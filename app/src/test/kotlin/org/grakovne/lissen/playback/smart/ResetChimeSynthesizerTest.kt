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
import kotlin.math.sin
import kotlin.math.sqrt

class ResetChimeSynthesizerTest {
  @Nested
  inner class DurationsAndDeterminism {
    @Test
    fun `reuses 24 kHz smart playback sample rate and produces exact sample counts`() {
      assertEquals(24_000, SAMPLE_RATE_HZ)

      assertEquals(8_160, ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME).size)
      assertEquals(8_640, ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL).size)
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
    fun `every chime starts and ends at exact zero with gentle opening and closing RMS, safe peak headroom, and bounded slew`() {
      val maxAllowedPeak = (0.50 * Short.MAX_VALUE.toDouble()).toInt()
      val minExpectedPeak = (0.30 * Short.MAX_VALUE.toDouble()).toInt()
      val openingSamples = (1 * SAMPLE_RATE_HZ) / 1_000
      val closingSamples = (2 * SAMPLE_RATE_HZ) / 1_000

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

        val normalizedPeak = maxAbs.toDouble() / Short.MAX_VALUE.toDouble()
        val openingRms = sliceRms(pcm, startInclusive = 0, endExclusive = openingSamples)
        assertTrue(
          openingRms < 0.10 * normalizedPeak,
          "$sound opening 1 ms RMS ($openingRms) must be < 0.10 * peak ($normalizedPeak)",
        )

        val closingRms = sliceRms(pcm, startInclusive = pcm.size - closingSamples, endExclusive = pcm.size)
        assertTrue(
          closingRms < 0.01 * normalizedPeak,
          "$sound closing 2 ms RMS ($closingRms) must be < 0.01 * peak ($normalizedPeak)",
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
      val pulseSplit = (95 * SAMPLE_RATE_HZ) / 1_000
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
    fun `all chime styles suppress harsh energy above 4 kHz across full zero-padded 16384-point FFT`() {
      val fftSize = 16_384
      val nyquistBin = fftSize / 2

      ResetChimeSound.entries.forEach { sound ->
        val pcm = ResetChimeSynthesizer.synthesize(sound)
        assertTrue(pcm.size <= fftSize, "$sound sample count (${pcm.size}) must fit in $fftSize-point FFT")

        val real = DoubleArray(fftSize)
        val imag = DoubleArray(fftSize)
        var timeDomainEnergy = 0.0
        for (i in pcm.indices) {
          val normalized = pcm[i].toDouble() / Short.MAX_VALUE.toDouble()
          real[i] = normalized
          timeDomainEnergy += normalized * normalized
        }

        radix2Fft(real, imag)

        var totalPower = 0.0
        var highBandPower = 0.0
        for (bin in 0..nyquistBin) {
          val magSq = real[bin] * real[bin] + imag[bin] * imag[bin]
          val binPower =
            if (bin == 0 || bin == nyquistBin) {
              magSq / fftSize.toDouble()
            } else {
              (2.0 * magSq) / fftSize.toDouble()
            }
          totalPower += binPower
          val freqHz = (bin.toDouble() * SAMPLE_RATE_HZ.toDouble()) / fftSize.toDouble()
          if (freqHz in 4_000.0..12_000.0) {
            highBandPower += binPower
          }
        }

        assertEquals(
          timeDomainEnergy,
          totalPower,
          1e-7,
          "$sound Parseval FFT energy ($totalPower) must match time-domain energy ($timeDomainEnergy)",
        )
        assertTrue(
          highBandPower < totalPower * 1e-4,
          "$sound [4_000, 12_000] Hz Parseval energy ($highBandPower) must be < 1e-4 * totalPower ($totalPower)",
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

  private fun sliceRms(
    pcm: ShortArray,
    startInclusive: Int,
    endExclusive: Int,
  ): Double {
    var sumSq = 0.0
    for (i in startInclusive until endExclusive) {
      val v = pcm[i].toDouble() / Short.MAX_VALUE.toDouble()
      sumSq += v * v
    }
    return sqrt(sumSq / (endExclusive - startInclusive).toDouble())
  }

  private fun activeRms(pcm: ShortArray): Double {
    val frameSamples = (10 * SAMPLE_RATE_HZ) / 1_000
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
    val omega = 2.0 * PI * frequencyHz / SAMPLE_RATE_HZ.toDouble()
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

  private fun radix2Fft(
    real: DoubleArray,
    imag: DoubleArray,
  ) {
    val n = real.size
    require(n > 0 && (n and (n - 1)) == 0 && imag.size == n)

    var j = 0
    for (i in 1 until n) {
      var bit = n shr 1
      while (j and bit != 0) {
        j = j xor bit
        bit = bit shr 1
      }
      j = j xor bit
      if (i < j) {
        val tmpRe = real[i]
        real[i] = real[j]
        real[j] = tmpRe
        val tmpIm = imag[i]
        imag[i] = imag[j]
        imag[j] = tmpIm
      }
    }

    var len = 2
    while (len <= n) {
      val halfLen = len shr 1
      val angle = -2.0 * PI / len.toDouble()
      val wLenRe = cos(angle)
      val wLenIm = sin(angle)
      var start = 0
      while (start < n) {
        var wRe = 1.0
        var wIm = 0.0
        for (k in 0 until halfLen) {
          val evenIdx = start + k
          val oddIdx = evenIdx + halfLen
          val uRe = real[evenIdx]
          val uIm = imag[evenIdx]
          val vRe = real[oddIdx] * wRe - imag[oddIdx] * wIm
          val vIm = real[oddIdx] * wIm + imag[oddIdx] * wRe
          real[evenIdx] = uRe + vRe
          imag[evenIdx] = uIm + vIm
          real[oddIdx] = uRe - vRe
          imag[oddIdx] = uIm - vIm
          val nextWRe = wRe * wLenRe - wIm * wLenIm
          val nextWIm = wRe * wLenIm + wIm * wLenRe
          wRe = nextWRe
          wIm = nextWIm
        }
        start += len
      }
      len = len shl 1
    }
  }
}
