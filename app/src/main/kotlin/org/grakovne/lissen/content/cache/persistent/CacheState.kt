package org.grakovne.lissen.content.cache.persistent

import androidx.annotation.Keep
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState

@Keep
data class CacheState(
  val status: CacheStatus,
  val progress: Double = 0.0,
  val bytesDone: Long = 0L,
  val bytesTotal: Long = 0L,
  val bytesPerSecond: Long = 0L,
  val etaSeconds: Long? = null,
  val message: String? = null,
  val outOfSpace: Boolean = false,
)

internal fun DownloadQueueItem.toCacheState(): CacheState =
  when (state) {
    DownloadQueueState.QUEUED,
    DownloadQueueState.ACTIVE,
    -> {
      CacheState(
        status = CacheStatus.Caching,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
      )
    }

    DownloadQueueState.PAUSED -> {
      CacheState(
        status = CacheStatus.Paused,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
      )
    }

    DownloadQueueState.ERROR -> {
      CacheState(
        status = CacheStatus.Error,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
        message = lastError,
      )
    }
  }
