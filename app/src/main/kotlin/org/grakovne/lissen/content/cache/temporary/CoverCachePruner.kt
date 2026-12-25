package org.grakovne.lissen.content.cache.temporary

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CoverCachePruner(
  private val maxBytes: Long = DEFAULT_MAX_BYTES,
  private val pruneToRatio: Double = DEFAULT_PRUNE_TO_RATIO,
  private val debounceBytes: Long = DEFAULT_DEBOUNCE_BYTES,
  private val debounceMillis: Long = DEFAULT_DEBOUNCE_MILLIS,
) {
  @Inject
  constructor() : this(
    maxBytes = DEFAULT_MAX_BYTES,
    pruneToRatio = DEFAULT_PRUNE_TO_RATIO,
    debounceBytes = DEFAULT_DEBOUNCE_BYTES,
    debounceMillis = DEFAULT_DEBOUNCE_MILLIS,
  )

  private val mutex = Mutex()
  private val folderStates = mutableMapOf<File, FolderPruneState>()

  fun shouldPrune(
    folder: File,
    bytesWrittenSincePrune: Long,
    lastPruneAt: Long,
    now: Long,
  ): Boolean {
    if (!folder.exists() || !folder.isDirectory) {
      return false
    }
    return bytesWrittenSincePrune >= debounceBytes || (now - lastPruneAt) >= debounceMillis
  }

  fun prune(folder: File): Int {
    if (!folder.exists() || !folder.isDirectory) {
      return 0
    }
    val files = folder.listFiles()?.filter { it.isFile }.orEmpty()
    var totalBytes = files.sumOf { it.length() }
    if (totalBytes <= maxBytes) {
      return 0
    }

    val targetBytes = (maxBytes * pruneToRatio.coerceIn(0.0, 1.0)).toLong()
    val sorted = files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
    var deleted = 0

    for (file in sorted) {
      if (totalBytes <= targetBytes) {
        break
      }
      if (!file.exists()) {
        continue
      }
      val fileSize = file.length()
      if (file.delete()) {
        totalBytes -= fileSize
        deleted++
      }
    }

    return deleted
  }

  suspend fun maybePrune(
    folder: File,
    bytesWritten: Long,
    now: Long = System.currentTimeMillis(),
  ): Int =
    mutex.withLock {
      val state = folderStates.getOrPut(folder) { FolderPruneState() }
      state.bytesWrittenSincePrune += bytesWritten.coerceAtLeast(0L)
      if (!shouldPrune(folder, state.bytesWrittenSincePrune, state.lastPruneAt, now)) {
        return@withLock 0
      }
      val deleted = withContext(Dispatchers.IO) { prune(folder) }
      state.bytesWrittenSincePrune = 0L
      state.lastPruneAt = now
      deleted
    }

  private class FolderPruneState(
    var bytesWrittenSincePrune: Long = 0L,
    var lastPruneAt: Long = 0L,
  )

  companion object {
    const val DEFAULT_MAX_BYTES = 200L * 1024 * 1024
    const val DEFAULT_PRUNE_TO_RATIO = 0.9
    const val DEFAULT_DEBOUNCE_BYTES = 4L * 1024 * 1024
    const val DEFAULT_DEBOUNCE_MILLIS = 60_000L
  }
}
