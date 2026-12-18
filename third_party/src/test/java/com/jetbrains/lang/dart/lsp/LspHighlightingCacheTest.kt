/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspHighlightingCache
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import kotlinx.coroutines.*
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class LspHighlightingCacheTest : BasePlatformTestCase() {
    private val queue = LinkedBlockingDeque<Pair<Job, Runnable>>()
    private val scope = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(context.job to block)
        }
    })
    private lateinit var file: VirtualFile
    private val replies = mutableListOf<CompletableDeferred<String?>>()
    private var supported = true
    private var published = 0

    private inner class Cache(override val cancellablePull: Boolean) : LspHighlightingCache<String>(project) {
        override fun isSupportedForFile(file: VirtualFile) = supported
        override suspend fun sendRequest(file: VirtualFile): List<Pair<Range, String>>? {
            val value = CompletableDeferred<String?>().also { replies.add(it) }.await() ?: return null
            return listOf(Range(Position(0, 0), Position(0, 1)) to value)
        }
        override suspend fun onResponseReceived(file: VirtualFile) { published++ }
    }

    override fun setUp() {
        super.setUp()
        file = myFixture.addFileToProject("source.txt", "abc").virtualFile
        project.replaceService(LspCoroutineScopeService::class.java, LspCoroutineScopeService(scope), testRootDisposable)
    }

    override fun tearDown() {
        try {
            scope.cancel()
            drain()
        } finally {
            super.tearDown()
        }
    }

    private fun Cache.pull() = ApplicationManager.getApplication().executeOnPooledThread(Callable {
        ReadAction.compute<List<String>, RuntimeException> { getHighlightings(file).map { it.highlightingInfo } }
    }).get(10, TimeUnit.SECONDS)

    private fun runNext(last: Boolean = false) {
        runTask(if (last) queue.removeLast() else queue.removeFirst())
    }

    // readAction can switch dispatchers. Pump this response to completion without starting its retry.
    private fun finishResponse(value: String) {
        replies.last().complete(value)
        val owner = queue.first.first
        val done = Runnable {}
        owner.invokeOnCompletion { queue.addLast(owner to done) }
        val pending = mutableListOf<Pair<Job, Runnable>>()
        while (true) {
            val task = checkNotNull(queue.pollFirst(10, TimeUnit.SECONDS)) { "Response did not finish" }
            if (task.second === done) break
            if (task.first === owner) runTask(task) else pending.add(task)
        }
        queue.addAll(pending)
    }

    private fun runTask(task: Pair<Job, Runnable>) {
        ApplicationManager.getApplication().executeOnPooledThread(task.second).get(10, TimeUnit.SECONDS)
    }

    private fun drain() {
        while (queue.isNotEmpty()) runNext()
    }

    private fun advanceGeneration() {
        val tracker = PsiModificationTracker.getInstance(project)
        val before = tracker.modificationCount
        myFixture.addFileToProject("change$before.txt", "change")
        assertTrue(tracker.modificationCount > before)
    }

    fun testDelayedOldLaunchCannotDisplaceNewGeneration() {
        val cache = Cache(true)
        cache.pull()
        val old = queue.single().first
        advanceGeneration()
        cache.pull()
        val current = queue.last().first
        runNext(last = true)
        // A delayed launch sampling PSI now would claim the third generation and cancel current.
        advanceGeneration()
        drain()
        assertTrue("the delayed launch cancelled the newer pull", current.isActive)
        assertTrue(old.isCancelled)
        assertEquals(1, replies.size)
        finishResponse("stale")
        drain()
        assertEquals(0, published)
        assertEquals(2, replies.size)
        cache.pull()
        assertTrue(queue.isEmpty())
        finishResponse("current")
        drain()
        assertEquals(listOf("current"), cache.pull())
        assertEquals(1, published)
    }

    fun testUnsupportedReadPreservesMarkerSnapshot() {
        val cache = Cache(true)
        cache.pull()
        drain()
        finishResponse("cached")
        supported = false
        assertTrue(cache.pull().isEmpty())
        supported = true
        assertEquals(listOf("cached"), cache.pull())
        assertTrue(queue.isEmpty())
        assertEquals(1, published)
    }

    fun testUnsupportedReadLeavesMarkerPullRunning() {
        val cache = Cache(true)
        cache.pull()
        val pull = queue.single().first
        drain()
        supported = false
        assertTrue(cache.pull().isEmpty())
        assertTrue(pull.isActive)
        supported = true
        cache.pull()
        assertTrue(queue.isEmpty())
        finishResponse("current")
        assertEquals(listOf("current"), cache.pull())
        assertEquals(1, published)
    }

    fun testCloseCancelsRunningMarkerPull() = checkRunningPullCancellation { fileClosed(file) }

    fun testClearCancelsRunningMarkerPull() = checkRunningPullCancellation { clearCache() }

    private fun checkRunningPullCancellation(close: Cache.() -> Unit) {
        val cache = Cache(true)
        cache.pull()
        drain()
        finishResponse("cached")
        advanceGeneration()
        assertEquals(listOf("cached"), cache.pull())
        val pull = queue.single().first
        drain()
        assertEquals(2, replies.size)
        cache.close()
        assertTrue(pull.isCancelled)
        replies.last().complete("obsolete")
        drain()
        assertEquals(1, published)
        assertTrue(cache.pull().isEmpty())
        drain()
        assertEquals(3, replies.size)
    }

    fun testCloseAndClearInvalidateQueuedPulls() {
        val cache = Cache(true)
        cache.pull()
        cache.fileClosed(file)
        drain()
        assertTrue(replies.isEmpty())
        cache.pull()
        cache.clearCache()
        drain()
        assertTrue(replies.isEmpty())
    }

    fun testUnsupportedStaleResponseCannotRetry() {
        val cache = Cache(true)
        cache.pull()
        drain()
        advanceGeneration()
        supported = false
        finishResponse("obsolete")
        drain()
        assertEquals(1, replies.size)
        assertEquals(0, published)
    }

    fun testCloseInvalidatesRetryBeforeItRuns() {
        val cache = Cache(true)
        cache.pull()
        drain()
        advanceGeneration()
        finishResponse("obsolete")
        assertEquals(1, queue.size)
        cache.fileClosed(file)
        drain()
        assertEquals(1, replies.size)
        assertEquals(0, published)
    }

    fun testReplacedPullCleanupCannotRemoveNewOwnerAndNullAllowsRetry() {
        val cache = Cache(true)
        cache.pull()
        drain()
        advanceGeneration()
        cache.pull()
        runNext(last = true)
        drain()
        cache.pull()
        assertTrue(queue.isEmpty())
        assertEquals(2, replies.size)
        replies.last().complete(null)
        drain()
        cache.pull()
        drain()
        assertEquals(3, replies.size)
        finishResponse("retry")
        drain()
        assertEquals(listOf("retry"), cache.pull())
        assertEquals(1, published)
    }

    fun testCancellationBeforeDispatchAndFailedRequestReleaseGeneration() {
        val cache = Cache(true)
        cache.pull()
        queue.single().first.cancel()
        drain()
        assertTrue(replies.isEmpty())
        cache.pull()
        drain()
        replies.single().completeExceptionally(CancellationException("request cancelled"))
        drain()
        cache.pull()
        drain()
        assertEquals(2, replies.size)
        assertEquals(0, published)
    }

    fun testNonMarkerPullStillDeduplicatesAndRetriesStaleResponse() {
        val cache = Cache(false)
        cache.pull()
        cache.pull()
        drain()
        advanceGeneration()
        finishResponse("obsolete")
        drain()
        assertEquals(2, replies.size)
        finishResponse("fresh")
        drain()
        assertEquals(listOf("fresh"), cache.pull())
        assertEquals(1, published)
    }
}
