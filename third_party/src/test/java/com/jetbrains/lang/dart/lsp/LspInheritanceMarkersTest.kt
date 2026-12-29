/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.google.gson.JsonObject
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspCommunicationChannel
import com.intellij.platform.dartlsp.api.LspServerDescriptor
import com.intellij.platform.dartlsp.api.LspServerManagerListener
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.api.customization.LspCustomization
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarker
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersDisabled
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersSupport
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.connector.Lsp4jServerConnectorSocket
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.future.future
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.Unregistration
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.jsonrpc.Endpoint
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.services.ServiceEndpoints
import org.eclipse.lsp4j.services.LanguageServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

class LspInheritanceMarkersTest : BasePlatformTestCase() {
    private val range = Range(Position(0, 0), Position(0, 1))
    private val calls = CopyOnWriteArrayList<String>()
    private val implementations = CopyOnWriteArrayList<CompletableFuture<Any>>()
    private val target = Location("file:///target.dart", range)
    private lateinit var root: DocumentSymbol
    private lateinit var server: LspServerImpl
    private lateinit var file: VirtualFile

    private fun members(count: Int) = List(count) { DocumentSymbol("m$it", SymbolKind.Method, range, range) }

    private fun open(
        memberCount: Int,
        container: SymbolKind = SymbolKind.Interface,
        dynamic: Boolean = false,
    ) {
        file = myFixture.configureByText("a.txt", "abc").virtualFile
        val descriptor = object : LspServerDescriptor(project, "Markers") {
            override val lspCommunicationChannel = LspCommunicationChannel.Socket(0, startProcess = false)
            override val lspCustomization = object : LspCustomization() {
                override val inheritanceMarkersCustomizer = LspInheritanceMarkersSupport()
            }
            override fun isSupportedFile(file: VirtualFile) = true
            override fun getFileUri(file: VirtualFile) = file.url
        }
        server = LspServerImpl(DartLspServerSupportProvider::class.java, descriptor, object : LspServerManagerListener {})
        root = DocumentSymbol("A", container, range, range).apply {
            children = members(memberCount)
        }
        val endpoint = object : Endpoint {
            override fun notify(method: String, parameter: Any?) { calls.add(method) }
            override fun request(method: String, parameter: Any?): CompletableFuture<Any> {
                calls.add(method)
                return when (method) {
                    "textDocument/documentSymbol" -> CompletableFuture.completedFuture(listOf(Either.forRight<Any, DocumentSymbol>(root)))
                    "textDocument/implementation" -> CompletableFuture<Any>().also { implementations.add(it) }
                    "textDocument/prepareTypeHierarchy" -> CompletableFuture.completedFuture(emptyList<Any>())
                    else -> error("Unexpected request $method")
                }
            }
        }
        // The snapshot has no in-process connector; inject the test endpoint instead of opening a socket.
        val connector = Lsp4jServerConnectorSocket(server)
        connector.lsp4jServer = ServiceEndpoints.toServiceObject(endpoint, LanguageServer::class.java)
        val capabilities = ServerCapabilities().apply {
            if (!dynamic) {
                setDocumentSymbolProvider(true)
                setImplementationProvider(true)
            }
            setTypeHierarchyProvider(true)
        }
        for ((field, value) in mapOf("lsp4jServerConnector" to connector, "initializeResult" to InitializeResult(capabilities), "state" to LspServerState.Running)) {
            LspServerImpl::class.java.getDeclaredField(field).apply { isAccessible = true }.set(server, value)
        }
        if (dynamic) {
            server.serverNotificationsHandler.registerCapability(RegistrationParams(listOf(
                Registration("impl", "textDocument/implementation", JsonObject()),
                Registration("symbols", "textDocument/documentSymbol", JsonObject()),
            )))
        }
        WriteAction.run<RuntimeException> { server.documentSyncManager.open(file) }
        waitFor { "textDocument/documentSymbol" in calls }
        assertEquals("textDocument/didOpen", calls.first())
    }

    override fun tearDown() {
        try {
            if (::server.isInitialized) {
                server.highlightingCacheRegistry.clearCache()
                server.requestExecutor.shutdownNow()
            }
        } finally {
            super.tearDown()
        }
    }

