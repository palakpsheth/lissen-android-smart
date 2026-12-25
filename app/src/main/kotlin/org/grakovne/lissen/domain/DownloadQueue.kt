package org.grakovne.lissen.domain

import androidx.annotation.Keep

@Keep
enum class DownloadQueueState {
  QUEUED,
  ACTIVE,
  PAUSED,
  ERROR,
}

@Keep
data class DownloadQueueItem(
  val itemId: String,
  val title: String,
  val seriesId: String?,
  val seriesTitle: String?,
  val option: DownloadOption,
  val currentPosition: Double,
  val libraryId: String?,
  val libraryType: LibraryType?,
  val state: DownloadQueueState,
  val sequential: Boolean,
  val bytesDone: Long,
  val bytesTotal: Long,
  val attempts: Int,
  val lastError: String?,
  val enqueuedAt: Long,
  val updatedAt: Long,
) {
  val progress: Double
    get() =
      when {
        bytesTotal <= 0L -> 0.0
        else -> (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0)
      }

  fun toTask(): ContentCachingTask =
    ContentCachingTask(
      itemId = itemId,
      options = option,
      currentPosition = currentPosition,
      libraryType = libraryType,
      sequential = sequential,
      seriesId = seriesId,
    )
}
