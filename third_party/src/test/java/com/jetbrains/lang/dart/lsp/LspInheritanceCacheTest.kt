// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspPullHighlightingCache
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspPullResult
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.future
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Deterministic response ordering is not controllable with a live Dart SDK.
class LspInheritanceCacheTest : BasePlatformTestCase() {
    private class Request(val job: Job) {
        val result = CompletableDeferred<LspPullResult<String>>()

        fun reply(name: String) {
            check(result.complete(LspPullResult.Full(listOf(Range(Position(0, 0), Position(0, 1)) to name))))
        }
    }

    private class Cache(project: Project, override val quiescenceDelay: Duration) : LspPullHighlightingCache<String>(project) {
        val requests = CopyOnWriteArrayList<Request>()
        val accepted = AtomicInteger()
        override fun isSupportedForFile(file: VirtualFile) = true

        override suspend fun sendRequest(file: VirtualFile): LspPullResult<String> {
            val app = ApplicationManager.getApplication()
            check(!app.isDispatchThread && !app.isReadAccessAllowed)
            val request = Request(currentCoroutineContext().job)
            requests.add(request)
            // A transport can finish even after the client cancels its request.
            return withContext(NonCancellable) { request.result.await() }
        }

        override suspend fun onResponseReceived(file: VirtualFile) {
            accepted.incrementAndGet()
        }
    }

    private fun withCache(delay: Duration = Duration.ZERO, test: (Cache, VirtualFile) -> Unit) {
        val file = myFixture.configureByText("a.txt", "hello").virtualFile
        val cache = Cache(project, delay)
        myFixture.editor.document.addDocumentListener(object : DocumentListener {
            override fun beforeDocumentChange(event: DocumentEvent) = cache.fileEdited(file, event)
        }, testRootDisposable)
        try {
            cache.schedulePull(file)
            waitFor { cache.requests.size == 1 }
            test(cache, file)
        } finally {
            cache.clearCache()
            cache.requests.forEach { it.result.cancel() }
        }
    }

    private fun read(cache: Cache, file: VirtualFile): List<Pair<Int, String>> {
        val result = LspCoroutineScopeService.getInstance(project).cs.future(Dispatchers.Default) {
            readAction { cache.getHighlightings(file).map { it.textRange.startOffset to it.highlightingInfo } }
        }
        waitFor { result.isDone }
        return result.getNow(emptyList())
    }

    fun testFirstPullSkipsDelayAndReopeningDoesNotReusePreviousResults() = withCache(60.seconds) { cache, file ->
        cache.requests.single().reply("previous")
        waitFor { cache.accepted.get() == 1 }
        assertEquals(listOf(0 to "previous"), read(cache, file))
        cache.fileClosed(file)
        assertEmpty(read(cache, file))
        waitFor { cache.requests.size == 2 }
        cache.requests.last().reply("reopened")
        waitFor { cache.accepted.get() == 2 }
        assertEquals(listOf(0 to "reopened"), read(cache, file))
    }

    fun testClosedFileRejectsLateResponseEvenAfterReopenAtSameStamp() = withCache { cache, file ->
        val original = cache.requests.single()
        cache.fileClosed(file)
        assertTrue(original.job.isCancelled)
        assertEmpty(read(cache, file))
        waitFor { cache.requests.size == 2 }
        cache.requests.last().reply("new")
        waitFor { cache.accepted.get() == 1 }
        original.reply("stale")
        waitFor { original.job.isCompleted }
        assertEquals(listOf(0 to "new"), read(cache, file))
        assertEquals(1, cache.accepted.get())
    }

    fun testOtherFileKeepsRequestButForcedRefreshSupersedesSameStamp() = withCache { cache, file ->
        val running = cache.requests.single()
        myFixture.addFileToProject("other.txt", "other")
        repeat(3) { assertEmpty(read(cache, file)) }
        assertFalse(running.job.isCancelled)
        cache.forceFullRepull(file)
        assertTrue(running.job.isCancelled)
        cache.schedulePull(file)
        waitFor { cache.requests.size == 2 }
        running.reply("old")
        waitFor { running.job.isCompleted }
        assertEmpty(read(cache, file))
        cache.requests.last().reply("new")
        waitFor { cache.accepted.get() == 1 }
        assertEquals(listOf(0 to "new"), read(cache, file))
        assertEquals(2, cache.requests.size)
    }

    fun testStaleResponseRetriggersWithoutAnotherDaemonPass() = withCache { cache, file ->
        val original = cache.requests.single()
        val document = myFixture.editor.document as DocumentEx
        WriteCommandAction.runWriteCommandAction(project) { document.setModificationStamp(document.modificationStamp + 1) }
        original.reply("old")
        waitFor { original.job.isCompleted && cache.requests.size == 2 }
        assertEquals(0, cache.accepted.get())
        cache.requests.last().reply("current")
        waitFor { cache.accepted.get() == 1 }
        assertEquals(listOf(0 to "current"), read(cache, file))
    }

    fun testBurstMovesOldAnchorOnceAndPublishesASingleReplacement() = withCache(150.milliseconds) { cache, file ->
        cache.requests.single().reply("old")
        waitFor { cache.accepted.get() == 1 }
        WriteCommandAction.runWriteCommandAction(project) {
            repeat(3) { myFixture.editor.document.insertString(0, "x") }
        }
        repeat(3) { assertEquals(listOf(3 to "old"), read(cache, file)) }
        waitFor { cache.requests.size == 2 }
        cache.requests.last().reply("replacement")
        waitFor { cache.accepted.get() == 2 }
        assertEquals(listOf(0 to "replacement"), read(cache, file))
        assertEquals(2, cache.requests.size)
    }

    fun testUndoToOriginalStampStillRepulls() = withCache { cache, file ->
        cache.requests.single().reply("old")
        waitFor { cache.accepted.get() == 1 }
        val document = myFixture.editor.document as DocumentEx
        val stamp = document.modificationStamp
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(0, "X")
            document.deleteString(0, 1)
            document.setModificationStamp(stamp)
        }
        cache.schedulePull(file)
        waitFor { cache.requests.size == 2 }
        cache.requests.last().reply("updated")
        waitFor { cache.accepted.get() == 2 }
        assertEquals(listOf(0 to "updated"), read(cache, file))
    }

    private fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("marker pull", condition, 5)
}
