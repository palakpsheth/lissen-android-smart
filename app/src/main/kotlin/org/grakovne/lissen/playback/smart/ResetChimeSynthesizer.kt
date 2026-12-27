package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.ResetChimeSound
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

const val CHIME_SAMPLE_RATE_HZ = SAMPLE_RATE_HZ

/**
 * Pure-Kotlin procedural PCM16 synthesizer for quiet bedtime timer-reset confirmation chimes.
 *
 * All waveforms are synthesized deterministically at [CHIME_SAMPLE_RATE_HZ] (`24 kHz` mono) with
 * raised-cosine attacks, smooth cosine releases (never hard-truncated), matched bedtime active RMS,
 * `<= -6 dBFS` peak headroom, and negligible energy above `4 kHz`.
 */
object ResetChimeSynthesizer {
  private const val MILLIS_PER_SECOND = 1_000

  private const val SOFT_CHIME_DURATION_MS = 340L
  private const val WARM_BELL_DURATION_MS = 360L
  private const val WOOD_TAP_DURATION_MS = 220L

  private const val SOFT_CHIME_GAIN = 0.555
  private const val WARM_BELL_GAIN = 0.695
  private const val WOOD_TAP_GAIN = 0.535

  fun durationMs(sound: ResetChimeSound): Long =
    when (sound) {
      ResetChimeSound.SOFT_CHIME -> SOFT_CHIME_DURATION_MS
      ResetChimeSound.WARM_BELL -> WARM_BELL_DURATION_MS
      ResetChimeSound.WOOD_TAP -> WOOD_TAP_DURATION_MS
    }

  fun synthesize(sound: ResetChimeSound): ShortArray =
    when (sound) {
      ResetChimeSound.SOFT_CHIME -> synthesizeSoftChime()
      ResetChimeSound.WARM_BELL -> synthesizeWarmBell()
      ResetChimeSound.WOOD_TAP -> synthesizeWoodTap()
    }

  /**
   * Warm two-note ascending fourth (`340 ms`, `8160` samples):
   * - Note 1 (`0..180 ms`): G4 (`392.0 Hz`, `0.82`) + soft G5 (`784.0 Hz`, `0.15`, faster decay),
   *   `12 ms` raised-cosine attack, `tau = 75 ms` decay, `25 ms` smooth cosine release before `180 ms`.
   * - Note 2 (`115..340 ms`): C5 (`523.25 Hz`, `0.85`) + soft C6 (`1046.5 Hz`, `0.12`, faster decay),
   *   `14 ms` raised-cosine attack, `tau = 95 ms` decay, `25 ms` final cosine taper.
   */
  private fun synthesizeSoftChime(): ShortArray {
    val totalSamples = msToSamples(SOFT_CHIME_DURATION_MS.toInt())
    val mix = DoubleArray(totalSamples)

    val note1Samples = msToSamples(180)
    val note1Attack = msToSamples(12)
    val note1Release = msToSamples(25)
    for (k in 0 until note1Samples) {
      val t = k.toDouble() / CHIME_SAMPLE_RATE_HZ.toDouble()
      val env = raisedCosineEnvelope(k, note1Samples, note1Attack, note1Release)
      val voice =
        0.82 * exp(-t / 0.075) * sin(2.0 * PI * 392.0 * t) +
          0.15 * exp(-t / 0.040) * sin(2.0 * PI * 784.0 * t)
      mix[k] += env * voice
    }

    val note2Start = msToSamples(115)
    val note2Samples = totalSamples - note2Start
    val note2Attack = msToSamples(14)
    val note2Taper = msToSamples(25)
    for (k in 0 until note2Samples) {
      val t = k.toDouble() / CHIME_SAMPLE_RATE_HZ.toDouble()
      val env = raisedCosineEnvelope(k, note2Samples, note2Attack, note2Taper)
      val voice =
        0.85 * exp(-t / 0.095) * sin(2.0 * PI * 523.25 * t) +
          0.12 * exp(-t / 0.050) * sin(2.0 * PI * 1046.5 * t)
      mix[note2Start + k] += env * voice
    }

    return quantizePcm16(mix, SOFT_CHIME_GAIN)
  }

