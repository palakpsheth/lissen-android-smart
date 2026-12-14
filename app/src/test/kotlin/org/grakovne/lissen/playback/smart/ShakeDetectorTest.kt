package org.grakovne.lissen.playback.smart

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShakeDetectorTest {
  @Test
  fun `two qualifying peaks inside the window are a shake`() {
    val detector = ShakeDetector(thresholdMs2 = 6f)

    assertFalse(detector.onSample(1_000L, 7f))
    assertTrue(detector.onSample(1_350L, 7f))
  }

  @Test
  fun `one peak is not a shake and the pending hit survives a too-fast second peak`() {
    val detector = ShakeDetector(thresholdMs2 = 6f)

    assertFalse(detector.onSample(1_000L, 7f))
    assertFalse(detector.onSample(1_050L, 7f))
    assertTrue(detector.onSample(1_300L, 7f))
  }

  @Test
  fun `sub-threshold samples never count`() {
    val detector = ShakeDetector(thresholdMs2 = 6f)

    assertFalse(detector.onSample(1_000L, 5.9f))
    assertFalse(detector.onSample(1_350L, 5.9f))
  }

  @Test
  fun `an unset threshold never counts`() {
    val detector = ShakeDetector()

    assertFalse(detector.onSample(1_000L, 7f))
    assertFalse(detector.onSample(1_350L, 7f))
  }

  @Test
  fun `reset clears a pending hit`() {
    val detector = ShakeDetector(thresholdMs2 = 6f)
    detector.onSample(1_000L, 7f)
    assertTrue(detector.hasPendingHit)

    detector.reset()

    assertFalse(detector.hasPendingHit)
  }
}
