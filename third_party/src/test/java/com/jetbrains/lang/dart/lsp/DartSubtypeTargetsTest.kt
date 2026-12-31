/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.Lsp4jServer
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.lang.dart.sdk.DartConfigurable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.future.await
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.HoverParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TypeHierarchyItem
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.TextDocumentService
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class DartSubtypeTargetsTest : BasePlatformTestCase() {
    private val range = Range(Position(0, 0), Position(0, 5))
    private val params = TypeHierarchySubtypesParams(TypeHierarchyItem("Parent", SymbolKind.Class, "file:///parent.dart", range, range))
    private var pending = CompletableFuture<List<TypeHierarchyItem>>()
    private val hover = CompletableFuture<Hover>()
    private val custom = CompletableFuture<Any>()
    private lateinit var owner: TestOwner
    private lateinit var adapter: DartSubtypeTargets
    private var synchronousFailure: IllegalStateException? = null
    private var notifications = 0
    private var getters = 0
    @Volatile private var calls = 0
    private lateinit var dir: Path
    private lateinit var parentDocument: Document
    private var enabled = false

    override fun setUp() {
        super.setUp()
        owner = TestOwner()
        adapter = DartSubtypeTargets(project, { owner })
        dir = Files.createTempDirectory("adapter-targets")
        enabled = DartConfigurable.isExperimentalLspFeaturesEnabled(project)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
    }

    override fun tearDown() {
        try {
            adapter.serverStopped()
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, enabled)
            dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private inner class TestOwner : LspServer {
        override val project get() = this@DartSubtypeTargetsTest.project
        override val providerClass = DartLspServerSupportProvider::class.java
        override val descriptor = DartLspServerDescriptor(project)
        override val initializeResult = null
        @Volatile override var state = LspServerState.Running
        lateinit var connection: DartLanguageServer
        val queued = CompletableFuture<Unit>()
        val finished = CompletableFuture<Unit>()
        var gate: CompletableDeferred<Unit>? = null
        var skip = false

        override suspend fun <T> sendRequest(lsp4jSender: (Lsp4jServer) -> CompletableFuture<T>): T? {
            queued.complete(Unit)
            try {
                gate?.await()
                if (skip) return null
                assertFalse(ApplicationManager.getApplication().isReadAccessAllowed)
                return lsp4jSender(connection).await()
            } finally {
                finished.complete(Unit)
            }
        }

        override fun sendNotification(lsp4jSender: (Lsp4jServer) -> Unit) = error("Unexpected notification")
        override fun <T> sendRequestSync(timeoutMs: Int, lsp4jSender: (Lsp4jServer) -> CompletableFuture<T>): T? =
            error("Synchronous request")
        override fun getDocumentIdentifier(file: VirtualFile) = error("Unexpected document lookup")
        override fun getDocumentVersion(document: Document) = error("Unexpected version lookup")
    }

    private fun textService(hoverResponse: CompletableFuture<Hover>): TextDocumentService =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TextDocumentService::class.java)) { _, method, args ->
            when (method.name) {
                "typeHierarchySubtypes" -> {
                    assertSame(params, args[0])
                    calls++
                    synchronousFailure?.let { throw it }
                    pending
                }
                "hover" -> hoverResponse
                else -> error("Unexpected request $method")
            }
        } as TextDocumentService

    private fun server(adapter: DartSubtypeTargets? = this.adapter): DartLanguageServer {
        val text = textService(hover)
        return serverWithService(adapter) {
            getters++
            text
        }
    }

    private fun serverWithService(adapter: DartSubtypeTargets? = null, service: () -> TextDocumentService): DartLanguageServer {
        val original = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DartLanguageServer::class.java)) { _, method, _ ->
            when (method.name) {
                "getTextDocumentService" -> service()
                "initialized" -> {
                    notifications++
                    null
                }
                "reanalyze" -> custom
                else -> error("Unexpected server method $method")
            }
        } as DartLanguageServer
        val wrapped = adapter?.wrap(original) ?: owner.descriptor.wrapLsp4jServer(original) as DartLanguageServer
        owner.connection = wrapped
        return wrapped
    }

    private fun target(uriValue: String) = TypeHierarchyItem("Child", SymbolKind.Class, uriValue, range, range)

    private fun await(response: CompletableFuture<*>) {
        PlatformTestUtil.waitWithEventsDispatching("Subtype response", { response.isDone }, 5)
    }

    private fun resolve(input: List<TypeHierarchyItem>): List<TypeHierarchyItem> {
        val before = calls
        pending = CompletableFuture()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending.complete(input)
        await(result)
        assertEquals(before + 1, calls)
        return result.getNow(null)
    }

    fun testOnlyDeletedChild() {
        val child = Files.createFile(dir.resolve("child.dart"))
        val stale = target(child.toUri().toString())
        Files.delete(child)
        assertEquals(emptyList<TypeHierarchyItem>(), resolve(listOf(stale)))
    }

    fun testSurvivorsAndUnknownUrisRetainIdentityAndOrder() {
        val valid = target(Files.createFile(dir.resolve("a b.dart")).toUri().toString())
        val remote = target("file://server/share/remote.dart")
        val virtual = target("dart:core")
        val invalid = target("file://%zz")
        val deleted = target(dir.resolve("missing.dart").toUri().toString())
        val input = listOf(remote, deleted, valid, virtual, invalid, valid)
        val result = resolve(input)
        assertEquals(6, input.size)
        assertEquals(listOf(remote, valid, virtual, invalid, valid), result)
        assertSame(valid, result[1])
    }

    fun testRecreatedAfterDeletion() {
        val path = Files.createFile(dir.resolve("new.dart"))
        val item = target(path.toUri().toString())
        Files.delete(path)
        assertTrue(resolve(listOf(item)).isEmpty())
        Files.createFile(path)
        assertSame(item, resolve(listOf(item)).single())
    }

    fun testUnsavedDocumentStillBackedByVfs() {
        val path = Files.createFile(dir.resolve("overlay.dart"))
        val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) { "Missing overlay file" }
        val manager = FileDocumentManager.getInstance()
        val doc = checkNotNull(manager.getDocument(file)) { "Missing overlay document" }
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("class Child {}") }
        try {
            assertTrue(manager.isDocumentUnsaved(doc))
            Files.move(path, dir.resolve("backup"))
            assertTrue(Files.notExists(path))
            val item = target(path.toUri().toString())
            assertSame(item, resolve(listOf(item)).single())
        } finally {
            if (Files.exists(dir.resolve("backup"))) Files.move(dir.resolve("backup"), path)
            manager.saveDocument(doc)
        }
    }

    fun testDisabledPassesThrough() {
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        val item = target(dir.resolve("gone.dart").toUri().toString())
        assertSame(item, resolve(listOf(item)).single())
    }

    fun testCustomRequestAndJavaDefaultHoverPassThrough() {
        val server = server(null)
        assertSame(custom, server.reanalyze())
        assertSame(hover, server.textDocumentService.hover(HoverParams()))
    }

    fun testNullAndErrorAreNotEmptySuccess() {
        val text = server().textDocumentService
        val result = text.typeHierarchySubtypes(params)
        pending.complete(null)
        await(result)
        assertNull(result.getNow(null))
        pending = CompletableFuture()
        val failure = IllegalStateException("subtype lookup failed")
        val failed = text.typeHierarchySubtypes(params)
        pending.completeExceptionally(failure)
        await(failed)
        try {
            failed.getNow(null)
            fail("Expected failure")
        } catch (e: CompletionException) {
            assertSame(failure, e.cause)
        }
    }

    private fun contentModified() = ResponseErrorException(
        ResponseError(ResponseErrorCode.ContentModified, "Document was modified before operation completed", null)
    )

    private fun openParent() {
        val path = Files.writeString(dir.resolve("parent.dart"), "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}")
        val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)) { "Missing parent file" }
        parentDocument = checkNotNull(FileDocumentManager.getInstance().getDocument(file)) { "Missing parent document" }
        params.item.uri = file.url
        params.item.data = mapOf("ref" to "anchor")
        params.item.name = "Anchor"
        params.item.selectionRange = Range(Position(0, 6), Position(0, 12))
    }

    fun testContentModifiedRecoversSurvivingSubtypeAndStillFiltersDeletedFiles() {
        openParent()
        val sentinel = TypeHierarchyItem("Sentinel", SymbolKind.Class, params.item.uri, range, Range(Position(1, 6), Position(1, 14)))
        val deleted = target(dir.resolve("child.dart").toUri().toString())
        val first = pending
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending = CompletableFuture.completedFuture(listOf(deleted, sentinel))
        first.completeExceptionally(contentModified())
        await(result)
        assertEquals(2, calls)
        assertTrue(owner.queued.isDone)
        assertSame(sentinel, result.getNow(null).single())
        assertEquals(1, getters)
    }

    fun testContentModifiedWithoutRunningOwnerDoesNotBypassTheRequestQueue() {
        openParent()
        val result = server(null).textDocumentService.typeHierarchySubtypes(params)
        val first = pending
        pending = CompletableFuture.completedFuture(listOf(target(params.item.uri)))
        val failure = contentModified()
        first.completeExceptionally(failure)
        await(result)
        assertEquals(1, calls)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
    }

    fun testShutdownDropsQueuedRecoveryWithoutLeavingTheCallerPending() {
        openParent()
        owner.gate = CompletableDeferred()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending.completeExceptionally(contentModified())
        await(owner.queued)
        adapter.serverStopped()
        await(result)
        assertTrue(result.isCancelled)
        assertEquals(1, calls)
    }

    fun testServerStopsBetweenEnqueueAndDispatch() {
        openParent()
        val gate = CompletableDeferred<Unit>()
        owner.gate = gate
        val failure = contentModified()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending.completeExceptionally(failure)
        await(owner.queued)
        owner.state = LspServerState.ShutdownNormally
        gate.complete(Unit)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testReplacementConnectionCannotReceiveAnOldRequest() {
        openParent()
        val original = server().textDocumentService
        owner.connection = server()
        val failure = contentModified()
        val result = original.typeHierarchySubtypes(params)
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testSkippedSendPreservesContentModified() {
        openParent()
        owner.skip = true
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testNullRecoveryReplyRemainsNull() {
        openParent()
        val first = pending
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending = CompletableFuture.completedFuture(null)
        first.completeExceptionally(contentModified())
        await(result)
        assertNull(result.getNow(null))
        assertEquals(2, calls)
    }

    fun testSynchronousFailureCompletesTheQueuedRequestExceptionally() {
        openParent()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val failure = IllegalStateException("Connection unavailable")
        synchronousFailure = failure
        pending.completeExceptionally(contentModified())
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(2, calls)
    }

    fun testRepeatedContentModifiedIsNotAnEmptySuccessOrAnUnboundedLoop() {
        openParent()
        val first = pending
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val last = contentModified()
        pending = CompletableFuture.failedFuture(last)
        first.completeExceptionally(CompletionException(contentModified()))
        await(result)
        assertEquals(2, calls)
        assertSame(last, result.handle { _, failure -> failure }.getNow(null))
    }

    fun testChangedParentDoesNotReplayAnObsoletePosition() {
        openParent()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        WriteCommandAction.runWriteCommandAction(project) { parentDocument.insertString(0, "// moved\n") }
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testParentEditedWhileRecoveryIsQueuedDoesNotReplay() {
        openParent()
        val gate = CompletableDeferred<Unit>()
        owner.gate = gate
        val text = server().textDocumentService
        val result = text.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(owner.queued)
        WriteCommandAction.runWriteCommandAction(project) { parentDocument.insertString(0, "// moved\n") }
        gate.complete(Unit)
        await(result)
        assertEquals(1, calls)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
    }

    fun testParentEditedDuringRecoveryCannotReturnObsoleteTargets() {
        openParent()
        val first = pending
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending = CompletableFuture()
        first.completeExceptionally(failure)
        PlatformTestUtil.waitWithEventsDispatching("Replacement request", { calls == 2 || result.isDone }, 5)
        assertEquals(2, calls)
        WriteCommandAction.runWriteCommandAction(project) { parentDocument.insertString(0, "// moved\n") }
        pending.complete(listOf(target(params.item.uri)))
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
    }

    fun testRenamedParentDoesNotReplayTheOldUri() {
        openParent()
        val text = server().textDocumentService
        val result = text.typeHierarchySubtypes(params)
        val file = checkNotNull(FileDocumentManager.getInstance().getFile(parentDocument)) { "Missing source file" }
        WriteCommandAction.runWriteCommandAction(project) { file.rename(this, "renamed.dart") }
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testMissingServerReferenceDoesNotTriggerRecovery() {
        openParent()
        params.item.data = null
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testCancelledRequestCodeDoesNotTriggerRecovery() {
        openParent()
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        val failure = ResponseErrorException(ResponseError(ResponseErrorCode.RequestCancelled, "cancelled", null))
        pending.completeExceptionally(failure)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testDisabledWhileRecoveringDoesNotSendAnotherRequest() {
        openParent()
        val gate = CompletableDeferred<Unit>()
        owner.gate = gate
        val text = server().textDocumentService
        val result = text.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        await(owner.queued)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        gate.complete(Unit)
        await(result)
        assertSame(failure, result.handle { _, error -> error }.getNow(null))
        assertEquals(1, calls)
    }

    fun testCancellationReachesReplacementRequest() {
        openParent()
        val first = pending
        val result = server().textDocumentService.typeHierarchySubtypes(params)
        pending = CompletableFuture()
        first.completeExceptionally(contentModified())
        PlatformTestUtil.waitWithEventsDispatching("Replacement request", { calls == 2 || result.isDone }, 5)
        assertEquals(2, calls)
        assertTrue(result.cancel(true))
        await(pending)
        assertTrue(pending.isCancelled)
    }

    fun testCancellationBeforeRecoveryPreventsAnotherRequest() {
        openParent()
        val gate = CompletableDeferred<Unit>()
        owner.gate = gate
        val text = server().textDocumentService
        val result = text.typeHierarchySubtypes(params)
        pending.completeExceptionally(contentModified())
        await(owner.queued)
        assertTrue(result.cancel(true))
        gate.complete(Unit)
        await(owner.finished)
        assertTrue(result.isCancelled)
        assertEquals(1, calls)
    }

    fun testCancellationBothWays() {
        val text = server().textDocumentService
        assertTrue(text.typeHierarchySubtypes(params).cancel(true))
        assertTrue(pending.isCancelled)
        pending = CompletableFuture()
        val result = text.typeHierarchySubtypes(params)
        pending.cancel(false)
        await(result)
        assertTrue(result.isCancelled)
    }

    fun testNoEagerOrDuplicateServiceAccessAndDefaultNotificationForwarded() {
        val server = server()
        server.initialized(InitializedParams())
        assertEquals(1, notifications)
        assertEquals(0, getters)
        assertSame(hover, server.textDocumentService.hover(HoverParams()))
        assertEquals(1, getters)
    }

    fun testReusesServiceProxyAcrossFlagChangesWithoutFreezingSubtypePolicy() {
        val server = server()
        val text = server.textDocumentService
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        assertTrue("Disabling the flag replaced the service proxy", text === server.textDocumentService)
        assertSame(pending, text.typeHierarchySubtypes(params))
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
        assertTrue("Re-enabling the flag replaced the service proxy", text === server.textDocumentService)
        val result = text.typeHierarchySubtypes(params)
        pending.complete(listOf(target(dir.resolve("deleted.dart").toUri().toString())))
        await(result)
        assertTrue(result.getNow(null).isEmpty())
        assertEquals(3, getters)
        assertEquals(2, calls)
    }

    fun testServiceReplacementDoesNotRetargetEarlierProxies() {
        var delegate = textService(hover)
        val server = serverWithService { delegate }
        val original = server.textDocumentService
        val replacementHover = CompletableFuture<Hover>()
        delegate = textService(replacementHover)
        val replacement = server.textDocumentService
        assertTrue("A new delegate needs its own proxy", original !== replacement)
        assertTrue("The replacement proxy was not reused", replacement === server.textDocumentService)
        assertSame(hover, original.hover(HoverParams()))
        assertSame(replacementHover, replacement.hover(HoverParams()))
    }

    fun testConcurrentFirstAccessSharesOneProxyPerConnection() {
        val adapter = DartSubtypeTargets(project, { owner })
        val delegate = textService(hover)
        val server = serverWithService(adapter) { delegate }
        val start = CompletableFuture<Unit>()
        val requests = List(16) { start.thenApplyAsync { server.textDocumentService } }
        start.complete(Unit)
        await(CompletableFuture.allOf(*requests.toTypedArray()))
        val text = server.textDocumentService
        assertTrue("Concurrent getters returned different proxies", requests.all { it.getNow(null) === text })
        assertTrue("Two connections shared a proxy", text !== serverWithService(adapter) { delegate }.textDocumentService)
        assertSame(hover, text.hover(HoverParams()))
    }

    fun testRejectedSchedulingCannotStrandTheResponse() {
        val failure = RejectedExecutionException("Executor unavailable")
        assertRejected(failure, DartSubtypeTargets(project, { owner }) { throw failure })
    }

    fun testRejectedSubmissionCannotStrandTheResponse() {
        val failure = RejectedExecutionException("Task rejected")
        assertRejected(failure, DartSubtypeTargets(project, { owner }) { Executor { throw failure } })
    }

    private fun assertRejected(failure: RejectedExecutionException, adapter: DartSubtypeTargets) {
        val result = server(adapter).textDocumentService.typeHierarchySubtypes(params)
        pending.complete(listOf(target("dart:core")))
        assertTrue("Response left pending", result.isCompletedExceptionally)
        try {
            result.getNow(null)
            fail("Expected rejection")
        } catch (e: CompletionException) {
            assertSame(failure, e.cause)
        }
    }

    fun testCancelWhileFilteringIsQueued() {
        val queue = mutableListOf<Runnable>()
        val service = server(DartSubtypeTargets(project, { owner }) { Executor { queue.add(it) } }).textDocumentService
        val result = service.typeHierarchySubtypes(params)
        pending.complete(listOf(target("dart:core")))
        assertFalse(result.isDone)
        assertTrue(result.cancel(true))
        queue.single().run()
        assertTrue(result.isCancelled)
    }
}
