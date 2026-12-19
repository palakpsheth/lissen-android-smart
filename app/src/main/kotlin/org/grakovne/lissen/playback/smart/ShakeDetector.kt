package org.grakovne.lissen.playback.smart

/**
 * Two acceleration peaks inside [windowMs] (and at least [minGapMs] apart) are a shake.
 * Shared by the Smart Sleep canary rescue and the ambient-tail wake gesture.
 */
class ShakeDetector(
  var thresholdMs2: Float = Float.NaN,
  private val minGapMs: Long = MIN_SHAKE_GAP_MS,
  private val windowMs: Long = SHAKE_WINDOW_MS,
) {
  private var lastHitMs = Long.MIN_VALUE

  val hasPendingHit: Boolean get() = lastHitMs != Long.MIN_VALUE

  fun onSample(
    elapsedMs: Long,
    magnitude: Float,
  ): Boolean {
    if (!thresholdMs2.isFinite() || !magnitude.isFinite() || magnitude < thresholdMs2) return false

    val previous = lastHitMs
    if (previous != Long.MIN_VALUE) {
      val gapMs = elapsedMs - previous
      if (gapMs in minGapMs..windowMs) {
        lastHitMs = Long.MIN_VALUE
        return true
      }
      if (gapMs in 0L until minGapMs) return false
    }

    lastHitMs = elapsedMs
    return false
  }

  fun reset() {
    lastHitMs = Long.MIN_VALUE
  }

  companion object {
    const val MIN_SHAKE_GAP_MS = 100L
    const val SHAKE_WINDOW_MS = 600L
  }
}
