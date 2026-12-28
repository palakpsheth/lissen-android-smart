package org.grakovne.lissen.playback.smart

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

internal interface ChimeTrackHandle {
  val isInitialized: Boolean

  fun write(pcm: ShortArray): Int

  fun setVolume(volume: Float)

  fun play()

  fun pause()

  fun flush()

  fun stop()

  fun release()
}

internal interface ChimeTrackFactory {
  fun minBufferSizeBytes(): Int

  fun create(bufferSizeBytes: Int): ChimeTrackHandle
}

/**
 * Plays short procedural reset chimes on the Android media stream (`USAGE_MEDIA` +
 * `CONTENT_TYPE_SONIFICATION`) without requesting `AudioFocus` or touching `ExoPlayer.volume`.
 *
 * All [ChimeTrackHandle] mutations and active-track state are strictly confined to a single-thread
 * [CoroutineDispatcher] (`Dispatchers.IO.limitedParallelism(1)`), coordinated across threads solely
 * through an atomic generation counter so rapid back-to-back plays or immediate [stop] calls never
 * race or leak native `AudioTrack` handles.
 */
@Singleton
class SmartSleepChimePlayer
  internal constructor(
    private val trackFactory: ChimeTrackFactory,
    audioDispatcher: CoroutineDispatcher,
    private val cleanupGraceMs: Long = DEFAULT_CLEANUP_GRACE_MS,
  ) {
    @Inject
    constructor() : this(
      trackFactory = AndroidChimeTrackFactory,
      audioDispatcher = Dispatchers.IO.limitedParallelism(1),
    )

    private val scope = CoroutineScope(SupervisorJob() + audioDispatcher)
    private val generation = AtomicLong(0L)
    private val synthesizedCache = ConcurrentHashMap<ResetChimeSound, ShortArray>()

    internal val playStartedCount = AtomicInteger(0)

    // Strictly confined to audioDispatcher.
    private var activeTrack: ChimeTrackHandle? = null
    private var cleanupJob: Job? = null

    fun play(
      sound: ResetChimeSound,
      volume: Float,
    ): Long {
      val safeVolume = SleepTimerSettings.clampResetChimeVolume(volume)
      val expectedGen = generation.incrementAndGet()
      scope.launch {
        playInternal(
          sound = sound,
          safeVolume = safeVolume,
          expectedGen = expectedGen,
        )
      }
      return expectedGen
    }

    fun stop() {
      val stopGen = generation.incrementAndGet()
      scope.launch {
        if (generation.get() == stopGen) {
          stopAndReleaseActive(muteBeforeStop = true)
        }
      }
    }

    fun stopIfCurrent(token: Long) {
      if (token <= 0L) return
      if (generation.compareAndSet(token, token + 1L)) {
        val stopGen = token + 1L
        scope.launch {
          if (generation.get() == stopGen) {
            stopAndReleaseActive(muteBeforeStop = true)
          }
        }
      }
    }

    private fun playInternal(
      sound: ResetChimeSound,
      safeVolume: Float,
      expectedGen: Long,
    ) {
      if (generation.get() != expectedGen) return
      stopAndReleaseActive(muteBeforeStop = true)

      val buffer: ShortArray
      val track: ChimeTrackHandle
      try {
        buffer = buildPaddedBuffer(sound)
        track = trackFactory.create(buffer.size * BYTES_PER_PCM16_SAMPLE)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w(e, "Failed to create reset chime AudioTrack for %s", sound)
        return
      }

      val initialized =
        runCatching { track.isInitialized }
          .onFailure { Timber.w(it, "Failed checking reset chime AudioTrack state") }
          .getOrDefault(false)
      if (!initialized) {
        runQuietly { track.release() }
        return
      }

      if (generation.get() != expectedGen) {
        runQuietly { track.release() }
        return
      }

      val written =
        runCatching { track.write(buffer) }
          .onFailure { Timber.w(it, "Failed writing reset chime PCM16 buffer") }
          .getOrDefault(-1)
      if (written < buffer.size) {
        runQuietly { track.release() }
        return
      }

      if (generation.get() != expectedGen) {
        runQuietly { track.release() }
        return
      }

      try {
        track.setVolume(safeVolume)
        track.play()
      } catch (e: Exception) {
        Timber.w(e, "Failed starting reset chime AudioTrack")
        runQuietly { track.release() }
        return
      }

      playStartedCount.incrementAndGet()
      activeTrack = track
      val paddedDurationMs = (buffer.size.toLong() * MILLIS_PER_SECOND) / SAMPLE_RATE_HZ
      cleanupJob =
        scope.launch {
          delay(paddedDurationMs + cleanupGraceMs)
          if (generation.get() == expectedGen) {
            stopAndReleaseActive(muteBeforeStop = false)
          }
        }
    }

    private fun stopAndReleaseActive(muteBeforeStop: Boolean) {
      cleanupJob?.cancel()
      cleanupJob = null
      val track = activeTrack ?: return
      activeTrack = null
      try {
        if (runCatching { track.isInitialized }.getOrDefault(false)) {
          if (muteBeforeStop) {
            runQuietly { track.setVolume(0f) }
          }
          runQuietly { track.pause() }
          runQuietly { track.flush() }
          runQuietly { track.stop() }
        }
      } finally {
        runQuietly { track.release() }
      }
    }

    private inline fun runQuietly(block: () -> Unit) {
      try {
        block()
      } catch (_: Exception) {
        // Best-effort AudioTrack teardown; ignore HAL state errors on stop/release.
      }
    }

    private fun buildPaddedBuffer(sound: ResetChimeSound): ShortArray {
      val pcm =
        synthesizedCache.computeIfAbsent(sound) { key ->
          ResetChimeSynthesizer.synthesize(key)
        }
      val rawBytes = (LEADING_SILENCE_SAMPLES + pcm.size + TRAILING_SILENCE_SAMPLES) * BYTES_PER_PCM16_SAMPLE
      val minBytes = trackFactory.minBufferSizeBytes().coerceAtLeast(0)
      val alignedBytes = (maxOf(rawBytes, minBytes) + 1) and 1.inv()
      val padded = ShortArray(alignedBytes / BYTES_PER_PCM16_SAMPLE)
      pcm.copyInto(
        destination = padded,
        destinationOffset = LEADING_SILENCE_SAMPLES,
      )
      return padded
    }

    internal companion object {
      private const val BYTES_PER_PCM16_SAMPLE = 2
      private const val MILLIS_PER_SECOND = 1_000L

      internal const val LEADING_SILENCE_MS = 18
      internal const val TRAILING_SILENCE_MS = 40
      internal const val LEADING_SILENCE_SAMPLES = (LEADING_SILENCE_MS * SAMPLE_RATE_HZ) / 1_000
      internal const val TRAILING_SILENCE_SAMPLES = (TRAILING_SILENCE_MS * SAMPLE_RATE_HZ) / 1_000
      internal const val DEFAULT_CLEANUP_GRACE_MS = 1_000L
    }
  }

