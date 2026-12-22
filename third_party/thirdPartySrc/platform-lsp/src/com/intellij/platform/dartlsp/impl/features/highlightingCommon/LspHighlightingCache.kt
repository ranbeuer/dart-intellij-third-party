package com.intellij.platform.dartlsp.impl.features.highlightingCommon

import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.Range
import kotlin.time.Duration

/**
 * Helps to keep reasonable highlighting ranges for edited files until updated info arrives from the server.
 */
internal abstract class LspHighlightingCache<T>(protected val project: Project) : LspCache {
  private val fileToCachedHighlightingsSnapshot: MutableMap<VirtualFile, CachedHighlightingsSnapshot<T>> = mutableMapOf()
  private val fileToPendingEdits: MultiMap<VirtualFile, PendingEdit> = MultiMap()
  private val fileToStampWhenRequestSent: MutableMap<VirtualFile, Long> = mutableMapOf()
  private val fileToInFlightRequest = mutableMapOf<VirtualFile, Pull>()

  // Until the final sample, this job can follow a new stamp without cancelling and restarting its delay.
  private class Pull(val job: Job, var settling: Boolean = true)

  // IJPL-255205 (e7be2e98): only markers opt into per-document pulls. Remove this split on upstream sync.
  protected open val quiescenceDelay: Duration? get() = null

  @RequiresReadLock
  abstract fun isSupportedForFile(file: VirtualFile): Boolean

  @RequiresBackgroundThread
  @RequiresReadLock
  internal fun getHighlightings(file: VirtualFile): List<LspCachedHighlighting<T>> {
    if (!isSupportedForFile(file)) return emptyList()

    synchronized(this) {
      val highlightingsSnapshot = fileToCachedHighlightingsSnapshot[file]

      if (quiescenceDelay != null || highlightingsSnapshot?.stamp != PsiModificationTracker.getInstance(project).modificationCount) {
        scheduleHighlightingsUpdate(file)
      }

      if (highlightingsSnapshot == null || highlightingsSnapshot.cachedHighlightings.isEmpty()) {
        return emptyList()
      }

      val updatedHighlightings = applyPendingEdits(file, highlightingsSnapshot.cachedHighlightings)

      fileToCachedHighlightingsSnapshot[file] = highlightingsSnapshot.copy(cachedHighlightings = updatedHighlightings)
      fileToPendingEdits.remove(file)

      return updatedHighlightings
    }
  }

  @RequiresReadLock
  internal fun schedulePull(file: VirtualFile): Job? {
    // The open-files lock can be held by a refresh. Never acquire it under the cache monitor.
    if (project.isDisposed || !isSupportedForFile(file)) return null
    return synchronized(this) { scheduleHighlightingsUpdate(file) }
  }

  /** Called under the cache monitor for document pulls. Own the job even while it is settling. */
  private fun scheduleHighlightingsUpdate(file: VirtualFile): Job? {
    val perDocument = quiescenceDelay != null
    val firstPull = if (perDocument) {
      val previous = fileToInFlightRequest[file]
      val snapshot = fileToCachedHighlightingsSnapshot[file]
      val stamp = FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp ?: return null
      if (snapshot?.stamp == stamp) return null
      // Reserve this stamp under the same monitor as the lazy job. Only a new stamp can supersede a send.
      if (fileToStampWhenRequestSent.put(file, stamp) == stamp) return previous?.job
      if (previous?.settling == true) return previous.job
      snapshot == null && previous == null
    }
    else false

    val start = if (perDocument) CoroutineStart.LAZY else CoroutineStart.DEFAULT
    val request = LspCoroutineScopeService.getInstance(project).cs.launch(start = start) {
      val stamp = if (perDocument) settleRequestStamp(file, firstPull, coroutineContext.job) ?: return@launch
                  else PsiModificationTracker.getInstance(project).modificationCount
      if (!perDocument) synchronized(this@LspHighlightingCache) {
        if (fileToStampWhenRequestSent.put(file, stamp) == stamp) return@launch
      }

      try {
        val items = sendRequest(file) ?: return@launch
        responseReceived(file, stamp, items, if (perDocument) coroutineContext.job else null)
      }
      catch (e: Exception) {
        if (!perDocument || e is CancellationException || e is ControlFlowException) throw e
        thisLogger().warn("LSP highlighting request failed for ${file.name}", e)
      }
    }
    if (perDocument) {
      // Register before dispatch, rather than after settling as in e7be2e98: close must cancel both phases.
      val pull = Pull(request)
      fileToInFlightRequest.put(file, pull)?.job?.cancel()
      request.invokeOnCompletion {
        synchronized(this) {
          // A newer request (possibly at the same stamp after a refresh) must retain both entries.
          if (fileToInFlightRequest.remove(file, pull)) fileToStampWhenRequestSent.remove(file)
        }
      }
      request.start()
    }
    return request
  }

