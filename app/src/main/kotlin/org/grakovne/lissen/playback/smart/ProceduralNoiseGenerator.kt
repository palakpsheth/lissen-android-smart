package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AmbientSoundMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

const val AMBIENT_MEDIA_ID_PREFIX = "lissen_smart_ambient:"
const val AMBIENT_URI_SCHEME = "lissen-ambient"
const val SAMPLE_RATE_HZ = 24_000
const val CHANNELS = 1
const val BITS_PER_SAMPLE = 16

private const val BYTES_PER_SAMPLE = CHANNELS * (BITS_PER_SAMPLE / 8)
private const val BYTES_PER_SECOND = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE
private const val RIFF_FIXED_OVERHEAD_BYTES = 36L
private const val MAX_AMBIENT_DURATION_SECONDS = ((Int.MAX_VALUE.toLong() - RIFF_FIXED_OVERHEAD_BYTES) / BYTES_PER_SECOND).toInt()

/**
 * Parses `lissen-ambient://<MODE>/<durationSeconds>` in pure Kotlin without `android.net.Uri`.
 */
fun parseAmbientUri(uriString: String): Pair<AmbientSoundMode, Int> {
  val prefix = "$AMBIENT_URI_SCHEME://"
  require(uriString.startsWith(prefix)) {
    "Unsupported ambient URI scheme: $uriString"
  }

  val remainder = uriString.removePrefix(prefix)
  val parts = remainder.split('/')
  require(parts.size == 2) {
    "Ambient URI must match $AMBIENT_URI_SCHEME://<MODE>/<durationSeconds>: $uriString"
  }

  val mode =
    AmbientSoundMode.entries.firstOrNull { it.name.equals(parts[0], ignoreCase = true) }
      ?: throw IllegalArgumentException("Unknown ambient sound mode '${parts[0]}' in URI: $uriString")

  val durationSeconds =
    parts[1].toIntOrNull()?.takeIf { it in 1..MAX_AMBIENT_DURATION_SECONDS }
      ?: throw IllegalArgumentException("Invalid ambient duration '${parts[1]}' in URI: $uriString")

  return mode to durationSeconds
}

/**
 * Deterministic, O(1)-seekable procedural ambient PCM16 audio generator.
 *
 * Synthesizes 4096-sample blocks seeded via SplitMix64 + xorshift64*, with filter warm-up and
 * equal-power overlap crossfade across adjacent blocks so arbitrary seeking is both bit-identical
 * to sequential playback and free of block-boundary clicks.
 */
