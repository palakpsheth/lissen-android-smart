package org.grakovne.lissen.playback.smart

import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.every
import io.mockk.mockk
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.service.LissenMediaSourceFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class AmbientTailVolumeAndroidTest {
  @Test
  fun ambientTailStartsSilentAndRampsToItsConfiguredVolume() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val preferences = mockk<PlaybackPreferences>(relaxed = true) { every { getPlaybackSpeed() } returns 1f }
    val activator = mockk<DefaultTimerActivator>(relaxed = true)
    val bus = PlaybackEventBus()
    var player: ExoPlayer? = null

    try {
      instrumentation.runOnMainSync {
        val created = ExoPlayer.Builder(context, LissenMediaSourceFactory(DefaultMediaSourceFactory(context))).build()
        player = created
        AmbientTailController(context, created, activator, bus, preferences).startAmbientTail(
          mode = AmbientSoundMode.BROWN_NOISE,
          durationMinutes = 1,
          volume = 0.5f,
          restoreItems = emptyList(),
          restoreIndex = 0,
          restorePositionMs = 0L,
          originalVolume = 1f,
        )

        // BEFORE the fix this was already 0.5f: the tail slammed on at full volume.
        println("ambient volume immediately after start = ${created.volume}")
        assertEquals(0f, created.volume, 0.001f)
      }

      awaitVolume(instrumentation, requireNotNull(player), expected = 0.5f)
      var afterRamp = 0f
      instrumentation.runOnMainSync { afterRamp = requireNotNull(player).volume }
      println("ambient volume after the ramp = $afterRamp")
    } finally {
      player?.let { created ->
        instrumentation.runOnMainSync { created.release() }
      }
    }
  }

  private fun awaitVolume(
    instrumentation: android.app.Instrumentation,
    player: ExoPlayer,
    expected: Float,
    timeoutMs: Long = 10_000L,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    var current = 0f
    while (System.currentTimeMillis() < deadline) {
      instrumentation.runOnMainSync { current = player.volume }
      if (abs(current - expected) < 0.001f) return
      Thread.sleep(50L)
    }
    assertEquals("timed out waiting for volume $expected (last $current)", expected, current, 0.001f)
  }
}
