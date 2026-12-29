/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspCommunicationChannel
import com.intellij.platform.dartlsp.api.LspServerDescriptor
import com.intellij.platform.dartlsp.api.LspServerManagerListener
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.api.customization.LspCustomization
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarker
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkerKind
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersDisabled
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersSupport
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.connector.Lsp4jServerConnectorSocket
import com.intellij.platform.dartlsp.impl.features.lineMarkers.LspInheritanceMarkerNavigationHandler
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import org.eclipse.lsp4j.TypeHierarchyItem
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
    private val cached = listOf(Location("file:///old", range))
    private var prepare: List<TypeHierarchyItem>? = emptyList()
    private var subtypes: List<TypeHierarchyItem>? = emptyList()
    private lateinit var server: LspServerImpl
    private lateinit var file: VirtualFile

    private fun open(
        memberCount: Int,
        container: SymbolKind = SymbolKind.Interface,
        support: LspInheritanceMarkersSupport = LspInheritanceMarkersSupport(),
        dynamic: Boolean = false,
    ) {
        file = myFixture.configureByText("a.txt", "abc").virtualFile
        val descriptor = object : LspServerDescriptor(project, "Markers") {
            override val lspCommunicationChannel = LspCommunicationChannel.Socket(0, startProcess = false)
            override val lspCustomization = object : LspCustomization() {
                override val inheritanceMarkersCustomizer = support
            }
            override fun isSupportedFile(file: VirtualFile) = true
            override fun getFileUri(file: VirtualFile) = file.url
        }
        server = LspServerImpl(DartLspServerSupportProvider::class.java, descriptor, object : LspServerManagerListener {})
        val root = DocumentSymbol("A", container, range, range).apply {
            children = List(memberCount) { DocumentSymbol("m$it", SymbolKind.Method, range, range) }
        }
        val endpoint = object : Endpoint {
            override fun notify(method: String, parameter: Any?) { calls.add(method) }
            override fun request(method: String, parameter: Any?): CompletableFuture<Any> {
                calls.add(method)
                return when (method) {
                    "textDocument/documentSymbol" -> CompletableFuture.completedFuture(listOf(Either.forRight<Any, DocumentSymbol>(root)))
                    "textDocument/implementation" -> CompletableFuture<Any>().also { implementations.add(it) }
                    "textDocument/prepareTypeHierarchy" -> CompletableFuture.completedFuture(prepare)
                    "typeHierarchy/subtypes" -> CompletableFuture.completedFuture(subtypes)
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

    fun testDefaultDisabledAndCandidateLimitIncludesContainer() {
        assertSame(LspInheritanceMarkersDisabled, LspCustomization().inheritanceMarkersCustomizer)
        open(200)
        val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
        val request = cache.schedulePull(file)
        waitFor { request == null || request.isCompleted }
        assertNull(cache.schedulePull(file))
        assertEquals(listOf("textDocument/didOpen", "textDocument/documentSymbol"), calls.toList())
    }

    fun testContextualNamespaceOptInDoesNotTreatItsMembersAsClassMethods() {
        open(200, SymbolKind.Namespace, object : LspInheritanceMarkersSupport() {
            override fun isClassLikeSymbol(project: Project, file: VirtualFile, symbol: DocumentSymbol): Boolean {
                check(ApplicationManager.getApplication().isReadAccessAllowed)
                return symbol.kind == SymbolKind.Namespace && file.name == "a.txt"
            }
        })
        // Counting these members as candidates would trip the cap and prevent this request.
        waitFor { "textDocument/prepareTypeHierarchy" in calls }
        assertTrue(implementations.isEmpty())
    }

    fun testContextualMethodFilterRunsUnderReadAccessBeforeTheCap() {
        open(200, support = object : LspInheritanceMarkersSupport() {
            override fun isMethodLikeSymbol(project: Project, file: VirtualFile, symbol: DocumentSymbol): Boolean {
                check(ApplicationManager.getApplication().isReadAccessAllowed)
                return symbol.name == "m1" && super.isMethodLikeSymbol(project, file, symbol)
            }
        })
        waitFor { implementations.size == 1 }
        val target = Location("file:///new", range)
        implementations.single().complete(Either.forLeft<List<Location>, Any>(listOf(target, target, Location(file.url, range))))
        val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
        val request = cache.schedulePull(file)
        waitFor { request == null || request.isCompleted }
        val result = LspCoroutineScopeService.getInstance(project).cs.future(Dispatchers.Default) {
            readAction { cache.getHighlightings(file).single().highlightingInfo }
        }
        waitFor { result.isDone }
        val marker = requireNotNull(result.getNow(null))
        assertEquals("m1", marker.symbolName)
        assertEquals(listOf(target), marker.targets)
    }

    fun testAtLimitFourConcurrentRequestsAndCloseCancelsBatch() {
        open(199)
        waitFor { implementations.size == 4 }
        implementations.first().complete(Either.forLeft<List<Location>, Any>(emptyList()))
        waitFor { implementations.size == 5 }
        WriteAction.run<RuntimeException> { server.documentSyncManager.close(file) }
        waitFor { implementations.drop(1).all { it.isCancelled } }
        assertEquals(5, implementations.size)
    }

    fun testSuccessfulEmptyAndSelfOnlyClicksNeverReuseCachedTargets() {
        open(0)
        assertEquals(emptyList<Location>(), click().getOrThrow())
        assertEquals(emptyList<Location>(), click(method = true, locations = listOf(Location(file.url, range))).getOrThrow())
    }

    private fun click(method: Boolean = false, failure: Exception? = null, locations: List<Location>? = null): Result<List<Location>> {
        val kind = if (method) LspInheritanceMarkerKind.IMPLEMENTED_METHOD else LspInheritanceMarkerKind.IMPLEMENTED_CLASS
        val marker = LspInheritanceMarker(kind, "A", SymbolKind.Interface, cached)
        val handler = LspInheritanceMarkerNavigationHandler(server, file, 0, marker)
        val previous = implementations.size
        val result = LspCoroutineScopeService.getInstance(project).cs.future {
            runCatching { handler.navigationTargets() }
        }
        if (method) {
            waitFor { implementations.size > previous }
            if (failure != null) implementations.last().completeExceptionally(failure)
            else implementations.last().complete(locations?.let { Either.forLeft<List<Location>, Any>(it) })
        }
        waitFor { result.isDone }
        return result.getNow(null)
    }

    fun testFreshClickWinsButSkippedRequestKeepsFallback() {
        open(0, SymbolKind.Function)
        val fresh = listOf(Location("file:///new", range))
        assertEquals(fresh, click(method = true, locations = fresh).getOrThrow())
        server.requestExecutor.shutdownNow()
        assertEquals(cached, click().getOrThrow())
        assertFalse("textDocument/prepareTypeHierarchy" in calls)
    }

    fun testSuccessfulNullPrepareDoesNotNavigateToCachedTargets() {
        open(0, SymbolKind.Function)
        prepare = null
        assertEquals(emptyList<Location>(), click().getOrThrow())
        assertFalse("typeHierarchy/subtypes" in calls)
    }

    fun testSuccessfulNullSubtypesDoesNotNavigateToCachedTargets() {
        open(0, SymbolKind.Function)
        prepare = listOf(TypeHierarchyItem("A", SymbolKind.Class, file.url, range, range))
        subtypes = null
        assertEquals(emptyList<Location>(), click().getOrThrow())
        assertTrue("typeHierarchy/subtypes" in calls)
    }

    fun testSuccessfulNullImplementationDoesNotNavigateToCachedTargets() {
        open(0, SymbolKind.Function)
        assertEquals(emptyList<Location>(), click(method = true).getOrThrow())
    }

    fun testFailedClickUsesCachedTargetsButCancellationEscapes() {
        open(0, SymbolKind.Function)
        assertTrue(click(true, CancellationException()).exceptionOrNull() is CancellationException)
        assertTrue(click(true, ProcessCanceledException()).exceptionOrNull() is ProcessCanceledException)
        assertEquals(cached, click(true, IllegalStateException("RPC failed")).getOrThrow())
    }

    private fun markers(): List<LspInheritanceMarker> {
        val result = LspCoroutineScopeService.getInstance(project).cs.future {
            readAction { server.highlightingCacheRegistry.inheritanceMarkersCache.getHighlightings(file).map { it.highlightingInfo } }
        }
        waitFor { result.isDone }
        return result.getNow(emptyList())
    }

    fun testTransientImplementationFailureRecoversWithoutAnEdit() {
        open(1)
        waitFor { implementations.size == 1 }
        val stamp = myFixture.editor.document.modificationStamp
        implementations.single().completeExceptionally(IllegalStateException("Transient implementation failure"))
        waitFor {
            markers()
            implementations.size == 2
        }
        implementations.last().complete(Either.forLeft<List<Location>, Any>(cached))
        waitFor { markers().singleOrNull()?.targets == cached }
        assertEquals(stamp, myFixture.editor.document.modificationStamp)
        assertEquals(2, implementations.size)
    }

    fun testSuccessfulEmptyImplementationIsCached() {
        open(1)
        waitFor { implementations.size == 1 }
        val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
        val request = checkNotNull(cache.schedulePull(file)) { "Expected a pending implementation request" }
        implementations.single().complete(Either.forLeft<List<Location>, Any>(emptyList()))
        waitFor { request.isCompleted }
        assertEmpty(markers())
        assertNull(cache.schedulePull(file))
        assertEquals(1, implementations.size)
    }

    fun testUnregisterDropsMethodWhenHierarchyRemainsAndDisablesWithoutSymbols() {
        open(1, dynamic = true)
        val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
        waitFor { implementations.size == 1 }
        implementations.single().complete(Either.forLeft<List<Location>, Any>(cached))
        val request = cache.schedulePull(file)
        waitFor { request == null || request.isCompleted }
        assertEquals(cached, markers().single().targets)
        fun unregister(id: String, method: String) {
            server.serverNotificationsHandler.unregisterCapability(UnregistrationParams(listOf(Unregistration(id, method))))
        }
        unregister("impl", "textDocument/implementation")
        assertTrue(cache.isSupportedForFile(file))
        assertTrue(markers().isEmpty())
        unregister("symbols", "textDocument/documentSymbol")
        assertFalse(cache.isSupportedForFile(file))
        assertTrue(markers().isEmpty())
        assertEquals(1, implementations.size)
    }

    private fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("marker requests", condition, 5)
}
