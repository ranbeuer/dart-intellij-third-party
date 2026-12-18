// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
// IJPL-255205 (e7be2e98): remove this backport when the upstream marker implementation is synced.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.platform.dartlsp.api.Lsp4jServer
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.LspDocument
import com.intellij.platform.dartlsp.impl.features.documentSymbol.containsPosition
import com.intellij.platform.dartlsp.impl.mapLocation
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import java.util.concurrent.CompletableFuture

/** The executor also returns null when it skipped the send. Only a sent JSON null means no targets.
 * Return the original future so cancellation still reaches the server. */
private suspend fun <T> LspServerImpl.requestTargets(
  send: (Lsp4jServer) -> CompletableFuture<T>,
  convert: suspend (T) -> List<Location>?,
): List<Location>? {
  var sent = false
  val response = sendRequest { send(it).also { sent = true } } ?: return if (sent) emptyList() else null
  return convert(response)
}

/**
 * Sends `textDocument/implementation` and returns the raw targets, or `null` when the request failed.
 */
internal suspend fun LspServerImpl.requestImplementationTargets(lspDocument: LspDocument, position: Position): List<Location>? {
  val params = ImplementationParams(lspDocument.id, position)
  return requestTargets({ it.textDocumentService.implementation(params) }) { response ->
    response.map(
      { locations -> locations.map { Location(it.uri, it.range) } },
      { links -> links.map { Location(it.targetUri, it.targetSelectionRange ?: it.targetRange) } },
    )
  }
}

/**
 * Sends `textDocument/prepareTypeHierarchy` and `typeHierarchy/subtypes`, and returns the raw targets,
 * or `null` when a request failed (an empty hierarchy is a successful empty result).
 */
internal suspend fun LspServerImpl.requestSubtypeTargets(lspDocument: LspDocument, position: Position): List<Location>? {
  val prepareParams = TypeHierarchyPrepareParams(lspDocument.id, position)
  return requestTargets({ it.textDocumentService.prepareTypeHierarchy(prepareParams) }) { items ->
    val item = items.firstOrNull() ?: return@requestTargets emptyList()
    requestTargets({ it.textDocumentService.typeHierarchySubtypes(TypeHierarchySubtypesParams(item)) }) { subtypes ->
      subtypes.map { Location(it.uri, it.selectionRange ?: it.range) }
    }
  }
}

/**
 * Maps the targets to the host file coordinates, and drops the queried symbol itself.
 * Some servers include the queried symbol in the `textDocument/implementation` results.
 * A self reference is a same-file target whose range covers the anchor position.
 * The range check also catches a server that reports the full declaration range.
 */
internal fun LspServerImpl.mapTargetsToHost(
  sourceDocument: LspDocument,
  hostAnchorStart: Position,
  targets: List<Location>,
): List<Location> =
  targets
    .map { documentMapping.findDocumentByUrl(it.uri)?.mapLocation(it) ?: it }
    .filterNot { it.uri == sourceDocument.fileUri && containsPosition(it.range, hostAnchorStart) }
    .distinct()
