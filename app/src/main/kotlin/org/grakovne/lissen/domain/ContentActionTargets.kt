package org.grakovne.lissen.domain

import androidx.annotation.Keep
import org.grakovne.lissen.content.cache.persistent.CacheState

@Keep
data class BookActionTarget(
  val bookId: String,
  val title: String,
  val author: String? = null,
  val libraryId: String? = null,
  val libraryType: LibraryType? = null,
  val seriesId: String? = null,
  val seriesName: String? = null,
  val seriesSequence: String? = null,
)

@Keep
data class SeriesActionTarget(
  val seriesId: String,
  val seriesName: String,
  val libraryId: String? = null,
  val libraryType: LibraryType? = null,
  val bookIds: List<String> = emptyList(),
)

@Keep
data class BookActionState(
  val progressState: BookProgressState = BookProgressState.NotStarted,
  val downloadState: CacheState = CacheState(CacheStatus.Idle),
  val isDownloaded: Boolean = false,
  val queueState: DownloadQueueState? = null,
  val pendingSync: Boolean = false,
  val syncFailed: Boolean = false,
)
