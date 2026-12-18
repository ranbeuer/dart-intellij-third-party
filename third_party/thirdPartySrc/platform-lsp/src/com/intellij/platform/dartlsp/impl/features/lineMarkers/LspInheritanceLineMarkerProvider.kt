// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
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
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.dartlsp.api.LspBundle
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarker
import com.intellij.platform.dartlsp.api.customization.LspInheritanceMarkerKind
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.LspServerManagerImpl
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.util.getLsp4jPosition
import com.intellij.platform.dartlsp.util.navigateOrShowPopup
import com.intellij.psi.PsiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.event.MouseEvent
import javax.swing.Icon

/** IJPL-255205 (189eef3b): snapshot-only provider; click re-requests targets. Remove after upstream sync. */
class LspInheritanceLineMarkerProvider : LineMarkerProviderDescriptor(), DumbAware {
  companion object {
    /** Ownership depends on capability, never on whether a pull produced any markers. */
    @JvmStatic
    fun hasProvider(project: Project, file: VirtualFile, kind: LspInheritanceMarkerKind): Boolean =
      file !is VirtualFileWindow && owner(openServers(project, file), file, kind) != null

    private fun openServers(project: Project, file: VirtualFile) =
      LspServerManagerImpl.getInstanceImpl(project).getServersWithThisFileOpen(file)

    private fun owner(servers: Collection<LspServerImpl>, file: VirtualFile, kind: LspInheritanceMarkerKind) =
      servers.firstOrNull { it.highlightingCacheRegistry.inheritanceMarkersCache.supportsMarkerKind(file, kind) }
  }

  override fun getName(): String = LspBundle.message("lineMarkers.LspInheritanceLineMarkerProvider.name")
  override fun getIcon(): Icon = AllIcons.Gutter.ImplementedMethod
  override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

  override fun collectSlowLineMarkers(elements: List<PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
    val psiFile = elements.firstOrNull()?.containingFile ?: return
    val file = psiFile.virtualFile ?: return
    if (file is VirtualFileWindow) return
    var elementSet: Set<PsiElement>? = null
    val servers = openServers(psiFile.project, file)
    val owners = LspInheritanceMarkerKind.entries.associateWith { owner(servers, file, it) }
    for (server in servers) {
      val cache = server.highlightingCacheRegistry.inheritanceMarkersCache
      if (server !in owners.values && cache.isSupportedForFile(file)) continue
      for (cached in cache.getHighlightings(file)) {
        ProgressManager.checkCanceled()
        if (owners[cached.highlightingInfo.kind] !== server) continue
        val range = cached.textRange.intersection(psiFile.textRange) ?: continue
        val anchor = psiFile.findElementAt(range.startOffset) ?: continue
        val set = elementSet ?: elements.toHashSet().also { elementSet = it }
        if (anchor !in set) continue
        result.add(createMarker(server, file, anchor, range, cached.highlightingInfo))
      }
    }
  }

  private fun createMarker(server: LspServerImpl, file: VirtualFile, anchor: PsiElement, range: TextRange, marker: LspInheritanceMarker): LineMarkerInfo<PsiElement> {
    val icon = when (marker.kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS -> AllIcons.Gutter.ImplementedMethod
      else -> AllIcons.Gutter.OverridenMethod
    }
    val tooltip = when (marker.kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS -> LspBundle.message("lineMarkers.tooltip.has.implementations")
      LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> LspBundle.message("lineMarkers.tooltip.is.overridden")
      LspInheritanceMarkerKind.SUBCLASSED_CLASS -> LspBundle.message("lineMarkers.tooltip.has.subtypes")
    }
    val info = LineMarkerInfo(anchor, range, icon, { tooltip }, LspInheritanceMarkerNavigationHandler(server, file, range.startOffset, marker), GutterIconRenderer.Alignment.RIGHT, { tooltip })
    return NavigateAction.setNavigateAction(info, tooltip, IdeActions.ACTION_GOTO_IMPLEMENTATION)
  }
}

internal class LspInheritanceMarkerNavigationHandler(
  private val server: LspServerImpl,
  private val file: VirtualFile,
  private val offset: Int,
  private val marker: LspInheritanceMarker,
) : GutterIconNavigationHandler<PsiElement> {
  override fun navigate(e: MouseEvent?, elt: PsiElement?) {
    val title = LspBundle.message(when (marker.kind) {
      LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.IMPLEMENTED_CLASS -> "lineMarkers.popup.title.implementations"
      LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> "lineMarkers.popup.title.overrides"
      LspInheritanceMarkerKind.SUBCLASSED_CLASS -> "lineMarkers.popup.title.subtypes"
    }, marker.symbolName)
    LspCoroutineScopeService.getInstance(server.project).cs.launch {
      if (!readAction { server.highlightingCacheRegistry.inheritanceMarkersCache.supportsMarkerKind(file, marker.kind) }) return@launch
      val locations = withBackgroundProgress(server.project, title) {
        val position = readAction {
          FileDocumentManager.getInstance().getDocument(file)?.let {
            if (offset > it.textLength) null else getLsp4jPosition(it, offset)
          }
        }
        val fresh = position?.let {
          val targets = try {
            when (marker.kind) {
              LspInheritanceMarkerKind.IMPLEMENTED_METHOD, LspInheritanceMarkerKind.OVERRIDDEN_METHOD -> server.requestImplementationTargets(file, it)
              else -> server.requestSubtypeTargets(file, it)
            }
          }
          catch (failure: Exception) {
            if (failure is CancellationException || failure is ControlFlowException) throw failure
            thisLogger().warn("LSP inheritance marker refresh failed", failure)
            null
          }
          targets?.let { locations -> server.withoutSelf(file, it, locations) }
        }
        fresh ?: marker.targets
      }
      withContext(Dispatchers.EDT) {
        if (server.highlightingCacheRegistry.inheritanceMarkersCache.supportsMarkerKind(file, marker.kind)) {
          navigateOrShowPopup(server, locations, title, e)
        }
      }
    }
  }
}
