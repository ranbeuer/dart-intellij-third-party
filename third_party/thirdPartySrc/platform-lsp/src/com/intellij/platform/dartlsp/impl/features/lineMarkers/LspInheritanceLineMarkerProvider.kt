// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
// IJPL-255205 (e7be2e98): remove this backport when the upstream marker implementation is synced.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.codeInsight.daemon.MergeableLineMarkerInfo
import com.intellij.codeInsight.daemon.NavigateAction
import com.intellij.icons.AllIcons
import com.intellij.injected.editor.VirtualFileWindow
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.NlsContexts
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.dartlsp.api.LspBundle
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarker
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkerKind
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkersSupport
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.LspServerManagerImpl
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.util.navigateOrShowPopup
import com.intellij.psi.PsiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.Location
import java.awt.event.MouseEvent
import javax.swing.Icon

/**
 * Shows the override/implement gutter icons for LSP-backed files.
 *
 * The provider only reads [LspInheritanceMarkersCache] snapshots.
 * The cache pulls the data from the server asynchronously and restarts the daemon when a response arrives.
 */
internal class LspInheritanceLineMarkerProvider : LineMarkerProviderDescriptor(), DumbAware {
  override fun getName(): String = LspBundle.message("lineMarkers.LspInheritanceLineMarkerProvider.name")

  override fun getIcon(): Icon = AllIcons.Gutter.ImplementedMethod

  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

  override fun collectSlowLineMarkers(elements: List<PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
    val psiFile = elements.firstOrNull()?.containingFile ?: return
    val virtualFile = psiFile.virtualFile ?: return
    if (virtualFile is VirtualFileWindow) return

    // computed lazily: most files have no LSP client with this feature
    var elementSet: Set<PsiElement>? = null

    for (client in LspServerManagerImpl.getInstanceImpl(psiFile.project).getServersWithThisFileOpen(virtualFile)) {
      ProgressManager.checkCanceled()
      if (client.descriptor.lspCustomization.inheritanceMarkersCustomizer !is LspInheritanceMarkersSupport) continue
      for (cached in client.highlightingCacheRegistry.inheritanceMarkersCache.getHighlightings(virtualFile)) {
        ProgressManager.checkCanceled()
        val marker = cached.highlightingInfo

        // A snapshot range can lag behind the document for a moment, and LineMarkerInfo rejects an out-of-file range.
        val anchorRange = cached.textRange.intersection(psiFile.textRange) ?: continue
        val anchor = psiFile.findElementAt(anchorRange.startOffset) ?: continue
        val set = elementSet ?: elements.asSequence().onEach { ProgressManager.checkCanceled() }.toHashSet().also { elementSet = it }
        // The contract of collectSlowLineMarkers: create markers only for the passed elements.
        if (anchor !in set) continue

        result.add(createLineMarkerInfo(client, virtualFile, anchor, anchorRange, marker))
      }
    }
  }

  private fun createLineMarkerInfo(
    lspServer: LspServerImpl,
    file: VirtualFile,
    anchor: PsiElement,
    anchorRange: TextRange,
    marker: LspInheritanceMarker,
  ): LineMarkerInfo<PsiElement> {
    val icon = when (marker.kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS -> AllIcons.Gutter.ImplementedMethod
      LspInheritanceMarkerKind.OVERRIDDEN_METHOD, LspInheritanceMarkerKind.SUBCLASSED_CLASS -> AllIcons.Gutter.OverridenMethod
    }
    val tooltip = tooltip(marker)
    val handler = LspInheritanceMarkerNavigationHandler(lspServer, file, anchorRange.startOffset, marker)
    val info = InheritanceMarkerInfo(anchor, anchorRange, icon, tooltip, handler)
    return NavigateAction.setNavigateAction(info, tooltip, IdeActions.ACTION_GOTO_IMPLEMENTATION)
  }

