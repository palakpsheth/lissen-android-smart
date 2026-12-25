package org.grakovne.lissen.content.cache.persistent

class DownloadSpeedMeter(
  private val windowMillis: Long = 3_000L,
) {
  private val samples = ArrayDeque<Pair<Long, Long>>()

  fun onBytes(
    nowMillis: Long,
    totalBytesDone: Long,
  ) {
    samples.addLast(nowMillis to totalBytesDone)
    val cutoff = nowMillis - windowMillis
    while (samples.size > 1 && samples.first().first < cutoff) {
      samples.removeFirst()
    }
  }

  fun bytesPerSecond(): Long {
    if (samples.size < 2) return 0L
    val first = samples.first()
    val last = samples.last()
    val elapsed = last.first - first.first
    val deltaBytes = last.second - first.second
    if (elapsed <= 0L || deltaBytes <= 0L) return 0L
    return (deltaBytes * 1_000L) / elapsed
  }

  fun etaSeconds(remainingBytes: Long): Long? {
    if (remainingBytes <= 0L) return 0L
    val speed = bytesPerSecond()
    if (speed <= 0L) return null
    return remainingBytes / speed
  }

  fun reset() {
    samples.clear()
  }
}