class ProceduralNoiseGenerator(
  private val seed: Long = DEFAULT_SEED,
) {
  private var cachedMode: AmbientSoundMode? = null
  private var cachedBlockIndex: Long = -1L
  private val cachedBody = DoubleArray(BLOCK_SAMPLES)
  private val cachedTail = DoubleArray(CROSSFADE_SAMPLES)
  private val scratchPrevTail = DoubleArray(CROSSFADE_SAMPLES)

  fun fillPcm16(
    mode: AmbientSoundMode,
    buffer: ShortArray,
    startSampleIndex: Long,
    totalSamples: Long,
  ) {
    fillPcm16(
      mode = mode,
      buffer = buffer,
      offset = 0,
      count = buffer.size,
      startSampleIndex = startSampleIndex,
      totalSamples = totalSamples,
    )
  }

  internal fun fillPcm16(
    mode: AmbientSoundMode,
    buffer: ShortArray,
    offset: Int,
    count: Int,
    startSampleIndex: Long,
    totalSamples: Long,
  ) {
    if (count <= 0) return

    if (mode == AmbientSoundMode.OFF || totalSamples <= 0L) {
      buffer.fill(0, offset, offset + count)
      return
    }

    var written = 0
    while (written < count) {
      val sampleIndex = startSampleIndex + written
      if (sampleIndex < 0L || sampleIndex >= totalSamples) {
        buffer[offset + written] = 0
        written++
        continue
      }

      val blockIndex = sampleIndex / BLOCK_SAMPLES
      val offsetInBlock = (sampleIndex % BLOCK_SAMPLES).toInt()
      val block = getOrSynthesizeBlock(mode, blockIndex)
      val remainingInBlock = BLOCK_SAMPLES - offsetInBlock
      val remainingBeforeEof = (totalSamples - sampleIndex).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
      val runCount = minOf(count - written, remainingInBlock, remainingBeforeEof)

      for (i in 0 until runCount) {
        val absoluteIndex = sampleIndex + i
        val gain = envelopeGain(absoluteIndex, totalSamples)
        val scaled = (block[offsetInBlock + i] * gain * Short.MAX_VALUE.toDouble()).roundToInt()
        buffer[offset + written + i] = scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
      }
      written += runCount
    }
  }

  private fun getOrSynthesizeBlock(
    mode: AmbientSoundMode,
    blockIndex: Long,
  ): DoubleArray {
    if (cachedMode == mode && cachedBlockIndex == blockIndex) {
      return cachedBody
    }

    val hasPrevTail =
      if (blockIndex == 0L) {
        false
      } else if (cachedMode == mode && cachedBlockIndex == blockIndex - 1L) {
        System.arraycopy(cachedTail, 0, scratchPrevTail, 0, CROSSFADE_SAMPLES)
        true
      } else {
        synthesizeRawBlock(mode, blockIndex - 1L, bodyOut = null, tailOut = scratchPrevTail)
        true
      }

    synthesizeRawBlock(mode, blockIndex, bodyOut = cachedBody, tailOut = cachedTail)

    if (hasPrevTail) {
      for (i in 0 until CROSSFADE_SAMPLES) {
        cachedBody[i] = scratchPrevTail[i] * CROSSFADE_OUT[i] + cachedBody[i] * CROSSFADE_IN[i]
      }
    }

    cachedMode = mode
    cachedBlockIndex = blockIndex
    return cachedBody
  }

  private fun synthesizeRawBlock(
    mode: AmbientSoundMode,
    blockIndex: Long,
    bodyOut: DoubleArray?,
    tailOut: DoubleArray,
  ) {
    val blockSeed = splitMix64(seed xor (mode.ordinal.toLong() * MODE_MIX) xor (blockIndex * BLOCK_MIX))
    val rng = XorShift64Star(blockSeed)
    val totalSteps = WARMUP_SAMPLES + BLOCK_SAMPLES + CROSSFADE_SAMPLES

    when (mode) {
      AmbientSoundMode.BROWN_NOISE -> {
        var brown = 0.0
        var lp = 0.0
        var prevLp = 0.0
        var dc = 0.0

        for (step in 0 until totalSteps) {
          val white = rng.nextSignedDouble()
          brown = 0.985 * brown + 0.065 * white
          lp = 0.65 * lp + 0.35 * brown
          dc = lp - prevLp + 0.995 * dc
          prevLp = lp

          val emittedIndex = step - WARMUP_SAMPLES
          if (emittedIndex >= 0) {
            val sample = tanh(dc * 1.15)
            if (emittedIndex < BLOCK_SAMPLES) {
              bodyOut?.set(emittedIndex, sample)
            } else {
              tailOut[emittedIndex - BLOCK_SAMPLES] = sample
            }
          }
        }
      }

      AmbientSoundMode.SOFT_RAIN -> {
        var b0 = 0.0
        var b1 = 0.0
        var b2 = 0.0
        var rainLp = 0.0
        var swell = 0.0
        var dropEnv = 0.0
        var dropLp = 0.0
        var prevCombined = 0.0
        var dc = 0.0

        for (step in 0 until totalSteps) {
          val white = rng.nextSignedDouble()
          b0 = 0.99765 * b0 + white * 0.0990460
          b1 = 0.96300 * b1 + white * 0.2965164
          b2 = 0.57000 * b2 + white * 1.0526913
          val pink = (b0 + b1 + b2 + white * 0.1848) * 0.11
          rainLp = 0.45 * rainLp + 0.55 * pink

          swell = 0.9992 * swell + 0.0008 * rng.nextSignedDouble()
          val bedGain = (1.0 + swell * 4.0).coerceIn(0.82, 1.18)

          dropEnv *= 0.992
          if (rng.nextUnitDouble() < 0.0012) {
            dropEnv = (dropEnv + 0.12 + rng.nextUnitDouble() * 0.22).coerceAtMost(0.45)
          }
          dropLp = 0.55 * dropLp + 0.45 * rng.nextSignedDouble()

          val combined = rainLp * bedGain + dropLp * dropEnv * 0.35
          dc = combined - prevCombined + 0.995 * dc
          prevCombined = combined

          val emittedIndex = step - WARMUP_SAMPLES
          if (emittedIndex >= 0) {
            val sample = tanh(dc)
            if (emittedIndex < BLOCK_SAMPLES) {
              bodyOut?.set(emittedIndex, sample)
            } else {
              tailOut[emittedIndex - BLOCK_SAMPLES] = sample
            }
          }
        }
      }

      AmbientSoundMode.OFF -> {
        bodyOut?.fill(0.0)
        tailOut.fill(0.0)
      }
    }
  }

  private fun envelopeGain(
    sampleIndex: Long,
    totalSamples: Long,
  ): Double {
    if (totalSamples <= 1L || sampleIndex < 0L || sampleIndex >= totalSamples) return 0.0

    val fadeInSamples = minOf(FADE_IN_MAX_SAMPLES, totalSamples / 4L)
    val fadeInGain =
      if (fadeInSamples > 0L && sampleIndex < fadeInSamples) {
        val progress = sampleIndex.toDouble() / fadeInSamples.toDouble()
        0.5 * (1.0 - cos(PI * progress))
      } else {
        1.0
      }

    val availableAfterFadeIn = (totalSamples - fadeInSamples).coerceAtLeast(1L)
    val taperSamples = minOf(TAPER_MAX_SAMPLES, availableAfterFadeIn)
    val taperStart = totalSamples - taperSamples
    val taperGain =
      if (sampleIndex >= taperStart) {
        if (taperSamples <= 1L) {
          0.0
        } else {
          val progress = (sampleIndex - taperStart).toDouble() / (taperSamples - 1L).toDouble()
          0.5 * (1.0 + cos(PI * progress))
        }
      } else {
        1.0
      }

    return fadeInGain * taperGain
  }

  private class XorShift64Star(
    initialSeed: Long,
  ) {
    private var state: Long = if (initialSeed != 0L) initialSeed else FALLBACK_NON_ZERO_STATE

    fun nextLong(): Long {
      var x = state
      x = x xor (x ushr 12)
      x = x xor (x shl 25)
      x = x xor (x ushr 27)
      state = x
      return x * XORSHIFT_MULTIPLIER
    }

    fun nextUnitDouble(): Double = (nextLong() ushr 11) * UNIT_DOUBLE_SCALE

    fun nextSignedDouble(): Double = nextUnitDouble() * 2.0 - 1.0
  }

  private companion object {
    private const val DEFAULT_SEED = 0x5EED_CAFE_1234L
    private const val BLOCK_SAMPLES = 4096
    private const val CROSSFADE_SAMPLES = 256
    private const val WARMUP_SAMPLES = 1024
    private const val FADE_IN_MAX_SAMPLES = 2L * SAMPLE_RATE_HZ
    private const val TAPER_MAX_SAMPLES = 30L * SAMPLE_RATE_HZ

    private const val MODE_MIX = 0x9E37_79B9_7F4A_7C15uL.toLong()
    private const val BLOCK_MIX = 0xBF58_476D_1CE4_E5B9uL.toLong()
    private const val SPLITMIX_ADD = 0x9E37_79B9_7F4A_7C15uL.toLong()
    private const val SPLITMIX_MUL_1 = 0xBF58_476D_1CE4_E5B9uL.toLong()
    private const val SPLITMIX_MUL_2 = 0x94D0_49BB_1331_11EBuL.toLong()
    private const val XORSHIFT_MULTIPLIER = 0x2545_F491_4F6C_DD1DL
    private const val FALLBACK_NON_ZERO_STATE = 0xD1B5_4A32_D192_ED03uL.toLong()
    private const val UNIT_DOUBLE_SCALE = 1.0 / (1L shl 53)

    private val CROSSFADE_IN =
      DoubleArray(CROSSFADE_SAMPLES) { i ->
        val t = (i + 0.5) / CROSSFADE_SAMPLES.toDouble()
        sin(PI * 0.5 * t)
      }

    private val CROSSFADE_OUT =
      DoubleArray(CROSSFADE_SAMPLES) { i ->
        val t = (i + 0.5) / CROSSFADE_SAMPLES.toDouble()
        cos(PI * 0.5 * t)
      }

    private fun splitMix64(x: Long): Long {
      var z = x + SPLITMIX_ADD
      z = (z xor (z ushr 30)) * SPLITMIX_MUL_1
      z = (z xor (z ushr 27)) * SPLITMIX_MUL_2
      return z xor (z ushr 31)
    }
  }
}
