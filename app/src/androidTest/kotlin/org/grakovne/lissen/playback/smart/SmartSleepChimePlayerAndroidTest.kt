package org.grakovne.lissen.playback.smart

import android.app.Instrumentation
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.playback.service.LissenMediaSourceFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import android.media.AudioAttributes as AndroidAudioAttributes
import androidx.media3.common.AudioAttributes as Media3AudioAttributes

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SmartSleepChimePlayerAndroidTest {
  @Test
  fun playsAllThreeChimeStylesAndStopsCleanly() {
    val factory = RecordingChimeTrackFactory()
    val chimePlayer = createPlayer(factory)
    val styles = ResetChimeSound.entries
    assertEquals(3, styles.size)

    try {
      styles.forEach { sound ->
        val playLatch = factory.armPlayLatch()
        val releaseLatch = factory.armReleaseLatch()
        chimePlayer.play(sound, 0.35f)
        assertTrue("Timed out waiting for AudioTrack.play() on $sound", playLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        chimePlayer.stop()
        assertTrue("Timed out waiting for AudioTrack.release() on $sound", releaseLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
      }

      assertAllTracksHealthy(factory, chimePlayer, expectedCount = styles.size)
      assertEquals(styles.size, factory.observedVolumes.size)
      factory.observedVolumes.forEach { volume ->
        assertEquals(0.35f, volume, 0.0001f)
      }
    } finally {
      drainActiveTracks(chimePlayer, factory)
    }
  }

  @Test
  fun rapidPlayStopCyclesDoNotExhaustAudioTracks() {
    val factory = RecordingChimeTrackFactory()
    val chimePlayer = createPlayer(factory)
    val styles = ResetChimeSound.entries

    try {
      repeat(45) { cycle ->
        val playLatch = factory.armPlayLatch()
        val releaseLatch = factory.armReleaseLatch()
        chimePlayer.play(styles[cycle % styles.size], 0.35f)
        assertTrue(
          "Timed out waiting for AudioTrack.play() on cycle $cycle",
          playLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        chimePlayer.stop()
        assertTrue(
          "Timed out waiting for AudioTrack.release() on cycle $cycle",
          releaseLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
      }

      assertAllTracksHealthy(factory, chimePlayer, expectedCount = 45)

      val minBytes =
        AudioTrack
          .getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
          ).coerceAtLeast(4096)
      val probe =
        AudioTrack
          .Builder()
          .setAudioAttributes(
            AndroidAudioAttributes
              .Builder()
              .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
              .setContentType(AndroidAudioAttributes.CONTENT_TYPE_SONIFICATION)
              .build(),
          ).setAudioFormat(
            AudioFormat
              .Builder()
              .setSampleRate(SAMPLE_RATE_HZ)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .build(),
          ).setBufferSizeInBytes(minBytes)
          .setTransferMode(AudioTrack.MODE_STATIC)
          .build()
      try {
        assertTrue(
          "Probe AudioTrack failed to initialize after 45 play/stop cycles (state=${probe.state})",
          probe.state != AudioTrack.STATE_UNINITIALIZED,
        )
      } finally {
        probe.release()
      }
    } finally {
      drainActiveTracks(chimePlayer, factory)
    }
  }

  @Test
  fun extremeAndHostileVolumesDoNotCrash() {
    val factory = RecordingChimeTrackFactory()
    val chimePlayer = createPlayer(factory)
    val hostileVolumes =
      listOf(
        0f,
        -5f,
        Float.NaN,
        Float.POSITIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        10f,
      )
    val expectedClampedVolumes =
      listOf(
        SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
        SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
      )

    try {
      hostileVolumes.forEach { volume ->
        val playLatch = factory.armPlayLatch()
        val releaseLatch = factory.armReleaseLatch()
        chimePlayer.play(ResetChimeSound.SOFT_CHIME, volume)
        assertTrue(
          "Timed out waiting for AudioTrack.play() on hostile volume=$volume",
          playLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
        chimePlayer.stop()
        assertTrue(
          "Timed out waiting for AudioTrack.release() on hostile volume=$volume",
          releaseLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
      }

      assertAllTracksHealthy(factory, chimePlayer, expectedCount = hostileVolumes.size)
      assertEquals(hostileVolumes.size, factory.observedVolumes.size)
      factory.observedVolumes.forEachIndexed { index, observed ->
        assertTrue("Observed setVolume($observed) must be finite", observed.isFinite())
        assertTrue(
          "Observed setVolume($observed) must stay within 0.05..1.00",
          observed in SleepTimerSettings.MIN_RESET_CHIME_VOLUME..SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
        )
        assertEquals(expectedClampedVolumes[index], observed, 0.0001f)
      }
    } finally {
      drainActiveTracks(chimePlayer, factory)
    }
  }

  @Test
  fun chimePlaybackDoesNotPauseErrorOrAlterLiveExoPlayerVolume() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val factory = RecordingChimeTrackFactory()
    val chimePlayer = createPlayer(factory)
    val playerError = AtomicReference<PlaybackException?>(null)
    val monitorPause = AtomicBoolean(false)
    val pausedUnexpectedly = AtomicBoolean(false)
    var player: ExoPlayer? = null
    val initialVolume = 0.72f

    try {
      instrumentation.runOnMainSync {
        val created =
          ExoPlayer
            .Builder(context)
            .setAudioAttributes(
              Media3AudioAttributes
                .Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build(),
              true,
            ).setMediaSourceFactory(LissenMediaSourceFactory(DefaultMediaSourceFactory(context)))
            .build()
        created.addListener(
          object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
              playerError.compareAndSet(null, error)
            }

            override fun onPlayWhenReadyChanged(
              playWhenReady: Boolean,
              reason: Int,
            ) {
              if (monitorPause.get() && !playWhenReady) {
                pausedUnexpectedly.set(true)
              }
            }
          },
        )
        created.repeatMode = Player.REPEAT_MODE_ONE
        created.volume = initialVolume
        created.setMediaItem(
          MediaItem
            .Builder()
            .setMediaId("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE")
            .setUri(Uri.parse("$AMBIENT_URI_SCHEME://BROWN_NOISE/1"))
            .build(),
        )
        created.prepare()
        created.playWhenReady = true
        player = created
      }

      val livePlayer = requireNotNull(player)
      awaitReady(instrumentation, livePlayer, playerError)
      monitorPause.set(true)

      val playLatch = factory.armPlayLatch()
      val releaseLatch = factory.armReleaseLatch()
      chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.35f)
      assertTrue(
        "Timed out waiting for concurrent chime AudioTrack.play()",
        playLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
      )
      Thread.sleep(200L)
      assertLivePlayerUndisturbed(
        instrumentation = instrumentation,
        player = livePlayer,
        expectedVolume = initialVolume,
        playerError = playerError,
        pausedUnexpectedly = pausedUnexpectedly,
      )

      chimePlayer.stop()
      assertTrue(
        "Timed out waiting for concurrent chime AudioTrack.release()",
        releaseLatch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
      )
      assertLivePlayerUndisturbed(
        instrumentation = instrumentation,
        player = livePlayer,
        expectedVolume = initialVolume,
        playerError = playerError,
        pausedUnexpectedly = pausedUnexpectedly,
      )

      assertAllTracksHealthy(factory, chimePlayer, expectedCount = 1)
      assertEquals(1, factory.observedVolumes.size)
      assertEquals(0.35f, factory.observedVolumes[0], 0.0001f)
    } finally {
      drainActiveTracks(chimePlayer, factory)
      player?.let { created ->
        instrumentation.runOnMainSync { created.release() }
      }
    }
  }

  private fun createPlayer(factory: RecordingChimeTrackFactory): SmartSleepChimePlayer =
    SmartSleepChimePlayer(
      trackFactory = factory,
      audioDispatcher = Dispatchers.IO.limitedParallelism(1),
    )

  private fun drainActiveTracks(
    chimePlayer: SmartSleepChimePlayer,
    factory: RecordingChimeTrackFactory,
  ) {
    chimePlayer.stop()
    val deadline = System.currentTimeMillis() + 2_000L
    while (factory.live.get() > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(25L)
    }
  }

  private fun assertAllTracksHealthy(
    factory: RecordingChimeTrackFactory,
    chimePlayer: SmartSleepChimePlayer,
    expectedCount: Int,
  ) {
    val created = factory.created.get()
    assertEquals("Expected exact number of created AudioTracks", expectedCount, created)
    assertEquals("Every created AudioTrack must initialize", created, factory.initialized.get())
    assertEquals("Every created AudioTrack must complete a full PCM16 write", created, factory.fullWrites.get())
    assertEquals("Every created AudioTrack must invoke play()", created, factory.played.get())
    assertEquals("Every created AudioTrack must be released", created, factory.released.get())
    assertEquals("SmartSleepChimePlayer.playStartedCount must match played tracks", created, chimePlayer.playStartedCount.get())
    assertEquals("No live AudioTrack handles may leak", 0, factory.live.get())
    assertEquals("No AudioTrack errors may occur", 0, factory.errors.get())
  }

  private fun awaitReady(
    instrumentation: Instrumentation,
    player: ExoPlayer,
    playerError: AtomicReference<PlaybackException?>,
    timeoutMs: Long = 10_000L,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    var state = Player.STATE_IDLE
    var playWhenReady = false
    while (System.currentTimeMillis() < deadline) {
      assertNull("ExoPlayer reported error while preparing procedural ambient media", playerError.get())
      instrumentation.runOnMainSync {
        state = player.playbackState
        playWhenReady = player.playWhenReady
      }
      if (state == Player.STATE_READY && playWhenReady) return
      Thread.sleep(50L)
    }
    assertEquals("Timed out waiting for ExoPlayer STATE_READY (playWhenReady=$playWhenReady)", Player.STATE_READY, state)
    assertTrue("Expected ExoPlayer playWhenReady=true", playWhenReady)
  }

  private fun assertLivePlayerUndisturbed(
    instrumentation: Instrumentation,
    player: ExoPlayer,
    expectedVolume: Float,
    playerError: AtomicReference<PlaybackException?>,
    pausedUnexpectedly: AtomicBoolean,
  ) {
    var playWhenReady = false
    var volume = -1f
    var suppressionReason = -1
    instrumentation.runOnMainSync {
      playWhenReady = player.playWhenReady
      volume = player.volume
      suppressionReason = player.playbackSuppressionReason
    }
    assertNull("Chime playback must not cause an ExoPlayer error", playerError.get())
    assertTrue("Chime playback must not pause ExoPlayer", playWhenReady)
    assertFalse("Chime playback must not momentarily clear playWhenReady", pausedUnexpectedly.get())
    assertEquals(
      "Chime playback must not trigger audio-focus suppression on ExoPlayer",
      Player.PLAYBACK_SUPPRESSION_REASON_NONE,
      suppressionReason,
    )
    assertEquals("Chime playback must not alter ExoPlayer.volume", expectedVolume, volume, 0.0001f)
  }

  private class RecordingChimeTrackFactory : ChimeTrackFactory {
    val created = AtomicInteger(0)
    val initialized = AtomicInteger(0)
    val fullWrites = AtomicInteger(0)
    val played = AtomicInteger(0)
    val released = AtomicInteger(0)
    val live = AtomicInteger(0)
    val errors = AtomicInteger(0)
    val observedVolumes = CopyOnWriteArrayList<Float>()

    @Volatile
    private var playLatch: CountDownLatch? = null

    @Volatile
    private var releaseLatch: CountDownLatch? = null

    fun armPlayLatch(): CountDownLatch = CountDownLatch(1).also { playLatch = it }

    fun armReleaseLatch(): CountDownLatch = CountDownLatch(1).also { releaseLatch = it }

    override fun minBufferSizeBytes(): Int =
      try {
        AndroidChimeTrackFactory.minBufferSizeBytes()
      } catch (e: Exception) {
        errors.incrementAndGet()
        throw e
      }

    override fun create(bufferSizeBytes: Int): ChimeTrackHandle =
      try {
        val delegate = AndroidChimeTrackFactory.create(bufferSizeBytes)
        created.incrementAndGet()
        live.incrementAndGet()
        RecordingHandle(delegate)
      } catch (e: Exception) {
        errors.incrementAndGet()
        throw e
      }

    private inner class RecordingHandle(
      private val delegate: ChimeTrackHandle,
    ) : ChimeTrackHandle {
      private val initializedRecorded = AtomicBoolean(false)
      private val releasedRecorded = AtomicBoolean(false)
      private var hasPlayed = false

      override val isInitialized: Boolean
        get() =
          try {
            val ready = delegate.isInitialized
            if (ready && initializedRecorded.compareAndSet(false, true)) {
              initialized.incrementAndGet()
            }
            ready
          } catch (e: Exception) {
            errors.incrementAndGet()
            throw e
          }

      override fun write(pcm: ShortArray): Int =
        try {
          val written = delegate.write(pcm)
          if (written == pcm.size) {
            fullWrites.incrementAndGet()
          } else {
            errors.incrementAndGet()
          }
          written
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }

      override fun setVolume(volume: Float) {
        try {
          delegate.setVolume(volume)
          if (!hasPlayed) {
            observedVolumes.add(volume)
          }
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }
      }

      override fun play() {
        try {
          delegate.play()
          hasPlayed = true
          played.incrementAndGet()
          playLatch?.countDown()
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }
      }

      override fun pause() {
        try {
          delegate.pause()
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }
      }

      override fun flush() {
        try {
          delegate.flush()
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }
      }

      override fun stop() {
        try {
          delegate.stop()
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        }
      }

      override fun release() {
        try {
          delegate.release()
        } catch (e: Exception) {
          errors.incrementAndGet()
          throw e
        } finally {
          if (releasedRecorded.compareAndSet(false, true)) {
            live.decrementAndGet()
            released.incrementAndGet()
            releaseLatch?.countDown()
          }
        }
      }
    }
  }

  private companion object {
    const val LATCH_TIMEOUT_SECONDS = 5L
  }
}
