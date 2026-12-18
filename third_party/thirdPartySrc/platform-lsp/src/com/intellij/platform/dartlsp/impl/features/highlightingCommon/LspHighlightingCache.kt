package com.intellij.platform.dartlsp.impl.features.highlightingCommon

import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dartlsp.impl.LspCoroutineScopeService
import com.intellij.platform.dartlsp.impl.cache.LspCache
import com.intellij.platform.dartlsp.util.getRangeInDocument
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.concurrency.annotations.RequiresBackgroundThread
import com.intellij.util.concurrency.annotations.RequiresReadLock
import com.intellij.util.containers.MultiMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.Range
import java.util.Collections
import kotlin.time.Duration

/**
 * Helps to keep reasonable highlighting ranges for edited files until updated info arrives from the server.
 */
internal abstract class LspHighlightingCache<T>(protected val project: Project) : LspCache {
  private val fileToCachedHighlightingsSnapshot: MutableMap<VirtualFile, CachedHighlightingsSnapshot<T>> = mutableMapOf()
  private val fileToPendingEdits: MultiMap<VirtualFile, PendingEdit> = MultiMap()
  private val fileToPsiModCountWhenRequestSent: MutableMap<VirtualFile, Long> = Collections.synchronizedMap(mutableMapOf())

  // IJPL-255205 (e7be2e98): only markers opt into per-document pulls. Remove this split on upstream sync.
  protected open val quiescenceDelay: Duration? get() = null
  private val fileToInFlightRequest = mutableMapOf<VirtualFile, Job>()

  @RequiresReadLock
  abstract fun isSupportedForFile(file: VirtualFile): Boolean

  @RequiresBackgroundThread
  @RequiresReadLock
  internal fun getHighlightings(file: VirtualFile): List<LspCachedHighlighting<T>> {
    if (!isSupportedForFile(file)) return emptyList()

    synchronized(this) {
      val highlightingsSnapshot = fileToCachedHighlightingsSnapshot[file]

      if (quiescenceDelay != null) {
        scheduleDocumentPull(file)
      }
      else if (highlightingsSnapshot?.stamp != PsiModificationTracker.getInstance(project).modificationCount) {
        scheduleHighlightingsUpdate(file)
      }

      if (highlightingsSnapshot == null || highlightingsSnapshot.cachedHighlightings.isEmpty()) {
        return emptyList()
      }

      val updatedHighlightings = applyPendingEdits(file, highlightingsSnapshot.cachedHighlightings)

      fileToCachedHighlightingsSnapshot[file] = CachedHighlightingsSnapshot(highlightingsSnapshot.stamp, updatedHighlightings)
      fileToPendingEdits.remove(file)

      return updatedHighlightings
    }
  }

  @RequiresReadLock
  internal fun schedulePull(file: VirtualFile): Job? {
    // The open-files lock can be held by a refresh. Never acquire it under the cache monitor.
    if (project.isDisposed || !isSupportedForFile(file)) return null
    return synchronized(this) { scheduleDocumentPull(file) }
  }

  /** Called under the monitor so close and refresh cancel even a pull still waiting to start. */
  private fun scheduleDocumentPull(file: VirtualFile): Job? {
    val stamp = FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp ?: return null
    val snapshot = fileToCachedHighlightingsSnapshot[file]
    if (snapshot?.stamp == stamp) return null
    fileToInFlightRequest[file]?.let { return it }
    val wait = if (snapshot == null) Duration.ZERO else requireNotNull(quiescenceDelay)
    val request = LspCoroutineScopeService.getInstance(project).cs.launch {
      try {
        delay(wait)
        val currentStamp = readAction {
          if (project.isDisposed || !isSupportedForFile(file)) return@readAction null
          FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp
        } ?: return@launch
        val items = sendRequest(file) ?: return@launch
        if (acceptResponse(file, currentStamp, items, coroutineContext.job)) onResponseReceived(file)
      }
      catch (e: Exception) {
        if (e is CancellationException || e is ControlFlowException) throw e
        thisLogger().warn("LSP highlighting request failed for ${file.name}", e)
      }
    }
    fileToInFlightRequest[file] = request
    request.invokeOnCompletion { synchronized(this) { fileToInFlightRequest.remove(file, request) } }
    return request
  }

  private suspend fun acceptResponse(file: VirtualFile, stamp: Long, items: List<Pair<Range, T>>, job: Job): Boolean = readAction {
    val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return@readAction false
    if (document.modificationStamp != stamp) return@readAction false
    val highlightings = buildHighlightings(document, items)
    synchronized(this) {
      // A refresh can supersede a job at the very same stamp.
      job.ensureActive()
      if (fileToInFlightRequest[file] !== job) return@synchronized false
      applyServerHighlightings(file, stamp, highlightings)
      true
    }
  }

