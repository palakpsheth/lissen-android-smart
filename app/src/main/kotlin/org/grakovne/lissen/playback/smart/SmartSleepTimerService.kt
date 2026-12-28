package org.grakovne.lissen.playback.smart

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.ordering.ChapterOrdering
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.BookmarkCoordinates
import org.grakovne.lissen.playback.PlaybackCommand
import org.grakovne.lissen.playback.PlaybackEvent
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackGeometry
import org.grakovne.lissen.playback.SeekTarget
import org.grakovne.lissen.playback.SleepTimerFadeService
import org.grakovne.lissen.playback.SmartSleepProjectionState
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.durationMs
import org.grakovne.lissen.playback.autoskip.skippable
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.grakovne.lissen.playback.service.PlaybackTimer
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.service.chapterStartMs
import timber.log.Timber
import java.time.Clock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.sqrt

@Singleton
@OptIn(UnstableApi::class)
class SmartSleepTimerService
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val exoPlayer: ExoPlayer,
    private val preferences: PlaybackPreferences,
    private val autoSkipPreferences: AutoSkipPreferences,
    private val syncState: SyncStateStore,
    private val playbackEventBus: PlaybackEventBus,
    private val playbackTimer: PlaybackTimer,
    private val sleepTimerFadeService: SleepTimerFadeService,
    private val playbackSynchronizationService: PlaybackSynchronizationService,
    private val ambientTailController: AmbientTailController,
    private val signalCollector: SmartSleepSignalCollector,
    private val telemetryRecorder: SmartSleepTelemetryRecorder,
    private val onlineLearner: SmartSleepOnlineLearner,
    private val mediaProvider: LissenMediaProvider,
    private val clock: Clock,
    private val chimePlayer: SmartSleepChimePlayer,
  ) : RunningComponent {
    @VisibleForTesting
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime

    @VisibleForTesting
    internal fun triggerCanaryFadeForTest(fadeSeconds: Int) {
      tickJob?.cancel()
      tickJob = null
      enterCanaryFade(fadeSeconds)
    }

    @VisibleForTesting
    internal fun feedAmbientWakeImuSampleForTest(
      elapsedMs: Long,
      sample: ImuSample20Hz,
      linearAccelMag: Float,
    ) {
      ambientWakeListener.onRawImuSample(elapsedMs, sample, linearAccelMag)
    }

    private val _smartSleepPhase = MutableStateFlow(SmartSleepPhase.INACTIVE)
    val smartSleepPhase: StateFlow<SmartSleepPhase> = _smartSleepPhase.asStateFlow()

    private val _isExpiryPending = MutableStateFlow(false)
    val isExpiryPending: StateFlow<Boolean> = _isExpiryPending.asStateFlow()

    @Volatile
    var isActive: Boolean = false
      private set

    @Volatile
    private var pendingEarbudRescueSessionId: String? = null

    val hasPendingEarbudRescue: Boolean
      get() = isActive && pendingEarbudRescueSessionId == sessionId && sessionId.isNotEmpty()

    private var scope: CoroutineScope? = null
    private var busJob: Job? = null
    private var tickJob: Job? = null
    private var expiryJob: Job? = null
    private var bookmarkJob: Job? = null

    @Volatile
    private var ambientShakeDetector: ShakeDetector? = null
    private var ambientWakeMonitoring = false

    @Volatile
    private var waking = false

    private val ambientWakeListener =
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          if (!ambientTailController.isAmbientTailPlaying.value) return
          val detector = ambientShakeDetector ?: return
          if (detector.onSample(elapsedMs, linearAccelMag)) {
            wakeFromAmbientTail()
          }
        }

        override fun onDiscreteSignal(
          type: SmartSleepEventType,
          valueFloat: Float,
        ) = Unit
      }

    private var engine: SmartSleepScoreEngine? = null
    private var activationSource: TimerActivationSource = TimerActivationSource.MANUAL

    @Volatile
    private var sessionId: String = ""
    private var sessionStartMinuteOfDay: Int = 0
    private var sessionMonitoringStarted = false
    private var previousSurface: SmartSleepSurface = SmartSleepSurface.UNKNOWN
    private var rescueSequence: Int = 0

    @Volatile
    private var inCanaryFade: Boolean = false
    private var awaitingCanaryExpiry: Boolean = false
    private var fadeStartChapterIndex: Int = 0
    private var fadeStartPositionMs: Long = 0L
    private var fadeStartBookSec: Double = 0.0
    private var fadeStartOriginalVolume: Float = 1.0f
    private var fadeStartElapsedMs: Long? = null
    private var fadeStartBook: DetailedItem? = null
    private var latestPressureHpa: Float? = null
    private var latestNetworkTransport: NetworkTransport = NetworkTransport.WIFI
    private var latestAirplaneMode: Boolean = false
    private var latestGpsSpeedKmh: Float? = null

    private var canaryWakeLock: PowerManager.WakeLock? = null
    private val shakeAxisXBuffer = ArrayDeque<Float>(MAX_SHAKE_AXIS_SAMPLES)
    private val shakeAxisYBuffer = ArrayDeque<Float>(MAX_SHAKE_AXIS_SAMPLES)
    private val shakeAxisZBuffer = ArrayDeque<Float>(MAX_SHAKE_AXIS_SAMPLES)
    private val shakeLock = Any()

    private val playerListener =
      object : Player.Listener {
        override fun onPlayWhenReadyChanged(
          playWhenReady: Boolean,
          reason: Int,
        ) {
          if (playWhenReady && !isAmbientPlaying()) {
            cancelPendingExpiry()
          } else if (!playWhenReady && !isAmbientPlaying() && !playbackTimer.isSmartTimerExpiring) {
            pendingEarbudRescueSessionId = null
            chimePlayer.stop()
          }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (isAmbientPlaying()) return
          if (isPlaying) {
            cancelPendingExpiry()
          }
          if (!isActive) return
          if (!isPlaying) {
            tickJob?.cancel()
            tickJob = null
            if (inCanaryFade && !playbackTimer.isSmartTimerExpiring) {
              // User manually paused during Canary Fade (e.g., earbud double-tap or UI pause).
              cancelCanaryFadeStateOnly()
              cleanupHardware()
            } else if (!inCanaryFade) {
              // Pause idle sensors cleanly while paused.
              cleanupHardware()
            }
          } else {
            if (!inCanaryFade) {
              engine?.onUserInteraction()?.let(::applyActions)
              startMonitoring()
            }
          }
        }
      }

    private val signalListener =
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: org.grakovne.lissen.domain.ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          if (!inCanaryFade) return
          synchronized(shakeLock) {
            if (shakeAxisXBuffer.size >= MAX_SHAKE_AXIS_SAMPLES) {
              shakeAxisXBuffer.removeFirst()
              shakeAxisYBuffer.removeFirst()
              shakeAxisZBuffer.removeFirst()
            }
            shakeAxisXBuffer.addLast(sample.axMmS2 / 1000f)
            shakeAxisYBuffer.addLast(sample.ayMmS2 / 1000f)
            shakeAxisZBuffer.addLast(sample.azMmS2 / 1000f)
          }
          val rescue = engine?.onAccelSample(elapsedMs, linearAccelMag)
          if (rescue != null) {
            scope?.launch(mainDispatcher) {
              rescueFade(rescue.reason)
            }
          }
        }

        override fun onDiscreteSignal(
          type: SmartSleepEventType,
          valueFloat: Float,
        ) {
          if (!isActive) return
          when (type) {
            SmartSleepEventType.SCREEN_WAKE_RESCUE,
            SmartSleepEventType.VOLUME_RESCUE,
            SmartSleepEventType.HARDWARE_MOTION,
            -> {
              if (inCanaryFade) {
                scope?.launch(mainDispatcher) {
                  rescueFade(type)
                }
              }
            }

            else -> {}
          }
        }
      }

    override fun onCreate() {
      val serviceScope = CoroutineScope(SupervisorJob() + mainDispatcher)
      scope = serviceScope
      exoPlayer.addListener(playerListener)
      busJob =
        serviceScope.launch {
          playbackEventBus.events.collect { event ->
            if (event == PlaybackEvent.TimerExpired && isActive && awaitingCanaryExpiry) {
              handleUnrescuedCanaryExpiry()
            }
          }
        }
    }

    fun stopResetChime() {
      chimePlayer.stop()
    }

    private fun playResetChimeIfEnabled() {
      val settings = preferences.getSleepTimerSettings().clamped()
      if (settings.resetChimeEnabled) {
        chimePlayer.play(settings.resetChimeSound, settings.resetChimeVolume)
      }
    }

    fun destroy() {
      stopSmartTimer()
      chimePlayer.stop()
      stopAmbientWakeMonitoring()
      exoPlayer.removeListener(playerListener)
      busJob?.cancel()
      busJob = null
      cancelPendingExpiry()
      bookmarkJob?.cancel()
      bookmarkJob = null
      scope?.cancel()
      scope = null
    }

    fun cancelPendingExpiry() {
      val hadPending = expiryJob != null || _isExpiryPending.value
      expiryJob?.cancel()
      expiryJob = null
      if (
        hadPending &&
        !isActive &&
        _smartSleepPhase.value == SmartSleepPhase.CANARY_FADING &&
        !ambientTailController.isAmbientTailPlaying.value
      ) {
        updateProjectionState(
          projectedRemainingSeconds = null,
          phase = SmartSleepPhase.INACTIVE,
          surface = SmartSleepSurface.UNKNOWN,
          readiness = 0f,
        )
      }
      _isExpiryPending.value = false
    }

    fun startSmartTimer(source: TimerActivationSource) {
      tickJob?.cancel()
      tickJob = null
      cancelPendingExpiry()
      releaseCanaryWakeLock()

      val settings = preferences.getSleepTimerSettings()
      val learned = preferences.getSmartSleepLearnedState()

      activationSource = source
      pendingEarbudRescueSessionId = null
      sessionId = UUID.randomUUID().toString()
      sessionStartMinuteOfDay = ZonedDateTime.now(clock).let { it.hour * 60 + it.minute }
      sessionMonitoringStarted = false
      previousSurface = SmartSleepSurface.UNKNOWN
      rescueSequence = 0
      inCanaryFade = false
      awaitingCanaryExpiry = false
      fadeStartElapsedMs = null
      latestPressureHpa = null
      latestNetworkTransport = NetworkTransport.WIFI
      latestAirplaneMode = false
      latestGpsSpeedKmh = null
      synchronized(shakeLock) { clearShakeBuffersLocked() }

      engine = SmartSleepScoreEngine(settings = settings, learned = learned, activationSource = source)
      isActive = true

      updateProjectionState(
        projectedRemainingSeconds =
          settings.resolve(learned).let { resolved ->
            val seed = resolved.nightstandBaseMinutes * 60L
            resolved.maxProjectionSeconds?.let { minOf(seed, it.toLong()) } ?: seed
          },
        phase = SmartSleepPhase.CALIBRATING,
        surface = SmartSleepSurface.UNKNOWN,
        readiness = 0f,
      )

      if (exoPlayer.isPlaying && !isAmbientPlaying()) {
        startMonitoring()
      }
    }

    fun stopSmartTimer() {
      val wasActive = isActive
      val wasFading = inCanaryFade
      isActive = false
      pendingEarbudRescueSessionId = null
      inCanaryFade = false
      awaitingCanaryExpiry = false
      engine = null

      tickJob?.cancel()
      tickJob = null
      cancelPendingExpiry()

      if (wasActive || wasFading) {
        chimePlayer.stop()
      }

      if (wasFading) {
        sleepTimerFadeService.cancelFadeAndRestore()
        playbackTimer.stopTimer()
      }

      cleanupHardware()

      if (!ambientTailController.isAmbientTailPlaying.value) {
        updateProjectionState(
          projectedRemainingSeconds = null,
          phase = SmartSleepPhase.INACTIVE,
          surface = SmartSleepSurface.UNKNOWN,
          readiness = 0f,
        )
      }
    }

    private fun startAmbientWakeMonitoring() {
      if (ambientWakeMonitoring) return
      if (!ambientTailController.isAmbientTailPlaying.value) return

      // shortcut: reuses the full smart collector while the tail plays, so the tail costs the
      // same sensors as an active smart session; add an accelerometer-only mode if drain shows up.
      val resolved = preferences.getSleepTimerSettings().resolve(preferences.getSmartSleepLearnedState())
      ambientShakeDetector = ShakeDetector(thresholdMs2 = resolved.shakeThresholdMs2)
      signalCollector.addListener(ambientWakeListener)
      signalCollector.start(AMBIENT_WAKE_CLIENT_ID)
      ambientWakeMonitoring = true
    }

    private fun stopAmbientWakeMonitoring() {
      if (!ambientWakeMonitoring) return

      ambientWakeMonitoring = false
      ambientShakeDetector = null
      signalCollector.removeListener(ambientWakeListener)
      signalCollector.stop(AMBIENT_WAKE_CLIENT_ID)
    }

    private fun wakeFromAmbientTail() {
      if (waking) return
      val serviceScope = scope ?: return
      waking = true
      serviceScope.launch(mainDispatcher) {
        try {
          stopAmbientWakeMonitoring()
          if (!ambientTailController.isAmbientTailPlaying.value) return@launch
          Timber.d("Waking from ambient tail via shake; restoring book and resuming playback")
          ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          if (exoPlayer.mediaItemCount > 0) {
            exoPlayer.play()
            if (exoPlayer.playWhenReady) {
              playResetChimeIfEnabled()
            }
          }
        } finally {
          waking = false
        }
      }
    }

    fun rescueFade(
      reason: SmartSleepEventType,
      recordLearner: Boolean = true,
    ): Boolean {
      if (!isActive || !inCanaryFade || playbackTimer.isSmartTimerExpiring || !exoPlayer.playWhenReady) return false

      inCanaryFade = false
      awaitingCanaryExpiry = false
      signalCollector.setHighRateShakeMode(false)
      releaseCanaryWakeLock()

      sleepTimerFadeService.cancelFadeAndRestore()
      playbackTimer.stopTimer()
      playResetChimeIfEnabled()

      engine?.onUserInteraction(reason)?.let { actions ->
        actions
          .filterIsInstance<SmartSleepAction.UpdateProjection>()
          .forEach { applyProjection(it) }
      }

      if (recordLearner) {
        pendingEarbudRescueSessionId = null
        recordRescueFeedback(reason)
      } else {
        pendingEarbudRescueSessionId = sessionId
      }
      return true
    }

    fun commitDeferredEarbudRescue() {
      val pendingId = pendingEarbudRescueSessionId ?: return
      pendingEarbudRescueSessionId = null
      if (!isActive || !exoPlayer.playWhenReady || pendingId != sessionId) return
      recordRescueFeedback(SmartSleepEventType.EARBUD_RESCUE_TAP)
    }

    fun onUserInteraction(reason: SmartSleepEventType? = null) {
      if (!isActive) return
      if (inCanaryFade) {
        rescueFade(reason ?: SmartSleepEventType.SCREEN_WAKE_RESCUE)
        return
      }
      engine?.onUserInteraction(reason)?.let(::applyActions)
    }

    private fun startMonitoring() {
      if (!isActive || isAmbientPlaying()) return
      if (!sessionMonitoringStarted) {
        sessionMonitoringStarted = true
        sessionStartMinuteOfDay = ZonedDateTime.now(clock).let { it.hour * 60 + it.minute }
      }
      signalCollector.addListener(signalListener)
      signalCollector.start(COLLECTOR_CLIENT_ID)
      if (tickJob?.isActive == true) return

      val serviceScope = scope ?: CoroutineScope(SupervisorJob() + mainDispatcher).also { scope = it }
      var launchedJob: Job? = null
      launchedJob =
        serviceScope.launch(mainDispatcher) {
          try {
            while (isActive && this@SmartSleepTimerService.isActive) {
              if (exoPlayer.isPlaying && !isAmbientPlaying()) {
                tickOnce()
              }
              delay(TICK_INTERVAL_MS)
            }
          } finally {
            if (tickJob === launchedJob) {
              tickJob = null
              cleanupHardware()
            }
          }
        }
      tickJob = launchedJob
    }

    private fun tickOnce() {
      val activeEngine = engine ?: return
      val settings = preferences.getSleepTimerSettings()
      val learned = preferences.getSmartSleepLearnedState()
      val resolved = settings.resolve(learned)

      activeEngine.updateThresholds(resolved, learned.clamped().localGroundPressureHpa)

      val nowElapsed = safeElapsedRealtime()
      val nowZoned = ZonedDateTime.now(clock)
      val collected = signalCollector.collectSignals(nowElapsed, resolved, nowZoned, consumerId = COLLECTOR_CLIENT_ID)
      latestPressureHpa = collected.snapshot.pressureHpa
      latestNetworkTransport = collected.snapshot.networkTransport
      latestAirplaneMode = collected.snapshot.airplaneMode
      latestGpsSpeedKmh = collected.snapshot.speedKmh
      val actions = activeEngine.onSignal(collected.snapshot)
      applyActions(actions)
    }

    private fun applyActions(actions: List<SmartSleepAction>) {
      for (action in actions) {
        when (action) {
          is SmartSleepAction.UpdateProjection -> {
            applyProjection(action)
          }

          is SmartSleepAction.StartCanaryFade -> {
            enterCanaryFade(action.fadeSeconds)
          }

          is SmartSleepAction.RescueFade -> {
            rescueFade(action.reason)
          }

          SmartSleepAction.CancelCanaryFade -> {
            cancelCanaryFadeForSuppression()
          }
        }
      }
    }

    private fun applyProjection(projection: SmartSleepAction.UpdateProjection) {
      if (projection.surface != previousSurface && projection.surface != SmartSleepSurface.UNKNOWN) {
        previousSurface = projection.surface
        telemetryRecorder.recordDiscreteEvent(
          type = SmartSleepEventType.SURFACE_CLASSIFIED,
          valueFloat = projection.surface.ordinal.toFloat(),
          bookPositionSec = currentBookPositionSec(),
        )
      }
      updateProjectionState(
        projectedRemainingSeconds = projection.projectedRemainingSeconds,
        phase = projection.phase,
        surface = projection.surface,
        readiness = projection.readiness,
      )
    }

    private fun enterCanaryFade(fadeSeconds: Int) {
      if (inCanaryFade) return

      val clampedFadeSeconds = fadeSeconds.coerceAtLeast(1)
      pendingEarbudRescueSessionId = null
      inCanaryFade = true
      awaitingCanaryExpiry = true
      _smartSleepPhase.value = SmartSleepPhase.CANARY_FADING
      synchronized(shakeLock) { clearShakeBuffersLocked() }

      fadeStartChapterIndex = exoPlayer.currentMediaItemIndex.coerceAtLeast(0)
      fadeStartPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
      fadeStartBook = currentBook()
      fadeStartBookSec =
        fadeStartBook?.let { book ->
          PlaybackGeometry.totalPosition(
            book = book,
            mediaItemIndex = fadeStartChapterIndex,
            filePosition = fadeStartPositionMs / 1000.0,
            chapterStart = exoPlayer.currentMediaItem?.chapterStartMs()?.div(1000.0),
          )
        } ?: (fadeStartPositionMs / 1000.0)
      fadeStartOriginalVolume = exoPlayer.volume
      fadeStartElapsedMs = safeElapsedRealtime()

      signalCollector.setHighRateShakeMode(true)
      acquireCanaryWakeLock((clampedFadeSeconds + CANARY_WAKELOCK_BUFFER_SECONDS) * 1000L)

      telemetryRecorder.recordDiscreteEvent(
        type = SmartSleepEventType.CANARY_FADE_START,
        valueFloat = clampedFadeSeconds.toFloat(),
        bookPositionSec = fadeStartBookSec,
        captureBurst = true,
      )

      Timber.d(
        "Entering Canary Fade: fadeSeconds=$clampedFadeSeconds, chapter=$fadeStartChapterIndex, posMs=$fadeStartPositionMs",
      )
      playbackEventBus.send(PlaybackCommand.StartCanaryFade(clampedFadeSeconds))
    }

    private fun cancelCanaryFadeForSuppression() {
      inCanaryFade = false
      awaitingCanaryExpiry = false
      chimePlayer.stop()
      signalCollector.setHighRateShakeMode(false)
      releaseCanaryWakeLock()
      sleepTimerFadeService.cancelFadeAndRestore()
      playbackTimer.stopTimer()
    }

    private fun cancelCanaryFadeStateOnly() {
      inCanaryFade = false
      awaitingCanaryExpiry = false
      chimePlayer.stop()
      signalCollector.setHighRateShakeMode(false)
      releaseCanaryWakeLock()
      sleepTimerFadeService.cancelFadeAndRestore()
      playbackTimer.stopTimer()
      val actions = engine?.onUserInteraction()
      if (actions != null) {
        actions
          .filterIsInstance<SmartSleepAction.UpdateProjection>()
          .forEach(::applyProjection)
      } else {
        _smartSleepPhase.value = SmartSleepPhase.INACTIVE
      }
    }

    private fun handleUnrescuedCanaryExpiry() {
      val book = fadeStartBook ?: currentBook()
      val startBookSec = fadeStartBookSec
      val origVolume = fadeStartOriginalVolume
      val surfaceAtExpiry = engine?.surface ?: SmartSleepSurface.UNKNOWN
      val pressureAtExpiry = latestPressureHpa
      val transportAtExpiry = latestNetworkTransport
      val airplaneAtExpiry = latestAirplaneMode
      val speedAtExpiry = latestGpsSpeedKmh
      val settings = preferences.getSleepTimerSettings()
      val learned = preferences.getSmartSleepLearnedState()
      val resolved = settings.resolve(learned)

      isActive = false
      inCanaryFade = false
      awaitingCanaryExpiry = false
      engine = null

      tickJob?.cancel()
      tickJob = null
      cleanupHardware()

      val extraRewindSec = resolved.extraPreFadeRewindMinutes * 60.0
      val rawTargetSec = (startBookSec - extraRewindSec).coerceAtLeast(0.0)

      var targetChapterIndex = fadeStartChapterIndex
      var targetOffsetMs = fadeStartPositionMs
      var targetBookSec = rawTargetSec
      var lastAwakeBookSec = rawTargetSec
      var lastAwakeChapterId: String? = null

      if (book != null && book.chapters.isNotEmpty()) {
        PlaybackGeometry.resolveSeek(book, from = startBookSec, to = rawTargetSec)?.let { seek ->
          val floored = floorToIntro(book, seek)
          targetChapterIndex = floored.chapterIndex
          targetOffsetMs = floored.chapterPositionMs
          targetBookSec = floored.totalPosition
        }
        if (resolved.createLastAwakeBookmark) {
          // the bookmark records where the listener was, not where playback could resume:
          // chapter availability must not move it
          PlaybackGeometry
            .resolveSeek(book, from = startBookSec, to = rawTargetSec, respectAvailability = false)
            ?.let { seek ->
              val floored = floorToIntro(book, seek)
              lastAwakeBookSec = floored.totalPosition
              lastAwakeChapterId = book.chapters.getOrNull(floored.chapterIndex)?.id
            }
        }
      }

      telemetryRecorder.recordDiscreteEvent(
        type = SmartSleepEventType.CANARY_EXPIRED,
        valueFloat = resolved.extraPreFadeRewindMinutes.toFloat(),
        bookPositionSec = targetBookSec,
      )

      val serviceScope = scope ?: return
      cancelPendingExpiry()
      _isExpiryPending.value = true
      var launchedExpiryJob: Job? = null
      launchedExpiryJob =
        serviceScope.launch(mainDispatcher, start = CoroutineStart.LAZY) {
          try {
            if (exoPlayer.playWhenReady || this@SmartSleepTimerService.isActive) return@launch
            if (book != null && book.chapters.isNotEmpty()) {
              if (exoPlayer.mediaItemCount > 0) {
                val safeIndex = targetChapterIndex.coerceIn(0, exoPlayer.mediaItemCount - 1)
                playbackSynchronizationService.suspendSyncForExpirySeek()
                exoPlayer.seekTo(safeIndex, targetOffsetMs.coerceAtLeast(0L))
              }

              playbackSynchronizationService.flushPausedProgressAndSuspendSync(
                item = book,
                totalSeconds = targetBookSec,
                chapterSeconds = targetOffsetMs / 1000.0,
              )
              ensureActive()
              if (expiryJob !== launchedExpiryJob || exoPlayer.playWhenReady || this@SmartSleepTimerService.isActive) {
                return@launch
              }

              val expiryRecord =
                LastUnrescuedExpiry(
                  bookId = book.id,
                  expiryEpochMs = clock.millis(),
                  rewoundToBookSeconds = targetBookSec,
                  appliedExtraRewindMinutes = resolved.extraPreFadeRewindMinutes,
                  surface = surfaceAtExpiry,
                )
              preferences.updateSmartSleepLearnedState { currentLearned ->
                onlineLearner.learnFromSession(
                  settings = settings,
                  currentLearned = currentLearned,
                  observation =
                    SmartSleepSessionObservation(
                      sessionId = "$sessionId-expiry",
                      sessionStartMinuteOfDay = sessionStartMinuteOfDay,
                      surface = surfaceAtExpiry,
                      outcomeType = SmartSleepOutcomeType.UNLABELED,
                      pressureHpa = pressureAtExpiry,
                      airplaneMode = airplaneAtExpiry,
                      networkTransport = transportAtExpiry,
                      gpsSpeedKmh = speedAtExpiry,
                      lastUnrescuedExpiry = expiryRecord,
                    ),
                )
              }

              if (resolved.createLastAwakeBookmark) {
                launchLastAwakeBookmarkUpsert(book = book, targetBookSec = lastAwakeBookSec, targetChapterId = lastAwakeChapterId)
              }
            }

            val shouldStartAmbientTail =
              resolved.ambientSoundMode != AmbientSoundMode.OFF &&
                book != null &&
                !exoPlayer.playWhenReady &&
                currentBook()?.id == book.id &&
                exoPlayer.mediaItemCount > 0
            if (shouldStartAmbientTail) {
              // the canary ramp and the tail ramp must never write volume at the same time
              sleepTimerFadeService.cancelFadeAndRestore()
              val restoreItems = (0 until exoPlayer.mediaItemCount).map { idx -> exoPlayer.getMediaItemAt(idx) }
              telemetryRecorder.recordDiscreteEvent(
                type = SmartSleepEventType.AMBIENT_TAIL_START,
                bookPositionSec = targetBookSec,
              )
              ambientTailController.startAmbientTail(
                mode = resolved.ambientSoundMode,
                durationMinutes = resolved.ambientSoundMinutes,
                volume = resolved.ambientSoundVolume,
                restoreItems = restoreItems,
                restoreIndex = targetChapterIndex,
                restorePositionMs = targetOffsetMs,
                originalVolume = origVolume,
                onEarlyStop = {
                  telemetryRecorder.recordDiscreteEvent(
                    type = SmartSleepEventType.AMBIENT_TAIL_EARLY_STOP,
                    bookPositionSec = targetBookSec,
                  )
                },
                onStopped = ::stopAmbientWakeMonitoring,
              )
              startAmbientWakeMonitoring()
            }
          } finally {
            if (expiryJob === launchedExpiryJob) {
              expiryJob = null
              if (!this@SmartSleepTimerService.isActive) {
                if (_smartSleepPhase.value == SmartSleepPhase.CANARY_FADING && !ambientTailController.isAmbientTailPlaying.value) {
                  updateProjectionState(
                    projectedRemainingSeconds = null,
                    phase = SmartSleepPhase.INACTIVE,
                    surface = SmartSleepSurface.UNKNOWN,
                    readiness = 0f,
                  )
                }
                cleanupHardware()
              }
              _isExpiryPending.value = false
            }
          }
        }
      expiryJob = launchedExpiryJob
      launchedExpiryJob.start()
    }

    private fun floorToIntro(
      book: DetailedItem,
      seek: SeekTarget,
    ): SeekTarget {
      val chapter = book.chapters.getOrNull(seek.chapterIndex) ?: return seek
      // Apply explicit chapter.introEndMs floor — NEVER forward-clamp on outroStartMs!
      val introEndMs = autoSkipPreferences.get(book.id).skippable(chapter.durationMs)?.introEndMs ?: 0L
      if (introEndMs <= 0L || seek.chapterPositionMs >= introEndMs) return seek

      val clampedMs = introEndMs.coerceAtMost(chapter.durationMs)
      return seek.copy(
        chapterPositionMs = clampedMs,
        // chapter.start is the position space progress and bookmarks use; the file timeline can
        // differ from it for books with gaps or overlaps
        totalPosition = chapter.start + clampedMs / 1000.0,
      )
    }

    private fun launchLastAwakeBookmarkUpsert(
      book: DetailedItem,
      targetBookSec: Double,
      targetChapterId: String?,
    ) {
      val timeLabel = ZonedDateTime.now(clock).format(LAST_AWAKE_TIME_FORMATTER)
      val title = "$LAST_AWAKE_BOOKMARK_PREFIX · $timeLabel"

      bookmarkJob?.cancel()
      bookmarkJob =
        scope?.launch(ioDispatcher) {
          try {
            val draft = BookmarkCoordinates.draft(book, targetBookSec, title) ?: return@launch
            val existing = mediaProvider.updateAndProvideBookmarks(book.id)

            val priorLastAwake = existing.filter { it.title.startsWith(LAST_AWAKE_BOOKMARK_PREFIX) }
            val manualBookmarkSeconds =
              existing
                .filterNot { it.title.startsWith(LAST_AWAKE_BOOKMARK_PREFIX) }
                .map { it.totalPosition.toLong() } // the cache id and ABS time both truncate
                .toSet()

            val canonical = ChapterOrdering.canonical(book)
            // the stored second can fall into a neighbouring chapter, so bounds come from the chapter the target is in
            val bounds =
              targetChapterId
                ?.let { id -> canonical.chapters.firstOrNull { it.id == id } }
                ?.let(ChapterOrdering::wholeSecondBounds)

            val second = draft.storedPosition.toLong()
            val candidateSecond =
              when (second in manualBookmarkSeconds) {
                false -> {
                  second
                }

                true -> {
                  val range = bounds
                  if (range == null) {
                    Timber.w(
                      "Last Awake bookmark at ${second}s collides with a manual bookmark and the chapter has no free whole second; skipping",
                    )
                    return@launch
                  }
                  ((second + 1)..range.last).firstOrNull { it !in manualBookmarkSeconds }
                    ?: ((second - 1) downTo range.first).firstOrNull { it !in manualBookmarkSeconds }
                    ?: run {
                      Timber.w(
                        "Last Awake bookmark at ${second}s is fully occupied by manual bookmarks in ${range.first}..${range.last}; skipping",
                      )
                      return@launch
                    }
                }
              }

            // Skip drop() on same-second "Last Awake" match so ABS upserts cleanly in place
            priorLastAwake
              .filter { it.totalPosition.toLong() != candidateSecond }
              .forEach { old -> mediaProvider.dropBookmark(old) }

            mediaProvider.createBookmark(
              title = title,
              libraryItemId = book.id,
              totalPosition = candidateSecond.toDouble(),
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Timber.w(e, "Failed to upsert Last Awake bookmark for ${book.id}")
          }
        }
    }

    private fun recordRescueFeedback(reason: SmartSleepEventType) {
      val bookPosSec = currentBookPositionSec()
      telemetryRecorder.recordAwakeRescue(reason, bookPosSec)

      val settings = preferences.getSleepTimerSettings()
      val reactionSec =
        fadeStartElapsedMs?.let { start ->
          ((safeElapsedRealtime() - start) / 1000f).coerceAtLeast(1f)
        }
      val shakeSamples =
        if (reason == SmartSleepEventType.SHAKE_RESCUE) {
          selectDominantShakeAxisSamples()
        } else {
          emptyList()
        }
      val rescueSessionId = "$sessionId-rescue-${++rescueSequence}"
      val currentSurface = engine?.surface ?: SmartSleepSurface.UNKNOWN

      preferences.updateSmartSleepLearnedState { currentLearned ->
        onlineLearner.learnFromSession(
          settings = settings,
          currentLearned = currentLearned,
          observation =
            SmartSleepSessionObservation(
              sessionId = rescueSessionId,
              surface = currentSurface,
              outcomeType = SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE,
              observedCanaryFadeSeconds = reactionSec?.let { it + CANARY_REACTION_HEADROOM_SECONDS },
              shakeSamplesAxisMs2 = shakeSamples,
              pressureHpa = latestPressureHpa,
              airplaneMode = latestAirplaneMode,
              networkTransport = latestNetworkTransport,
              gpsSpeedKmh = latestGpsSpeedKmh,
            ),
        )
      }
    }

    private fun clearShakeBuffersLocked() {
      shakeAxisXBuffer.clear()
      shakeAxisYBuffer.clear()
      shakeAxisZBuffer.clear()
    }

    private fun selectDominantShakeAxisSamples(): List<Float> =
      synchronized(shakeLock) {
        if (shakeAxisXBuffer.isEmpty()) return emptyList()
        listOf(
          shakeAxisXBuffer.toList(),
          shakeAxisYBuffer.toList(),
          shakeAxisZBuffer.toList(),
        ).maxByOrNull(::axisRms).orEmpty()
      }

    private fun axisRms(samples: List<Float>): Double {
      if (samples.isEmpty()) return 0.0
      var sumSq = 0.0
      for (value in samples) {
        if (value.isFinite()) {
          sumSq += value.toDouble() * value.toDouble()
        }
      }
      return sqrt(sumSq / samples.size)
    }

    private fun updateProjectionState(
      projectedRemainingSeconds: Long?,
      phase: SmartSleepPhase,
      surface: SmartSleepSurface,
      readiness: Float,
    ) {
      _smartSleepPhase.value = phase

      playbackEventBus.updateSmartSleepProjection(
        SmartSleepProjectionState(
          projectedRemainingSeconds = projectedRemainingSeconds,
          phase = phase,
          surface = surface,
          readiness = readiness,
        ),
      )
      telemetryRecorder.updateSmartTimerState(
        active = isActive,
        source = if (isActive) activationSource else null,
        readiness = readiness,
        phase = phase,
        surface = surface,
      )
    }

    private fun acquireCanaryWakeLock(timeoutMs: Long) {
      releaseCanaryWakeLock()
      try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock =
          pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CANARY_WAKELOCK_TAG).apply {
            setReferenceCounted(false)
          }
        lock.acquire(timeoutMs.coerceAtLeast(1_000L))
        canaryWakeLock = lock
      } catch (e: Exception) {
        Timber.w(e, "Unable to acquire bounded Canary Fade wake lock")
      }
    }

    private fun releaseCanaryWakeLock() {
      val lock = canaryWakeLock ?: return
      canaryWakeLock = null
      try {
        if (lock.isHeld) {
          lock.release()
        }
      } catch (_: Exception) {
      }
    }

    private fun cleanupHardware() {
      try {
        signalCollector.setHighRateShakeMode(false)
      } finally {
        try {
          signalCollector.removeListener(signalListener)
        } finally {
          try {
            signalCollector.stop(COLLECTOR_CLIENT_ID)
          } finally {
            releaseCanaryWakeLock()
          }
        }
      }
    }

    private fun currentBook(): DetailedItem? = syncState.value.item ?: preferences.getPlayingItem()

    private fun currentBookPositionSec(): Double {
      val book = currentBook() ?: return 0.0
      return runCatching {
        PlaybackGeometry.totalPosition(
          book = book,
          mediaItemIndex = exoPlayer.currentMediaItemIndex,
          filePosition = exoPlayer.currentPosition / 1000.0,
          chapterStart = exoPlayer.currentMediaItem?.chapterStartMs()?.div(1000.0),
        )
      }.getOrDefault(0.0)
    }

    private fun isAmbientPlaying(): Boolean =
      ambientTailController.isAmbientTailPlaying.value ||
        runCatching { exoPlayer.isAmbientMediaActive() }.getOrDefault(false)

    private fun safeElapsedRealtime(): Long = runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)

    companion object {
      const val LAST_AWAKE_BOOKMARK_PREFIX = "Last Awake"

      private const val COLLECTOR_CLIENT_ID = "smart_sleep_timer"
      internal const val AMBIENT_WAKE_CLIENT_ID = "ambient_wake"
      private const val TICK_INTERVAL_MS = 1_000L
      private const val CANARY_WAKELOCK_BUFFER_SECONDS = 15
      private const val CANARY_WAKELOCK_TAG = "lissen:SmartSleepCanaryFade"
      private const val CANARY_REACTION_HEADROOM_SECONDS = 15f
      private const val MAX_SHAKE_AXIS_SAMPLES = 40

      private val LAST_AWAKE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    }
  }
