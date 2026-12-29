/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.dart.analysisServer

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.impl.EditorTracker
import com.intellij.codeInsight.multiverse.CodeInsightContext
import com.intellij.codeInsight.multiverse.EditorContextManager
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorGutterComponentEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.BaseProjectDirectories
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServerManager
import com.intellij.platform.dartlsp.api.LspServerManagerListener
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.impl.features.lineMarkers.LspInheritanceMarkerNavigationHandler
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.ModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import com.intellij.ui.UiInterceptors
import com.intellij.ui.components.JBList
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.UIUtil
import com.jetbrains.lang.dart.lsp.DartBridgeLspServerManager
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.util.DartTestUtils
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import java.awt.event.MouseEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

class DartLspGutterTest : CodeInsightFixtureTestCase<ModuleFixtureBuilder<*>>() {
    private val tracker get() = EditorTracker.getInstance(project)
    private val daemon get() = DaemonCodeAnalyzer.getInstance(project) as DaemonCodeAnalyzerImpl
    private var oldTimer = false
    private var oldSetting = false
    private var oldEditors = emptyList<Editor>()

    private val opened = ConcurrentHashMap.newKeySet<VirtualFile>()
    private val servers get() = LspServerManager.getInstance(project).getServersForProvider(DartLspServerSupportProvider::class.java)

    override fun setUp() {
        super.setUp()
        oldSetting = DartConfigurable.isExperimentalLspFeaturesEnabled(project)
        DartTestUtils.configureDartSdk(myModule, myFixture.testRootDisposable, true)
        (myFixture as CodeInsightTestFixtureImpl).canChangeDocumentDuringHighlighting(true)
        oldTimer = daemon.isUpdateByTimerEnabled
        oldEditors = tracker.activeEditors.toList()
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
        val root = checkNotNull(myFixture.tempDirFixture.getFile("")) { "Missing fixture content root" }
        PlatformTestUtil.waitWithEventsDispatching("Project root $root", {
            val dirs = BaseProjectDirectories.getInstance(project)
            !dirs.isProcessing && dirs.contains(root)
        }, 10)
        LspServerManager.getInstance(project).addLspServerManagerListener(object : LspServerManagerListener {
            override fun fileOpened(lspServer: LspServer, file: VirtualFile) {
                opened.add(file)
            }

            override fun fileClosed(lspServer: LspServer, file: VirtualFile) {
                opened.remove(file)
            }
        }, myFixture.testRootDisposable, true)
        // The normal bridge startup is disabled in unit test mode.
        project.getService(DartBridgeLspServerManager::class.java).startBridgeServer()
        PlatformTestUtil.waitWithEventsDispatching("Dart LSP running", { servers.any { it.state == LspServerState.Running } }, 10)
        daemon.setUpdateByTimerEnabled(true)
    }

