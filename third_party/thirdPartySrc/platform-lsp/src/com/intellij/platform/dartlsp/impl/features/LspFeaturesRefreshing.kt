// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
// IJPL-255205 (e7be2e98): remove this backport when the upstream marker implementation is synced.
package com.intellij.platform.dartlsp.impl.features

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager

internal object LspFeaturesRefreshing {
  /**
   * Restarts the daemon for the file, so the next pass reads the fresh LSP cache snapshot.
   * The line marker, code lens and folding passes read these caches.
   */
  internal fun restartDaemonForFile(project: Project, file: VirtualFile) {
    runInEdt {
      if (project.isDisposed) return@runInEdt
      val psiFile = PsiManager.getInstance(project).findFile(file) ?: return@runInEdt
      DaemonCodeAnalyzer.getInstance(project).restart(psiFile)
    }
  }
}
