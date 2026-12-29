/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.intellij.platform.dartlsp.impl.features.highlightingCommon

import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.impl.cache.LspCache

// Both cache generations implement LspCache. Only the newer one has a per-file pull lifecycle.
// Remove these extensions when the snapshot uses LspPullResult throughout.
internal fun LspCache.fileEdited(file: VirtualFile, event: DocumentEvent) {
    when (this) {
        is LspHighlightingCache<*> -> fileEdited(file, event)
        is LspPullHighlightingCache<*> -> fileEdited(file, event)
        else -> error("Unexpected highlighting cache: ${javaClass.name}")
    }
}

internal val LspCache.supportsPull: Boolean
    get() = this is LspPullHighlightingCache<*> && supportsPull

internal fun LspCache.fileClosed(file: VirtualFile) {
    check(this is LspPullHighlightingCache<*>) { "File closure requires a pull cache" }
    fileClosed(file)
}

internal fun LspCache.forceFullRepull(file: VirtualFile) {
    check(this is LspPullHighlightingCache<*>) { "Invalidation requires a pull cache" }
    forceFullRepull(file)
}
