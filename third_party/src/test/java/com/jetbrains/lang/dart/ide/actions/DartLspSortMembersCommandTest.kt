/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.actions

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.CommandProcessor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.Lsp4jServer
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServerDescriptor
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.api.LspServerSupportProvider
import com.intellij.testFramework.PsiTestUtil
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase
import com.jetbrains.lang.dart.lsp.DartLspServerDescriptor
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.services.TextDocumentService
import org.eclipse.lsp4j.services.WorkspaceService
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Tests the `workspace/executeCommand` handling of [DartLspSortMembers] without a real server:
 * waiting, cancellation, timeout and the `workspace/applyEdit` handler, plus the happy path against a fake [LspServer].
 */
class DartLspSortMembersCommandTest : DartCodeInsightFixtureTestCase() {

    private class Slot : DartLspSortMembers.ApplyEditSlot {
        @Volatile
        override var handler: ((WorkspaceEdit) -> Unit)? = null

        /** Simulates the server's `workspace/applyEdit`: consumes the handler, as `LspServerNotificationsHandlerImpl` does. */
        fun applyEdit(edit: WorkspaceEdit) {
            val h = checkNotNull(handler) { "no applyEdit handler installed" }
            handler = null
            h(edit)
        }
    }

    private val someEdit = WorkspaceEdit(mapOf("file:///a.dart" to listOf(TextEdit(Range(Position(0, 0), Position(0, 0)), "x"))))

    fun testAwaitBoundedTimesOut() {
        try {
            DartLspSortMembers.awaitBounded(CompletableFuture<Any?>(), timeoutMs = 100)
            fail("TimeoutException expected")
        } catch (_: TimeoutException) {
        }
    }

    fun testNoEditWhenCommandReturnsNull() {
        val slot = Slot()
        val outcome = DartLspSortMembers.runCommand("cmd", slot) { CompletableFuture.completedFuture(null) }
        assertEquals(DartLspSortMembers.CommandOutcome.NoEdit, outcome)
        assertNull(slot.handler)
    }

    fun testCapturesApplyEdit() {
        val slot = Slot()
        val outcome = DartLspSortMembers.runCommand("cmd", slot) {
            slot.applyEdit(someEdit)
            CompletableFuture.completedFuture(null)
        }
        assertEquals(DartLspSortMembers.CommandOutcome.Captured(someEdit), outcome)
        assertNull(slot.handler)
    }

    fun testParseErrorIsFailed() {
        val slot = Slot()
        val outcome = DartLspSortMembers.runCommand("cmd", slot) {
            CompletableFuture.failedFuture<Any?>(ResponseErrorException(ResponseError(-32008, "File has parse errors", null)))
        }
        assertEquals(DartLspSortMembers.CommandOutcome.Failed("File has parse errors"), outcome)
        assertNull(slot.handler)
    }

    fun testFutureCancelledByServerShutdownIsFailed() {
        val slot = Slot()
        val outcome = DartLspSortMembers.runCommand("cmd", slot) {
            CompletableFuture<Any?>().apply { cancel(true) }
        }
        assertTrue(outcome is DartLspSortMembers.CommandOutcome.Failed)
    }

    fun testTimeoutCancelsRequestAndDiscardsLateApplyEditTemporarily() {
        val slot = Slot()
        val future = CompletableFuture<Any?>()
        val outcome = DartLspSortMembers.runCommand("cmd", slot, timeoutMs = 100, discardDelayMs = 200) { future }

        assertEquals(DartLspSortMembers.CommandOutcome.Failed("cmd timed out"), outcome)
        assertTrue(future.isCancelled)
        val discard = slot.handler
        assertNotNull("a late workspace/applyEdit must be discarded, not applied by the default handler", discard)

        val deadline = System.currentTimeMillis() + 5_000
        while (slot.handler != null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertNull("the discard handler must be removed after the delay", slot.handler)
    }

    fun testDiscardHandlerNotInstalledWhenEditAlreadyCaptured() {
        val slot = Slot()
        val otherActionsHandler: (WorkspaceEdit) -> Unit = {}
        val outcome = DartLspSortMembers.runCommand("cmd", slot, timeoutMs = 100) {
            slot.applyEdit(someEdit)
            // Another action starts waiting for its own workspace/applyEdit before our command answers.
            slot.handler = otherActionsHandler
            CompletableFuture<Any?>()
        }
        assertEquals(DartLspSortMembers.CommandOutcome.Failed("cmd timed out"), outcome)
        assertSame(otherActionsHandler, slot.handler)
    }

    fun testUserCancellationCancelsRequest() {
        val slot = Slot()
        val future = CompletableFuture<Any?>()
        val indicator = EmptyProgressIndicator()
        val canceller = Thread {
            Thread.sleep(100)
            indicator.cancel()
        }.apply { start() }
        // Run off the EDT, as the action does (under a modal progress).
        val run = ApplicationManager.getApplication().executeOnPooledThread<Throwable?> {
            try {
                ProgressManager.getInstance().runProcess({ DartLspSortMembers.runCommand("cmd", slot) { future } }, indicator)
                null
            } catch (t: Throwable) {
                t
            }
        }
        val thrown = run.get(5, TimeUnit.SECONDS)
        canceller.join()
        assertTrue("ProcessCanceledException expected, got $thrown", thrown is ProcessCanceledException)
        assertTrue(future.isCancelled)
        assertNotNull("a late workspace/applyEdit must be discarded", slot.handler)
    }

    fun testHappyPathAppliesEdit() {
        val dir = FileUtil.createTempDirectory("sortMembers", null, true)
        val ioFile = File(dir, "a.dart").apply { writeText("void b() {}\nvoid a() {}\n") }
        val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(ioFile))
        val dirFile = checkNotNull(file.parent)
        // LspIntentionAction only edits files in the project content.
        PsiTestUtil.addContentRoot(module, dirFile)
        try {
            doTestHappyPath(file)
        } finally {
            PsiTestUtil.removeContentEntry(module, dirFile)
        }
    }

