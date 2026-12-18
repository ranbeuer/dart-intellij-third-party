// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.blockingContext
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.customization.*
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.features.highlightingCommon.LspHighlightingCache
import com.intellij.psi.PsiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SymbolKind

/** IJPL-255205 (189eef3b), adapted to this snapshot's nullable-result cache. Remove after upstream sync. */
internal class LspInheritanceMarkersCache(private val server: LspServerImpl) : LspHighlightingCache<LspInheritanceMarker>(server.project) {
  override val cancellablePull: Boolean = true

  override fun isSupportedForFile(file: VirtualFile): Boolean {
    val customizer = server.descriptor.lspCustomization.inheritanceMarkersCustomizer
    return customizer is LspInheritanceMarkersSupport && file.isValid && server.isFileOpened(file) &&
           customizer.shouldAskServerForMarkers(file) && server.supportsDocumentSymbol(file) &&
           server.serverCapabilities?.documentSymbolProvider?.left != false &&
           (implementationAllowed(file) || hierarchyAllowed(file))
  }

  fun supportsMarkerKind(file: VirtualFile, kind: LspInheritanceMarkerKind): Boolean =
    isSupportedForFile(file) && when (kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD -> implementationAllowed(file)
      LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> hierarchyAllowed(file) && implementationAllowed(file)
      else -> hierarchyAllowed(file)
    }

  private fun implementationAllowed(file: VirtualFile): Boolean =
    server.supportsGotoImplementation(file) && server.descriptor.lspCustomization.goToImplementationCustomizer is LspGoToImplementationSupport

  private fun hierarchyAllowed(file: VirtualFile): Boolean =
    server.supportsTypeHierarchy(file) && server.descriptor.lspCustomization.typeHierarchyCustomizer is LspTypeHierarchySupport

  override suspend fun sendRequest(file: VirtualFile): List<Pair<Range, LspInheritanceMarker>>? {
    // The old cache invalidates on project PSI changes: debounce these expensive per-symbol pulls.
    delay(Registry.intValue("dart.lsp.inheritance.markers.quiescence.ms", 1000).toLong())
    if (!readAction { isSupportedForFile(file) }) return null
    val customizer = server.descriptor.lspCustomization.inheritanceMarkersCustomizer as? LspInheritanceMarkersSupport ?: return null
    // Reuse the shared synchronous cache without holding a read lock or blocking a Default worker.
    val roots = withContext(Dispatchers.IO) {
      blockingContext { server.requestExecutor.getDocumentSymbolsCaching(file) }
    } ?: return null
    val all = flatten(roots)
    val implementation = implementationAllowed(file)
    val hierarchy = hierarchyAllowed(file)
    val (methods, containers, classMethods) = readAction {
      val methods = if (implementation) all.filter {
        it.parent?.kind == SymbolKind.Interface && customizer.isImplementationCandidate(project, file, it.symbol)
      } else emptyList()
      val containers = if (hierarchy) all.filter {
        customizer.isClassLikeSymbol(it.symbol.kind) || customizer.isHierarchyOnlySymbol(project, file, it.symbol)
      } else emptyList()
      val classMethods = if (implementation && hierarchy) all.filter {
        it.parent != null && it.parent.kind != SymbolKind.Interface &&
        customizer.isClassLikeSymbol(it.parent.kind) && customizer.isImplementationCandidate(project, file, it.symbol)
      } else emptyList()
      Triple(methods, containers, classMethods)
    }
    val candidateCount = methods.size + containers.size + classMethods.size
    if (candidateCount > Registry.intValue("dart.lsp.inheritance.markers.max.symbols", 200)) {
      thisLogger().debug("Skipped inheritance markers for ${file.name}: $candidateCount candidates")
      return emptyList()
    }
    val semaphore = Semaphore(4)
    return coroutineScope {
      val work = methods.map { entry -> async {
        listOfNotNull(semaphore.withPermit { safely { methodMarker(file, entry) } })
      } }.toMutableList()
      val byContainer = classMethods.groupBy { it.parent }
      for (entry in containers) {
        work.add(async {
          val marker = semaphore.withPermit { safely { classMarker(file, entry.symbol) } } ?: return@async emptyList()
          val children = coroutineScope {
            byContainer[entry.symbol].orEmpty().map { child -> async {
              semaphore.withPermit { safely { methodMarker(file, child) } }
            } }.awaitAll().filterNotNull()
          }
          listOf(marker) + children
        })
      }
      work.awaitAll().flatten()
    }
  }

  /** One failed symbol must not cancel sibling computations; cancellation must still propagate. */
  private suspend fun <T> safely(compute: suspend () -> T?): T? = try { compute() }
  catch (e: CancellationException) { throw e }
  catch (e: ProcessCanceledException) { throw e }
  catch (e: Exception) { thisLogger().warn("LSP inheritance marker computation failed", e); null }

  private suspend fun methodMarker(file: VirtualFile, entry: Entry): Pair<Range, LspInheritanceMarker>? {
    val targets = server.requestImplementationTargets(file, entry.symbol.selectionRange.start) ?: return null
    val kind = if (entry.parent?.kind == SymbolKind.Interface) LspInheritanceMarkerKind.IMPLEMENTED_METHOD
               else LspInheritanceMarkerKind.OVERRIDDEN_METHOD
    return marker(file, entry.symbol, kind, targets)
  }

  private suspend fun classMarker(file: VirtualFile, symbol: DocumentSymbol): Pair<Range, LspInheritanceMarker>? {
    val targets = server.requestSubtypeTargets(file, symbol.selectionRange.start) ?: return null
    val kind = if (symbol.kind == SymbolKind.Interface) LspInheritanceMarkerKind.IMPLEMENTED_CLASS
               else LspInheritanceMarkerKind.SUBCLASSED_CLASS
    return marker(file, symbol, kind, targets)
  }

  private fun marker(file: VirtualFile, symbol: DocumentSymbol, kind: LspInheritanceMarkerKind, targets: List<Location>): Pair<Range, LspInheritanceMarker>? {
    val filtered = server.withoutSelf(file, symbol.selectionRange.start, targets)
    if (filtered.isEmpty()) return null
    return symbol.selectionRange to LspInheritanceMarker(kind, symbol.name, symbol.kind, filtered)
  }

  override suspend fun onResponseReceived(file: VirtualFile) = refreshMarkers(file)

  internal suspend fun refreshMarkers(file: VirtualFile) {
    readAction {
      if (!isSupportedForFile(file)) return@readAction
      PsiManager.getInstance(project).findFile(file)?.let { DaemonCodeAnalyzer.getInstance(project).restart(it) }
    }
  }

  private data class Entry(val symbol: DocumentSymbol, val parent: DocumentSymbol?)
  private fun flatten(roots: List<DocumentSymbol>): List<Entry> {
    val result = mutableListOf<Entry>()
    fun visit(symbol: DocumentSymbol, parent: DocumentSymbol?) {
      result.add(Entry(symbol, parent))
      symbol.children?.forEach { visit(it, symbol) }
    }
    roots.forEach { visit(it, null) }
    return result
  }
}
