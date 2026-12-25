package org.grakovne.lissen.content.cache.persistent.entity

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.ContentCachingTask
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.makeDownloadOption
import org.grakovne.lissen.domain.makeId

@Keep
@Entity(
  tableName = "download_queue",
  indices = [
    Index(value = ["seriesId"], name = "index_download_queue_seriesId"),
  ],
)
data class DownloadQueueEntity(
  @PrimaryKey val itemId: String,
  val title: String,
  val seriesId: String?,
  val seriesTitle: String?,
  val optionId: String,
  val currentPosition: Double,
  val libraryId: String?,
  val libraryType: String?,
  val state: String,
  val sequential: Boolean,
  val bytesDone: Long,
  val bytesTotal: Long,
  val attempts: Int,
  val lastError: String?,
  val enqueuedAt: Long,
  val updatedAt: Long,
) {
  fun toTask(): ContentCachingTask = toDomain().toTask()
}

internal fun DownloadQueueEntity.toDomain(): DownloadQueueItem =
  DownloadQueueItem(
    itemId = itemId,
    title = title,
    seriesId = seriesId,
    seriesTitle = seriesTitle,
    option = optionId.makeDownloadOption() ?: AllItemsDownloadOption,
    currentPosition = currentPosition,
    libraryId = libraryId,
    libraryType = libraryType?.let { raw -> runCatching { LibraryType.valueOf(raw) }.getOrNull() },
    state = runCatching { DownloadQueueState.valueOf(state) }.getOrDefault(DownloadQueueState.QUEUED),
    sequential = sequential,
    bytesDone = bytesDone,
    bytesTotal = bytesTotal,
    attempts = attempts,
    lastError = lastError,
    enqueuedAt = enqueuedAt,
    updatedAt = updatedAt,
  )

internal fun DownloadQueueItem.toEntity(): DownloadQueueEntity =
  DownloadQueueEntity(
    itemId = itemId,
    title = title,
    seriesId = seriesId,
    seriesTitle = seriesTitle,
    optionId = option.makeId(),
    currentPosition = currentPosition,
    libraryId = libraryId,
    libraryType = libraryType?.name,
    state = state.name,
    sequential = sequential,
    bytesDone = bytesDone,
    bytesTotal = bytesTotal,
    attempts = attempts,
    lastError = lastError,
    enqueuedAt = enqueuedAt,
    updatedAt = updatedAt,
  )
