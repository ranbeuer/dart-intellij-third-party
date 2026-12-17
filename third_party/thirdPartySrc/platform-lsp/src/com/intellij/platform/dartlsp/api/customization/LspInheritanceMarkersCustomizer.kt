// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.dartlsp.api.customization

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import org.eclipse.lsp4j.DocumentSymbol
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.SymbolKind

/**
 * IJPL-255205, 189eef3b: remove after upstream sync includes inheritance markers.
 * Document symbols supply anchors, implementation supplies member targets, and type hierarchy supplies class targets.
 * Interface members are queried always; class members only when their container has subtypes.
 * Top-level functions and members of other containers are not queried.
 */
sealed class LspInheritanceMarkersCustomizer

open class LspInheritanceMarkersSupport : LspInheritanceMarkersCustomizer() {
  /** One pull costs documentSymbol plus one request per selected symbol. */
  open fun shouldAskServerForMarkers(file: VirtualFile): Boolean = true
  open fun isMethodLikeSymbol(kind: SymbolKind): Boolean = kind == SymbolKind.Method || kind == SymbolKind.Function
  open fun isClassLikeSymbol(kind: SymbolKind): Boolean =
    kind == SymbolKind.Class || kind == SymbolKind.Interface || kind == SymbolKind.Struct

  /** Called under a read action before counting member candidates against the file budget. */
  open fun isImplementationCandidate(project: Project, file: VirtualFile, symbol: DocumentSymbol): Boolean =
    isMethodLikeSymbol(symbol.kind)

  /** Called under a read action for additional hierarchy targets whose members cannot be overridden. */
  open fun isHierarchyOnlySymbol(project: Project, file: VirtualFile, symbol: DocumentSymbol): Boolean = false
}

object LspInheritanceMarkersDisabled : LspInheritanceMarkersCustomizer()

class LspInheritanceMarker(
  val kind: LspInheritanceMarkerKind,
  val symbolName: String,
  val symbolKind: SymbolKind,
  val targets: List<Location>,
)

enum class LspInheritanceMarkerKind {
  IMPLEMENTED_METHOD, OVERRIDDEN_METHOD, IMPLEMENTED_CLASS, SUBCLASSED_CLASS,
}
