package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AmbientSoundMode
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.sqrt

class ProceduralNoiseGeneratorTest {
  @Nested
  inner class ConstantsAndUriParsing {
    @Test
    fun `exposes required ambient audio constants`() {
      assertEquals("lissen_smart_ambient:", AMBIENT_MEDIA_ID_PREFIX)
      assertEquals("lissen-ambient", AMBIENT_URI_SCHEME)
      assertEquals(24_000, SAMPLE_RATE_HZ)
      assertEquals(1, CHANNELS)
      assertEquals(16, BITS_PER_SAMPLE)
    }

    @Test
    fun `parses valid brown noise and soft rain URIs`() {
      assertEquals(
        AmbientSoundMode.BROWN_NOISE to 60,
        parseAmbientUri("lissen-ambient://BROWN_NOISE/60"),
      )
      assertEquals(
        AmbientSoundMode.SOFT_RAIN to 900,
        parseAmbientUri("lissen-ambient://SOFT_RAIN/900"),
      )
      assertEquals(
        AmbientSoundMode.BROWN_NOISE to 30,
        parseAmbientUri("lissen-ambient://brown_noise/30"),
      )
    }

    @Test
    fun `rejects malformed ambient URIs`() {
      val invalidUris =
        listOf(
          "",
          "https://BROWN_NOISE/60",
          "lissen-ambient://WHITE_NOISE/60",
          "lissen-ambient://BROWN_NOISE/0",
          "lissen-ambient://BROWN_NOISE/-10",
          "lissen-ambient://BROWN_NOISE/abc",
          "lissen-ambient://BROWN_NOISE",
          "lissen-ambient://BROWN_NOISE/60/extra",
          "lissen-ambient://BROWN_NOISE/999999999",
        )

      invalidUris.forEach { uri ->
        assertThrows(IllegalArgumentException::class.java, { parseAmbientUri(uri) }, "Expected rejection for $uri")
      }
    }
  }