  /**
   * Reads this document's modification stamp and, except for the first pull, waits until the document
   * is stable across one full [quiescenceDelay].
   */
  private suspend fun settleRequestStamp(file: VirtualFile, firstPull: Boolean, job: Job): Long? {
    var stamp = readAction { readDocModStamp(file) } ?: return null
    val quiescence = checkNotNull(quiescenceDelay) { "Document pulls require a quiescence delay" }
    while (true) {
      val previousStamp = stamp
      if (quiescence > Duration.ZERO && !firstPull) delay(quiescence)
      // Even the first pull must revalidate. An edit must either precede this sample or see a registered send.
      stamp = readAction {
        val current = readDocModStamp(file) ?: return@readAction null
        if (current == previousStamp) synchronized(this) {
          job.ensureActive()
          val pull = fileToInFlightRequest[file] ?: return@readAction null
          if (pull.job !== job || fileToCachedHighlightingsSnapshot[file]?.stamp == current) return@readAction null
          fileToStampWhenRequestSent[file] = current
          pull.settling = false
        }
        current
      } ?: return null
      if (stamp == previousStamp) break
    }
    return stamp
  }

  @RequiresReadLock
  private fun readDocModStamp(file: VirtualFile): Long? {
    if (project.isDisposed || !isSupportedForFile(file)) return null
    return FileDocumentManager.getInstance().getDocument(file)?.modificationStamp
  }

  protected abstract suspend fun sendRequest(file: VirtualFile): List<Pair<Range, T>>?

  // IJPL-255205: opt in only for servers missing cross-file hierarchy notifications.
  protected open fun declarationTokens(document: Document): List<String>? = null
  protected open fun declarationsChanged(file: VirtualFile) {}

