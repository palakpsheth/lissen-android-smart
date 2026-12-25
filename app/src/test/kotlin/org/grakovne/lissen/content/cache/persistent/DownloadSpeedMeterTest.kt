package org.grakovne.lissen.content.cache.persistent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DownloadSpeedMeterTest {
  @Test
  fun `no samples gives zero speed and null eta`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    assertEquals(0L, meter.bytesPerSecond())
    assertNull(meter.etaSeconds(1_000))
  }

  @Test
  fun `constant speed is measured over the window`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.onBytes(2_000, 2_000)
    meter.onBytes(3_000, 3_000)
    assertEquals(1_000L, meter.bytesPerSecond())
    assertEquals(5L, meter.etaSeconds(5_000))
  }

  @Test
  fun `old samples outside the window are dropped`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.onBytes(10_000, 11_000)
    assertEquals(0L, meter.bytesPerSecond())
  }

  @Test
  fun `zero elapsed time does not divide by zero`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(1_000, 100)
    meter.onBytes(1_000, 200)
    assertEquals(0L, meter.bytesPerSecond())
  }

  @Test
  fun `non-positive remaining gives zero eta`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    assertEquals(0L, meter.etaSeconds(0))
  }

  @Test
  fun `reset clears the window`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.reset()
    assertEquals(0L, meter.bytesPerSecond())
  }
}
