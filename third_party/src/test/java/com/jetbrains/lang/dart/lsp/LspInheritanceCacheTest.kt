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
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspHighlightingCache
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Adapted from JetBrains LspHighlightingCacheTest (e7be2e98) for the snapshot's nullable pull result.
class LspInheritanceCacheTest : BasePlatformTestCase() {
    private class Cache(project: Project, override val quiescenceDelay: Duration?) : LspHighlightingCache<String>(project) {
        val requests = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        val accepted = AtomicInteger()
        override fun isSupportedForFile(file: VirtualFile) = true

        override suspend fun sendRequest(file: VirtualFile): List<Pair<Range, String>> {
            val app = ApplicationManager.getApplication()
            check(!app.isDispatchThread && !app.isReadAccessAllowed)
            val gate = CompletableDeferred<Unit>()
            requests.add(gate)
            // Model an uncooperative transport that can return after cancellation.
            withContext(NonCancellable) { gate.await() }
            return listOf(Range(Position(0, 0), Position(0, 1)) to "value")
        }

        override suspend fun onResponseReceived(file: VirtualFile) {
            accepted.incrementAndGet()
        }
    }

    private fun withCache(delay: Duration, test: (Cache, VirtualFile) -> Unit) {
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
            cache.requests.forEach { it.complete(Unit) }
        }
    }

    fun testOtherCachesStillRefreshOnUnrelatedPsiChange() {
        val file = myFixture.configureByText("a.txt", "hello").virtualFile
        val cache = Cache(project, null)
        fun pass() = LspCoroutineScopeService.getInstance(project).cs.future { readAction { cache.getHighlightings(file) } }
        try {
            pass()
            waitFor { cache.requests.size == 1 }
            cache.requests.single().complete(Unit)
            waitFor { cache.accepted.get() == 1 }
            myFixture.addFileToProject("other.txt", "other")
            val second = pass()
            waitFor { second.isDone && cache.requests.size == 2 }
            assertEquals("value", second.getNow(emptyList()).single().highlightingInfo)
        } finally {
            cache.clearCache()
            cache.requests.forEach { it.complete(Unit) }
        }
    }

    fun testFirstPullSkipsDelayAndCloseEvictsEvenWithoutStampChange() = withCache(60.seconds) { cache, file ->
        cache.requests.single().complete(Unit)
        waitFor { cache.accepted.get() == 1 }
        cache.fileClosed(file)
        cache.schedulePull(file)
        waitFor { cache.requests.size == 2 }
    }

    fun testOtherFileKeepsRequestButForcedRefreshSupersedesSameStamp() = withCache(Duration.ZERO) { cache, file ->
        val other = myFixture.addFileToProject("other.txt", "other")
        WriteCommandAction.runWriteCommandAction(project) {
            other.viewProvider.document.insertString(0, "X")
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
        val running = requireNotNull(cache.schedulePull(file))
        assertSame(running, cache.schedulePull(file))
        cache.forceFullRepull(file)
        assertTrue(running.isCancelled)
        cache.schedulePull(file)
        waitFor { cache.requests.size == 2 }
        cache.requests.forEach { it.complete(Unit) }
        waitFor { cache.accepted.get() == 1 }
        waitFor { running.isCompleted }
        assertNull(cache.schedulePull(file))
        assertEquals(2, cache.requests.size)
        assertEquals(1, cache.accepted.get())
    }

    fun testUndoToOriginalStampStillRepullsAndCloseCancelsSettlingPull() = withCache(150.milliseconds) { cache, file ->
        cache.requests.single().complete(Unit)
        waitFor { cache.accepted.get() == 1 }
        val document = myFixture.editor.document
        val stamp = document.modificationStamp
        WriteCommandAction.runWriteCommandAction(project) {
            document.insertString(0, "X")
            document.deleteString(0, 1)
            (document as DocumentEx).setModificationStamp(stamp)
        }
        cache.schedulePull(file)
        waitFor { cache.requests.size == 2 }
        cache.requests.last().complete(Unit)
        waitFor { cache.accepted.get() == 2 }
        cache.forceFullRepull(file)
        val settling = requireNotNull(cache.schedulePull(file))
        cache.fileClosed(file)
        waitFor { settling.isCompleted }
        assertTrue(settling.isCancelled)
        assertEquals(2, cache.requests.size)
    }

    private fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("marker pull", condition, 5)
}