  @Nested
  inner class AcousticAndEnvelopeInvariants {
    @Test
    fun `60s brown noise stays in PCM16 range with low DC mean, non-zero RMS, and monotonic final-30s taper`() {
      val totalSamples = 60L * SAMPLE_RATE_HZ
      val buffer = ShortArray(totalSamples.toInt())
      ProceduralNoiseGenerator().fillPcm16(
        mode = AmbientSoundMode.BROWN_NOISE,
        buffer = buffer,
        startSampleIndex = 0L,
        totalSamples = totalSamples,
      )

      assertAcousticInvariants(buffer, modeLabel = "BROWN_NOISE")
    }

    @Test
    fun `60s soft rain stays in PCM16 range with low DC mean, non-zero RMS, and monotonic final-30s taper`() {
      val totalSamples = 60L * SAMPLE_RATE_HZ
      val buffer = ShortArray(totalSamples.toInt())
      ProceduralNoiseGenerator().fillPcm16(
        mode = AmbientSoundMode.SOFT_RAIN,
        buffer = buffer,
        startSampleIndex = 0L,
        totalSamples = totalSamples,
      )

      assertAcousticInvariants(buffer, modeLabel = "SOFT_RAIN")
    }

    @Test
    fun `soft rain has brighter spectral slope than brown noise`() {
      val totalSamples = 60L * SAMPLE_RATE_HZ
      val steadyStart = 10L * SAMPLE_RATE_HZ
      val windowSize = 4 * SAMPLE_RATE_HZ
      val brown = ShortArray(windowSize)
      val rain = ShortArray(windowSize)
      val generator = ProceduralNoiseGenerator()

      generator.fillPcm16(AmbientSoundMode.BROWN_NOISE, brown, steadyStart, totalSamples)
      generator.fillPcm16(AmbientSoundMode.SOFT_RAIN, rain, steadyStart, totalSamples)

      val brownDiffRatio = firstDifferenceRms(brown) / rms(brown, 0, brown.size)
      val rainDiffRatio = firstDifferenceRms(rain) / rms(rain, 0, rain.size)

      assertTrue(
        rainDiffRatio > brownDiffRatio * 1.5,
        "Expected SOFT_RAIN spectral slope ($rainDiffRatio) to exceed BROWN_NOISE ($brownDiffRatio)",
      )
    }

    @Test
    fun `10s duration clamps taper cleanly without starting pre-attenuated`() {
      listOf(AmbientSoundMode.BROWN_NOISE, AmbientSoundMode.SOFT_RAIN).forEach { mode ->
        val refTotal = 60L * SAMPLE_RATE_HZ
        val refWindow = ShortArray(SAMPLE_RATE_HZ)
        ProceduralNoiseGenerator().fillPcm16(
          mode = mode,
          buffer = refWindow,
          startSampleIndex = 10L * SAMPLE_RATE_HZ,
          totalSamples = refTotal,
        )
        val steadyRms = rms(refWindow, 0, refWindow.size)

        val shortTotal = 10L * SAMPLE_RATE_HZ
        val shortBuffer = ShortArray(shortTotal.toInt())
        ProceduralNoiseGenerator().fillPcm16(
          mode = mode,
          buffer = shortBuffer,
          startSampleIndex = 0L,
          totalSamples = shortTotal,
        )

        // Right after the 2s fade-in, the signal must NOT be pre-attenuated by an unclamped 30s divisor.
        val postFadeInRms = rms(shortBuffer, 2 * SAMPLE_RATE_HZ, 3 * SAMPLE_RATE_HZ)
        assertTrue(
          postFadeInRms >= steadyRms * 0.75,
          "$mode 10s post-fade-in RMS ($postFadeInRms) was pre-attenuated vs 60s steady RMS ($steadyRms)",
        )

        // Remaining 8 seconds taper monotonically down to 0.
        val windows =
          listOf(
            rms(shortBuffer, 2 * SAMPLE_RATE_HZ, 4 * SAMPLE_RATE_HZ),
            rms(shortBuffer, 4 * SAMPLE_RATE_HZ, 6 * SAMPLE_RATE_HZ),
            rms(shortBuffer, 6 * SAMPLE_RATE_HZ, 8 * SAMPLE_RATE_HZ),
            rms(shortBuffer, 8 * SAMPLE_RATE_HZ, 10 * SAMPLE_RATE_HZ),
          )
        for (i in 0 until windows.lastIndex) {
          assertTrue(
            windows[i] > windows[i + 1],
            "$mode 10s taper must decrease monotonically: window[$i]=${windows[i]} vs window[${i + 1}]=${windows[i + 1]}",
          )
        }
        assertEquals(0, shortBuffer.first().toInt(), "$mode must start at 0")
        assertEquals(0, shortBuffer.last().toInt(), "$mode must end at 0")
      }
    }

    @Test
    fun `OFF mode fills silence`() {
      val buffer = ShortArray(SAMPLE_RATE_HZ) { 1234 }
      ProceduralNoiseGenerator().fillPcm16(
        mode = AmbientSoundMode.OFF,
        buffer = buffer,
        startSampleIndex = 0L,
        totalSamples = SAMPLE_RATE_HZ.toLong(),
      )

      assertTrue(buffer.all { it == 0.toShort() })
    }
  }

  @Nested
  inner class DeterminismAndSeeking {
    @Test
    fun `chunked and random-access fills match sequential fill sample-for-sample`() {
      listOf(AmbientSoundMode.BROWN_NOISE, AmbientSoundMode.SOFT_RAIN).forEach { mode ->
        val totalSamples = 20L * SAMPLE_RATE_HZ
        val fullLen = 25_000
        val sequential = ShortArray(fullLen)
        ProceduralNoiseGenerator().fillPcm16(mode, sequential, 0L, totalSamples)

        // Odd offsets straddling multiple 4096-sample block boundaries.
        val probeRanges = listOf(0 to 137, 4090 to 25, 4096 to 4096, 12_345 to 5_432, 20_000 to 5_000)
        probeRanges.forEach { (start, count) ->
          val slice = ShortArray(count)
          ProceduralNoiseGenerator().fillPcm16(mode, slice, start.toLong(), totalSamples)
          assertArrayEquals(
            sequential.copyOfRange(start, start + count),
            slice,
            "$mode mismatch at seek offset $start (count=$count)",
          )
        }
      }
    }

    @Test
    fun `different seeds produce distinct streams`() {
      val totalSamples = 10L * SAMPLE_RATE_HZ
      val a = ShortArray(4096)
      val b = ShortArray(4096)

      ProceduralNoiseGenerator(seed = 1L).fillPcm16(AmbientSoundMode.BROWN_NOISE, a, 48_000L, totalSamples)
      ProceduralNoiseGenerator(seed = 2L).fillPcm16(AmbientSoundMode.BROWN_NOISE, b, 48_000L, totalSamples)

      assertFalse(a.contentEquals(b))
    }
  }