  private suspend fun responseReceived(file: VirtualFile, stamp: Long, items: List<Pair<Range, T>>, job: Job?) {
    val highlightings = readAction {
      if (job == null && stamp != PsiModificationTracker.getInstance(project).modificationCount) {
        scheduleHighlightingsUpdate(file)
        return@readAction null
      }

      val document = FileDocumentManager.getInstance().getDocument(file) ?: return@readAction null
      if (job != null && document.modificationStamp != stamp) {
        // This document changed while the request was in flight, so the response ranges are stale.
        synchronized(this) {
          if (fileToInFlightRequest[file]?.job === job && job.isActive) scheduleHighlightingsUpdate(file)
        }
        return@readAction null
      }
      val result = buildHighlightings(document, items)
      // Commit document pulls under the same read action as the stamp check, even for stamp-only changes.
      if (job != null) {
        val tokens = declarationTokens(document)
        val changed = synchronized(this) {
          val previous = fileToCachedHighlightingsSnapshot[file]
          if (!applyServerHighlightings(file, stamp, result, job, tokens)) return@readAction null
          previous?.edited == true && tokens != null && tokens != previous.declarations
        }
        if (changed) declarationsChanged(file)
      }
      result
    } ?: return

    if (job == null) applyServerHighlightings(file, stamp, highlightings)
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

  protected fun applyServerHighlightings(
    file: VirtualFile,
    stamp: Long,
    highlightings: List<LspCachedHighlighting<T>>,
    job: Job? = null,
    declarations: List<String>? = null,
  ): Boolean = synchronized(this) {
    // A forced refresh may have cancelled this request after the last suspension point.
    job?.ensureActive()
    if (job != null && fileToInFlightRequest[file]?.job !== job) return false
    fileToCachedHighlightingsSnapshot[file] = CachedHighlightingsSnapshot(stamp, highlightings, declarations)
    fileToPendingEdits.remove(file)
    if (job == null) fileToStampWhenRequestSent.remove(file)
    true
  }

  /**
   * Called when the cache has been updated with just received information from the server.
   * Implementations may want, for example, to restart code highlighting.
   */
  protected abstract suspend fun onResponseReceived(file: VirtualFile)

  internal fun fileEdited(file: VirtualFile, e: DocumentEvent) = synchronized(this) {
    val snapshot = fileToCachedHighlightingsSnapshot[file]
    if (!snapshot?.cachedHighlightings.isNullOrEmpty()) {
      fileToPendingEdits.putValue(file, PendingEdit(e.offset, e.oldLength, e.newLength))
    }
    if (quiescenceDelay == null) return@synchronized

    // Retain edit provenance through a forced refresh, including edits during the initial pull.
    if (snapshot != null || file in fileToInFlightRequest) {
      fileToCachedHighlightingsSnapshot[file] = CachedHighlightingsSnapshot(
        STALE_DOC_MOD_STAMP, snapshot?.cachedHighlightings.orEmpty(), snapshot?.declarations, edited = true,
      )
    }
    // Undo can restore the original stamp. Supersede a sent request, but let a settling job sample again.
    if (fileToInFlightRequest[file]?.settling == false) forceFullRepull(file)
    // The edited document can leave the active split before the next daemon pass.
    if (file in fileToCachedHighlightingsSnapshot && file !in fileToInFlightRequest) scheduleHighlightingsUpdate(file)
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
    fileToStampWhenRequestSent.clear()
    val requests = fileToInFlightRequest.values.toList()
    fileToInFlightRequest.clear()
    requests.forEach { it.job.cancel() }
    clearAdditionalCache()
  }

  protected open fun clearAdditionalCache() {}
  protected open fun clearAdditionalCache(file: VirtualFile) {}

  internal fun fileClosed(file: VirtualFile) {
    val previous = synchronized(this) {
      fileToInFlightRequest.remove(file)?.job?.cancel()
      fileToStampWhenRequestSent.remove(file)
      fileToPendingEdits.remove(file)
      clearAdditionalCache(file)
      fileToCachedHighlightingsSnapshot.remove(file)
    }
    // Closing a saved editor cancels its pull, not the effects of its edits on other files.
    if (previous?.edited == true && !project.isDisposed) {
      LspCoroutineScopeService.getInstance(project).cs.launch {
        val tokens = constrainedReadAction(ReadConstraint.withDocumentsCommitted(project)) {
          FileDocumentManager.getInstance().getCachedDocument(file)?.let { declarationTokens(it) }
        }
        if (tokens == null || tokens != previous.declarations) declarationsChanged(file)
      }
    }
  }

  internal fun forceFullRepull(file: VirtualFile, discardResults: Boolean = false) = synchronized(this) {
    val running = fileToInFlightRequest.remove(file)
    running?.job?.cancel()
    fileToStampWhenRequestSent.remove(file)
    val snapshot = fileToCachedHighlightingsSnapshot[file]
    if (snapshot != null || running != null) {
      if (discardResults) fileToPendingEdits.remove(file)
      val retained = if (discardResults) emptyList() else snapshot?.cachedHighlightings.orEmpty()
      fileToCachedHighlightingsSnapshot[file] = snapshot?.copy(stamp = STALE_DOC_MOD_STAMP, cachedHighlightings = retained)
        ?: CachedHighlightingsSnapshot(STALE_DOC_MOD_STAMP, retained)
    }
  }

  private companion object {
    const val STALE_DOC_MOD_STAMP: Long = -1L
  }

  private data class CachedHighlightingsSnapshot<T>(
    /** Document modification stamp for per-document pulls, PSI modification count otherwise. */
    val stamp: Long,
    val cachedHighlightings: List<LspCachedHighlighting<T>>,
    val declarations: List<String>? = null,
    val edited: Boolean = false,
  )
}