    private fun doTestHappyPath(file: VirtualFile) {
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(file))

        val descriptor = DartLspServerDescriptor(project)
        val sortedEdit = WorkspaceEdit(
            mapOf(descriptor.getFileUri(file) to listOf(TextEdit(Range(Position(0, 0), Position(2, 0)), "void a() {}\nvoid b() {}\n"))),
        )
        val slot = Slot()
        var executedCommand: String? = null
        val server = createFakeLspServer(descriptor) {
            listOf(Either.forRight(CodeAction("Sort Members").apply {
                kind = DartLspSortMembers.SOURCE_SORT_MEMBERS
                command = Command("Sort Members", "dart.edit.sortMembers")
            }))
        }

        val result = ProgressManager.getInstance().runProcessWithProgressSynchronously<DartLspSortMembers.Result, RuntimeException>(
            {
                DartLspSortMembers.computeEdit(server, file, slot) { params ->
                    executedCommand = params.command
                    slot.applyEdit(sortedEdit)
                    CompletableFuture.completedFuture(null)
                }
            }, "", false, project,
        )

        assertEquals("dart.edit.sortMembers", executedCommand)
        assertTrue("expected an edit, got $result", result is DartLspSortMembers.Result.Edit)
        CommandProcessor.getInstance().executeCommand(project, { (result as DartLspSortMembers.Result.Edit).apply() }, "", null)
        assertEquals("void a() {}\nvoid b() {}\n", document.text)
    }

    private fun createFakeLspServer(
        serverDescriptor: LspServerDescriptor,
        onCodeAction: (CodeActionParams) -> List<Either<Command, CodeAction>>?,
    ): LspServer {
        val textDocumentService = Proxy.newProxyInstance(
            TextDocumentService::class.java.classLoader,
            arrayOf(TextDocumentService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "codeAction" -> CompletableFuture.completedFuture(onCodeAction(args[0] as CodeActionParams))
                else -> CompletableFuture.completedFuture(null)
            }
        } as TextDocumentService

        val workspaceService = Proxy.newProxyInstance(
            WorkspaceService::class.java.classLoader,
            arrayOf(WorkspaceService::class.java),
        ) { _, _, _ -> CompletableFuture.completedFuture(null) } as WorkspaceService

        val lsp4jServer = Proxy.newProxyInstance(
            Lsp4jServer::class.java.classLoader,
            arrayOf(Lsp4jServer::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTextDocumentService" -> textDocumentService
                "getWorkspaceService" -> workspaceService
                else -> null
            }
        } as Lsp4jServer

        return object : LspServer {
            override val providerClass: Class<out LspServerSupportProvider> = DartLspServerSupportProvider::class.java
            override val project = this@DartLspSortMembersCommandTest.project
            override val descriptor: LspServerDescriptor = serverDescriptor
            override val state: LspServerState = LspServerState.Running
            override val initializeResult: InitializeResult = InitializeResult(ServerCapabilities().apply { setCodeActionProvider(true) })

            override fun sendNotification(lsp4jSender: (Lsp4jServer) -> Unit) = lsp4jSender(lsp4jServer)

            override suspend fun <Lsp4jResponse> sendRequest(
                lsp4jSender: (Lsp4jServer) -> CompletableFuture<Lsp4jResponse>,
            ): Lsp4jResponse? = lsp4jSender(lsp4jServer).get()

            override fun <Lsp4jResponse> sendRequestSync(
                timeoutMs: Int,
                lsp4jSender: (Lsp4jServer) -> CompletableFuture<Lsp4jResponse>,
            ): Lsp4jResponse? = lsp4jSender(lsp4jServer).get()

            override fun getDocumentIdentifier(file: VirtualFile): TextDocumentIdentifier =
                TextDocumentIdentifier(descriptor.getFileUri(file))

            override fun getDocumentVersion(document: Document): Int = 1
        }
    }
}
