/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.actions

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspServerManager
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.util.LspWorkspaceEditApplier
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.util.concurrency.annotations.RequiresEdt
import com.jetbrains.lang.dart.logging.PluginLogger
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import com.jetbrains.lang.dart.sdk.DartConfigurable
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CodeActionTriggerKind
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * Runs Dart's `source.sortMembers` over LSP (#716).
 *
 * The server's code action only carries a command (`dart.edit.sortMembers`). Executing it makes the server send
 * `workspace/applyEdit` and wait for the answer; the command itself returns `null`, or an error such as `-32008`
 * (file has parse errors). Unlike [LspServerImpl.executeCommandExpectingWorkspaceEdit], this sends the
 * `workspace/executeCommand` request itself, so it can tell "already sorted" (no edit, no error) from "failed" (error).
 *
 * The edit is captured instead of applied, so callers apply it inside their own command (single undo step).
 */
object DartLspSortMembers {
  private val LOG = PluginLogger.createLogger(DartLspSortMembers::class.java)

  const val SOURCE_SORT_MEMBERS: String = "source.sortMembers"

  sealed interface Result {
    class Edit internal constructor(internal val applier: LspWorkspaceEditApplier) : Result {
      @RequiresEdt
      fun apply() = applier.applyWorkspaceEdit()
    }

    data object NoChange : Result

    data class Failed(val reason: String?) : Result
  }

  /** Whether *Sort Members* should go over LSP: the code-actions gate of #526 and a running Dart LSP server. */
  @JvmStatic
  fun isEnabled(project: Project): Boolean =
    DartConfigurable.isLspCodeActionsEnabled(project) && findServer(project) != null

  private fun findServer(project: Project): LspServerImpl? =
    LspServerManager.getInstance(project)
      .getServersForProvider(DartLspServerSupportProvider::class.java)
      .firstOrNull() as? LspServerImpl

  /**
   * Asks the server to sort the members of [file] and returns the resulting edit without applying it.
   * Cancellable via the current progress indicator.
   */
  @JvmStatic
  @RequiresBackgroundThread
  fun computeEdit(project: Project, file: VirtualFile): Result {
    val server = findServer(project) ?: return Result.Failed("Dart LSP server is not running")
    if (!file.isInLocalFileSystem) return Result.Failed("Not a local file")

    val params = CodeActionParams(
      server.getDocumentIdentifier(file),
      Range(Position(0, 0), Position(0, 0)), // ignored by the server for source actions
      CodeActionContext(emptyList(), listOf(SOURCE_SORT_MEMBERS)).apply { triggerKind = CodeActionTriggerKind.Invoked },
    )
    val action = server.sendRequestSync { it.textDocumentService.codeAction(params) }
                   ?.mapNotNull { it.right }
                   ?.firstOrNull { it.disabled == null && (it.kind == null || it.kind == SOURCE_SORT_MEMBERS) }
                 ?: return Result.Failed("No source.sortMembers code action")

    val inlineEdit = action.edit
    if (inlineEdit != null && inlineEdit != WorkspaceEdit()) return toResult(server, inlineEdit)

    val command = action.command ?: return Result.Failed("Code action has neither edit nor command")
    return executeCommand(server, command)
  }

  private fun executeCommand(server: LspServerImpl, command: Command): Result {
    var capturedEdit: WorkspaceEdit? = null
    val handler: (WorkspaceEdit) -> Unit = { capturedEdit = it }
    val handlers = server.serverNotificationsHandler
    handlers.nextApplyEditHandler = handler

    val future: CompletableFuture<Any?> =
      server.lsp4jServer.workspaceService.executeCommand(ExecuteCommandParams(command.command, command.arguments))
    try {
      // The server sends `workspace/applyEdit` and waits for our answer before it answers `executeCommand`,
      // so once `future` completes, the edit (if any) has been captured.
      try {
        @Suppress("UsagesOfObsoleteApi")
        ProgressIndicatorUtils.awaitWithCheckCanceled(future, ProgressManager.getInstance().progressIndicator)
      }
      catch (e: RuntimeException) {
        // awaitWithCheckCanceled rethrows a failed future as RuntimeException(ExecutionException);
        // let `future.get()` below report it. Cancellation (or anything else) propagates as is.
        if (e is ProcessCanceledException || !future.isCompletedExceptionally) throw e
      }
      future.get()
    }
    catch (e: ExecutionException) {
      val error = (e.cause as? ResponseErrorException)?.responseError
      LOG.info("${command.command} failed: ${error?.code} ${error?.message ?: e.cause}")
      return Result.Failed(error?.message ?: e.cause?.message)
    }
    finally {
      if (!future.isDone) {
        // Cancelled: swallow a late `workspace/applyEdit` instead of letting the default handler apply it.
        val discard: (WorkspaceEdit) -> Unit = {}
        handlers.nextApplyEditHandler = discard
        future.whenComplete { _, _ -> if (handlers.nextApplyEditHandler === discard) handlers.nextApplyEditHandler = null }
      }
      else if (handlers.nextApplyEditHandler === handler) {
        handlers.nextApplyEditHandler = null
      }
    }

    val edit = capturedEdit ?: return Result.NoChange
    return toResult(server, edit)
  }

  private fun toResult(server: LspServerImpl, edit: WorkspaceEdit): Result {
    if (edit.changes.isNullOrEmpty() && edit.documentChanges.isNullOrEmpty()) return Result.NoChange
    val applier = ReadAction.compute<LspWorkspaceEditApplier?, RuntimeException> { LspWorkspaceEditApplier.create(server, edit) }
                  ?: return Result.Failed("Cannot apply the server's edit")
    return Result.Edit(applier)
  }
}
