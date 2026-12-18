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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Adapted from JetBrains LspHighlightingCacheTest (e7be2e98) for the snapshot's nullable pull result.
class LspInheritanceCacheTest : BasePlatformTestCase() {
    private class Cache(project: Project, private val delay: Duration?) : LspHighlightingCache<String>(project) {
        val afterSample = AtomicReference<(() -> Unit)?>(null)
        override val quiescenceDelay: Duration?
            get() {
                val app = ApplicationManager.getApplication()
                if (!app.isDispatchThread && !app.isReadAccessAllowed) afterSample.getAndSet(null)?.invoke()
                return delay
            }

        val requests = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
        val accepted = AtomicInteger()
        @Volatile var lastSendNanos = 0L
        override fun isSupportedForFile(file: VirtualFile) = true

        override suspend fun sendRequest(file: VirtualFile): List<Pair<Range, String>> {
            val app = ApplicationManager.getApplication()
            check(!app.isDispatchThread && !app.isReadAccessAllowed)
            val gate = CompletableDeferred<Unit>()
            lastSendNanos = System.nanoTime()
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

    fun testCloseBeforeFirstSampleCancelsTheRegisteredJob() {
        val file = myFixture.configureByText("a.txt", "hello").virtualFile
        val cache = Cache(project, Duration.ZERO)
        // The first read cannot start until this write action exits.
        WriteCommandAction.runWriteCommandAction(project) {
            val job = requireNotNull(cache.schedulePull(file))
            cache.fileClosed(file)
            assertTrue(job.isCancelled)
        }
        assertTrue(cache.requests.isEmpty())
        assertEquals(0, cache.accepted.get())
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

    // Changing just the stamp intentionally bypasses the beforeDocumentChange listener.
    private fun advanceStamp() {
        val document = myFixture.editor.document as DocumentEx
        WriteCommandAction.runWriteCommandAction(project) { document.setModificationStamp(document.modificationStamp + 1) }
    }

    fun testEditAfterSampleBeforeSendUsesLatestDocument() = checkEditAfterSample {
        WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.insertString(0, "X") }
    }

    fun testStampChangeAfterSampleBeforeSendWithoutNotification() = checkEditAfterSample { advanceStamp() }

    private fun checkEditAfterSample(edit: () -> Unit) {
        val file = myFixture.configureByText("a.txt", "hello").virtualFile
        val cache = Cache(project, Duration.ZERO)
        myFixture.editor.document.addDocumentListener(object : DocumentListener {
            override fun beforeDocumentChange(event: DocumentEvent) = cache.fileEdited(file, event)
        }, testRootDisposable)
        val sampled = CountDownLatch(1)
        val resume = CountDownLatch(1)
        cache.afterSample.set {
            sampled.countDown()
            check(resume.await(5, TimeUnit.SECONDS)) { "Timed out waiting for the edit" }
        }
        try {
            cache.schedulePull(file)
            waitFor { sampled.count == 0L }
            edit()
            val latest = checkNotNull(cache.schedulePull(file)) { "The edited document needs a pull" }
            repeat(3) { assertSame(latest, cache.schedulePull(file)) }
            resume.countDown()
            waitFor { cache.requests.isNotEmpty() }
            cache.requests.single().complete(Unit)
            waitFor { latest.isCompleted }
            assertEquals("The first response must already be for the edited document", 1, cache.accepted.get())
            assertEquals(1, cache.requests.size)
            assertNull(cache.schedulePull(file))
        } finally {
            resume.countDown()
            cache.clearCache()
            cache.requests.forEach { it.complete(Unit) }
        }
    }

    fun testChangedStampWhileSettlingNeedsAFullStableWindow() = withCache(400.milliseconds) { cache, file ->
        cache.requests.single().complete(Unit)
        waitFor { cache.accepted.get() == 1 }
        advanceStamp()
        val settling = requireNotNull(cache.schedulePull(file))
        val halfway = System.nanoTime() + 200.milliseconds.inWholeNanoseconds
        waitFor { System.nanoTime() >= halfway }
        val changed = System.nanoTime()
        advanceStamp()
        repeat(5) { assertSame(settling, cache.schedulePull(file)) }
        waitFor { cache.requests.size == 2 }
        assertTrue("Sent before the new stamp settled", cache.lastSendNanos - changed >= 400.milliseconds.inWholeNanoseconds)
        assertSame(settling, cache.schedulePull(file))
        cache.requests.last().complete(Unit)
        waitFor { settling.isCompleted }
        assertEquals(2, cache.accepted.get())
        assertEquals(2, cache.requests.size)
    }

    fun testStaleResponseRetriggersWithoutAnotherDaemonPass() = withCache(Duration.ZERO) { cache, file ->
        val original = requireNotNull(cache.schedulePull(file))
        advanceStamp()
        cache.requests.single().complete(Unit)
        waitFor { original.isCompleted && cache.requests.size == 2 }
        assertEquals(0, cache.accepted.get())
        cache.requests.last().complete(Unit)
        waitFor { cache.accepted.get() == 1 }
        assertNull(cache.schedulePull(file))
    }

    fun testChangedStampSupersedesBlockedSendButDuplicatePassesShareItsReplacement() = withCache(Duration.ZERO) { cache, file ->
        val original = requireNotNull(cache.schedulePull(file))
        advanceStamp()
        val replacement = requireNotNull(cache.schedulePull(file))
        assertNotSame(original, replacement)
        assertTrue(original.isCancelled)
        repeat(5) { assertSame(replacement, cache.schedulePull(file)) }
        waitFor { cache.requests.size == 2 }
        cache.requests.first().complete(Unit)
        waitFor { original.isCompleted }
        assertEquals(0, cache.accepted.get())
        assertSame(replacement, cache.schedulePull(file))
        cache.requests.last().complete(Unit)
        waitFor { replacement.isCompleted }
        assertEquals(1, cache.accepted.get())
        assertNull(cache.schedulePull(file))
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
