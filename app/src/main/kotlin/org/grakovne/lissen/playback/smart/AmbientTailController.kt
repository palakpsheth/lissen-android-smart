package org.grakovne.lissen.playback.smart

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.SmartSleepProjectionState
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(UnstableApi::class)
class AmbientTailController
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val exoPlayer: ExoPlayer,
    private val defaultTimerActivator: DefaultTimerActivator,
    private val playbackEventBus: PlaybackEventBus,
    private val sharedPreferences: PlaybackPreferences,
  ) {
    private val _isAmbientTailPlaying = MutableStateFlow(false)
    val isAmbientTailPlaying: StateFlow<Boolean> = _isAmbientTailPlaying.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fadeInJob: Job? = null

    @VisibleForTesting
    internal var uriParser: (String) -> Uri = Uri::parse

    private var restoreSnapshot: RestoreSnapshot? = null
    private var onEarlyStopCallback: (() -> Unit)? = null
    private var onStoppedCallback: (() -> Unit)? = null
    private var listenerAttached = false
    private var handlingStop = false

    private val playerListener =
      object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
          if (playbackState == Player.STATE_ENDED && _isAmbientTailPlaying.value) {
            stopAndRestorePausedBook(earlyStop = false)
          }
        }

        override fun onPlayWhenReadyChanged(
          playWhenReady: Boolean,
          reason: Int,
        ) {
          if (!playWhenReady && _isAmbientTailPlaying.value) {
            stopAndRestorePausedBook(earlyStop = true)
          }
        }

        override fun onPlayerError(error: PlaybackException) {
          if (_isAmbientTailPlaying.value) {
            stopAndRestorePausedBook(earlyStop = false)
          }
        }

        override fun onMediaItemTransition(
          mediaItem: MediaItem?,
          reason: Int,
        ) {
          if (_isAmbientTailPlaying.value && !handlingStop && !mediaItem.isAmbientMedia()) {
            Timber.d("External media item replaced ambient tail (reason=$reason); cancelling without restore")
            cancelWithoutRestore()
          }
        }
      }

    fun startAmbientTail(
      mode: AmbientSoundMode,
      durationMinutes: Int,
      volume: Float,
      restoreItems: List<MediaItem>,
      restoreIndex: Int,
      restorePositionMs: Long,
      originalVolume: Float,
      onEarlyStop: (() -> Unit)? = null,
      onStopped: (() -> Unit)? = null,
    ) {
      if (mode == AmbientSoundMode.OFF) return

      val clampedMinutes =
        durationMinutes.coerceIn(
          SleepTimerSettings.MIN_AMBIENT_SOUND_MINUTES,
          SleepTimerSettings.MAX_AMBIENT_SOUND_MINUTES,
        )
      val clampedVolume =
        volume
          .takeIf { it.isFinite() }
          ?.coerceIn(
            SleepTimerSettings.MIN_AMBIENT_SOUND_VOLUME,
            SleepTimerSettings.MAX_AMBIENT_SOUND_VOLUME,
          )
          ?: SleepTimerSettings.DEFAULT_AMBIENT_SOUND_VOLUME
      val safeOriginalVolume = originalVolume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f

      detachListener()
      restoreSnapshot =
        RestoreSnapshot(
          items = restoreItems,
          index = restoreIndex,
          positionMs = restorePositionMs.coerceAtLeast(0L),
          originalVolume = safeOriginalVolume,
        )
      onEarlyStopCallback = onEarlyStop
      // a restarted tail must not strand the previous wake lease
      onStoppedCallback?.invoke()
      onStoppedCallback = onStopped

      val uriString = "$AMBIENT_URI_SCHEME://${mode.name}/${clampedMinutes * SECONDS_PER_MINUTE}"
      val title = resolveTitle(mode)
      val mediaItem =
        MediaItem
          .Builder()
          .setMediaId("$AMBIENT_MEDIA_ID_PREFIX${mode.name}")
          .setUri(uriParser(uriString))
          .setMediaMetadata(
            MediaMetadata
              .Builder()
              .setTitle(title)
              .setIsBrowsable(false)
              .setIsPlayable(true)
              .build(),
          ).build()

      _isAmbientTailPlaying.value = true
      playbackEventBus.updateSmartSleepProjection(
        SmartSleepProjectionState(
          projectedRemainingSeconds = null,
          phase = SmartSleepPhase.AMBIENT_TAIL,
        ),
      )

      Timber.d("Starting ambient tail: mode=$mode, minutes=$clampedMinutes, volume=$clampedVolume")
      exoPlayer.setMediaItem(mediaItem)
      exoPlayer.volume = 0f
      fadeInJob?.cancel()
      fadeInJob =
        scope.launch {
          val steps = (AMBIENT_FADE_IN_MS / AMBIENT_FADE_STEP_MS).toInt()
          repeat(steps) { step ->
            delay(AMBIENT_FADE_STEP_MS)
            exoPlayer.volume = clampedVolume * (step + 1) / steps
          }
          exoPlayer.volume = clampedVolume
        }
      exoPlayer.setPlaybackSpeed(1f)
      exoPlayer.prepare()
      exoPlayer.playWhenReady = true
      attachListener()
    }

    fun stopAndRestorePausedBook(earlyStop: Boolean = true) {
      if (!_isAmbientTailPlaying.value || handlingStop) return
      handlingStop = true

      val snapshot = restoreSnapshot
      val earlyCallback = onEarlyStopCallback
      val stoppedCallback = onStoppedCallback
      restoreSnapshot = null
      onEarlyStopCallback = null
      onStoppedCallback = null

      try {
        detachListener()
        fadeInJob?.cancel()
        fadeInJob = null
        exoPlayer.playWhenReady = false
        exoPlayer.stop()
        if (snapshot != null) {
          exoPlayer.volume = snapshot.originalVolume
          exoPlayer.setPlaybackSpeed(sharedPreferences.getPlaybackSpeed())
          if (snapshot.items.isNotEmpty()) {
            val safeIndex = snapshot.index.coerceIn(0, snapshot.items.lastIndex)
            exoPlayer.setMediaItems(snapshot.items, safeIndex, snapshot.positionMs)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = false
          } else {
            exoPlayer.clearMediaItems()
          }
        } else {
          exoPlayer.clearMediaItems()
        }
      } finally {
        playbackEventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(
            projectedRemainingSeconds = null,
            phase = SmartSleepPhase.INACTIVE,
          ),
        )
        defaultTimerActivator.onTimerExpired()
        _isAmbientTailPlaying.value = false
        handlingStop = false
        Timber.d("Ambient tail stopped: earlyStop=$earlyStop, restoredItems=${snapshot?.items?.size ?: 0}")
        if (earlyStop) {
          earlyCallback?.invoke()
        }
        stoppedCallback?.invoke()
      }
    }

    fun cancelWithoutRestore() {
      if (!_isAmbientTailPlaying.value && restoreSnapshot == null) return
      val snapshot = restoreSnapshot
      val stoppedCallback = onStoppedCallback
      restoreSnapshot = null
      onEarlyStopCallback = null
      onStoppedCallback = null
      fadeInJob?.cancel()
      fadeInJob = null
      try {
        detachListener()
        if (exoPlayer.isAmbientMediaActive()) {
          exoPlayer.playWhenReady = false
          exoPlayer.stop()
          exoPlayer.clearMediaItems()
        }
        if (snapshot != null) {
          exoPlayer.volume = snapshot.originalVolume
          exoPlayer.setPlaybackSpeed(sharedPreferences.getPlaybackSpeed())
        }
      } finally {
        playbackEventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(
            projectedRemainingSeconds = null,
            phase = SmartSleepPhase.INACTIVE,
          ),
        )
        _isAmbientTailPlaying.value = false
        stoppedCallback?.invoke()
      }
    }

    private fun attachListener() {
      if (!listenerAttached) {
        exoPlayer.addListener(playerListener)
        listenerAttached = true
      }
    }

    private fun detachListener() {
      if (listenerAttached) {
        exoPlayer.removeListener(playerListener)
        listenerAttached = false
      }
    }

    private fun resolveTitle(mode: AmbientSoundMode): String {
      val (resId, fallback) =
        when (mode) {
          AmbientSoundMode.BROWN_NOISE -> R.string.ambient_tail_title_brown_noise to "Brown noise"
          AmbientSoundMode.SOFT_RAIN -> R.string.ambient_tail_title_soft_rain to "Soft rain"
          AmbientSoundMode.OFF -> R.string.ambient_tail_title_brown_noise to "Brown noise"
        }
      return runCatching { context.getString(resId) }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    private data class RestoreSnapshot(
      val items: List<MediaItem>,
      val index: Int,
      val positionMs: Long,
      val originalVolume: Float,
    )

    private companion object {
      private const val SECONDS_PER_MINUTE = 60
      private const val AMBIENT_FADE_IN_MS = 3_000L
      private const val AMBIENT_FADE_STEP_MS = 100L
    }
  }
