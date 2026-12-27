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
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.playback.service.LissenMediaSourceFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.media.AudioAttributes as AndroidAudioAttributes
import androidx.media3.common.AudioAttributes as Media3AudioAttributes

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class SmartSleepChimePlayerAndroidTest {
  @Test
  fun playsAllThreeChimeStylesAndStopsCleanly() {
    val chimePlayer = SmartSleepChimePlayer()
    val styles = ResetChimeSound.entries
    assertEquals(3, styles.size)

    try {
      styles.forEach { sound ->
        chimePlayer.play(sound, 0.35f)
        Thread.sleep(150L)
        chimePlayer.stop()
        Thread.sleep(100L)
      }
    } finally {
      chimePlayer.stop()
      Thread.sleep(150L)
    }
  }

  @Test
  fun rapidPlayStopCyclesDoNotExhaustAudioTracks() {
    val chimePlayer = SmartSleepChimePlayer()
    val styles = ResetChimeSound.entries

    try {
      repeat(45) { cycle ->
        chimePlayer.play(styles[cycle % styles.size], 0.35f)
        Thread.sleep(40L)
        chimePlayer.stop()
        Thread.sleep(20L)
      }
      chimePlayer.stop()
      Thread.sleep(250L)

      val minBytes =
        AudioTrack
          .getMinBufferSize(
            CHIME_SAMPLE_RATE_HZ,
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
              .setSampleRate(CHIME_SAMPLE_RATE_HZ)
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
      chimePlayer.stop()
      Thread.sleep(150L)
    }
  }

  @Test
  fun extremeAndHostileVolumesDoNotCrash() {
    val chimePlayer = SmartSleepChimePlayer()
    val hostileVolumes =
      listOf(
        0f,
        -5f,
        Float.NaN,
        Float.POSITIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        10f,
      )

    try {
      hostileVolumes.forEach { volume ->
        chimePlayer.play(ResetChimeSound.SOFT_CHIME, volume)
        Thread.sleep(100L)
        chimePlayer.stop()
        Thread.sleep(50L)
      }
    } finally {
      chimePlayer.stop()
      Thread.sleep(150L)
    }
  }

  @Test
  fun chimePlaybackDoesNotPauseErrorOrAlterLiveExoPlayerVolume() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val chimePlayer = SmartSleepChimePlayer()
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

      chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.35f)
      Thread.sleep(200L)
      assertLivePlayerUndisturbed(
        instrumentation = instrumentation,
        player = livePlayer,
        expectedVolume = initialVolume,
        playerError = playerError,
        pausedUnexpectedly = pausedUnexpectedly,
      )

      chimePlayer.stop()
      Thread.sleep(150L)
      assertLivePlayerUndisturbed(
        instrumentation = instrumentation,
        player = livePlayer,
        expectedVolume = initialVolume,
        playerError = playerError,
        pausedUnexpectedly = pausedUnexpectedly,
      )
    } finally {
      chimePlayer.stop()
      Thread.sleep(150L)
      player?.let { created ->
        instrumentation.runOnMainSync { created.release() }
      }
    }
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
}
