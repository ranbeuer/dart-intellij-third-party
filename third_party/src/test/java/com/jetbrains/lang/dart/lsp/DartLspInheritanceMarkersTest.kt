/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.codeHighlighting.Pass
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviders
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.Lsp4jServer
import com.intellij.platform.dartlsp.api.LspCommunicationChannel
import com.intellij.platform.dartlsp.api.LspServerDescriptor
import com.intellij.platform.dartlsp.api.LspServerManager
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersSupport
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.LspServerManagerImpl
import com.intellij.platform.dartlsp.impl.features.lineMarkers.LspInheritanceLineMarkerProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.ModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import com.jetbrains.lang.dart.ide.marker.DartServerImplementationsMarkerProvider
import com.jetbrains.lang.dart.ide.marker.DartServerOverrideMarkerProvider
import com.jetbrains.lang.dart.psi.DartComponentName
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.util.DartTestUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.services.LanguageClient
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DartLspInheritanceMarkersTest : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>() {
    private var previousExperimental = false

    override fun setUp() {
        super.setUp()
        DartTestUtils.configureDartSdk(myModule, myFixture.testRootDisposable, true)
        (myFixture as CodeInsightTestFixtureImpl).canChangeDocumentDuringHighlighting(true)
        previousExperimental = DartConfigurable.isExperimentalLspFeaturesEnabled(project)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
    }

    override fun tearDown() {
        try {
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, previousExperimental)
        } finally {
            super.tearDown()
        }
    }

    fun testClassAndLegacyRouting() {
        val (target, text) = configure("class Base {}", "class Concrete extends Base {}")
        val sourceOffset = baseOffset()
        val marker = awaitMarker(sourceOffset, "Base")
        assertNull("Only LSP owns the downward marker", legacyAt(sourceOffset))
        navigate(marker, target, text.indexOf("Concrete"))

        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        assertEmpty(collectMarkers())
        PlatformTestUtil.waitWithEventsDispatching("Legacy downward marker", { legacyAt(sourceOffset) != null }, 10)
    }

    fun testMethodAndUpwardMarker() {
        val (target, text) = configure(
            "abstract class Base { void method(); }",
            "class Concrete extends Base { void method() {} }",
        )
        val sourceOffset = myFixture.file.text.indexOf("method")
        val targetOffset = text.indexOf("method")
        val marker = awaitMarker(sourceOffset, "method")
        assertNull(legacyAt(sourceOffset))
        navigate(marker, target, targetOffset)
        // The separate upward gutter remains legacy, even while downward markers use LSP.
        PlatformTestUtil.waitWithEventsDispatching("Legacy upward marker", {
            ReadAction.compute<Boolean, RuntimeException> {
                val name = componentNameAt(psiFileFor(target), targetOffset)
                DartServerOverrideMarkerProvider().getLineMarkerInfo(name) != null
            }
        }, 10)
    }

    fun testOverBudgetPublishesNoMarkersAndDoesNotRestoreLegacy() {
        val cap = Registry.get("dart.lsp.inheritance.markers.max.symbols")
        assertEquals(200, cap.asInteger())
        cap.setValue(2, myFixture.testRootDisposable)
        configure("class Base {}\nclass Unrelated {}\n", "class Concrete extends Base {}")
        awaitMarker(baseOffset(), "Base") // Exactly two eligible symbols: the marker is still allowed.
        cap.setValue(1, myFixture.testRootDisposable)
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.textLength, "\n")
        }
        PlatformTestUtil.waitWithEventsDispatching("Over-cap snapshot replaces the existing marker", {
            collectMarkers().isEmpty()
        }, 10)
        assertNull("The upstream cap must not enable legacy fallback", legacyAt(baseOffset()))
    }

    fun testDocumentSymbolDisabledKeepsOnlyLegacyMarker() = withEndpoint(symbols = false) { requests ->
        assertNotNull("LSP without discovery must not suppress legacy", legacyAt(baseOffset()))
        assertEmpty(collectMarkers())
        assertEquals(0, requests.get())
    }

    fun testValidEmptySubtypeResponseKeepsLegacySuppressed() = withEndpoint(symbols = true) { requests ->
        PlatformTestUtil.waitWithEventsDispatching("Subtype request received", {
            collectMarkers()
            requests.get() != 0
        }, 10)
        assertEquals(1, requests.get())
        assertEmpty(collectMarkers())
        assertNull("An empty LSP result does not restore the legacy marker", legacyAt(baseOffset()))
        assertNotNull("Without implementation capability the member stays legacy",
            legacyAt(myFixture.file.text.indexOf("method")))
    }

    fun testSubtypeRefreshErrorNavigatesToCachedTarget() {
        val failRefresh = CompletableFuture<Unit>()
        withEndpoint(symbols = true, subtypeResponse = { target ->
            if (failRefresh.isDone) {
                CompletableFuture.failedFuture(ResponseErrorException(ResponseError(-32603, "Unavailable", null)))
            } else {
                val selection = Range(Position(1, 6), Position(1, 14))
                CompletableFuture.completedFuture(listOf(TypeHierarchyItem("Concrete", SymbolKind.Class, target.url, selection, selection)))
            }
        }) { requests ->
            val marker = awaitMarker(baseOffset(), "Base")
            assertEquals(1, requests.get())
            failRefresh.complete(Unit)
            navigate(marker, targetFile(), "import 'source.dart';\nclass ".length)
            assertEquals("The click must refresh subtypes", 2, requests.get())
        }
    }

    fun testEmptySubtypeRefreshDoesNotNavigate() = checkEmptyHierarchyRefresh(emptyPrepare = false)

    fun testEmptyPrepareRefreshDoesNotNavigate() = checkEmptyHierarchyRefresh(emptyPrepare = true)

    private fun checkEmptyHierarchyRefresh(emptyPrepare: Boolean) {
        val prepares = AtomicInteger()
        withEndpoint(symbols = true, prepareEmpty = { prepares.incrementAndGet() > 1 && emptyPrepare }, subtypeResponse = { target ->
            val selection = Range(Position(1, 6), Position(1, 14))
            val concrete = TypeHierarchyItem("Concrete", SymbolKind.Class, target.url, selection, selection)
            CompletableFuture.completedFuture(if (prepares.get() == 1) listOf(concrete) else emptyList())
        }) { requests ->
            val marker = awaitMarker(baseOffset(), "Base")
            assertEquals(1, prepares.get())
            assertEquals(1, requests.get())
            assertClickStaysPut(marker)
            assertEquals(2, prepares.get())
            assertEquals(if (emptyPrepare) 1 else 2, requests.get())
        }
    }

    fun testEmptyImplementationRefreshDoesNotNavigate() {
        val implementation = PendingRequest().apply { complete() }
        withEndpoint(symbols = true, pendingImplementation = implementation, implementationEmpty = { implementation.calls.get() > 0 }) {
            val marker = awaitMarker(myFixture.file.text.indexOf("method"), "method")
            assertEquals(1, implementation.calls.get())
            assertClickStaysPut(marker)
            assertEquals(2, implementation.calls.get())
        }
    }

    fun testEmptyPreparePullOmitsClassMarker() {
        val prepares = AtomicInteger()
        withEndpoint(symbols = true, pendingImplementation = PendingRequest().apply { complete() },
                     prepareEmpty = { prepares.incrementAndGet(); true }) { requests ->
            // The member marker confirms the whole snapshot has been published.
            awaitMarker(myFixture.file.text.indexOf("method"), "method")
            assertEquals(1, prepares.get())
            assertEquals(0, requests.get())
            assertFalse(collectMarkers().any { it.startOffset == baseOffset() })
            assertNull(legacyAt(baseOffset()))
        }
    }

    fun testOpenReschedulesMissedMarkerPassForSourceOnly() = checkOpening(symbols = true)

    fun testUnsupportedOpenDoesNotRescheduleMarkerPass() = checkOpening(symbols = false)

    fun testCloseBeforeOpenRefreshDoesNotRescheduleMarkerPass() = checkOpening(symbols = true, closeImmediately = true)

    private fun checkOpening(symbols: Boolean, closeImmediately: Boolean = false) = withEndpoint(symbols) {
        val manager = LspServerManagerImpl.getInstanceImpl(project)
        val server = manager.getServersForProvider(DartLspServerSupportProvider::class.java).single() as LspServerImpl
        val source = myFixture.file
        val target = psiFileFor(targetFile())
        val status = (DaemonCodeAnalyzer.getInstance(project) as DaemonCodeAnalyzerImpl).fileStatusMap
        val app = ApplicationManager.getApplication()
        // Keep the editor open but replay registration after the provider has already returned.
        app.runWriteAction(Runnable { server.documentSyncManager.close(source.virtualFile) })
        assertEmpty(collectMarkers())
        val scope = manager.cs.coroutineContext.job
        val opened = app.runWriteAction<List<Job>> {
            for (file in listOf(source, target)) {
                val document = documentFor(file)
                status.markFileUpToDate(document, Pass.SLOW_LINE_MARKERS)
                assertNull(status.getFileDirtyScope(document, file, Pass.SLOW_LINE_MARKERS))
            }
            val before = scope.children.toSet()
            server.documentSyncManager.open(source.virtualFile)
            if (closeImmediately) server.documentSyncManager.close(source.virtualFile)
            scope.children.filterNot { it in before }.toList()
        }
        // Drain only work scheduled by open, without pumping unrelated daemon/DAS events or collecting again.
        val done = CountDownLatch(opened.size)
        opened.forEach { it.invokeOnCompletion { done.countDown() } }
        assertTrue("Open work completed", done.await(10, TimeUnit.SECONDS))
        assertNull("No project-wide restart", status.getFileDirtyScope(documentFor(target), target, Pass.SLOW_LINE_MARKERS))
        assertEquals("Only a supported, still-open file needs another marker pass", symbols && !closeImmediately,
            status.getFileDirtyScope(documentFor(source), source, Pass.SLOW_LINE_MARKERS) != null)
    }

    fun testWriteDoesNotRestartPendingDocumentSymbols() {
        val pending = PendingRequest()
        withEndpoint(symbols = true, pendingSymbols = pending) { subtypes ->
            completeAfterWrite(pending)
            PlatformTestUtil.waitWithEventsDispatching("Subtype request after symbol response", { subtypes.get() != 0 }, 10)
            assertEquals("Write should not restart the symbol request", 1, pending.calls.get())
        }
    }

    fun testWriteDoesNotRestartPendingImplementation() {
        val pending = PendingRequest()
        withEndpoint(symbols = true, pendingImplementation = pending) {
            completeAfterWrite(pending)
            awaitMarker(myFixture.file.text.indexOf("method"), "method")
            assertEquals("Write should not restart the implementation request", 1, pending.calls.get())
        }
    }

    private fun completeAfterWrite(pending: PendingRequest) {
        PlatformTestUtil.waitWithEventsDispatching("Marker request in flight", {
            collectMarkers()
            pending.calls.get() != 0
        }, 10)
        // No document edit: a write action alone must not restart the in-flight RPC.
        ApplicationManager.getApplication().runWriteAction(Runnable {})
        pending.complete()
    }

    private class PendingRequest {
        val calls = AtomicInteger()
        private val gate = CompletableFuture<Unit>()

        fun <T> reply(result: T): CompletableFuture<T> {
            calls.incrementAndGet()
            return gate.thenApply { result }
        }

        fun complete() { gate.complete(Unit) }
    }

    /** Stand-in for the protocol endpoint, leaving both registered marker providers unmodified. */
    private fun withEndpoint(
        symbols: Boolean,
        pendingSymbols: PendingRequest? = null,
        pendingImplementation: PendingRequest? = null,
        prepareEmpty: () -> Boolean = { false },
        implementationEmpty: () -> Boolean = { false },
        subtypeResponse: (VirtualFile) -> CompletableFuture<List<TypeHierarchyItem>> = { CompletableFuture.completedFuture(emptyList()) },
        check: (AtomicInteger) -> Unit,
    ) {
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        val (target, _) = configure("class Base { void method() {} }", "class Concrete extends Base { void method() {} }")
        val classOffset = baseOffset()
        val memberOffset = myFixture.file.text.indexOf("method")
        PlatformTestUtil.waitWithEventsDispatching("Legacy class and member markers available before switching servers", {
            legacyAt(classOffset) != null && legacyAt(memberOffset) != null
        }, 10)
        project.getService(DartBridgeLspServerManager::class.java).stopBridgeServer()
        val manager = LspServerManager.getInstance(project)
        val provider = DartLspServerSupportProvider::class.java
        PlatformTestUtil.waitWithEventsDispatching("Original bridge stopped", { manager.getServersForProvider(provider).isEmpty() }, 10)
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
        val source = myFixture.file.virtualFile
        val requests = AtomicInteger()
        val executor = Executors.newCachedThreadPool()
        try {
            ServerSocket(0).use { listener ->
                val accepted = executor.submit(Callable { listener.accept() })
                manager.ensureServerStarted(provider, object : LspServerDescriptor(project, "Marker test") {
                    override val lspCustomization = DartLspServerDescriptor(project).lspCustomization
                    override val lspCommunicationChannel = LspCommunicationChannel.Socket(listener.localPort, startProcess = false)
                    override fun isSupportedFile(file: VirtualFile) = file == source
                    override fun getFileUri(file: VirtualFile) = file.url
                    override fun findFileByUri(fileUri: String) = when (fileUri) {
                        source.url -> source
                        target.url -> target
                        else -> null
                    }
                })
                PlatformTestUtil.waitWithEventsDispatching("Marker test socket connected", { accepted.isDone }, 10)
                accepted.get().use { socket ->
                    val nameRange = Range(Position(0, classOffset), Position(0, classOffset + "Base".length))
                    val declaration = Range(Position(0, 0), Position(0, myFixture.file.textLength))
                    val memberRange = Range(Position(0, memberOffset), Position(0, memberOffset + "method".length))
                    val endpoint = object : Lsp4jServer, TextDocumentService, WorkspaceService {
                        override fun initialize(params: InitializeParams) = CompletableFuture.completedFuture(InitializeResult(ServerCapabilities().apply {
                            setDocumentSymbolProvider(symbols)
                            setTypeHierarchyProvider(true)
                            setImplementationProvider(pendingImplementation != null)
                        }))
                        override fun documentSymbol(params: DocumentSymbolParams): CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> {
                            val root = if (pendingImplementation == null) DocumentSymbol("Base", SymbolKind.Class, declaration, nameRange)
                            else DocumentSymbol("Base", SymbolKind.Interface, declaration, nameRange).apply {
                                children = listOf(DocumentSymbol("method", SymbolKind.Method, memberRange, memberRange))
                            }
                            val result = listOf(Either.forRight<SymbolInformation, DocumentSymbol>(root))
                            return pendingSymbols?.reply(result) ?: CompletableFuture.completedFuture(result)
                        }
                        override fun implementation(params: ImplementationParams): CompletableFuture<Either<List<Location>, List<LocationLink>>> {
                            val locations = if (implementationEmpty()) emptyList() else listOf(Location(source.url, nameRange))
                            val result = Either.forLeft<List<Location>, List<LocationLink>>(locations)
                            return checkNotNull(pendingImplementation).reply(result)
                        }
                        override fun prepareTypeHierarchy(params: TypeHierarchyPrepareParams) = CompletableFuture.completedFuture(
                            if (prepareEmpty()) emptyList() else listOf(TypeHierarchyItem("Base", SymbolKind.Class, source.url, declaration, nameRange)))
                        override fun typeHierarchySubtypes(params: TypeHierarchySubtypesParams): CompletableFuture<List<TypeHierarchyItem>> {
                            requests.incrementAndGet()
                            return subtypeResponse(target)
                        }
                        override fun shutdown() = CompletableFuture.completedFuture<Any>(null)
                        override fun exit() {}
                        override fun getTextDocumentService() = this
                        override fun getWorkspaceService() = this
                        override fun didOpen(params: DidOpenTextDocumentParams) {}
                        override fun didChange(params: DidChangeTextDocumentParams) {}
                        override fun didClose(params: DidCloseTextDocumentParams) {}
                        override fun didSave(params: DidSaveTextDocumentParams) {}
                        override fun didChangeConfiguration(params: DidChangeConfigurationParams) {}
                        override fun didChangeWatchedFiles(params: DidChangeWatchedFilesParams) {}
                    }
                    val launcher = Launcher.Builder<LanguageClient>().setLocalService(endpoint).setRemoteInterface(LanguageClient::class.java)
                        .setInput(socket.getInputStream()).setOutput(socket.getOutputStream()).setExecutorService(executor).create()
                    launcher.startListening()
                    try {
                        awaitOpen(source)
                        check(requests)
                    } finally {
                        manager.stopServers(provider)
                        PlatformTestUtil.waitWithEventsDispatching("Test server stopped", { manager.getServersForProvider(provider).isEmpty() }, 10)
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    fun testDefaultSupportDoesNotOptIntoDartSymbols() {
        val support = LspInheritanceMarkersSupport()
        assertTrue(support.isClassLikeSymbol(SymbolKind.Class))
        assertTrue(support.isMethodLikeSymbol(SymbolKind.Method))
        assertFalse(support.isMethodLikeSymbol(SymbolKind.Field))
        assertFalse(support.isClassLikeSymbol(SymbolKind.Namespace))
        val file = myFixture.configureByText("source.dart", "extension type A(int value) {}")
        val name = Range(Position(0, 15), Position(0, 16))
        val symbol = DocumentSymbol("A", SymbolKind.Namespace, Range(Position(0, 0), Position(0, file.textLength)), name)
        assertFalse(support.isHierarchyOnlySymbol(project, file.virtualFile, symbol))
        symbol.kind = SymbolKind.Field
        assertFalse(support.isImplementationCandidate(project, file.virtualFile, symbol))
        symbol.kind = SymbolKind.Method
        assertTrue(support.isImplementationCandidate(project, file.virtualFile, symbol))
    }

    fun testFieldNavigatesToImplementingGetter() = checkDestination("id", "class Base { final int id = 0; }",
        "class Concrete implements Base { int get id => 1; }", "id")

    fun testStaticFieldDoesNotNavigateToUnrelatedGetter() {
        val source = "class Base { static final int id = 0; }"
        configure(source, "class Concrete extends Base { int get id => 1; }")
        awaitMarker(baseOffset(), "Base") // Wait for the complete snapshot, including any member requests.
        assertEquals(listOf(baseOffset()), collectMarkers().map { it.startOffset })
    }

    fun testStaticFieldsDoNotConsumeCandidateBudget() {
        Registry.get("dart.lsp.inheritance.markers.max.symbols").setValue(2, myFixture.testRootDisposable)
        val source = "class Base { static final int first = 0, second = 1; final int id = 2; }"
        configure(source, "class Concrete implements Base { int get id => 3; }")
        awaitMarker(source.indexOf("id"), "id") // Only Base and the instance field fit.
    }

    fun testExtensionTypeOnlyQueriesItsDeclaration() {
        // Even an empty response for Plain or ping would consume another candidate and suppress A.
        Registry.get("dart.lsp.inheritance.markers.max.symbols").setValue(1, myFixture.testRootDisposable)
        val source = "extension Plain on int {}\nextension type A(int value) { void ping() {} }"
        val (target, text) = configure(source, "extension type B(int value) implements A {}")
        val marker = awaitMarker(source.indexOf("A"), "A")
        assertEquals(listOf(source.indexOf("A")), collectMarkers().map { it.startOffset })
        navigate(marker, target, text.indexOf("B"))
    }

    fun testFieldsCountTowardDefaultCandidateLimit() {
        assertEquals(200, Registry.intValue("dart.lsp.inheritance.markers.max.symbols"))
        val fields = (1..198).joinToString("\n") { "int f$it = 0;" }
        configure("class Base {}\nclass Fields {\n$fields\n}", "class Concrete extends Base {}")
        awaitMarker(baseOffset(), "Base") // Two classes plus 198 fields, even though Fields has no subtypes.
        WriteCommandAction.runWriteCommandAction(project) {
            val document = myFixture.editor.document
            document.insertString(document.textLength - 1, "int extra = 0;\n")
        }
        PlatformTestUtil.waitWithEventsDispatching("201 candidates suppress the whole snapshot", {
            collectMarkers().isEmpty()
        }, 10)
        assertNull(legacyAt(baseOffset()))
    }

    fun testGetter() = checkDestination("value", "abstract class Base { int get value; }",
        "class Concrete extends Base { int get value => 0; }", "value")

    fun testSetter() = checkDestination("value", "abstract class Base { set value(int n); }",
        "class Concrete extends Base { set value(int n) {} }", "value")

    fun testOperator() = checkDestination("+", "abstract class Base { Base operator +(Base other); }",
        "class Concrete extends Base { Base operator +(Base other) => this; }", "+")

    fun testMixin() = checkDestination("Feature", "mixin Feature {}", "class Concrete with Feature {}", "Concrete")

    private fun checkDestination(anchor: String, source: String, concrete: String, destination: String) {
        val (target, text) = configure(source, concrete)
        navigate(awaitMarker(source.indexOf(anchor), anchor), target, text.indexOf(destination))
    }

    private fun configure(source: String, concrete: String): Pair<VirtualFile, String> {
        val text = "import 'source.dart';\n$concrete\n"
        val target = myFixture.addFileToProject("target.dart", text).virtualFile
        myFixture.configureByText("source.dart", source)
        myFixture.doHighlighting()
        project.getService(DartBridgeLspServerManager::class.java).startBridgeServer()
        awaitOpen(myFixture.file.virtualFile)
        return target to text
    }

    private fun awaitOpen(file: VirtualFile) {
        PlatformTestUtil.waitWithEventsDispatching("Bridge opened source", {
            LspServerManager.getInstance(project).getServersForProvider(DartLspServerSupportProvider::class.java)
                .any { it is LspServerImpl && it.isFileOpened(file) }
        }, 10)
    }

    private fun baseOffset(): Int = myFixture.file.text.indexOf("Base").also {
        check(it >= 0) { "Expected a Base declaration in ${myFixture.file.name}" }
    }

    private fun targetFile() = checkNotNull(myFixture.findFileInTempDir("target.dart")) {
        "Expected target.dart in the test fixture"
    }

    private fun psiFileFor(file: VirtualFile) = checkNotNull(myFixture.psiManager.findFile(file)) {
        "Expected a PSI file for ${file.path}"
    }

    private fun documentFor(file: PsiFile) = checkNotNull(file.viewProvider.document) {
        "Expected a document for ${file.name}"
    }

    private fun componentNameAt(file: PsiFile, offset: Int) =
        checkNotNull(PsiTreeUtil.getParentOfType(file.findElementAt(offset), DartComponentName::class.java)) {
            "Expected a Dart component name at offset $offset in ${file.name}"
        }

    private fun legacyAt(offset: Int): LineMarkerInfo<*>? = ReadAction.compute<LineMarkerInfo<*>?, RuntimeException> {
        val name = componentNameAt(myFixture.file, offset)
        DartServerImplementationsMarkerProvider().getLineMarkerInfo(name)
    }

    private fun collectMarkers(): List<LineMarkerInfo<*>> {
        val provider = LineMarkerProviders.getInstance().allForLanguageOrAny(myFixture.file.language)
            .filterIsInstance<LspInheritanceLineMarkerProvider>().single()
        return ApplicationManager.getApplication().executeOnPooledThread(Callable {
            ReadAction.compute<List<LineMarkerInfo<*>>, RuntimeException> {
                val result = mutableListOf<LineMarkerInfo<*>>()
                provider.collectSlowLineMarkers(PsiTreeUtil.collectElements(myFixture.file) { true }.toList(), result)
                result
            }
        }).get()
    }

    private fun awaitMarker(offset: Int, anchor: String): LineMarkerInfo<*> {
        var markers = emptyList<LineMarkerInfo<*>>()
        PlatformTestUtil.waitWithEventsDispatching("LSP downward marker for $anchor at $offset", {
            markers = collectMarkers().filter { it.startOffset == offset }
            markers.isNotEmpty()
        }, 10)
        return markers.single().also { assertEquals(offset + anchor.length, it.endOffset) }
    }

    private fun assertClickStaysPut(marker: LineMarkerInfo<*>) {
        val editors = FileEditorManager.getInstance(project)
        val editor = myFixture.editor
        assertSame(editor, editors.selectedTextEditor)
        val offset = editor.caretModel.offset
        val scope = LspCoroutineScopeService.getInstance(project).cs.coroutineContext.job
        val before = scope.children.toSet()
        click(marker)
        // Navigation runs on the EDT inside this job, so completion includes the navigation decision.
        val navigation = scope.children.single { it !in before }
        PlatformTestUtil.waitWithEventsDispatching("Click refresh completed", { navigation.isCompleted }, 10)
        assertFalse(navigation.isCancelled)
        assertSame(editor, editors.selectedTextEditor)
        assertEquals(offset, editor.caretModel.offset)
    }

    private fun click(marker: LineMarkerInfo<*>) {
        @Suppress("UNCHECKED_CAST")
        marker as LineMarkerInfo<PsiElement>
        val handler = checkNotNull(marker.navigationHandler) {
            "Expected a navigation handler for the marker at offset ${marker.startOffset}"
        }
        handler.navigate(null, marker.element)
    }

    private fun navigate(marker: LineMarkerInfo<*>, target: VirtualFile, offset: Int) {
        click(marker)
        PlatformTestUtil.waitWithEventsDispatching("Exact gutter destination", {
            val editors = FileEditorManager.getInstance(project)
            editors.selectedFiles.contains(target) && editors.selectedTextEditor?.caretModel?.offset == offset
        }, 10)
    }
}
