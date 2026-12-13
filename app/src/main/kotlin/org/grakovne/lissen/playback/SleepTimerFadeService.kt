package org.grakovne.lissen.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.service.PlaybackTimer
import org.grakovne.lissen.playback.smart.AmbientTailController
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fades the volume to silence before the sleep timer pauses playback. There is one ramp: the
 * first tick inside the window captures the volume and moves it linearly to zero at expiry.
 * Later ticks never change its timing. The volume is never raised while playing. After an
 * expiry it stays at zero until the player stops; cancelling the timer restores it at once.
 */
@Singleton
class SleepTimerFadeService
  @OptIn(UnstableApi::class)
  @Inject
  constructor(
    private val player: ExoPlayer,
    private val playbackEventBus: PlaybackEventBus,
    private val preferences: PlaybackPreferences,
    private val playbackTimer: PlaybackTimer,
    private val ambientTailController: AmbientTailController,
  ) : RunningComponent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _isFading = MutableStateFlow(false)
    val isFading: StateFlow<Boolean> = _isFading.asStateFlow()

    private var fadeJob: Job? = null
    private var awaitingRestore = false
    private var originalVolume = 1f

    private val playerListener =
      object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (!isPlaying) {
            restoreAfterPlaybackStopped()
          }
        }
      }

    override fun onCreate() {
      player.addListener(playerListener)

      scope.launch {
        playbackEventBus.events.collect { event ->
          when (event) {
            is PlaybackEvent.TimerTick -> {
              onTick(event.remainingSeconds)
            }

            PlaybackEvent.TimerExpired -> {
              onTimerExpired()
            }

            PlaybackEvent.TimerCancelled -> {
              onTimerCancelled()
            }

            else -> {}
          }
        }
      }
    }

    /**
     * Starts a Smart Sleep Canary Fade directly on the main thread, bypassing [settings.fadeEnabled]
     * and the standard [SleepTimerSettings.MAX_FADE_SECONDS] cap.
     */
    fun startCanaryFade(fadeSeconds: Int) {
      val clampedSeconds = fadeSeconds.coerceAtLeast(1)
      fadeJob?.cancel()
      fadeJob = null
      awaitingRestore = false
      if (!_isFading.value) {
        originalVolume = player.volume
      }
      startFade(clampedSeconds.toLong(), captureVolume = false)
    }

    /** Cancels an active fade (e.g., Canary Fade rescue) and restores [originalVolume] immediately. */
    fun cancelFadeAndRestore(): Boolean {
      fadeJob?.cancel()
      fadeJob = null

      if (!_isFading.value) return false
      _isFading.value = false
      restoreVolume()
      return true
    }

    private fun onTick(remainingSeconds: Long) {
      if (playbackTimer.isSmartTimerRunning) return
      if (_isFading.value) return

      val settings = preferences.getSleepTimerSettings()
      if (!settings.fadeEnabled) return

      if (remainingSeconds <= 0L || remainingSeconds > settings.fadeSeconds) return

      startFade(remainingSeconds, captureVolume = true)
    }

    private fun startFade(
      remainingSeconds: Long,
      captureVolume: Boolean,
    ) {
      _isFading.value = true
      if (captureVolume) {
        originalVolume = player.volume
      }

      val durationMillis = remainingSeconds * MILLIS_PER_SECOND
      Timber.d("Sleep timer fade started: volume=$originalVolume, durationMillis=$durationMillis")

      fadeJob =
        scope.launch {
          var elapsedMillis = 0L

          while (elapsedMillis < durationMillis) {
            delay(FADE_STEP_MILLIS)
            elapsedMillis += FADE_STEP_MILLIS
            player.volume = fadeVolumeAt(originalVolume, elapsedMillis, durationMillis)
          }

          player.volume = 0f
        }
    }

    private fun onTimerExpired() {
      fadeJob?.cancel()
      fadeJob = null

      if (!_isFading.value) return

      // Force zero volume at the exact moment of the pause, even if the ramp is slightly behind.
      if (!ambientTailController.isAmbientTailPlaying.value) {
        player.volume = 0f
      }
      _isFading.value = false

      if (ambientTailController.isAmbientTailPlaying.value) {
        awaitingRestore = false
      } else if (player.isPlaying) {
        awaitingRestore = true
      } else {
        restoreVolume()
      }
    }

    private fun onTimerCancelled() {
      fadeJob?.cancel()
      fadeJob = null

      // after an expiry `_isFading` is already cleared, so a late cancellation keeps the silence
      if (_isFading.value) {
        _isFading.value = false
        restoreVolume()
      }
    }

    private fun restoreAfterPlaybackStopped() {
      if (!awaitingRestore) return

      restoreVolume()
    }

    private fun restoreVolume() {
      awaitingRestore = false
      if (ambientTailController.isAmbientTailPlaying.value) {
        Timber.d("Sleep timer fade restore suppressed while ambient tail is playing")
        return
      }
      player.volume = originalVolume
      Timber.d("Sleep timer fade reverted: volume=$originalVolume")
    }

    companion object {
      private const val MILLIS_PER_SECOND = 1000L
      private const val FADE_STEP_MILLIS = 50L
    }
  }

internal fun fadeVolumeAt(
  originalVolume: Float,
  elapsedMillis: Long,
  durationMillis: Long,
): Float =
  if (durationMillis <= 0L) {
    0f
  } else {
    val fraction = (elapsedMillis.toFloat() / durationMillis).coerceIn(0f, 1f)
    (originalVolume * (1f - fraction)).coerceIn(0f, 1f)
  }
