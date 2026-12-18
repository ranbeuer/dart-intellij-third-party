// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.dartlsp.impl.features.lineMarkers

import com.intellij.openapi.application.readAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspServer.Companion.DEFAULT_REQUEST_TIMEOUT_MS
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.mapLocationLink
import com.intellij.platform.dartlsp.impl.util.toLocationLink
import com.intellij.platform.dartlsp.util.getOffsetInDocument
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.lsp4j.ImplementationParams
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException

// IJPL-255205 (189eef3b): keep the marker RPC outside the read action, unlike action-based navigation.
internal suspend fun LspServerImpl.requestImplementationTargets(file: VirtualFile, position: Position): List<Location>? {
  val params = readAction {
    val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
    val offset = getOffsetInDocument(document, position) ?: return@readAction null
    documentMapping.withDocumentAtFileOffset(file, offset) { lspDocument, mappedPosition ->
      ImplementationParams(lspDocument.id, mappedPosition)
    }
  } ?: return null
  val response = try {
    withTimeoutOrNull(DEFAULT_REQUEST_TIMEOUT_MS.toLong()) { sendRequest { it.textDocumentService.implementation(params) } }
  }
  catch (e: ResponseErrorException) {
    logWarn("Error response from server: $e")
    return null
  } ?: return null
  return response.map({ locations -> locations.map { it.toLocationLink() } }, { it }).map { link ->
    val mapped = documentMapping.findDocumentByUrl(link.targetUri)?.mapLocationLink(link) ?: link
    Location(mapped.targetUri, mapped.targetSelectionRange ?: mapped.targetRange)
  }.distinct()
}

internal suspend fun LspServerImpl.requestSubtypeTargets(file: VirtualFile, position: Position): List<Location>? {
  val docPos = readAction {
    val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
    val offset = getOffsetInDocument(document, position) ?: return@readAction null
    documentMapping.getDocumentPosition(file, document, offset)
  } ?: return null
  val items = sendRequest { it.textDocumentService.prepareTypeHierarchy(TypeHierarchyPrepareParams(docPos.document.id, docPos.position)) }
              ?: return null
  val item = items.firstOrNull() ?: return emptyList()
  val subtypes = sendRequest { it.textDocumentService.typeHierarchySubtypes(TypeHierarchySubtypesParams(item)) } ?: return null
  return subtypes.map {
    val location = Location(it.uri, it.selectionRange ?: it.range)
    documentMapping.findDocumentByUrl(location.uri)?.let { doc ->
      Location(doc.fileUri, doc.toHostRange(location.range))
    } ?: location
  }
}

/** Drop self results, including servers returning the whole declaration rather than its name. */
internal fun LspServerImpl.withoutSelf(file: VirtualFile, anchor: Position, targets: List<Location>): List<Location> =
  targets.filterNot {
    it.uri == descriptor.getFileUri(file) &&
    compareValuesBy(it.range.start, anchor, { p -> p.line }, { p -> p.character }) <= 0 &&
    compareValuesBy(anchor, it.range.end, { p -> p.line }, { p -> p.character }) < 0
  }.distinct()
