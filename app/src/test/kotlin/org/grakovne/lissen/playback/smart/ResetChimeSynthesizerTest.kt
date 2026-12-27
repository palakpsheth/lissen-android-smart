package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sqrt

class ResetChimeSynthesizerTest {
  @Nested
  inner class DurationsAndDeterminism {
    @Test
    fun `reuses 24 kHz smart playback sample rate and produces exact sample counts`() {
      assertEquals(24_000, CHIME_SAMPLE_RATE_HZ)
      assertEquals(SAMPLE_RATE_HZ, CHIME_SAMPLE_RATE_HZ)

      assertEquals(340L, ResetChimeSynthesizer.durationMs(ResetChimeSound.SOFT_CHIME))
      assertEquals(8_160, ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME).size)

      assertEquals(360L, ResetChimeSynthesizer.durationMs(ResetChimeSound.WARM_BELL))
      assertEquals(8_640, ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL).size)

      assertEquals(220L, ResetChimeSynthesizer.durationMs(ResetChimeSound.WOOD_TAP))
      assertEquals(5_280, ResetChimeSynthesizer.synthesize(ResetChimeSound.WOOD_TAP).size)
    }

    @Test
    fun `synthesizes bit-exact deterministic waveforms without sharing mutable backing arrays`() {
      ResetChimeSound.entries.forEach { sound ->
        val first = ResetChimeSynthesizer.synthesize(sound)
        val second = ResetChimeSynthesizer.synthesize(sound)

        assertNotSame(first, second, "$sound should return a fresh array per synthesize() call")
        assertArrayEquals(first, second, "$sound must be bit-identical across runs")
      }

      val softChime = ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME)
      val warmBell = ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL)
      val woodTap = ResetChimeSynthesizer.synthesize(ResetChimeSound.WOOD_TAP)

      assertFalse(softChime.contentEquals(warmBell))
      assertFalse(softChime.contentEquals(woodTap))
      assertFalse(warmBell.contentEquals(woodTap))
    }
  }

  @Nested
  inner class EnvelopeAndClickSafety {
    @Test
    fun `every chime starts and ends at exact zero with near-zero DC offset, safe peak headroom, and bounded slew`() {
      val maxAllowedPeak = (0.50 * Short.MAX_VALUE.toDouble()).toInt()
      val minExpectedPeak = (0.30 * Short.MAX_VALUE.toDouble()).toInt()

      ResetChimeSound.entries.forEach { sound ->
        val pcm = ResetChimeSynthesizer.synthesize(sound)
        assertTrue(pcm.isNotEmpty(), "$sound buffer must not be empty")
        assertEquals(0, pcm.first().toInt(), "$sound must start at exact 0")
        assertEquals(0, pcm.last().toInt(), "$sound must taper to exact 0 at final sample")

        var sum = 0.0
        var maxAbs = 0
        for (sample in pcm) {
          val v = sample.toInt()
          sum += v.toDouble()
          maxAbs = maxOf(maxAbs, abs(v))
        }

        val normalizedDcMean = abs(sum / pcm.size.toDouble()) / Short.MAX_VALUE.toDouble()
        assertTrue(
          normalizedDcMean < 0.005,
          "$sound |DC mean| ($normalizedDcMean) must be < 0.005",
        )

        assertTrue(
          maxAbs in minExpectedPeak..maxAllowedPeak,
          "$sound peak ($maxAbs) must stay within [$minExpectedPeak..$maxAllowedPeak] (<= 0.50 * Short.MAX_VALUE)",
        )

        var maxDelta = 0
        for (i in 1 until pcm.size) {
          val delta = abs(pcm[i].toInt() - pcm[i - 1].toInt())
          maxDelta = maxOf(maxDelta, delta)
        }
        val normalizedMaxDelta = maxDelta.toDouble() / Short.MAX_VALUE.toDouble()
        assertTrue(
          normalizedMaxDelta <= 0.12,
          "$sound max sample-to-sample slew ($normalizedMaxDelta) indicates click or truncation discontinuity",
        )
      }
    }
  }

  @Nested
  inner class SpectralAndLoudnessCalibration {
    @Test
    fun `SOFT_CHIME ascends from G4 392 Hz in first half to C5 523_25 Hz in second half`() {
      val pcm = ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME)
      val mid = pcm.size / 2
      val firstHalf = pcm.copyOfRange(0, mid)
      val secondHalf = pcm.copyOfRange(mid, pcm.size)

      val firstG4 = goertzelPower(firstHalf, 392.0)
      val firstC5 = goertzelPower(firstHalf, 523.25)
      val firstA4 = goertzelPower(firstHalf, 440.0)

      assertTrue(
        firstG4 > firstC5 * 2.0 && firstG4 > firstA4 * 10.0,
        "Expected G4 (392 Hz) to dominate first half of SOFT_CHIME (g4=$firstG4, c5=$firstC5, a4=$firstA4)",
      )

      val secondG4 = goertzelPower(secondHalf, 392.0)
      val secondC5 = goertzelPower(secondHalf, 523.25)
      val secondA4 = goertzelPower(secondHalf, 440.0)

      assertTrue(
        secondC5 > secondG4 * 100.0 && secondC5 > secondA4 * 100.0,
        "Expected C5 (523.25 Hz) to dominate second half of SOFT_CHIME (c5=$secondC5, g4=$secondG4, a4=$secondA4)",
      )
    }

    @Test
    fun `WARM_BELL centers on A4 440 Hz with faster-decaying upper partials`() {
      val pcm = ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL)
      val energyA4 = goertzelPower(pcm, 440.0)
      val energyG4 = goertzelPower(pcm, 392.0)
      val energyC5 = goertzelPower(pcm, 523.25)
      val energyA5 = goertzelPower(pcm, 880.0)
      val energyE6 = goertzelPower(pcm, 1318.5)

      assertTrue(
        energyA4 > energyG4 * 100.0 && energyA4 > energyC5 * 100.0,
        "Expected A4 (440 Hz) to dominate WARM_BELL fundamental (a4=$energyA4, g4=$energyG4, c5=$energyC5)",
      )
      assertTrue(
        energyA4 > energyA5 * 10.0 && energyA5 > energyE6,
        "Expected muted A5 (880 Hz) and subtle E6 (1318.5 Hz) below A4 fundamental (a4=$energyA4, a5=$energyA5, e6=$energyE6)",
      )

      val mid = pcm.size / 2
      val earlyOvertoneRatio =
        goertzelPower(pcm.copyOfRange(0, mid), 880.0) / goertzelPower(pcm.copyOfRange(0, mid), 440.0)
      val lateOvertoneRatio =
        goertzelPower(pcm.copyOfRange(mid, pcm.size), 880.0) / goertzelPower(pcm.copyOfRange(mid, pcm.size), 440.0)
      assertTrue(
        lateOvertoneRatio < earlyOvertoneRatio * 0.25,
        "Expected 880 Hz partial to decay faster than 440 Hz fundamental (early=$earlyOvertoneRatio, late=$lateOvertoneRatio)",
      )
    }

    @Test
    fun `WOOD_TAP steps from E4 330 Hz first pulse to A4 440 Hz second pulse`() {
      val pcm = ResetChimeSynthesizer.synthesize(ResetChimeSound.WOOD_TAP)
      val pulseSplit = (95 * CHIME_SAMPLE_RATE_HZ) / 1_000
      val pulse1 = pcm.copyOfRange(0, pulseSplit)
      val pulse2 = pcm.copyOfRange(pulseSplit, pcm.size)

      val pulse1E4 = goertzelPower(pulse1, 330.0)
      val pulse1A4 = goertzelPower(pulse1, 440.0)
      assertTrue(
        pulse1E4 > pulse1A4 * 50.0,
        "Expected E4 (330 Hz) to dominate WOOD_TAP first pulse (e4=$pulse1E4, a4=$pulse1A4)",
      )

      val pulse2E4 = goertzelPower(pulse2, 330.0)
      val pulse2A4 = goertzelPower(pulse2, 440.0)
      assertTrue(
        pulse2A4 > pulse2E4 * 50.0,
        "Expected A4 (440 Hz) to dominate WOOD_TAP second pulse (a4=$pulse2A4, e4=$pulse2E4)",
      )
    }

    @Test
    fun `all chime styles suppress harsh energy above 4 kHz`() {
      ResetChimeSound.entries.forEach { sound ->
        val pcm = ResetChimeSynthesizer.synthesize(sound)
        val totalMeanSquare = wholeRms(pcm).let { it * it }
        var highFreqPowerSum = 0.0
        var freq = 4_200.0
        while (freq <= 11_400.0) {
          highFreqPowerSum += goertzelPower(pcm, freq)
          freq += 200.0
        }

        assertTrue(
          highFreqPowerSum < totalMeanSquare * 1e-4,
          "$sound energy > 4 kHz ($highFreqPowerSum) must stay negligible vs total power ($totalMeanSquare)",
        )
      }
    }

    @Test
    fun `all chime styles match bedtime active RMS within 6 dB and land gently at default 0_35 volume`() {
      val activeRmsBySound =
        ResetChimeSound.entries.associateWith { sound ->
          activeRms(ResetChimeSynthesizer.synthesize(sound))
        }

      activeRmsBySound.forEach { (sound, rms) ->
        assertTrue(
          rms in 0.12..0.22,
          "$sound active RMS ($rms) must fall in target [0.12..0.22] full-scale window",
        )

        // AES17 sine-referenced dBFS at default 0.35f volume slider: 0 dBFS = full-scale sine (RMS = 1/sqrt(2)).
        val aes17BedtimeDbFs = 20.0 * log10(SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME * rms * sqrt(2.0))
        assertTrue(
          aes17BedtimeDbFs in -24.0..-20.0,
          "$sound @ 0.35f AES17 loudness ($aes17BedtimeDbFs dBFS) must land in [-24.0..-20.0] dBFS",
        )

        // Raw square-wave full-scale dBFS (20 * log10(0.35 * activeRms)) is 3.01 dB lower (~ -26.2..-25.5 dBFS).
        val rawBedtimeDbFs = 20.0 * log10(SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME * rms)
        assertTrue(
          rawBedtimeDbFs in -27.0..-22.0,
          "$sound @ 0.35f raw RMS dBFS ($rawBedtimeDbFs dBFS) must land in [-27.0..-22.0] dBFS",
        )
      }

      val maxRms = activeRmsBySound.values.max()
      val minRms = activeRmsBySound.values.min()
      val spreadDb = 20.0 * log10(maxRms / minRms)
      assertTrue(
        spreadDb <= 6.0,
        "Active RMS spread across chime styles ($spreadDb dB) must not exceed 6 dB: $activeRmsBySound",
      )
    }
  }

  private fun wholeRms(pcm: ShortArray): Double {
    var sumSq = 0.0
    for (sample in pcm) {
      val v = sample.toDouble() / Short.MAX_VALUE.toDouble()
      sumSq += v * v
    }
    return sqrt(sumSq / pcm.size.toDouble())
  }

  private fun activeRms(pcm: ShortArray): Double {
    val frameSamples = (10 * CHIME_SAMPLE_RATE_HZ) / 1_000
    val activeGateRms = 0.02
    var activeSumSq = 0.0
    var activeCount = 0
    var start = 0
    while (start < pcm.size) {
      val end = minOf(start + frameSamples, pcm.size)
      var frameSumSq = 0.0
      for (i in start until end) {
        val v = pcm[i].toDouble() / Short.MAX_VALUE.toDouble()
        frameSumSq += v * v
      }
      val frameRms = sqrt(frameSumSq / (end - start).toDouble())
      if (frameRms >= activeGateRms) {
        activeSumSq += frameSumSq
        activeCount += (end - start)
      }
      start = end
    }
    assertTrue(activeCount > 0, "Expected non-empty active frames")
    return sqrt(activeSumSq / activeCount.toDouble())
  }

  private fun goertzelPower(
    pcm: ShortArray,
    frequencyHz: Double,
  ): Double {
    val n = pcm.size
    val omega = 2.0 * PI * frequencyHz / CHIME_SAMPLE_RATE_HZ.toDouble()
    val coeff = 2.0 * cos(omega)
    var s1 = 0.0
    var s2 = 0.0
    for (sample in pcm) {
      val v = sample.toDouble() / Short.MAX_VALUE.toDouble()
      val s0 = v + coeff * s1 - s2
      s2 = s1
      s1 = s0
    }
    val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
    return power / (n.toDouble() * n.toDouble())
  }
}
