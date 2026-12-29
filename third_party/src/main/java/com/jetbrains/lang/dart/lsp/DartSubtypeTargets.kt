/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.concurrency.AppExecutorUtil
import com.jetbrains.lang.dart.sdk.DartConfigurable
import org.eclipse.lsp4j.TypeHierarchyItem
import org.eclipse.lsp4j.services.TextDocumentService
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor

/**
 * A subtype reply can precede the analyzer's filesystem removal event. Check new replies
 * before the inheritance gutter or Type Hierarchy consumes them, without refreshing either cache.
 */
internal class DartSubtypeTargets(
    private val project: Project,
    private val executor: () -> Executor = { AppExecutorUtil.getAppExecutorService() },
) {
    fun wrap(server: DartLanguageServer): DartLanguageServer {
        return intercept(DartLanguageServer::class.java, server, "getTextDocumentService") { service ->
            intercept(TextDocumentService::class.java, service as TextDocumentService, "typeHierarchySubtypes") { response ->
                @Suppress("UNCHECKED_CAST")
                if (!project.isDisposed && DartConfigurable.isExperimentalLspFeaturesEnabled(project)) {
                    filter(response as CompletableFuture<List<TypeHierarchyItem>>)
                } else response
            }
        }
    }

    // Kotlin delegation would run LSP4J's Java default methods instead of forwarding them to the RPC proxy.
    private fun <T> intercept(type: Class<T>, original: T, name: String, transform: (Any?) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                else -> {
                    val response = try {
                        method.invoke(original, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                    if (method.name == name) transform(response) else response
                }
            }
        })

    private fun filter(request: CompletableFuture<List<TypeHierarchyItem>>): CompletableFuture<List<TypeHierarchyItem>> {
        val result = CompletableFuture<List<TypeHierarchyItem>>()
        result.whenComplete { _, _ -> if (result.isCancelled) request.cancel(true) }
        request.thenCompose { targets ->
            if (targets.isNullOrEmpty()) CompletableFuture.completedFuture(targets)
            else CompletableFuture.supplyAsync({
                targets.filterNot {
                    ProgressManager.checkCanceled()
                    if (result.isCancelled || project.isDisposed) throw CancellationException()
                    missingLocalFile(it.uri)
                }
            }, executor())
        }.whenComplete { filtered, problem ->
            val cause = (problem as? CompletionException)?.cause ?: problem
            if (cause == null) result.complete(filtered) else result.completeExceptionally(cause)
        }
        return result
    }

    private fun missingLocalFile(value: String?): Boolean {
        if (value == null || !value.startsWith("file:/") || value.startsWith("file:////")) return false
        return try {
            val uri = URI.create(value)
            if (uri.rawAuthority != null || uri.query != null || uri.fragment != null) return false
            // Missing on disk is not enough: an unsaved editor may still own a valid virtual file.
            val path = Path.of(uri)
            path.isAbsolute && path.normalize() == path && Files.notExists(path, LinkOption.NOFOLLOW_LINKS) &&
                LocalFileSystem.getInstance().findFileByNioFile(path)?.isValid != true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
