package org.grakovne.lissen.content.cache.persistent

import androidx.annotation.Keep
import org.grakovne.lissen.domain.CacheStatus

@Keep
data class CacheState(
  val status: CacheStatus,
  val progress: Double = 0.0,
  val bytesDone: Long = 0L,
  val bytesTotal: Long = 0L,
  val bytesPerSecond: Long = 0L,
  val etaSeconds: Long? = null,
  val message: String? = null,
)
