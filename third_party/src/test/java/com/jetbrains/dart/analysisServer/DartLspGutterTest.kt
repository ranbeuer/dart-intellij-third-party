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
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.BaseProjectDirectories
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
import com.jetbrains.lang.dart.lsp.DartBridgeLspServerManager
import com.jetbrains.lang.dart.lsp.DartLspServerSupportProvider
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.util.DartTestUtils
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
        assertSize(2, actions.getChildren(null).toList())
        val children = MergeableLineMarkerInfo.getMergedMarkers(button)
        assertEquals(listOf("Alpha", "work"), children.map { it.element?.text }.sortedBy { it })
        assertTrue(children.all { it.navigationHandler is LspInheritanceMarkerNavigationHandler })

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
