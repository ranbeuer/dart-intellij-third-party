// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
// IJPL-255205 (e7be2e98): remove this backport when the upstream marker implementation is synced.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.codeInsight.daemon.impl.EditorTracker
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.customization.LspGoToImplementationSupport
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarker
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkerKind
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersSupport
import com.intellij.platform.dartlsp.api.customization.LspTypeHierarchySupport
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.LspServerManagerImpl
import com.intellij.platform.dartlsp.impl.LspDocument
import com.intellij.platform.dartlsp.impl.aggregatePerDocumentResults
import com.intellij.platform.dartlsp.impl.features.LspFeaturesRefreshing
import com.intellij.platform.dartlsp.impl.features.documentSymbol.toDocumentSymbols
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspHighlightingCache
import com.intellij.psi.PsiDocumentManager
import com.intellij.util.ui.launchOnShow
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.DocumentSymbolParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Pulls the inheritance markers for a file.
 *
 * Traffic gates keep the per-symbol request count low:
 * - An interface member is queried always. It is where a marker is the most likely.
 * - A class method is queried only after `typeHierarchy/subtypes` confirmed that the class has subtypes,
 *   because the method's overriders can live only in the subtypes.
 * - A top-level function, and a method of any other container, are not queried.
 */
internal class LspInheritanceMarkersCache(
  private val lspServer: LspServerImpl,
) : LspHighlightingCache<LspInheritanceMarker>(lspServer.project) {

  private val capLoggedFiles = mutableSetOf<VirtualFile>()

  /**
   * One pull costs one `documentSymbol` request plus one request per queried symbol,
   * so allow one second for edits to settle after the initial pull.
   */
  override val quiescenceDelay: Duration
    get() = Registry.intValue("dart.lsp.inheritance.markers.quiescence.ms", 1000).milliseconds

  override fun isSupportedForFile(file: VirtualFile): Boolean {
    val customizer = lspServer.descriptor.lspCustomization.inheritanceMarkersCustomizer
    return customizer is LspInheritanceMarkersSupport &&
           lspServer.isFileOpened(file) &&
           customizer.shouldAskServerForMarkers(file) &&
           lspServer.serverCapabilities?.documentSymbolProvider?.left != false &&
           lspServer.supportsDocumentSymbol(file) &&
           (implementationRequestsAllowed(file) || typeHierarchyRequestsAllowed(file))
  }

  /**
   * The per-symbol requests respect the customizers that gate the same requests for the other features.
   */
  private fun implementationRequestsAllowed(file: VirtualFile): Boolean =
    lspServer.supportsGotoImplementation(file) &&
    lspServer.descriptor.lspCustomization.goToImplementationCustomizer is LspGoToImplementationSupport

  private fun typeHierarchyRequestsAllowed(file: VirtualFile): Boolean {
    val customizer = lspServer.descriptor.lspCustomization.typeHierarchyCustomizer
    return customizer is LspTypeHierarchySupport &&
           lspServer.supportsTypeHierarchy(file) &&
           customizer.shouldAskServerForTypeHierarchy(file)
  }

  override suspend fun sendRequest(file: VirtualFile): List<Pair<Range, LspInheritanceMarker>>? {
    val customizer = lspServer.descriptor.lspCustomization.inheritanceMarkersCustomizer as? LspInheritanceMarkersSupport
                     ?: return null
    val implementationAllowed = implementationRequestsAllowed(file)
    val typeHierarchyAllowed = typeHierarchyRequestsAllowed(file)

    val perDocument = lspServer.documentMapping.forEachDocumentInFile(file) { lspDocument ->
      val params = DocumentSymbolParams(lspDocument.id)
      val response = lspServer.sendRequest { it.textDocumentService.documentSymbol(params) }
                     ?: return@forEachDocumentInFile null

      val roots = response.toDocumentSymbols()
      val scope = constrainedReadAction(ReadConstraint.withDocumentsCommitted(project)) {
        selectSymbols(file, customizer, roots, implementationAllowed, typeHierarchyAllowed)
      }
      val candidateCount = scope.interfaceMembers.size + scope.containers.size + scope.classMembers.size
      if (candidateCount > Registry.intValue("dart.lsp.inheritance.markers.max.symbols", 200)) {
        logCapSkip(file, candidateCount)
        return@forEachDocumentInFile emptyList()
      }

      computeMarkers(lspDocument, scope)
    }
    return perDocument.aggregatePerDocumentResults()
  }

  private fun selectSymbols(
    file: VirtualFile,
    customizer: LspInheritanceMarkersSupport,
    roots: List<DocumentSymbol>,
    implementationAllowed: Boolean,
    typeHierarchyAllowed: Boolean,
  ): SymbolScope {
    val allSymbols = flattenWithParent(roots)
    val interfaceMembers = if (implementationAllowed) {
      allSymbols.filter {
        ProgressManager.checkCanceled()
        it.parent?.kind == SymbolKind.Interface && customizer.isMethodLikeSymbol(project, file, it.symbol)
      }
    }
    else emptyList()
    val containers = if (typeHierarchyAllowed) {
      allSymbols.filter {
        ProgressManager.checkCanceled()
        customizer.isClassLikeSymbol(project, file, it.symbol)
      }
    }
    else emptyList()
    val classMembers = if (implementationAllowed && typeHierarchyAllowed) {
      allSymbols.filter {
        ProgressManager.checkCanceled()
        val parent = it.parent
        parent != null && parent.kind != SymbolKind.Interface &&
        customizer.isClassLikeSymbol(parent.kind) && customizer.isMethodLikeSymbol(project, file, it.symbol)
      }
    }
    else emptyList()
    return SymbolScope(interfaceMembers, containers, classMembers)
  }

  private suspend fun computeMarkers(
    lspDocument: LspDocument,
    scope: SymbolScope,
  ): List<Pair<Range, LspInheritanceMarker>> {
    val semaphore = Semaphore(MAX_PARALLEL_REQUESTS)
    return coroutineScope {
      val work = ArrayList<Deferred<List<Pair<Range, LspInheritanceMarker>>>>()

      // Cancellation releases permits before it reaches every sibling. Check the batch, not just the child.
      suspend fun compute(computation: suspend () -> Pair<Range, LspInheritanceMarker>?) = semaphore.withPermit {
        this@coroutineScope.ensureActive()
        // Let the pull handle failures like documentSymbol errors. Publishing a partial batch
        // would mark missing symbols as up to date and suppress the next read's retry.
        computation()
      }

      for ((symbol, parent) in scope.interfaceMembers) {
        work.add(async { listOfNotNull(compute { computeMethodDownMarker(lspDocument, symbol, parent?.kind) }) })
      }

      val classMembersByContainer = scope.classMembers.groupBy { it.parent }
      for ((containerSymbol, _) in scope.containers) {
        work.add(async {
          val classMarker = compute { computeClassDownMarker(lspDocument, containerSymbol) }
                            ?: return@async emptyList()
          val result = ArrayList<Pair<Range, LspInheritanceMarker>>()
          result.add(classMarker)
          // The container has subtypes, so its methods can have overriders.
          val members = classMembersByContainer[containerSymbol].orEmpty()
          coroutineScope {
            members.map { (symbol, parent) ->
              async { compute { computeMethodDownMarker(lspDocument, symbol, parent?.kind) } }
            }.awaitAll().filterNotNull().forEach(result::add)
          }
          result
        })
      }

      work.awaitAll().flatten()
    }
  }

  private suspend fun computeMethodDownMarker(
    lspDocument: LspDocument,
    symbol: DocumentSymbol,
    parentKind: SymbolKind?,
  ): Pair<Range, LspInheritanceMarker>? {
    val targets = lspServer.requestImplementationTargets(lspDocument, symbol.selectionRange.start) ?: return null
    val kind = if (parentKind == SymbolKind.Interface) LspInheritanceMarkerKind.IMPLEMENTED_METHOD
               else LspInheritanceMarkerKind.OVERRIDDEN_METHOD
    return createMarker(lspDocument, symbol, kind, targets)
  }

  private suspend fun computeClassDownMarker(lspDocument: LspDocument, symbol: DocumentSymbol): Pair<Range, LspInheritanceMarker>? {
    val targets = lspServer.requestSubtypeTargets(lspDocument, symbol.selectionRange.start) ?: return null
    val kind = if (symbol.kind == SymbolKind.Interface) LspInheritanceMarkerKind.IMPLEMENTED_CLASS
               else LspInheritanceMarkerKind.SUBCLASSED_CLASS
    return createMarker(lspDocument, symbol, kind, targets)
  }

  private fun createMarker(
    lspDocument: LspDocument,
    symbol: DocumentSymbol,
    kind: LspInheritanceMarkerKind,
    targets: List<Location>,
  ): Pair<Range, LspInheritanceMarker>? {
    val hostAnchorRange = lspDocument.toHostRange(symbol.selectionRange)
    val hostTargets = lspServer.mapTargetsToHost(lspDocument, hostAnchorRange.start, targets)
    if (hostTargets.isEmpty()) return null
    return hostAnchorRange to LspInheritanceMarker(kind, symbol.name, symbol.kind, hostTargets)
  }

  private suspend fun logCapSkip(file: VirtualFile, symbolCount: Int) {
    val context = currentCoroutineContext()
    val firstTime = synchronized(capLoggedFiles) {
      context.ensureActive()
      capLoggedFiles.add(file)
    }
    if (firstTime) {
      thisLogger().info("Skipped the LSP inheritance markers for ${file.name}: " +
                        "$symbolCount symbols exceed the dart.lsp.inheritance.markers.max.symbols limit")
    }
  }

  override fun declarationTokens(document: Document): List<String>? {
    val support = lspServer.descriptor.lspCustomization.inheritanceMarkersCustomizer as? LspInheritanceMarkersSupport ?: return null
    val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(document) ?: return null
    return support.declarationTokens(psiFile)
  }

  internal fun affectsInheritance(file: VirtualFile): Boolean {
    if (project.isDisposed || !file.isValid || file.isDirectory) return false
    val support = lspServer.descriptor.lspCustomization.inheritanceMarkersCustomizer as? LspInheritanceMarkersSupport
    return support?.affectsInheritance(project, file) == true
  }

  // Accepted edits exclude their source. VFS batches don't have a single source editor.
  override fun declarationsChanged(file: VirtualFile) = refreshOpenEditors(file)

  internal fun refreshOpenEditors(exclude: VirtualFile? = null) {
    runInEdt {
      if (project.isDisposed) return@runInEdt
      val manager = FileEditorManager.getInstance(project)
      // The daemon can retain previously active editors behind another tab. Prefer real
      // split selections, falling back to daemon activity for editors without a visible UI.
      val visible = manager.selectedFiles.toMutableSet()
      if (manager.selectedEditors.none { it.component.isShowing }) {
        EditorTracker.getInstance(project).activeEditors.mapNotNullTo(visible) { it.virtualFile }
      }
      for ((peer, editors) in manager.allEditors.filterIsInstance<TextEditor>().groupBy { it.file }) {
        ProgressManager.checkCanceled()
        if (peer == null || peer == exclude || !isSupportedForFile(peer)) continue
        if (peer in visible) {
          editors.forEach { it.getUserData(pendingRefresh)?.let(Disposer::dispose) }
          forceFullRepull(peer)
          schedulePull(peer)
        }
        else editors.forEach { refreshWhenShown(project, it, peer) }
      }
    }
  }

  override suspend fun onResponseReceived(file: VirtualFile) {
    LspFeaturesRefreshing.restartDaemonForFile(lspServer.project, file)
  }

  override fun clearAdditionalCache() {
    synchronized(capLoggedFiles) { capLoggedFiles.clear() }
  }

  override fun clearAdditionalCache(file: VirtualFile) {
    synchronized(capLoggedFiles) { capLoggedFiles.remove(file) }
  }

  private data class SymbolWithParent(val symbol: DocumentSymbol, val parent: DocumentSymbol?)

  private class SymbolScope(
    val interfaceMembers: List<SymbolWithParent>,
    val containers: List<SymbolWithParent>,
    val classMembers: List<SymbolWithParent>,
  )

  private fun flattenWithParent(symbols: List<DocumentSymbol>): List<SymbolWithParent> {
    val result = ArrayList<SymbolWithParent>()
    fun visit(symbol: DocumentSymbol, parent: DocumentSymbol?) {
      ProgressManager.checkCanceled()
      result.add(SymbolWithParent(symbol, parent))
      symbol.children?.forEach { visit(it, symbol) }
    }
    symbols.forEach { visit(it, null) }
    return result
  }

  companion object {
    private const val MAX_PARALLEL_REQUESTS = 4
  }
}

// An unfocused split need not fire selectionChanged. Follow component visibility instead.
// Never capture a server: it may restart while the editor is hidden.
private val pendingRefresh = Key.create<Disposable>("dart.lsp.inheritance.pending")

private fun refreshWhenShown(project: Project, editor: TextEditor, file: VirtualFile) {
  if (editor.getUserData(pendingRefresh) != null) return
  val lifetime = Disposer.newDisposable(editor, "LSP inheritance markers")
  editor.putUserData(pendingRefresh, lifetime)
  val job = editor.editor.contentComponent.launchOnShow("Refresh LSP inheritance markers") {
    readAction {
      if (project.isDisposed || !file.isValid) return@readAction
      for (server in LspServerManagerImpl.getInstanceImpl(project).getServersWithThisFileOpen(file)) {
        val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
        if (!cache.isSupportedForFile(file)) continue
        cache.forceFullRepull(file)
        cache.schedulePull(file)
      }
      // A pull refreshes all views of the same document.
      FileEditorManager.getInstance(project).getEditors(file).forEach { it.getUserData(pendingRefresh)?.let(Disposer::dispose) }
    }
  }
  Disposer.register(lifetime) {
    editor.putUserData(pendingRefresh, null)
    job.cancel()
  }
}
