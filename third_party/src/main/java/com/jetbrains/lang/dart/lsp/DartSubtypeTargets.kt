/*
 * Copyright 2026 The Chromium Authors. All rights reserved.
 * Use of this source code is governed by a BSD-style license that can be
 * found in the LICENSE file.
 */
package com.jetbrains.lang.dart.lsp

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.concurrency.AppExecutorUtil
import com.jetbrains.lang.dart.sdk.DartConfigurable
import org.eclipse.lsp4j.TypeHierarchyItem
import org.eclipse.lsp4j.TypeHierarchySubtypesParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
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
 * With experimental LSP enabled, check new subtype replies for both the inheritance gutter
 * and Type Hierarchy. The analyzer can reply before processing a filesystem removal.
 * Neither consumer's cache is refreshed here.
 */
internal class DartSubtypeTargets(
    private val project: Project,
    private val executor: () -> Executor = { AppExecutorUtil.getAppExecutorService() },
) {
    private class ServiceProxy(val delegate: TextDocumentService, val proxy: TextDocumentService)

    fun wrap(server: DartLanguageServer): DartLanguageServer {
        val lock = Any()
        var cached: ServiceProxy? = null
        return intercept(DartLanguageServer::class.java, server, "getTextDocumentService") {
            // The getter can return a different service. Never redirect a proxy already handed out.
            val service = server.textDocumentService
            synchronized(lock) {
                val current = cached
                if (current != null && current.delegate === service) return@synchronized current.proxy
                val proxy = wrapService(service)
                cached = ServiceProxy(service, proxy)
                proxy
            }
        }
    }

    private fun wrapService(service: TextDocumentService): TextDocumentService =
        intercept(TextDocumentService::class.java, service, "typeHierarchySubtypes") { args ->
            val params = args.single() as TypeHierarchySubtypesParams
            if (enabled()) subtypes(service, params) else service.typeHierarchySubtypes(params)
        }

    // Kotlin delegation would run LSP4J's Java default methods instead of forwarding them to the RPC proxy.
    private fun <T> intercept(type: Class<T>, original: T, name: String, handle: (Array<out Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                name -> handle(args ?: emptyArray())
                else -> try {
                    method.invoke(original, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        })

    private fun enabled() = !project.isDisposed && DartConfigurable.isExperimentalLspFeaturesEnabled(project)

    private fun subtypes(service: TextDocumentService, params: TypeHierarchySubtypesParams): CompletableFuture<List<TypeHierarchyItem>> {
        val result = CompletableFuture<List<TypeHierarchyItem>>()
        fun request(): CompletableFuture<List<TypeHierarchyItem>> {
            val response = service.typeHierarchySubtypes(params)
            result.whenComplete { _, _ -> if (result.isCancelled) response.cancel(true) }
            return response
        }

        val sourceUnchanged = sourceGuard(params.item)
        // Dart can invalidate analysis when a different file disappears. Reuse the server's opaque
        // declaration reference once, only if its source is still current. Never replay a cancellation.
        val response = request().exceptionallyCompose { error ->
            val cause = (error as? CompletionException)?.cause ?: error
            if ((cause as? ResponseErrorException)?.responseError?.code != ResponseErrorCode.ContentModified.value ||
                sourceUnchanged == null || result.isCancelled) {
                return@exceptionallyCompose CompletableFuture.failedFuture(cause)
            }
            CompletableFuture.completedFuture(Unit).thenComposeAsync({
                if (result.isCancelled || !enabled() || !sourceUnchanged()) throw cause
                request().thenApply { targets ->
                    if (!enabled() || !sourceUnchanged()) throw cause
                    targets
                }
            }, executor())
        }
        return filter(response, result)
    }

    // Never load a file or create a document just to make a request eligible for recovery.
    private fun sourceGuard(item: TypeHierarchyItem): (() -> Boolean)? {
        if (item.data == null) return null
        val path = localPath(item.uri) ?: return null
        val file = LocalFileSystem.getInstance().findFileByPathIfCached(FileUtil.toSystemIndependentName(path.toString())) ?: return null
        val manager = FileDocumentManager.getInstance()
        val document = manager.getCachedDocument(file) ?: return null
        val stamp = document.modificationStamp
        val url = file.url
        return { file.isValid && file.url == url && manager.getCachedDocument(file) === document && document.modificationStamp == stamp }
    }

    private fun filter(
        response: CompletableFuture<List<TypeHierarchyItem>>,
        result: CompletableFuture<List<TypeHierarchyItem>>,
    ): CompletableFuture<List<TypeHierarchyItem>> {
        response.thenCompose { targets ->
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

    private fun localPath(value: String?): Path? {
        if (value == null || !value.startsWith("file:/") || value.startsWith("file:////")) return null
        return try {
            val uri = URI.create(value)
            if (uri.rawAuthority != null || uri.query != null || uri.fragment != null) return null
            Path.of(uri).takeIf { it.isAbsolute && it.normalize() == it }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private fun missingLocalFile(value: String?): Boolean {
        val path = localPath(value) ?: return false
        return try {
            // Missing on disk is not enough: an unsaved editor may still own a valid virtual file.
            Files.notExists(path, LinkOption.NOFOLLOW_LINKS) && LocalFileSystem.getInstance().findFileByNioFile(path)?.isValid != true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