    override fun tearDown() {
        try {
            daemon.setUpdateByTimerEnabled(oldTimer)
            tracker.setActiveEditorsInTests(oldEditors)
            project.getService(DartBridgeLspServerManager::class.java).stopBridgeServer()
            PlatformTestUtil.waitWithEventsDispatching("Dart LSP stopped", { servers.isEmpty() }, 10)
        } finally {
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, oldSetting)
            super.tearDown()
        }
    }

    private fun source(name: String, text: String) = myFixture.addFileToProject("$name.dart", text).virtualFile

    private fun show(file: VirtualFile, context: CodeInsightContext? = null): Editor {
        val descriptor = if (context == null) OpenFileDescriptor(project, file) else OpenFileDescriptor(project, file, context, -1)
        val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, true)
        PlatformTestUtil.waitWithEventsDispatching("Dart LSP opened ${file.name}", { file in opened }, 10)
        return checkNotNull(editor) { "Cannot open ${file.name}" }.also { tracker.setActiveEditorsInTests(listOf(it)) }
    }

    private fun replace(editor: Editor, text: String) {
        WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(text) }
        PsiDocumentManager.getInstance(project).commitDocument(editor.document)
    }

    private fun buttons(editor: Editor): List<LineMarkerInfo.LineMarkerGutterIconRenderer<*>> {
        val gutter = editor.gutter as EditorGutterComponentEx
        val lastLine = editor.offsetToVisualPosition(editor.document.textLength).line
        return (0..lastLine).flatMap { gutter.getGutterRenderers(it) }
            .filter { it.icon == AllIcons.Gutter.OverridenMethod || it.icon == AllIcons.Gutter.ImplementedMethod }
            .map { it as LineMarkerInfo.LineMarkerGutterIconRenderer<*> }
    }

    private fun downward(editor: Editor) = buttons(editor).map { it.lineMarkerInfo }

    private fun expect(editor: Editor, vararg anchors: String) {
        // Always include a positive control: an empty list can just mean the daemon has not run yet.
        require(anchors.isNotEmpty())
        val offsets = anchors.map { editor.document.text.indexOf(it).also { offset -> require(offset >= 0) } }.sorted()
        val psiFile = checkNotNull(PsiDocumentManager.getInstance(project).getPsiFile(editor.document)) { "Missing PSI file" }
        PlatformTestUtil.waitWithEventsDispatching("Expected downward markers at $offsets in ${editor.virtualFile?.name}", {
            !daemon.isRunningOrPending && daemon.isAllAnalysisFinished(psiFile) &&
                downward(editor).map { it.startOffset }.sorted() == offsets
        }, 12)
        assertTrue(downward(editor).all { it.navigationHandler is LspInheritanceMarkerNavigationHandler })
        assertEquals(anchors.sorted(), downward(editor).map { it.element?.text }.sortedBy { it })
    }

    private fun navigate(editor: Editor, anchor: String, target: VirtualFile, offset: Int) {
        val manager = FileEditorManager.getInstance(project)
        val renderer = buttons(editor).single { it.lineMarkerInfo.element?.text == anchor }
        val marker = renderer.lineMarkerInfo
        assertSame(editor, manager.selectedTextEditor)
        editor.caretModel.moveToOffset(marker.startOffset)
        assertTrue(editor.virtualFile != target || editor.caretModel.offset != offset)
        assertFalse(renderer.tooltipText.isNullOrBlank())
        assertEquals(renderer.tooltipText, renderer.accessibleName)
        val action = checkNotNull(renderer.clickAction) { "No gutter action for $anchor" }
        val mouse = MouseEvent(editor.contentComponent, MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, false)
        action.actionPerformed(AnActionEvent.createEvent(action, DataContext.EMPTY_CONTEXT, null, "GutterIcon", ActionUiKind.NONE, mouse))
        PlatformTestUtil.waitWithEventsDispatching("$anchor should navigate to ${target.name}:$offset", {
            val selected = manager.selectedTextEditor
            selected?.virtualFile == target && selected.caretModel.offset == offset
        }, 10)
    }

    fun testSameLineClassAndMethodNavigateToDifferentDeclarations() {
        val text = "class Parent { void work() {} }\nclass Child extends Parent { void work() {} }"
        val file = source("same_line", text)
        val editor = show(file)
        expect(editor, "Parent", "work")
        navigate(editor, "Parent", file, text.indexOf("Child"))
        navigate(editor, "work", file, text.lastIndexOf("work"))
    }

    fun testNavigateToUnopenedImplementationAcrossFilesWithHomonyms() {
        val parent = source("parent", "abstract class Parent {\n  void runTask();\n  void inherited() {}\n}")
        val other = source("other", "abstract class Parent { void runTask(); }")
        source("decoy", "import 'other.dart'; class Decoy extends Parent { void runTask() {} }")
        val text = "import 'parent.dart' as p;\nclass Child extends p.Parent {\n  /* 🌍 */ void runTask() {}\n}"
        val child = source("child", text)
        val editor = show(parent)
        expect(editor, "Parent", "runTask")
        assertFalse(child in opened)
        navigate(editor, "runTask", child, text.indexOf("runTask"))
        val again = show(parent)
        expect(again, "Parent", "runTask")
        navigate(again, "Parent", child, text.indexOf("Child"))
        assertFalse(FileEditorManager.getInstance(project).isFileOpen(other))
    }

    fun testReparentWithinFileMovesMarkersWithoutTouchingParents() {
        val parents = "class Alpha { void work() {} }\nclass Beta { void runTask() {} }\n"
        val editor = show(source("parents", parents + "class Child extends Alpha { void work() {} }"))
        expect(editor, "Alpha", "work")
        replace(editor, parents + "class Child extends Beta { void runTask() {} }")
        expect(editor, "Beta", "runTask")
        replace(editor, parents + "class Child extends Beta {}")
        expect(editor, "Beta")
    }

    fun testChooserListsOnlyRealOverridesAndOpensSelectedOne() {
        val base = source("base", "abstract class Base { void runTask(); }")
        val first = "import 'base.dart';\nclass First implements Base { void runTask() {} }"
        val last = "import 'base.dart';\nclass Last extends Base {\n  void runTask() {}\n}"
        val a = source("a", first)
        val b = source("b", last)
        source("unrelated", "class Unrelated { void runTask() {} }")
        val editor = show(base)
        expect(editor, "Base", "runTask")
        val descriptor = servers.single().descriptor
        val expected = setOf(
            descriptor.getFileUri(a) to Position(1, first.substringAfter('\n').indexOf("runTask")),
            descriptor.getFileUri(b) to Position(2, 7),
        )
        val offered = mutableListOf<Pair<String, Position>>()
        UiInterceptors.registerPossible(myFixture.testRootDisposable, object : UiInterceptors.UiInterceptor<JBPopup>(JBPopup::class.java) {
            override fun doIntercept(popup: JBPopup) {
                val list = checkNotNull(UIUtil.findComponentOfType(popup.content, JBList::class.java)) { "No targets in chooser" }
                for (index in 0 until list.model.size) {
                    val target = list.model.getElementAt(index) as Location
                    offered.add(target.uri to target.range.start)
                }
                val index = offered.indexOfFirst { it.first == descriptor.getFileUri(b) }
                check(index >= 0) { "Missing ${b.name} in $offered" }
                list.selectedIndex = index
                popup.closeOk(null)
            }
        })
        navigate(editor, "runTask", b, last.indexOf("runTask"))
        assertEquals(2, offered.size)
        assertEquals(expected, offered.toSet())
    }

    fun testRemovingOneOfTwoImplementationsStillNavigatesToTheSurvivor() {
        val base = "abstract class Base { void work(); }\n"
        val first = "class First implements Base { void work() {} }\n"
        val last = "class Last implements Base { void work() {} }"
        val file = source("multiple", base + first + last)
        val editor = show(file)
        expect(editor, "Base", "work")
        // Shift the anchors too, so a stale pass cannot satisfy the assertion after the edit.
        val updated = "// only one left\n" + base + last
        replace(editor, updated)
        expect(editor, "Base", "work")
        navigate(editor, "work", file, updated.lastIndexOf("work"))
        navigate(editor, "Base", file, updated.indexOf("Last"))
    }

    fun testEditsMoveNavigationTargetBeforeClick() {
        val parent = source("parent", "class Parent { void work() {} }")
        val text = "import 'parent.dart';\nclass Child extends Parent { void work() {} }"
        val child = source("child", text)
        val editor = show(parent)
        expect(editor, "Parent", "work")
        val moved = "// first line\n// second line\n$text"
        replace(show(child), moved)
        val again = show(parent)
        expect(again, "Parent", "work")
        navigate(again, "work", child, moved.lastIndexOf("work"))
    }

    fun testUnrelatedNamesAndInheritedMethodsDoNotAcquireMarkers() {
        val text = """
            void work() {}
            class Unrelated { void work() {} }
            class Parent { void work() {} }
            class Child extends Parent {}
            extension Extension on Parent { void extra() {} }
        """.trimIndent()
        val file = source("unrelated", text)
        val editor = show(file)
        expect(editor, "Parent")
        navigate(editor, "Parent", file, text.indexOf("Child"))
    }

    fun testExperimentalFlagSelectsExactlyOneDownwardProvider() {
        val text = "class Parent { void work() {} }\nclass Child extends Parent { void work() {} }"
        val enabled = show(source("enabled", text))
        expect(enabled, "Parent", "work")
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        val disabled = show(source("disabled", text))
        val offsets = listOf(text.indexOf("Parent"), text.indexOf("work"))
        PlatformTestUtil.waitWithEventsDispatching("Legacy markers only", {
            downward(disabled).map { it.startOffset }.sorted() == offsets
        }, 12)
        assertTrue(downward(disabled).none { it.navigationHandler is LspInheritanceMarkerNavigationHandler })
    }

    private fun reopen(editor: Editor): Editor {
        val file = checkNotNull(editor.virtualFile) { "Missing file to reopen" }
        // The headless editor manager can otherwise schedule the first pass in AnyContext,
        // leaving the previous module's markers visible on the retained document.
        val context = checkNotNull(EditorContextManager.getInstance(project).getCachedEditorContexts(editor)?.mainContext) {
            "Missing previous editor context for ${file.name}"
        }
        FileEditorManager.getInstance(project).closeFile(file)
        PlatformTestUtil.waitWithEventsDispatching("Editor and LSP closed ${file.name}", {
            editor.isDisposed && file !in opened
        }, 10)
        return show(file, context)
    }

    private fun directSubtypes(parent: VirtualFile): List<Pair<String, String>> {
        val server = servers.single()
        val id = server.getDocumentIdentifier(parent)
        val result = CompletableFuture.supplyAsync({
            val root = checkNotNull(server.sendRequestSync {
                it.textDocumentService.prepareTypeHierarchy(TypeHierarchyPrepareParams(id, Position(0, 6)))
            }) { "Missing hierarchy root for ${parent.name}" }.single()
            checkNotNull(server.sendRequestSync {
                it.textDocumentService.typeHierarchySubtypes(TypeHierarchySubtypesParams(root))
            }) { "Missing subtype response for ${parent.name}" }.map { it.name to it.uri }.sortedBy { it.first }
        }, AppExecutorUtil.getAppExecutorService())
        PlatformTestUtil.waitWithEventsDispatching("subtype list", { result.isDone }, 10)
        return result.getNow(null)
    }

    fun testRemovingOnlyOneDirectSubtypeKeepsSiblingAndNavigation() {
        val parent = source("parent", "class Parent {}")
        val first = source("a", "import 'parent.dart';\nclass A extends Parent {}")
        val text = "import 'parent.dart';\nclass B extends Parent {}"
        val second = source("b", text)
        val editor = show(parent)
        expect(editor, "Parent")
        val descriptor = servers.single().descriptor
        val target = "B" to descriptor.getFileUri(second)
        assertEquals(listOf("A" to descriptor.getFileUri(first), target), directSubtypes(parent))
        WriteCommandAction.runWriteCommandAction(project) { first.delete(this) }
        val reopened = reopen(editor)
        expect(reopened, "Parent")
        assertEquals(listOf(target), directSubtypes(parent))
        navigate(reopened, "Parent", second, text.indexOf("B"))
    }

    fun testValidSubtypeAfterRecreatingTheSamePath() {
        val parent = source("parent", "class Parent {}")
        val text = "import 'parent.dart';\nclass Child extends Parent {}"
        val child = source("child", text)
        val editor = show(parent)
        expect(editor, "Parent")
        WriteCommandAction.runWriteCommandAction(project) { child.delete(this) }
        val restored = source("child", text)
        val reopened = reopen(editor)
        expect(reopened, "Parent")
        assertEquals(listOf("Child" to servers.single().descriptor.getFileUri(restored)), directSubtypes(parent))
        navigate(reopened, "Parent", restored, text.indexOf("Child"))
    }

    fun testReopenUnchangedParentAfterOnlySubtypeIsDeleted() {
        val parent = source("parent", "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}")
        val child = source("child", "import 'parent.dart';\nclass Child extends Parent {}")
        val editor = show(parent)
        expect(editor, "Anchor", "Parent")
        val stamp = editor.document.modificationStamp
        assertFalse(child in opened)
        WriteCommandAction.runWriteCommandAction(project) { child.delete(this) }
        val reopened = reopen(editor)
        expect(reopened, "Anchor")
        assertEquals(stamp, reopened.document.modificationStamp)
        navigate(reopened, "Anchor", parent, reopened.document.text.indexOf("Sentinel"))
    }

    fun testReopenUnchangedParentAfterUnsavedChildChangesBase() {
        val parent = source("parent", "class Alpha {}\nclass Beta {}")
        val original = "import 'parent.dart';\nclass Child extends Alpha {}\nclass Grandchild extends Child {}"
        val child = source("child", original)
        val editor = show(parent)
        expect(editor, "Alpha")
        val stamp = editor.document.modificationStamp
        val childEditor = show(child)
        // Establish that both files have completed their initial marker pass before editing.
        expect(childEditor, "Child")
        val text = original.replace("extends Alpha", "extends Beta")
        replace(childEditor, text)
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(childEditor.document))
        val reopened = reopen(editor)
        expect(reopened, "Beta")
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(childEditor.document))
        assertEquals(stamp, reopened.document.modificationStamp)
        navigate(reopened, "Beta", child, text.indexOf("Child"))
    }

    fun testFirstAndLastSubtypeInSameDocument() {
        val initial = "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}"
        val parent = show(source("parent", initial))
        expect(parent, "Anchor")
        replace(parent, initial + "\nclass Child extends Parent {}")
        expect(parent, "Anchor", "Parent")
        replace(parent, initial)
        expect(parent, "Anchor")
    }
}
