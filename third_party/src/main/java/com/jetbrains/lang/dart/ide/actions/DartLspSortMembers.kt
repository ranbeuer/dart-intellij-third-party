/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.actions

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServer.Companion.DEFAULT_REQUEST_TIMEOUT_MS
import com.intellij.platform.dartlsp.api.LspServerManager
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.impl.LspServerImpl
import com.intellij.platform.dartlsp.impl.util.LspWorkspaceEditApplier
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.concurrency.annotations.RequiresEdt
import com.jetbrains.lang.dart.logging.PluginLogger
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import com.jetbrains.lang.dart.sdk.DartConfigurable
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CodeActionTriggerKind
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs Dart's `source.sortMembers` over LSP (#716).
 *
 * The server's code action only carries a command (`dart.edit.sortMembers`). Executing it makes the server send
 * `workspace/applyEdit` and wait for the answer; the command itself returns `null`, or an error such as `-32008`
 * (file has parse errors). Unlike [LspServerImpl.executeCommandExpectingWorkspaceEdit], this sends the
 * `workspace/executeCommand` request itself, so it can tell "already sorted" (no edit, no error) from "failed" (error).
 *
 * The edit is captured instead of applied, so callers apply it inside their own command (single undo step).
 *
 * Note: this couples to internal `platform-lsp` APIs ([LspServerImpl], `nextApplyEditHandler`, `lsp4jServer`,
 * [LspWorkspaceEditApplier]). `intellij-community` has no generic source-action runner; retiring `platform-lsp` needs an
 * upstream API for capturing a command-triggered `WorkspaceEdit` with error reporting.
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
      .firstOrNull { it.state == LspServerState.Running } as? LspServerImpl

  /**
   * Asks the server to sort the members of [file] and returns the resulting edit without applying it.
   * Cancellable via the current progress indicator.
   */
  @JvmStatic
  @RequiresBackgroundThread
  fun computeEdit(project: Project, file: VirtualFile): Result {
    val server = findServer(project) ?: return Result.Failed("Dart LSP server is not running")
    val handlers = server.serverNotificationsHandler
    val slot = object : ApplyEditSlot {
      override var handler: ((WorkspaceEdit) -> Unit)?
        get() = handlers.nextApplyEditHandler
        set(value) {
          handlers.nextApplyEditHandler = value
        }
    }
    return computeEdit(server, file, slot) { server.lsp4jServer.workspaceService.executeCommand(it) }
  }

  /** [computeEdit] against any [LspServer]; [executeCommand] sends `workspace/executeCommand`. Visible for testing. */
  @RequiresBackgroundThread
  internal fun computeEdit(
    server: LspServer,
    file: VirtualFile,
    slot: ApplyEditSlot,
    timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS.toLong(),
    executeCommand: (ExecuteCommandParams) -> CompletableFuture<*>,
  ): Result {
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
    return when (val outcome = runCommand(command.command, slot, timeoutMs) {
      executeCommand(ExecuteCommandParams(command.command, command.arguments))
    }) {
      is CommandOutcome.Failed -> Result.Failed(outcome.reason)
      CommandOutcome.NoEdit -> Result.NoChange
      is CommandOutcome.Captured -> toResult(server, outcome.edit)
    }
  }

  /** Where the server's next `workspace/applyEdit` goes; the handler is consumed (reset to `null`) when used. */
  internal interface ApplyEditSlot {
    var handler: ((WorkspaceEdit) -> Unit)?
  }

  internal sealed interface CommandOutcome {
    data class Captured(val edit: WorkspaceEdit) : CommandOutcome
    data object NoEdit : CommandOutcome
    data class Failed(val reason: String?) : CommandOutcome
  }

  /**
   * Sends a command with [send] and waits for it, capturing the `workspace/applyEdit` the server sends meanwhile via [slot].
   * Independent of [LspServerImpl] for testing.
   */
  internal fun runCommand(
    commandName: String,
    slot: ApplyEditSlot,
    timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS.toLong(),
    discardDelayMs: Long = DEFAULT_REQUEST_TIMEOUT_MS.toLong(),
    send: () -> CompletableFuture<*>,
  ): CommandOutcome {
    val capturedEdit = AtomicReference<WorkspaceEdit?>()
    val handler: (WorkspaceEdit) -> Unit = { capturedEdit.set(it) }
    slot.handler = handler

    val future = try {
      send()
    }
    catch (e: Throwable) {
      if (slot.handler === handler) slot.handler = null
      throw e
    }
    try {
      // The server sends `workspace/applyEdit` and waits for our answer before it answers `executeCommand`,
      // so once `future` completes, the edit (if any) has been captured.
      awaitBounded(future, timeoutMs)
    }
    catch (e: ExecutionException) {
      val error = (e.cause as? ResponseErrorException)?.responseError
      LOG.info("$commandName failed: ${error?.code} ${error?.message ?: e.cause}")
      return CommandOutcome.Failed(error?.message ?: e.cause?.message)
    }
    catch (e: CancellationException) {
      // ProcessCanceledException extends CancellationException: the user cancelled, so propagate it.
      if (e is ProcessCanceledException) throw e
      // The request was cancelled from elsewhere (e.g. the server or bridge stopped).
      return CommandOutcome.Failed("$commandName was cancelled")
    }
    catch (_: TimeoutException) {
      future.cancel(true)
      return CommandOutcome.Failed("$commandName timed out")
    }
    finally {
      val abandoned = !future.isDone || future.isCancelled
      if (abandoned && capturedEdit.get() == null && slot.handler === handler) {
        // Cancelled or timed out before the edit arrived: swallow a late `workspace/applyEdit` instead of letting the
        // default handler apply it. Our future may never complete (or completed through our own cancel), so drop the
        // discard handler after a bounded delay. If the edit was already captured, the handler was consumed, so nothing
        // is installed and another action's `workspace/applyEdit` cannot be swallowed.
        val discard: (WorkspaceEdit) -> Unit = {}
        slot.handler = discard
        AppExecutorUtil.getAppScheduledExecutorService().schedule(
          { if (slot.handler === discard) slot.handler = null },
          discardDelayMs, TimeUnit.MILLISECONDS)
      }
      else if (slot.handler === handler) {
        slot.handler = null
      }
    }

    val edit = capturedEdit.get() ?: return CommandOutcome.NoEdit
    return CommandOutcome.Captured(edit)
  }

  /**
   * Waits for [future] for at most [timeoutMs], checking for cancellation of the current progress.
   * Cancels [future] if the progress is cancelled. Throws [ExecutionException], [CancellationException] or [TimeoutException].
   */
  internal fun awaitBounded(future: CompletableFuture<*>, timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS.toLong()) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
      try {
        ProgressManager.checkCanceled()
      }
      catch (e: Throwable) {
        future.cancel(true)
        throw e
      }
      try {
        future.get(50, TimeUnit.MILLISECONDS)
        return
      }
      catch (e: TimeoutException) {
        if (System.nanoTime() >= deadline) throw e
      }
    }
  }

  private fun toResult(server: LspServer, edit: WorkspaceEdit): Result {
    if (edit.changes.isNullOrEmpty() && edit.documentChanges.isNullOrEmpty()) return Result.NoChange
    val applier = ApplicationManager.getApplication().runReadAction(
      Computable<LspWorkspaceEditApplier?> { LspWorkspaceEditApplier.create(server, edit) })
                  ?: return Result.Failed("Cannot apply the server's edit")
    return Result.Edit(applier)
  }
}