  private fun assertAcousticInvariants(
    buffer: ShortArray,
    modeLabel: String,
  ) {
    assertEquals(0, buffer.first().toInt(), "$modeLabel must fade in from 0")
    assertEquals(0, buffer.last().toInt(), "$modeLabel must taper to 0 at end")

    var sum = 0.0
    var maxAbs = 0
    for (sample in buffer) {
      val v = sample.toInt()
      assertTrue(v in Short.MIN_VALUE..Short.MAX_VALUE)
      sum += v.toDouble()
      maxAbs = maxOf(maxAbs, abs(v))
    }
    val normalizedDcMean = abs(sum / buffer.size) / Short.MAX_VALUE.toDouble()
    assertTrue(
      normalizedDcMean < 0.02,
      "$modeLabel |DC mean| ($normalizedDcMean) must be < 0.02",
    )
    assertTrue(maxAbs > 1_000, "$modeLabel peak amplitude ($maxAbs) unexpectedly tiny")

    val steadyRms = rms(buffer, 5 * SAMPLE_RATE_HZ, 25 * SAMPLE_RATE_HZ)
    assertTrue(steadyRms > 0.05, "$modeLabel steady RMS ($steadyRms) must be clearly non-zero")

    val fadeInFirstHalfRms = rms(buffer, 0, SAMPLE_RATE_HZ)
    assertTrue(
      fadeInFirstHalfRms < steadyRms * 0.65,
      "$modeLabel fade-in RMS ($fadeInFirstHalfRms) should ramp up smoothly below steady RMS ($steadyRms)",
    )

    // Verify monotonic decay across 6 consecutive 5-second windows of the final 30s [30s..60s).
    val taperWindows =
      (0 until 6).map { w ->
        val start = (30 + w * 5) * SAMPLE_RATE_HZ
        val end = (35 + w * 5) * SAMPLE_RATE_HZ
        rms(buffer, start, end)
      }
    for (i in 0 until taperWindows.lastIndex) {
      assertTrue(
        taperWindows[i] > taperWindows[i + 1],
        "$modeLabel final-30s taper not monotonic: w[$i]=${taperWindows[i]} vs w[${i + 1}]=${taperWindows[i + 1]}",
      )
    }

    val finalHalfSecondRms = rms(buffer, buffer.size - SAMPLE_RATE_HZ / 2, buffer.size)
    assertTrue(
      finalHalfSecondRms < steadyRms * 0.05,
      "$modeLabel final 0.5s RMS ($finalHalfSecondRms) must approach 0",
    )
  }

  private fun rms(
    buffer: ShortArray,
    startInclusive: Int,
    endExclusive: Int,
  ): Double {
    var sumSq = 0.0
    val count = endExclusive - startInclusive
    for (i in startInclusive until endExclusive) {
      val normalized = buffer[i].toDouble() / Short.MAX_VALUE.toDouble()
      sumSq += normalized * normalized
    }
    return sqrt(sumSq / count)
  }

  private fun firstDifferenceRms(buffer: ShortArray): Double {
    var sumSq = 0.0
    for (i in 1 until buffer.size) {
      val diff = (buffer[i].toDouble() - buffer[i - 1].toDouble()) / Short.MAX_VALUE.toDouble()
      sumSq += diff * diff
    }
    return sqrt(sumSq / (buffer.size - 1))
  }
}
