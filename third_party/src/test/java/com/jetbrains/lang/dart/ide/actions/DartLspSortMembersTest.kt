/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.ide.actions

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.progress.ProgressManager
import com.jetbrains.lang.dart.DartCodeInsightFixtureTestCase
import com.jetbrains.lang.dart.sdk.DartConfigurable
import com.jetbrains.lang.dart.sdk.DartSdk

class DartLspSortMembersTest : DartCodeInsightFixtureTestCase() {

    override fun tearDown() {
        try {
            // Light fixtures share the project: don't leak the experimental LSP flag to other tests.
            PropertiesComponent.getInstance(project).unsetValue("dart.lsp.experimental.enabled")
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testLegacyPathWhenExperimentalLspIsOff() {
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        assertFalse(DartLspSortMembers.isEnabled(project))
    }

    fun testLegacyPathWhenSdkIsTooOldForLspCodeActions() {
        // The test SDK (3.14.0-65.0.dev) is older than the code actions gate (3.14.0-137.0.dev).
        DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
        try {
            assertFalse(DartLspSortMembers.isEnabled(project))
        } finally {
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
        }
    }

    fun testLegacyPathWhenLspServerIsNotRunning() {
        val sdk = requireNotNull(DartSdk.getDartSdk(project))
        val versionField = DartSdk::class.java.getDeclaredField("myVersion").apply { isAccessible = true }
        val originalVersion = sdk.version
        try {
            versionField.set(sdk, "3.14.0")
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, true)
            assertTrue(DartConfigurable.isLspCodeActionsEnabled(project))
            // No Dart LSP server runs in light tests, so the action must keep using the legacy request.
            assertFalse(DartLspSortMembers.isEnabled(project))
        } finally {
            DartConfigurable.setExperimentalLspFeaturesEnabled(project, false)
            versionField.set(sdk, originalVersion)
        }
    }

    fun testComputeEditFailsWithoutServer() {
        val file = myFixture.addFileToProject("lib/a.dart", "void b() {}\nvoid a() {}\n").virtualFile
        val result = ProgressManager.getInstance().runProcessWithProgressSynchronously<DartLspSortMembers.Result, RuntimeException>(
            { DartLspSortMembers.computeEdit(project, file) }, "", false, project,
        )
        assertTrue(result is DartLspSortMembers.Result.Failed)
    }
}
