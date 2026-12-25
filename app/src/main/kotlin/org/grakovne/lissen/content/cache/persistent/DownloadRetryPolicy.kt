package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.isTransientFailure

class DownloadRetryPolicy(
  val maxRetries: Int = 3,
  val delaysMillis: List<Long> = listOf(2_000L, 5_000L, 15_000L),
) {
  fun delayForRetry(retryIndex: Int): Long? {
    if (retryIndex < 0 || retryIndex >= maxRetries) return null
    return delaysMillis.getOrNull(retryIndex)
  }

  fun isTransient(error: OperationError): Boolean = error.isTransientFailure()
}