  /**
   * Single muted bell / singing bowl (`360 ms`, `8640` samples):
   * A4 (`440.0 Hz`, `0.78`, `tau = 115 ms`) + muted A5 (`880.0 Hz`, `0.16`, faster decay) +
   * subtle E6 (`1318.5 Hz`, `0.06`, very fast decay), `16 ms` raised-cosine attack, `30 ms` final taper.
   */
  private fun synthesizeWarmBell(): ShortArray {
    val totalSamples = msToSamples(WARM_BELL_DURATION_MS.toInt())
    val attackSamples = msToSamples(16)
    val taperSamples = msToSamples(30)
    val mix = DoubleArray(totalSamples)

    for (k in 0 until totalSamples) {
      val t = k.toDouble() / CHIME_SAMPLE_RATE_HZ.toDouble()
      val env = raisedCosineEnvelope(k, totalSamples, attackSamples, taperSamples)
      val voice =
        0.78 * exp(-t / 0.115) * sin(2.0 * PI * 440.0 * t) +
          0.16 * exp(-t / 0.065) * sin(2.0 * PI * 880.0 * t) +
          0.06 * exp(-t / 0.035) * sin(2.0 * PI * 1318.5 * t)
      mix[k] = env * voice
    }

    return quantizePcm16(mix, WARM_BELL_GAIN)
  }

  /**
   * Soft double wooden marimba pulse (`220 ms`, `5280` samples):
   * - Pulse 1 (`0..95 ms`): E4 (`330.0 Hz`) + short woody transient (`1320.0 Hz`, `0.12`, `tau = 7 ms`),
   *   `4 ms` raised-cosine attack, `tau = 24 ms` decay, `15 ms` smooth cosine release before `95 ms`.
   * - Pulse 2 (`95..220 ms`): A4 (`440.0 Hz`) + short woody transient (`1760.0 Hz`, `0.10`, `tau = 7 ms`),
   *   `4 ms` raised-cosine attack, `tau = 32 ms` decay, `15 ms` final cosine taper.
   */
  private fun synthesizeWoodTap(): ShortArray {
    val totalSamples = msToSamples(WOOD_TAP_DURATION_MS.toInt())
    val mix = DoubleArray(totalSamples)

    val pulse1Samples = msToSamples(95)
    val pulseAttack = msToSamples(4)
    val pulseRelease = msToSamples(15)
    for (k in 0 until pulse1Samples) {
      val t = k.toDouble() / CHIME_SAMPLE_RATE_HZ.toDouble()
      val env = raisedCosineEnvelope(k, pulse1Samples, pulseAttack, pulseRelease)
      val voice =
        exp(-t / 0.024) * sin(2.0 * PI * 330.0 * t) +
          0.12 * exp(-t / 0.007) * sin(2.0 * PI * 1320.0 * t)
      mix[k] += env * voice
    }

    val pulse2Start = pulse1Samples
    val pulse2Samples = totalSamples - pulse2Start
    for (k in 0 until pulse2Samples) {
      val t = k.toDouble() / CHIME_SAMPLE_RATE_HZ.toDouble()
      val env = raisedCosineEnvelope(k, pulse2Samples, pulseAttack, pulseRelease)
      val voice =
        exp(-t / 0.032) * sin(2.0 * PI * 440.0 * t) +
          0.10 * exp(-t / 0.007) * sin(2.0 * PI * 1760.0 * t)
      mix[pulse2Start + k] += env * voice
    }

    return quantizePcm16(mix, WOOD_TAP_GAIN)
  }

  private fun raisedCosineEnvelope(
    localSample: Int,
    totalSamples: Int,
    attackSamples: Int,
    taperSamples: Int,
  ): Double {
    if (totalSamples <= 1 || localSample < 0 || localSample >= totalSamples) {
      return 0.0
    }

    val attackGain =
      if (attackSamples > 0 && localSample < attackSamples) {
        0.5 * (1.0 - cos(PI * localSample.toDouble() / attackSamples.toDouble()))
      } else {
        1.0
      }

    val taperStart = totalSamples - taperSamples
    val taperGain =
      if (taperSamples > 0 && localSample >= taperStart) {
        if (taperSamples <= 1) {
          0.0
        } else {
          val taperOffset = localSample - taperStart
          0.5 * (1.0 + cos(PI * taperOffset.toDouble() / (taperSamples - 1).toDouble()))
        }
      } else {
        1.0
      }

    return attackGain * taperGain
  }

  private fun quantizePcm16(
    samples: DoubleArray,
    gain: Double,
  ): ShortArray {
    val pcm = ShortArray(samples.size)
    for (i in samples.indices) {
      val scaled = (samples[i] * gain).coerceIn(-1.0, 1.0) * Short.MAX_VALUE.toDouble()
      pcm[i] = scaled.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    return pcm
  }

  private fun msToSamples(durationMs: Int): Int = (durationMs * CHIME_SAMPLE_RATE_HZ) / MILLIS_PER_SECOND
}
