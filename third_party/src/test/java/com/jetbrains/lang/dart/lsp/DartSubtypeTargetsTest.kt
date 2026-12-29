/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.command.WriteCommandAction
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
    private var calls = 0
    private lateinit var dir: Path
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

    private fun server(adapter: DartSubtypeTargets? = null): DartLanguageServer {
        val text = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TextDocumentService::class.java)) { _, method, args ->
            when (method.name) {
                "typeHierarchySubtypes" -> {
                    assertSame(params, args[0])
                    calls++
                    pending
                }
                "hover" -> hover
                else -> error("Unexpected request $method")
            }
        } as TextDocumentService
        val original = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DartLanguageServer::class.java)) { _, method, _ ->
            when (method.name) {
                "getTextDocumentService" -> {
                    getters++
                    text
                }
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