  // IJPL-255205: let LineMarkersPass group same-line actions until upstream does so itself.
  private class InheritanceMarkerInfo(
    anchor: PsiElement,
    range: TextRange,
    private val markerIcon: Icon,
    tooltip: @NlsContexts.Tooltip String,
    handler: LspInheritanceMarkerNavigationHandler,
  ) : MergeableLineMarkerInfo<PsiElement>(anchor, range, markerIcon, { tooltip }, handler, GutterIconRenderer.Alignment.RIGHT, { tooltip }) {
    override fun canMergeWith(info: MergeableLineMarkerInfo<*>): Boolean = info is InheritanceMarkerInfo
    override fun getCommonIcon(infos: List<MergeableLineMarkerInfo<*>>): Icon = markerIcon
    override fun getCommonIconAlignment(infos: List<MergeableLineMarkerInfo<*>>) = GutterIconRenderer.Alignment.RIGHT
  }

  private fun tooltip(marker: LspInheritanceMarker): @NlsContexts.Tooltip String = when (marker.kind) {
    LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS ->
      LspBundle.message("lineMarkers.tooltip.has.implementations")
    LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> LspBundle.message("lineMarkers.tooltip.is.overridden")
    LspInheritanceMarkerKind.SUBCLASSED_CLASS -> LspBundle.message("lineMarkers.tooltip.has.subtypes")
  }
}

/**
 * Re-requests the targets on click, so the popup shows the current state,
 * and falls back to the cached targets only on failure, never on a successful empty response.
 */
internal class LspInheritanceMarkerNavigationHandler(
  private val lspServer: LspServerImpl,
  private val file: VirtualFile,
  private val anchorStartOffset: Int,
  private val marker: LspInheritanceMarker,
) : GutterIconNavigationHandler<PsiElement> {

  override fun navigate(e: MouseEvent?, elt: PsiElement?) {
    val project = lspServer.project
    if (project.isDisposed) return
    val title = popupTitle(marker)
    LspCoroutineScopeService.getInstance(project).cs.launch {
      val locations = withBackgroundProgress(project, title) {
        navigationTargets()
      }
      withContext(Dispatchers.EDT) {
        if (project.isDisposed || !lspServer.isFileOpened(file)) return@withContext
        navigateOrShowPopup(lspServer, locations, title, e)
      }
    }
  }

  internal suspend fun navigationTargets(): List<Location> =
    try {
      freshTargets() ?: marker.targets
    }
    catch (e: Exception) {
      if (e is CancellationException || e is ControlFlowException) throw e
      thisLogger().warn("LSP inheritance marker navigation request failed", e)
      marker.targets
    }

  private suspend fun freshTargets(): List<Location>? {
    val docPos = readAction {
      val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
      lspServer.documentMapping.getDocumentPosition(file, document, anchorStartOffset)
    } ?: return null

    val targets = when (marker.kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.OVERRIDDEN_METHOD ->
        lspServer.requestImplementationTargets(docPos.document, docPos.position)
      LspInheritanceMarkerKind.IMPLEMENTED_CLASS, LspInheritanceMarkerKind.SUBCLASSED_CLASS ->
        lspServer.requestSubtypeTargets(docPos.document, docPos.position)
    } ?: return null

    val hostAnchorStart = docPos.document.toHostPosition(docPos.position)
    return lspServer.mapTargetsToHost(docPos.document, hostAnchorStart, targets)
  }

  private fun popupTitle(marker: LspInheritanceMarker): @NlsContexts.PopupTitle String = when (marker.kind) {
    LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS ->
      LspBundle.message("lineMarkers.popup.title.implementations", marker.symbolName)
    LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> LspBundle.message("lineMarkers.popup.title.overrides", marker.symbolName)
    LspInheritanceMarkerKind.SUBCLASSED_CLASS -> LspBundle.message("lineMarkers.popup.title.subtypes", marker.symbolName)
  }
}
