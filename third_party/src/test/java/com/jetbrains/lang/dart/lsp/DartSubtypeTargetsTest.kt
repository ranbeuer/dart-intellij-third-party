/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.jetbrains.lang.dart.sdk.DartConfigurable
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
    private var notifications = 0
    private var getters = 0
    @Volatile private var calls = 0
    private lateinit var dir: Path
    private lateinit var parentDocument: Document
    private var enabled = false

    override fun setUp() {
        super.setUp()
        dir = Files.createTempDirectory("adapter-targets")
        enabled = DartConfigurable.isExperimentalLspFeaturesEnabled(project)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
    }

    override fun tearDown() {
        try {
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, enabled)
            dir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun textService(hoverResponse: CompletableFuture<Hover>): TextDocumentService =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TextDocumentService::class.java)) { _, method, args ->
            when (method.name) {
                "typeHierarchySubtypes" -> {
                    assertSame(params, args[0])
                    calls++
                    pending
                }
                "hover" -> hoverResponse
                else -> error("Unexpected request $method")
            }
        } as TextDocumentService

    private fun server(adapter: DartSubtypeTargets? = null): DartLanguageServer {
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
        return adapter?.wrap(original) ?: DartLspServerDescriptor(project).wrapLsp4jServer(original) as DartLanguageServer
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
        val server = server()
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
        assertSame(sentinel, result.getNow(null).single())
        assertEquals(1, getters)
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
        val queue = mutableListOf<Runnable>()
        val text = server(DartSubtypeTargets(project) { Executor { queue.add(it) } }).textDocumentService
        val result = text.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        WriteCommandAction.runWriteCommandAction(project) { parentDocument.insertString(0, "// moved\n") }
        queue.single().run()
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
        val queue = mutableListOf<Runnable>()
        val text = server(DartSubtypeTargets(project) { Executor { queue.add(it) } }).textDocumentService
        val result = text.typeHierarchySubtypes(params)
        val failure = contentModified()
        pending.completeExceptionally(failure)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        queue.single().run()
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
        val queue = mutableListOf<Runnable>()
        val text = server(DartSubtypeTargets(project) { Executor { queue.add(it) } }).textDocumentService
        val result = text.typeHierarchySubtypes(params)
        pending.completeExceptionally(contentModified())
        assertTrue(result.cancel(true))
        queue.single().run()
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
        val adapter = DartSubtypeTargets(project)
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
        assertRejected(failure, DartSubtypeTargets(project) { throw failure })
    }

    fun testRejectedSubmissionCannotStrandTheResponse() {
        val failure = RejectedExecutionException("Task rejected")
        assertRejected(failure, DartSubtypeTargets(project) { Executor { throw failure } })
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
        val service = server(DartSubtypeTargets(project) { Executor { queue.add(it) } }).textDocumentService
        val result = service.typeHierarchySubtypes(params)
        pending.complete(listOf(target("dart:core")))
        assertFalse(result.isDone)
        assertTrue(result.cancel(true))
        queue.single().run()
        assertTrue(result.isCancelled)
    }
}
