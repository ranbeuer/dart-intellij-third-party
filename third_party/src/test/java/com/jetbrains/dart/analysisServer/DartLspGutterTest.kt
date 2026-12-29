/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.dart.analysisServer

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.MergeableLineMarkerInfo
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.impl.EditorTracker
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.BaseProjectDirectories
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.api.LspServer
import com.intellij.platform.dartlsp.api.LspServerManager
import com.intellij.platform.dartlsp.api.LspServerManagerListener
import com.intellij.platform.dartlsp.api.LspServerState
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.features.lineMarkers.LspInheritanceMarkerNavigationHandler
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.builders.ModuleFixtureBuilder
import com.intellij.testFramework.fixtures.CodeInsightFixtureTestCase
import com.intellij.testFramework.fixtures.impl.CodeInsightTestFixtureImpl
import com.jetbrains.lang.dart.lsp.DartBridgeLspServerManager
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.util.DartTestUtils
import kotlinx.coroutines.future.future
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
            override fun fileOpened(server: LspServer, file: VirtualFile) {
                opened.add(file)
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

    private fun show(file: VirtualFile): Editor {
        val editor = FileEditorManager.getInstance(project).openTextEditor(OpenFileDescriptor(project, file), true)
        PlatformTestUtil.waitWithEventsDispatching("Dart LSP opened ${file.name}", { file in opened }, 10)
        return checkNotNull(editor) { "Cannot open ${file.name}" }.also { tracker.setActiveEditorsInTests(listOf(it)) }
    }

    private fun replace(editor: Editor, text: String) {
        WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(text) }
        PsiDocumentManager.getInstance(project).commitDocument(editor.document)
    }

    private fun downward(editor: Editor) = DaemonCodeAnalyzerImpl.getLineMarkers(editor.document, project)
        .filter { it.icon == AllIcons.Gutter.OverridenMethod || it.icon == AllIcons.Gutter.ImplementedMethod }

    private fun declarations(editor: Editor) = downward(editor)
        .flatMap { marker -> MergeableLineMarkerInfo.getMergedMarkers(marker).ifEmpty { listOf(marker) } }

    private fun markerOffsets(editor: Editor) = declarations(editor)
        .filter { it.navigationHandler is LspInheritanceMarkerNavigationHandler }
        .map { it.startOffset }.sorted()

    private fun expect(editor: Editor, vararg anchors: String) {
        val offsets = anchors.map { editor.document.text.indexOf(it).also { offset -> require(offset >= 0) } }.sorted()
        PlatformTestUtil.waitWithEventsDispatching("Expected downward markers at $offsets in ${editor.virtualFile?.name}", {
            markerOffsets(editor) == offsets
        }, 12)
    }

    fun testOneGutterButtonKeepsBothClassAndMethodActions() {
        val alpha = show(source("alpha", "class Alpha { void work() {} }\nclass Child extends Alpha { void work() {} }"))
        expect(alpha, "Alpha", "work")
        val buttons = downward(alpha)
        assertEquals("One downward button on line 1", 1, buttons.size)
        val button = buttons.single()
        val actions = checkNotNull(button.createGutterRenderer()?.popupMenuActions) { "Missing inheritance actions" }
        assertEquals(2, (actions as DefaultActionGroup).childrenCount)
        val children = MergeableLineMarkerInfo.getMergedMarkers(button)
        assertEquals(listOf("Alpha", "work"), children.map { it.element?.text }.sortedBy { it })
        assertTrue(children.all { it.navigationHandler is LspInheritanceMarkerNavigationHandler })
        val childLine = alpha.document.text.substringAfter('\n')
        for (entry in children) {
            val target = if (entry.element?.text == "Alpha") "Child" else "work"
            val handler = entry.navigationHandler as LspInheritanceMarkerNavigationHandler
            val locations = LspCoroutineScopeService.getInstance(project).cs.future { handler.navigationTargets() }
            PlatformTestUtil.waitWithEventsDispatching("Navigate to $target", { locations.isDone }, 10)
            val location = locations.getNow(null).single()
            val file = checkNotNull(alpha.virtualFile) { "Missing Alpha file" }
            assertEquals(servers.single().descriptor.getFileUri(file), location.uri)
            assertEquals(1, location.range.start.line)
            assertEquals(childLine.indexOf(target), location.range.start.character)
        }

        replace(alpha, "class Alpha {\n  void work() {}\n}\nclass Child extends Alpha { void work() {} }")
        expect(alpha, "Alpha", "work")
        assertEquals(listOf(0, 1), downward(alpha).map { alpha.document.getLineNumber(it.startOffset) }.sorted())
    }

    fun testExperimentalFlagSelectsExactlyOneDownwardProvider() {
        val text = "class Parent { void work() {} }\nclass Child extends Parent { void work() {} }"
        val offsets = listOf(text.indexOf("Parent"), text.indexOf("work"))
        fun downwardOffsets(editor: Editor) = declarations(editor).map { it.startOffset }.sorted()
        val enabled = show(source("enabled", text))
        expect(enabled, "Parent", "work")
        assertEquals(offsets, downwardOffsets(enabled))
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        val disabled = show(source("disabled", text))
        PlatformTestUtil.waitWithEventsDispatching("Legacy markers only", { downwardOffsets(disabled) == offsets }, 12)
        assertEmpty(markerOffsets(disabled))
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

    fun testReparentAndRemoveOnlyChildWithParentsOpen() {
        // A positive marker in each file distinguishes a missing subtype from an unfinished daemon pass.
        val control = "\nclass Anchor {}\nclass Sentinel extends Anchor {}"
        val a = source("a", "abstract class Alpha { void work(); }" + control)
        val b = source("b", "abstract class Beta { void work(); }" + control)
        fun child(parent: String) = "import 'a.dart'; import 'b.dart'; class Child extends $parent { void work() {} }"
        val c = source("child", child("Alpha"))
        val first = show(a)
        expect(first, "Alpha", "work", "Anchor")
        val second = show(b)
        expect(second, "Anchor")
        val firstStamp = first.document.modificationStamp
        val secondStamp = second.document.modificationStamp
        val editor = show(c)
        tracker.setActiveEditorsInTests(listOf(first, second, editor))
        replace(editor, child("Beta"))
        expect(first, "Anchor")
        expect(second, "Beta", "work", "Anchor")
        replace(editor, "// Child removed")
        expect(second, "Anchor")
        replace(editor, child("Alpha"))
        expect(first, "Alpha", "work", "Anchor")
        assertEquals(firstStamp, first.document.modificationStamp)
        assertEquals(secondStamp, second.document.modificationStamp)
    }

    fun testAddFirstSubtypeInAnotherFile() = assertSubtypeChange(true)

    fun testRemoveLastSubtypeInAnotherFile() = assertSubtypeChange(false)

    private fun assertSubtypeChange(add: Boolean) {
        val parent = source("parent", "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}")
        val empty = "import 'parent.dart';"
        val full = "$empty class Child extends Parent {}"
        val child = source("child", if (add) empty else full)
        val baseEditor = show(parent)
        if (add) expect(baseEditor, "Anchor") else expect(baseEditor, "Anchor", "Parent")
        val editor = show(child)
        tracker.setActiveEditorsInTests(listOf(baseEditor, editor))
        replace(editor, if (add) full else empty)
        if (add) expect(baseEditor, "Anchor", "Parent") else expect(baseEditor, "Anchor")
    }

    fun testOnlyOverrideRemovedAndRestoredWhileParentTabIsHidden() {
        val parent = source("parent", "class Parent { void work() {} }")
        val declaration = "import 'parent.dart'; class Child extends Parent "
        val implementation = declaration + "{ void work() {} }"
        val child = source("child", implementation)
        val baseEditor = show(parent)
        expect(baseEditor, "Parent", "work")
        val stamp = baseEditor.document.modificationStamp
        val childEditor = show(child)
        replace(childEditor, declaration + "{}")
        expect(show(parent), "Parent")
        replace(show(child), implementation)
        expect(show(parent), "Parent", "work")
        assertEquals(stamp, baseEditor.document.modificationStamp)
    }

    fun testReparentBeforeChildIsOpened() {
        val parent = source("parent", "class Alpha {}\nclass Beta {}")
        val child = source("child", "import 'parent.dart';\nclass Child extends Alpha {}")
        val editor = show(parent)
        expect(editor, "Alpha")
        assertFalse(child in opened)
        val document = checkNotNull(FileDocumentManager.getInstance().getDocument(child)) { "Missing child document" }
        WriteCommandAction.runWriteCommandAction(project) {
            val start = document.text.indexOf("Alpha")
            document.replaceString(start, start + "Alpha".length, "Beta")
        }
        PsiDocumentManager.getInstance(project).commitDocument(document)
        expect(editor, "Beta")
        assertFalse(FileEditorManager.getInstance(project).isFileOpen(child))
    }

    fun testCreateFirstSubtypeWithoutOpeningIt() {
        val editor = show(parentWithAnchor())
        expect(editor, "Anchor")
        val child = WriteCommandAction.writeCommandAction(project).compute<VirtualFile, RuntimeException> {
            val directory = checkNotNull(editor.virtualFile) { "Missing parent file" }.parent
            directory.createChildData(this, "child.dart").also {
                it.setBinaryContent("import 'parent.dart';\nclass Child extends Parent {}".toByteArray())
            }
        }
        expect(editor, "Anchor", "Parent")
        assertFalse(child in opened)
    }

    fun testDeleteOnlyUnopenedSubtype() = removeSubtype { it.delete(this) }

    fun testMoveOnlyUnopenedSubtypeAwayFromRelativeImport() {
        val destination = myFixture.tempDirFixture.findOrCreateDir("nested")
        removeSubtype { it.move(this, destination) }
    }

    private fun parentWithAnchor() = source("parent", "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}")

    private fun removeSubtype(operation: (VirtualFile) -> Unit) {
        val parent = parentWithAnchor()
        val child = source("child", "import 'parent.dart';\nclass Child extends Parent {}")
        val editor = show(parent)
        expect(editor, "Anchor", "Parent")
        assertFalse(child in opened)
        WriteCommandAction.runWriteCommandAction(project) { operation(child) }
        expect(editor, "Anchor")
        assertFalse(child in opened)
    }

    fun testSavedChildClosedBeforeSettlement() {
        val parent = show(source("parent", "class Anchor {}\nclass Sentinel extends Anchor {}\nclass Parent {}"))
        expect(parent, "Anchor")
        val child = show(source("child", "import 'parent.dart';"))
        tracker.setActiveEditorsInTests(listOf(parent, child))
        replace(child, "import 'parent.dart'; class Child extends Parent {}")
        FileDocumentManager.getInstance().saveDocument(child.document)
        FileEditorManager.getInstance(project).closeFile(checkNotNull(child.virtualFile) { "Missing child file" })
        tracker.setActiveEditorsInTests(listOf(parent))
        expect(parent, "Anchor", "Parent")
    }

    fun testReparentSameNameAndRemoveOnlyOverride() {
        val base = "class Parent { void work() {} }\nclass Anchor {}\nclass Sentinel extends Anchor {}"
        val a = source("a", base)
        val b = source("b", base)
        fun child(prefix: String, body: String) =
            "import 'a.dart' as a; import 'b.dart' as b; class Child extends $prefix.Parent { $body }"
        val c = source("child", child("a", ""))
        val first = show(a)
        expect(first, "Parent", "Anchor")
        val second = show(b)
        expect(second, "Anchor")
        val editor = show(c)
        tracker.setActiveEditorsInTests(listOf(first, second, editor))
        replace(editor, child("b", "void work() {}"))
        expect(first, "Anchor")
        expect(second, "Parent", "work", "Anchor")
        replace(editor, child("b", ""))
        expect(second, "Parent", "Anchor")
    }

    fun testAccessorsAndFieldsExcludeStaticMembers() {
        val base = source("base", """
            abstract class Parent {
              int get value;
              set label(String s);
              int count = 0;
              static void helper() {}
              static int constant = 0;
            }
        """.trimIndent())
        source("child", """
            import 'base.dart';
            class Child extends Parent {
              int get value => 1;
              set label(String s) {}
              int count = 1;
              static void helper() {}
              static int constant = 1;
            }
        """.trimIndent())
        expect(show(base), "Parent", "value", "label", "count")
    }

    fun testStaticAccessorsAndGroupedFields() {
        val base = source("base", """
            class Parent {
              int first = 0, second = 1;
              static int get value => 1;
              static set label(String name) {}
              static int a = 0, b = 1;
              void work() {}
            }
            class Child extends Parent {
              int first = 2, second = 3;
              static int get value => 2;
              static set label(String name) {}
              static int a = 1, b = 2;
              void work() {}
            }
        """.trimIndent())
        expect(show(base), "Parent", "first", "second", "work")
    }

    fun testExtensionTypeIsNotAnOrdinaryExtension() {
        val base = source("base", """
            extension type Id(int value) {}
            extension AddOne on int { int get next => this + 1; }
            extension type EmployeeId(int value) implements Id {}
        """.trimIndent())
        expect(show(base), "Id")
    }
}
