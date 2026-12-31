// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.dartlsp.impl.features.navigation

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.customization.LspGoToImplementationSupport
import com.intellij.platform.dartlsp.impl.LspServerImpl

// The snapshot's IJPL-189562 customization predates the per-file predicate. Remove on sync.
private fun LspGoToImplementationSupport.shouldAskServerForImplementations(file: VirtualFile): Boolean = true

internal fun LspServerImpl.isGotoImplementationEnabledFor(file: VirtualFile): Boolean {
  val customizer = descriptor.lspCustomization.goToImplementationCustomizer
  return customizer is LspGoToImplementationSupport && supportsGotoImplementation(file) && customizer.shouldAskServerForImplementations(file)
}