    private fun markers(): List<LspInheritanceMarker> {
        val result = LspCoroutineScopeService.getInstance(project).cs.future {
            readAction { server.highlightingCacheRegistry.inheritanceMarkersCache.getHighlightings(file).map { it.highlightingInfo } }
        }
        waitFor { result.isDone }
        return result.getNow(emptyList())
    }

    private fun answer(index: Int, vararg locations: Location) {
        check(implementations[index].complete(Either.forLeft<List<Location>, Any>(locations.toList())))
    }

    fun testOverLimitRemovesOldMarkersWithoutPartialQueries() {
        assertSame(LspInheritanceMarkersDisabled, LspCustomization().inheritanceMarkersCustomizer)
        open(1)
        waitFor { implementations.size == 1 }
        answer(0, target)
        waitFor { markers().singleOrNull()?.targets == listOf(target) }
        val before = calls.size
        root.children = members(200) // 201 candidates including the container
        server.highlightingCacheRegistry.invalidatePulledResults(file)
        waitFor { markers().isEmpty() }
        assertEquals(listOf("textDocument/documentSymbol"), calls.drop(before))
    }

    fun testExactlyAtLimitCompletesAllMethodsWithBoundedConcurrency() {
        open(199)
        waitFor { implementations.size == 4 }
        for (index in 0 until 199) {
            waitFor { implementations.size > index }
            assertTrue("More than four outstanding requests", implementations.size - index <= 4)
            answer(index, target)
        }
        waitFor { markers().size == 199 }
        val result = markers()
        assertEquals((0 until 199).map { "m$it" }.toSet(), result.map { it.symbolName }.toSet())
        assertTrue(result.all { it.targets == listOf(target) })
        assertEquals(199, implementations.size)
    }

    fun testDuplicateAndSelfLocationsNeverAppearAsDestinations() {
        open(1)
        waitFor { implementations.size == 1 }
        answer(0, target, Location(file.url, range), target)
        waitFor { markers().singleOrNull()?.targets == listOf(target) }
        assertEquals("m0", markers().single().symbolName)
    }

    fun testFailedMemberDoesNotHideSiblingAndReopenRecoversAtSameStamp() {
        open(2)
        val stamp = myFixture.editor.document.modificationStamp
        waitFor { implementations.size == 2 }
        implementations.first().completeExceptionally(IllegalStateException("Transient implementation failure"))
        answer(1, target)
        waitFor { markers().singleOrNull()?.targets == listOf(target) }
        WriteAction.run<RuntimeException> {
            server.documentSyncManager.close(file)
            server.documentSyncManager.open(file)
        }
        waitFor { implementations.size == 4 }
        answer(2, target)
        answer(3, target)
        waitFor { markers().size == 2 }
        assertEquals(setOf("m0", "m1"), markers().map { it.symbolName }.toSet())
        assertTrue(markers().all { it.targets == listOf(target) })
        assertEquals(stamp, myFixture.editor.document.modificationStamp)
    }

    fun testEmptyNullAndSelfOnlyResultsDoNotProducePhantomSiblings() {
        open(4)
        waitFor { implementations.size == 4 }
        answer(0)
        implementations[1].complete(null)
        answer(2, Location(file.url, range))
        answer(3, target)
        waitFor { markers().singleOrNull()?.targets == listOf(target) }
        assertEquals(1, markers().size)
        assertEquals(4, implementations.size)
    }

    fun testWithdrawDocumentSymbolsHidesPreviouslyVisibleMarkers() {
        open(1, dynamic = true)
        waitFor { implementations.size == 1 }
        answer(0, target)
        waitFor { markers().singleOrNull()?.targets == listOf(target) }
        val symbols = Unregistration("symbols", "textDocument/documentSymbol")
        server.serverNotificationsHandler.unregisterCapability(UnregistrationParams(listOf(symbols)))
        assertFalse(server.highlightingCacheRegistry.inheritanceMarkersCache.isSupportedForFile(file))
        assertEmpty(markers())
        assertEquals(1, implementations.size)
    }

    private fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("marker requests", condition, 5)
}