  private fun scheduleHighlightingsUpdate(file: VirtualFile) {
    LspCoroutineScopeService.getInstance(project).cs.launch {
      val psiModCount = PsiModificationTracker.getInstance(project).modificationCount
      val previousModCount = fileToPsiModCountWhenRequestSent.put(file, psiModCount)
      if (psiModCount == previousModCount) return@launch // the same request has been already sent

      val infosFromServer = sendRequest(file) ?: return@launch
      responseReceived(file, psiModCount, infosFromServer)
    }
  }

  protected abstract suspend fun sendRequest(file: VirtualFile): List<Pair<Range, T>>?

  /**
   * @param psiModCount `PsiModificationTracker.modificationCount` at the moment of sending the request to the server
   */
  private suspend fun responseReceived(file: VirtualFile, psiModCount: Long, infosFromServer: List<Pair<Range, T>>) {
    val highlightings = readAction {
      if (psiModCount != PsiModificationTracker.getInstance(project).modificationCount) {
        scheduleHighlightingsUpdate(file)
        return@readAction null
      }

      val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
      buildHighlightings(document, infosFromServer)
    }
    if (highlightings == null) return

    applyServerHighlightings(file, psiModCount, highlightings)
    onResponseReceived(file)
  }

  protected fun buildHighlightings(document: Document, infosFromServer: List<Pair<Range, T>>): List<LspCachedHighlighting<T>> {
    val result = ArrayList<LspCachedHighlighting<T>>(infosFromServer.size)
    for (infoFromServer in infosFromServer) {
      val textRange = getRangeInDocument(document, infoFromServer.first) ?: continue
      result.add(LspCachedHighlighting(textRange, infoFromServer.second))
    }
    return result
  }

  protected fun applyServerHighlightings(file: VirtualFile, psiModCount: Long, highlightings: List<LspCachedHighlighting<T>>) {
    synchronized(this) {
      fileToCachedHighlightingsSnapshot[file] = CachedHighlightingsSnapshot(psiModCount, highlightings)
      fileToPendingEdits.remove(file)
      fileToPsiModCountWhenRequestSent.remove(file)
    }
  }

  /**
   * Called when the cache has been updated with just received information from the server.
   * Implementations may want, for example, to restart code highlighting.
   */
  protected abstract suspend fun onResponseReceived(file: VirtualFile)

  internal fun fileEdited(file: VirtualFile, e: DocumentEvent) = synchronized(this) {
    // Undo can restore the original stamp. Invalidate even an empty snapshot and restart a settling pull.
    val running = fileToInFlightRequest.containsKey(file)
    if (running || (fileToCachedHighlightingsSnapshot.containsKey(file) && quiescenceDelay != null)) {
      forceFullRepull(file)
      if (running) scheduleDocumentPull(file)
    }
    if (!fileToCachedHighlightingsSnapshot[file]?.cachedHighlightings.isNullOrEmpty()) {
      fileToPendingEdits.putValue(file, PendingEdit(e.offset, e.oldLength, e.newLength))
    }
  }

  private fun applyPendingEdits(
    file: VirtualFile,
    highlightings: List<LspCachedHighlighting<T>>,
  ): List<LspCachedHighlighting<T>> {
    val edits = fileToPendingEdits[file]
    return applyPendingEdits(highlightings, edits)
  }

  override fun clearCache() = synchronized(this) {
    fileToCachedHighlightingsSnapshot.clear()
    fileToPendingEdits.clear()
    fileToPsiModCountWhenRequestSent.clear()
    val requests = fileToInFlightRequest.values.toList()
    fileToInFlightRequest.clear()
    requests.forEach { it.cancel() }
    clearAdditionalCache()
  }

  protected open fun clearAdditionalCache() {}
  protected open fun clearAdditionalCache(file: VirtualFile) {}

  internal fun fileClosed(file: VirtualFile) = synchronized(this) {
    fileToInFlightRequest.remove(file)?.cancel()
    fileToCachedHighlightingsSnapshot.remove(file)
    fileToPendingEdits.remove(file)
    clearAdditionalCache(file)
  }

  internal fun forceFullRepull(file: VirtualFile, discardResults: Boolean = false) = synchronized(this) {
    val running = fileToInFlightRequest.remove(file)
    running?.cancel()
    val snapshot = fileToCachedHighlightingsSnapshot[file]
    if (snapshot != null || running != null) {
      if (discardResults) fileToPendingEdits.remove(file)
      val retained = if (discardResults) emptyList() else snapshot?.cachedHighlightings.orEmpty()
      fileToCachedHighlightingsSnapshot[file] = CachedHighlightingsSnapshot(-1L, retained)
    }
  }

  private class CachedHighlightingsSnapshot<T>(
    /** Document modification stamp for per-document pulls, PSI modification count otherwise. */
    val stamp: Long,
    val cachedHighlightings: List<LspCachedHighlighting<T>>,
  )
}