internal object AndroidChimeTrackFactory : ChimeTrackFactory {
  override fun minBufferSizeBytes(): Int =
    AudioTrack.getMinBufferSize(
      SAMPLE_RATE_HZ,
      AudioFormat.CHANNEL_OUT_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    )

  override fun create(bufferSizeBytes: Int): ChimeTrackHandle {
    val attributes =
      AudioAttributes
        .Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    val format =
      AudioFormat
        .Builder()
        .setSampleRate(SAMPLE_RATE_HZ)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()

    val audioTrack =
      AudioTrack
        .Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(format)
        .setBufferSizeInBytes(bufferSizeBytes)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()

    return AndroidChimeTrackHandle(audioTrack)
  }
}

private class AndroidChimeTrackHandle(
  private val audioTrack: AudioTrack,
) : ChimeTrackHandle {
  /**
   * `MODE_STATIC` tracks start in [AudioTrack.STATE_NO_STATIC_DATA] before [write] and transition
   * to [AudioTrack.STATE_INITIALIZED] once static PCM data is loaded; native allocation failure or
   * [release] leaves [AudioTrack.STATE_UNINITIALIZED].
   */
  override val isInitialized: Boolean
    get() = audioTrack.state != AudioTrack.STATE_UNINITIALIZED

  override fun write(pcm: ShortArray): Int = audioTrack.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)

  override fun setVolume(volume: Float) {
    audioTrack.setVolume(volume)
  }

  override fun play() {
    audioTrack.play()
  }

  override fun pause() {
    audioTrack.pause()
  }

  override fun flush() {
    audioTrack.flush()
  }

  override fun stop() {
    audioTrack.stop()
  }

  override fun release() {
    audioTrack.release()
  }
}
