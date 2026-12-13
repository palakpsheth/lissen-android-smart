package org.grakovne.lissen.playback.smart

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import timber.log.Timber
import java.time.Clock
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

/**
 * Records local-only 1 Hz signal frames, discrete sleep events, ±15 s 20 Hz IMU bursts, and
 * continuous 20 Hz IMU chunks across ALL active playback (including unarmed / fixed-timer
 * listening) to feed [SmartSleepReplayOptimizer]. Unregisters 100% of sensors on pause/expiry.
 */
@Singleton
@OptIn(UnstableApi::class)
class SmartSleepTelemetryRecorder
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val exoPlayer: ExoPlayer,
    private val preferences: PlaybackPreferences,
    private val syncState: SyncStateStore,
    private val signalCollector: SmartSleepSignalCollector,
    private val telemetryStore: SmartSleepTelemetryStore,
    private val replayOptimizer: SmartSleepReplayOptimizer,
    private val clock: Clock,
  ) : RunningComponent {
    @VisibleForTesting
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    @VisibleForTesting
    internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime

    private var scope: CoroutineScope? = null
    private var writerJob: Job? = null
    private var tickJob: Job? = null
    private var postResumeSeekJob: Job? = null
    private var unlockReceiverRegistered = false

    private val controlChannel = Channel<ControlOp>(capacity = Channel.UNLIMITED)
    private val dataChannel =
      Channel<DataOp>(
        capacity = DATA_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )
    private val optimizerMutex = Mutex()
    private val burstLock = Any()

    // Current session state (accessed on mainDispatcher / guarded by burstLock for 20 Hz callbacks)
    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeSessionStartElapsedMs: Long = 0L

    @Volatile
    private var activeSessionSmartTimerRecorded: Boolean = false

    @Volatile
    private var lastClosedSessionId: String? = null

    @Volatile
    private var lastClosedSessionStartElapsedMs: Long = 0L

    @Volatile
    private var cachedRawWaveformEnabled: Boolean = true

    @Volatile
    private var cachedMaxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB

    @Volatile
    private var lastThrottledImu: Boolean = false

    @Volatile
    private var currentSmartTimerActive: Boolean = false

    @Volatile
    private var currentActivationSource: TimerActivationSource? = null

    @Volatile
    private var currentReadiness: Float = 0f

    @Volatile
    private var currentSmartPhase: SmartSleepPhase = SmartSleepPhase.INACTIVE

    @Volatile
    private var currentSmartSurface: SmartSleepSurface = SmartSleepSurface.UNKNOWN

    // 20 Hz pre-trigger ring buffer (±15s = 300 pre + 300 post samples) & 1s continuous batch
    private val preBurstRing = ArrayDeque<Pair<Long, ImuSample20Hz>>(PRE_BURST_SAMPLES)
    private val pendingBursts = ArrayList<PendingBurst>()
    private val pendingContinuousImuBatch = ArrayList<ImuSample20Hz>(IMU_BATCH_SIZE)

    private var postResumeTracker: PostResumeSeekTracker? = null

    private val playerListener =
      object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (runCatching { exoPlayer.isAmbientMediaActive() }.getOrDefault(false)) return
          if (isPlaying) {
            onPlaybackStarted()
          } else {
            onPlaybackStopped()
          }
        }
      }

    private val signalListener =
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          handleRawImuSample(elapsedMs, sample)
        }

        override fun onDiscreteSignal(
          type: SmartSleepEventType,
          valueFloat: Float,
        ) {
          val captureBurst = type == SmartSleepEventType.HARDWARE_MOTION || type == SmartSleepEventType.SCREEN_WAKE_RESCUE
          recordDiscreteEvent(type = type, valueFloat = valueFloat, captureBurst = captureBurst)
        }
      }

    private val morningUnlockReceiver =
      object : BroadcastReceiver() {
        override fun onReceive(
          context: Context?,
          intent: Intent?,
        ) {
          if (intent?.action == Intent.ACTION_USER_PRESENT) {
            onMorningUnlock(clock.millis())
          }
        }
      }

    override fun onCreate() {
      val serviceScope = CoroutineScope(SupervisorJob() + mainDispatcher)
      scope = serviceScope
      exoPlayer.addListener(playerListener)
      startWriterLoop(serviceScope)
      registerMorningUnlockReceiver()
    }

    fun destroy() {
      onPlaybackStopped()
      exoPlayer.removeListener(playerListener)
      if (unlockReceiverRegistered) {
        unlockReceiverRegistered = false
        try {
          context.unregisterReceiver(morningUnlockReceiver)
        } catch (_: Exception) {
        }
      }
      postResumeSeekJob?.cancel()
      postResumeSeekJob = null
      writerJob?.cancel()
      writerJob = null
      scope?.cancel()
      scope = null
    }

    fun updateSmartTimerState(
      active: Boolean,
      source: TimerActivationSource?,
      readiness: Float,
      phase: SmartSleepPhase,
      surface: SmartSleepSurface,
    ) {
      val prevActive = currentSmartTimerActive
      val prevSource = currentActivationSource
      currentSmartTimerActive = active
      currentActivationSource = source
      currentReadiness = readiness
      currentSmartPhase = phase
      currentSmartSurface = surface

      val sessionId = activeSessionId ?: return
      if (active != prevActive || source != prevSource || (active && !activeSessionSmartTimerRecorded)) {
        if (active) {
          activeSessionSmartTimerRecorded = true
        }
        val relElapsed = if (active) (safeElapsedRealtime() - activeSessionStartElapsedMs).coerceAtLeast(0L) else null
        controlChannel.trySend(
          ControlOp.UpdateSessionActivation(
            sessionId = sessionId,
            smartTimerActive = active,
            activationSource = source,
            activatedElapsedMs = relElapsed,
          ),
        )
      }
    }

    fun recordDiscreteEvent(
      type: SmartSleepEventType,
      valueFloat: Float = 0f,
      bookPositionSec: Double = 0.0,
      captureBurst: Boolean = false,
    ) {
      val active = activeSessionId
      val allowLastClosedSession =
        type == SmartSleepEventType.AMBIENT_TAIL_START ||
          type == SmartSleepEventType.AMBIENT_TAIL_EARLY_STOP ||
          type == SmartSleepEventType.CANARY_EXPIRED
      val sessionId: String
      val startElapsedMs: Long
      if (active != null) {
        sessionId = active
        startElapsedMs = activeSessionStartElapsedMs
      } else if (allowLastClosedSession) {
        sessionId = lastClosedSessionId ?: return
        startElapsedMs = lastClosedSessionStartElapsedMs
      } else {
        return
      }
      val nowElapsed = safeElapsedRealtime()
      val relElapsed = (nowElapsed - startElapsedMs).coerceAtLeast(0L)
      val event =
        TelemetryDiscreteEvent(
          elapsedMs = relElapsed,
          epochMs = clock.millis(),
          type = type,
          valueFloat = valueFloat,
          bookPositionSec = bookPositionSec,
        )
      controlChannel.trySend(ControlOp.DiscreteEvent(sessionId, event, cachedMaxStorageMb))

      if (type == SmartSleepEventType.CANARY_EXPIRED) {
        val appliedExtraRewindMinutes =
          if (valueFloat.isFinite() && valueFloat > 0f) {
            valueFloat.roundToInt()
          } else {
            val settings = preferences.getSleepTimerSettings()
            val learned = preferences.getSmartSleepLearnedState()
            settings.resolve(learned).extraPreFadeRewindMinutes
          }.coerceIn(
            SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
            SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
          )
        controlChannel.trySend(
          ControlOp.MarkUnrescuedExpiry(
            sessionId = sessionId,
            appliedExtraRewindMinutes = appliedExtraRewindMinutes,
          ),
        )
      }

      if (captureBurst && active != null) {
        startBurstWindow(sessionId = sessionId, triggerEvent = type, fallbackRelElapsedMs = relElapsed)
      }
    }

    fun recordAwakeRescue(
      type: SmartSleepEventType,
      bookPositionSec: Double = 0.0,
    ) {
      val sessionId = activeSessionId ?: return
      val nowElapsed = safeElapsedRealtime()
      val relElapsed = (nowElapsed - activeSessionStartElapsedMs).coerceAtLeast(0L)
      recordDiscreteEvent(type = type, bookPositionSec = bookPositionSec, captureBurst = true)
      controlChannel.trySend(ControlOp.AwakeRescue(sessionId, relElapsed))
    }

    fun recordManualSeek(
      bookId: String,
      fromSeconds: Double,
      toSeconds: Double,
    ) {
      if (!fromSeconds.isFinite() || !toSeconds.isFinite()) return
      val delta = toSeconds - fromSeconds
      recordDiscreteEvent(
        type = SmartSleepEventType.MANUAL_SEEK,
        valueFloat = delta.toFloat(),
        bookPositionSec = toSeconds,
      )

      val tracker = postResumeTracker ?: return
      if (tracker.committed || tracker.bookId != bookId) return
      val nowElapsed = safeElapsedRealtime()
      if (nowElapsed <= tracker.windowEndElapsedMs) {
        tracker.netSeekSeconds += delta
        tracker.sawSeek = true
      }
    }

    fun onMorningUnlock(unlockEpochMs: Long = clock.millis()) {
      if (!preferences.getSleepTimerSettings().localTelemetryEnabled) return
      controlChannel.trySend(ControlOp.MorningUnlock(unlockEpochMs))
    }

    @VisibleForTesting
    internal suspend fun flushPendingWrites() {
      val barrier = CompletableDeferred<Unit>()
      controlChannel.send(ControlOp.FlushBarrier(barrier))
      barrier.await()
    }

    private fun onPlaybackStarted() {
      val settings = preferences.getSleepTimerSettings()
      refreshCachedSettings(settings)
      if (!settings.localTelemetryEnabled) return

      val bookId = currentBookId()
      startPostResumeSeekWindow(bookId, settings)

      if (activeSessionId != null) return

      val sessionId = UUID.randomUUID().toString()
      val startElapsed = safeElapsedRealtime()
      lastClosedSessionId = null
      activeSessionId = sessionId
      activeSessionStartElapsedMs = startElapsed
      activeSessionSmartTimerRecorded = currentSmartTimerActive
      synchronized(burstLock) {
        preBurstRing.clear()
        pendingBursts.clear()
        pendingContinuousImuBatch.clear()
      }

      signalCollector.addListener(signalListener)
      signalCollector.start(COLLECTOR_CLIENT_ID)

      controlChannel.trySend(
        ControlOp.OpenSession(
          sessionId = sessionId,
          startedAtEpochMs = clock.millis(),
          bookId = bookId,
          smartTimerActive = currentSmartTimerActive,
          activationSource = currentActivationSource,
          maxStorageMb = cachedMaxStorageMb,
        ),
      )
      recordDiscreteEvent(SmartSleepEventType.SESSION_START)

      val serviceScope = scope ?: return
      tickJob?.cancel()
      tickJob =
        serviceScope.launch(mainDispatcher) {
          try {
            while (isActive && activeSessionId == sessionId) {
              sampleFrame1Hz(sessionId)
              delay(TICK_INTERVAL_MS)
            }
          } finally {
            if (activeSessionId == sessionId) {
              releaseSignalCollector()
            }
          }
        }
    }

    private fun onPlaybackStopped() {
      val tracker = postResumeTracker
      if (tracker != null && !tracker.committed && tracker.sawSeek) {
        commitPostResumeSeekTracker(tracker)
      }
      postResumeSeekJob?.cancel()
      postResumeSeekJob = null

      val sessionId = activeSessionId ?: return
      lastClosedSessionId = sessionId
      lastClosedSessionStartElapsedMs = activeSessionStartElapsedMs
      activeSessionId = null
      activeSessionSmartTimerRecorded = false

      try {
        tickJob?.cancel()
        tickJob = null
      } finally {
        releaseSignalCollector()
      }

      val settings = preferences.getSleepTimerSettings()
      refreshCachedSettings(settings)
      flushBurstAndImuBuffersToChannel(sessionId, cachedMaxStorageMb)

      val endElapsed = (safeElapsedRealtime() - activeSessionStartElapsedMs).coerceAtLeast(0L)
      controlChannel.trySend(
        ControlOp.DiscreteEvent(
          sessionId = sessionId,
          event =
            TelemetryDiscreteEvent(
              elapsedMs = endElapsed,
              epochMs = clock.millis(),
              type = SmartSleepEventType.SESSION_END,
            ),
          maxStorageMb = cachedMaxStorageMb,
        ),
      )
      controlChannel.trySend(
        ControlOp.CloseSession(
          sessionId = sessionId,
          endedAtEpochMs = clock.millis(),
          finalSurface = currentSmartSurface,
          maxStorageMb = cachedMaxStorageMb,
        ),
      )
    }

    private fun refreshCachedSettings(settings: SleepTimerSettings) {
      cachedRawWaveformEnabled = settings.rawWaveformFlightRecorderEnabled
      cachedMaxStorageMb = settings.localTelemetryMaxStorageMb
    }

    private fun releaseSignalCollector() {
      try {
        signalCollector.removeListener(signalListener)
      } finally {
        signalCollector.stop(COLLECTOR_CLIENT_ID)
      }
    }

    private fun sampleFrame1Hz(sessionId: String) {
      val settings = preferences.getSleepTimerSettings()
      refreshCachedSettings(settings)
      if (!settings.localTelemetryEnabled) {
        onPlaybackStopped()
        return
      }
      val learned = preferences.getSmartSleepLearnedState()
      val resolved = settings.resolve(learned)
      val nowElapsed = safeElapsedRealtime()
      val nowZoned = ZonedDateTime.now(clock)
      val collected = signalCollector.collectSignals(nowElapsed, resolved, nowZoned, consumerId = COLLECTOR_CLIENT_ID)

      lastThrottledImu =
        shouldThrottleContinuousImu(
          isPowerSaveMode = collected.isPowerSaveMode,
          batteryPercent = collected.batteryPercent,
          isCharging = collected.snapshot.chargingType.isPlugged,
        )

      val playbackSpeed = runCatching { exoPlayer.playbackParameters.speed }.getOrDefault(1.0f)
      val snap = collected.snapshot
      val frame =
        TelemetryFrame1Hz(
          elapsedMs = (nowElapsed - activeSessionStartElapsedMs).coerceAtLeast(0L),
          lux = snap.lux,
          linearAccelRms1s = collected.linearAccelRms1s,
          linearAccelRms3s = snap.linearAccelRms3s,
          linearAccelP9560s = snap.linearAccelP9560s,
          linearAccelPeak = snap.linearAccelPeak,
          gyroRms1s = collected.gyroRms1sRadS,
          gyroRms3s = snap.gyroRms3sRadS,
          gravityZ = collected.gravityZ,
          isFaceDown = snap.isFaceDown,
          chargingTypeOrdinal = snap.chargingType.ordinal,
          batteryPercent = collected.batteryPercent,
          batteryTempDeciC = collected.batteryTempDeciC,
          dndActive = snap.isDndActive,
          minutesToNextAlarm = collected.minutesToNextAlarm,
          localMinuteOfDay = snap.localMinuteOfDay,
          dayOfWeek = nowZoned.dayOfWeek.value,
          utcOffsetMinutes = nowZoned.offset.totalSeconds / 60,
          volumeFraction = snap.volumeFraction,
          audioRoute = snap.audioRoute,
          screenInteractive = snap.screenInteractive,
          deviceLocked = collected.deviceLocked,
          screenBrightness = snap.screenBrightness,
          secondsSinceUnlock = collected.secondsSinceUnlock,
          networkTransport = snap.networkTransport,
          airplaneMode = snap.airplaneMode,
          pressureHpa = snap.pressureHpa,
          inCarMode = snap.inCarMode,
          speedKmh = snap.speedKmh,
          playbackSpeed = playbackSpeed,
          stepCountDelta = collected.stepCountDelta,
          readiness = currentReadiness,
          phase = currentSmartPhase,
          surface = currentSmartSurface,
        )
      dataChannel.trySend(DataOp.Frame1Hz(sessionId, frame, cachedMaxStorageMb))
    }

    private fun handleRawImuSample(
      elapsedMs: Long,
      sample: ImuSample20Hz,
    ) {
      val sessionId = activeSessionId ?: return
      val rawWaveformEnabled = cachedRawWaveformEnabled
      val maxStorageMb = cachedMaxStorageMb
      val relElapsed = (elapsedMs - activeSessionStartElapsedMs).coerceAtLeast(0L)
      var completedBursts: MutableList<Pair<String, ImuBurstWindow>>? = null
      var continuousBatchToEmit: List<ImuSample20Hz>? = null

      synchronized(burstLock) {
        if (preBurstRing.size >= PRE_BURST_SAMPLES) {
          preBurstRing.removeFirst()
        }
        preBurstRing.addLast(relElapsed to sample)

        if (pendingBursts.isNotEmpty()) {
          val iterator = pendingBursts.iterator()
          while (iterator.hasNext()) {
            val burst = iterator.next()
            burst.samples.add(sample)
            burst.remainingPostSamples -= 1
            if (burst.remainingPostSamples <= 0) {
              val target = completedBursts ?: ArrayList<Pair<String, ImuBurstWindow>>(2).also { completedBursts = it }
              target.add(
                burst.sessionId to
                  ImuBurstWindow(
                    triggerEvent = burst.triggerEvent,
                    startElapsedMs = burst.startElapsedMs,
                    samples = burst.samples.toList(),
                  ),
              )
              iterator.remove()
            }
          }
        }

        if (rawWaveformEnabled && !lastThrottledImu) {
          pendingContinuousImuBatch.add(sample)
          if (pendingContinuousImuBatch.size >= IMU_BATCH_SIZE) {
            continuousBatchToEmit = pendingContinuousImuBatch.toList()
            pendingContinuousImuBatch.clear()
          }
        }
      }

      completedBursts?.forEach { (sid, window) ->
        dataChannel.trySend(DataOp.Burst20Hz(sid, window, maxStorageMb))
      }
      continuousBatchToEmit?.let { batch ->
        dataChannel.trySend(DataOp.Imu20HzChunk(sessionId, batch, maxStorageMb))
      }
    }

    private fun startBurstWindow(
      sessionId: String,
      triggerEvent: SmartSleepEventType,
      fallbackRelElapsedMs: Long,
    ) {
      val maxStorageMb = cachedMaxStorageMb
      synchronized(burstLock) {
        if (pendingBursts.size >= MAX_CONCURRENT_BURSTS) {
          val oldest = pendingBursts.removeAt(0)
          dataChannel.trySend(
            DataOp.Burst20Hz(
              oldest.sessionId,
              ImuBurstWindow(oldest.triggerEvent, oldest.startElapsedMs, oldest.samples.toList()),
              maxStorageMb,
            ),
          )
        }
        val startMs = preBurstRing.firstOrNull()?.first ?: fallbackRelElapsedMs
        val samples = ArrayList<ImuSample20Hz>(PRE_BURST_SAMPLES + POST_BURST_SAMPLES)
        preBurstRing.forEach { (_, sample) -> samples.add(sample) }
        pendingBursts.add(
          PendingBurst(
            sessionId = sessionId,
            triggerEvent = triggerEvent,
            startElapsedMs = startMs,
            samples = samples,
            remainingPostSamples = POST_BURST_SAMPLES,
          ),
        )
      }
    }

    private fun flushBurstAndImuBuffersToChannel(
      sessionId: String,
      maxStorageMb: Int,
    ) {
      val burstsToFlush: List<Pair<String, ImuBurstWindow>>
      val imuToFlush: List<ImuSample20Hz>
      synchronized(burstLock) {
        burstsToFlush =
          pendingBursts
            .filter { it.samples.isNotEmpty() }
            .map { burst ->
              burst.sessionId to
                ImuBurstWindow(
                  triggerEvent = burst.triggerEvent,
                  startElapsedMs = burst.startElapsedMs,
                  samples = burst.samples.toList(),
                )
            }
        pendingBursts.clear()
        imuToFlush = pendingContinuousImuBatch.toList()
        pendingContinuousImuBatch.clear()
      }

      burstsToFlush.forEach { (sid, burst) ->
        dataChannel.trySend(DataOp.Burst20Hz(sid, burst, maxStorageMb))
      }
      if (imuToFlush.isNotEmpty()) {
        dataChannel.trySend(DataOp.Imu20HzChunk(sessionId, imuToFlush, maxStorageMb))
      }
    }

    private fun startPostResumeSeekWindow(
      bookId: String,
      settings: SleepTimerSettings,
    ) {
      postResumeSeekJob?.cancel()
      val learned = preferences.getSmartSleepLearnedState()
      val resolved = settings.resolve(learned)
      val lastExpiry = learned.lastUnrescuedExpiry
      val alreadyRewoundSec =
        if (lastExpiry != null && lastExpiry.bookId == bookId) {
          lastExpiry.appliedExtraRewindMinutes * 60.0 + resolved.canaryFadeSeconds.toDouble()
        } else {
          0.0
        }

      val nowElapsed = safeElapsedRealtime()
      val tracker =
        PostResumeSeekTracker(
          bookId = bookId,
          resumeEpochMs = clock.millis(),
          windowEndElapsedMs = nowElapsed + POST_RESUME_SEEK_WINDOW_MS,
          alreadyRewoundSeconds = alreadyRewoundSec,
        )
      postResumeTracker = tracker

      postResumeSeekJob =
        scope?.launch(mainDispatcher) {
          delay(POST_RESUME_SEEK_WINDOW_MS)
          if (postResumeTracker === tracker && !tracker.committed) {
            commitPostResumeSeekTracker(tracker)
          }
        }
    }

    private fun commitPostResumeSeekTracker(tracker: PostResumeSeekTracker) {
      if (tracker.committed) return
      tracker.committed = true
      controlChannel.trySend(
        ControlOp.PostResumeManualSeek(
          bookId = tracker.bookId,
          resumeEpochMs = tracker.resumeEpochMs,
          netSeekSecondsWithin3Min = tracker.netSeekSeconds,
          alreadyRewoundSeconds = tracker.alreadyRewoundSeconds,
        ),
      )
    }

    private fun startWriterLoop(serviceScope: CoroutineScope) {
      writerJob?.cancel()
      writerJob =
        serviceScope.launch(ioDispatcher) {
          val framesBuffer = ArrayList<TelemetryFrame1Hz>(FLUSH_FRAMES_THRESHOLD)
          val imuBuffer = ArrayList<ImuSample20Hz>(FLUSH_IMU_THRESHOLD)
          val deferredDataOps = ArrayDeque<DataOp>()
          var bufferedSessionId: String? = null
          var bufferedMaxStorageMb = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB
          var lastFlushElapsedMs = safeElapsedRealtime()

          fun flushBuffers() {
            val sid = bufferedSessionId
            if (sid != null) {
              if (framesBuffer.isNotEmpty()) {
                try {
                  telemetryStore.appendFrames1Hz(sid, framesBuffer.toList(), bufferedMaxStorageMb)
                } catch (e: Exception) {
                  Timber.w(e, "Failed to flush 1 Hz telemetry frames")
                }
                framesBuffer.clear()
              }
              if (imuBuffer.isNotEmpty()) {
                try {
                  telemetryStore.appendImu20Hz(sid, imuBuffer.toList(), bufferedMaxStorageMb)
                } catch (e: Exception) {
                  Timber.w(e, "Failed to flush 20 Hz IMU samples")
                }
                imuBuffer.clear()
              }
            } else {
              framesBuffer.clear()
              imuBuffer.clear()
            }
            lastFlushElapsedMs = safeElapsedRealtime()
          }

          fun processDataOp(op: DataOp) {
            try {
              when (op) {
                is DataOp.Frame1Hz -> {
                  if (bufferedSessionId != op.sessionId) {
                    flushBuffers()
                    bufferedSessionId = op.sessionId
                  }
                  bufferedMaxStorageMb = op.maxStorageMb
                  framesBuffer.add(op.frame)
                  val nowMs = safeElapsedRealtime()
                  if (framesBuffer.size >= FLUSH_FRAMES_THRESHOLD || nowMs - lastFlushElapsedMs >= FLUSH_INTERVAL_MS) {
                    flushBuffers()
                  }
                }

                is DataOp.Imu20HzChunk -> {
                  if (bufferedSessionId != op.sessionId) {
                    flushBuffers()
                    bufferedSessionId = op.sessionId
                  }
                  bufferedMaxStorageMb = op.maxStorageMb
                  imuBuffer.addAll(op.samples)
                  val nowMs = safeElapsedRealtime()
                  if (imuBuffer.size >= FLUSH_IMU_THRESHOLD || nowMs - lastFlushElapsedMs >= FLUSH_INTERVAL_MS) {
                    flushBuffers()
                  }
                }

                is DataOp.Burst20Hz -> {
                  telemetryStore.appendBurst20Hz(op.sessionId, op.burst, op.maxStorageMb)
                }
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              Timber.w(e, "Telemetry data operation failed: ${op::class.simpleName}")
            }
          }

          fun replayDeferredForSession(sessionId: String) {
            if (deferredDataOps.isEmpty()) return
            val remaining = ArrayList<DataOp>(deferredDataOps.size)
            while (deferredDataOps.isNotEmpty()) {
              val pending = deferredDataOps.removeFirst()
              if (pending.sessionId == sessionId) {
                processDataOp(pending)
              } else {
                remaining.add(pending)
              }
            }
            remaining.forEach(deferredDataOps::addLast)
          }

          fun drainDataForSession(sessionId: String) {
            replayDeferredForSession(sessionId)
            while (true) {
              val next = dataChannel.tryReceive().getOrNull() ?: break
              if (next.sessionId == sessionId) {
                processDataOp(next)
              } else {
                deferredDataOps.addLast(next)
              }
            }
          }

          fun drainAllData() {
            while (deferredDataOps.isNotEmpty()) {
              processDataOp(deferredDataOps.removeFirst())
            }
            while (true) {
              val next = dataChannel.tryReceive().getOrNull() ?: break
              processDataOp(next)
            }
          }

          fun processControlOp(op: ControlOp) {
            try {
              when (op) {
                is ControlOp.OpenSession -> {
                  flushBuffers()
                  bufferedSessionId = op.sessionId
                  bufferedMaxStorageMb = op.maxStorageMb
                  telemetryStore.openSession(
                    sessionId = op.sessionId,
                    startedAtEpochMs = op.startedAtEpochMs,
                    bookId = op.bookId,
                    smartTimerActive = op.smartTimerActive,
                    activationSource = op.activationSource,
                    maxStorageMb = op.maxStorageMb,
                  )
                  replayDeferredForSession(op.sessionId)
                }

                is ControlOp.UpdateSessionActivation -> {
                  telemetryStore.updateSessionActivation(
                    sessionId = op.sessionId,
                    smartTimerActive = op.smartTimerActive,
                    activationSource = op.activationSource,
                    activatedElapsedMs = op.activatedElapsedMs,
                  )
                }

                is ControlOp.MarkUnrescuedExpiry -> {
                  telemetryStore.markUnrescuedExpiry(
                    sessionId = op.sessionId,
                    appliedExtraRewindMinutes = op.appliedExtraRewindMinutes,
                  )
                }

                is ControlOp.DiscreteEvent -> {
                  telemetryStore.appendEvent(op.sessionId, op.event, op.maxStorageMb)
                }

                is ControlOp.AwakeRescue -> {
                  telemetryStore.recordAwakeRescue(op.sessionId, op.rescueElapsedMs)
                }

                is ControlOp.CloseSession -> {
                  drainDataForSession(op.sessionId)
                  flushBuffers()
                  telemetryStore.closeSession(
                    sessionId = op.sessionId,
                    endedAtEpochMs = op.endedAtEpochMs,
                    finalSurface = op.finalSurface,
                    maxStorageMb = op.maxStorageMb,
                  )
                  bufferedSessionId = null
                  serviceScope.launch(ioDispatcher) {
                    maybeRunReplayOptimization(op.endedAtEpochMs)
                  }
                }

                is ControlOp.MorningUnlock -> {
                  val recorded = telemetryStore.recordMorningUnlock(op.unlockEpochMs)
                  if (recorded) {
                    serviceScope.launch(ioDispatcher) {
                      maybeRunReplayOptimization(op.unlockEpochMs)
                    }
                  }
                }

                is ControlOp.PostResumeManualSeek -> {
                  val recorded =
                    telemetryStore.recordPostResumeManualSeek(
                      bookId = op.bookId,
                      resumeEpochMs = op.resumeEpochMs,
                      netSeekSecondsWithin3Min = op.netSeekSecondsWithin3Min,
                      alreadyRewoundSeconds = op.alreadyRewoundSeconds,
                    )
                  if (recorded) {
                    serviceScope.launch(ioDispatcher) {
                      maybeRunReplayOptimization(op.resumeEpochMs)
                    }
                  }
                }

                is ControlOp.FlushBarrier -> {
                  drainAllData()
                  flushBuffers()
                  op.deferred.complete(Unit)
                }
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              Timber.w(e, "Telemetry writer operation failed: ${op::class.simpleName}")
              if (op is ControlOp.FlushBarrier) {
                op.deferred.complete(Unit)
              }
            }
          }

          while (isActive) {
            select<Unit> {
              controlChannel.onReceive { op ->
                processControlOp(op)
              }
              dataChannel.onReceive { op ->
                processDataOp(op)
              }
            }
          }
        }
    }

    private suspend fun maybeRunReplayOptimization(nowEpochMs: Long) {
      if (currentSmartPhase == SmartSleepPhase.CANARY_FADING) return
      val settings = preferences.getSleepTimerSettings()
      if (!settings.autoReplayOptimizationEnabled) return
      if (!optimizerMutex.tryLock()) return

      try {
        val currentLearned = preferences.getSmartSleepLearnedState()
        val sessions = telemetryStore.loadReplayableSessions()
        if (sessions.isEmpty()) return

        val result =
          withContext(defaultDispatcher) {
            replayOptimizer.optimize(
              settings = settings,
              currentLearned = currentLearned,
              sessions = sessions,
              nowEpochMs = nowEpochMs,
            )
          }
        if (result.updatedState != currentLearned) {
          val latestSettings = preferences.getSleepTimerSettings()
          if (latestSettings.autoReplayOptimizationEnabled) {
            preferences.commitOptimizedLearnedState(
              baseline = currentLearned,
              optimized = result.updatedState,
              latestSettings = latestSettings,
            )
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w(e, "Smart sleep replay optimization failed")
      } finally {
        optimizerMutex.unlock()
      }
    }

    private fun registerMorningUnlockReceiver() {
      try {
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        ContextCompat.registerReceiver(context, morningUnlockReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        unlockReceiverRegistered = true
      } catch (e: Exception) {
        Timber.w(e, "Unable to register morning unlock receiver")
      }
    }

    private fun currentBookId(): String =
      syncState.value.item?.id
        ?: preferences.getPlayingItem()?.id
        ?: UNKNOWN_BOOK_ID

    private fun safeElapsedRealtime(): Long = runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)

    private class PendingBurst(
      val sessionId: String,
      val triggerEvent: SmartSleepEventType,
      val startElapsedMs: Long,
      val samples: ArrayList<ImuSample20Hz>,
      var remainingPostSamples: Int,
    )

    private class PostResumeSeekTracker(
      val bookId: String,
      val resumeEpochMs: Long,
      val windowEndElapsedMs: Long,
      val alreadyRewoundSeconds: Double,
      var netSeekSeconds: Double = 0.0,
      var sawSeek: Boolean = false,
      var committed: Boolean = false,
    )

    private sealed interface ControlOp {
      data class OpenSession(
        val sessionId: String,
        val startedAtEpochMs: Long,
        val bookId: String,
        val smartTimerActive: Boolean,
        val activationSource: TimerActivationSource?,
        val maxStorageMb: Int,
      ) : ControlOp

      data class UpdateSessionActivation(
        val sessionId: String,
        val smartTimerActive: Boolean,
        val activationSource: TimerActivationSource?,
        val activatedElapsedMs: Long?,
      ) : ControlOp

      data class MarkUnrescuedExpiry(
        val sessionId: String,
        val appliedExtraRewindMinutes: Int,
      ) : ControlOp

      data class DiscreteEvent(
        val sessionId: String,
        val event: TelemetryDiscreteEvent,
        val maxStorageMb: Int,
      ) : ControlOp

      data class AwakeRescue(
        val sessionId: String,
        val rescueElapsedMs: Long,
      ) : ControlOp

      data class CloseSession(
        val sessionId: String,
        val endedAtEpochMs: Long,
        val finalSurface: SmartSleepSurface,
        val maxStorageMb: Int,
      ) : ControlOp

      data class MorningUnlock(
        val unlockEpochMs: Long,
      ) : ControlOp

      data class PostResumeManualSeek(
        val bookId: String,
        val resumeEpochMs: Long,
        val netSeekSecondsWithin3Min: Double,
        val alreadyRewoundSeconds: Double,
      ) : ControlOp

      data class FlushBarrier(
        val deferred: CompletableDeferred<Unit>,
      ) : ControlOp
    }

    private sealed interface DataOp {
      val sessionId: String

      data class Frame1Hz(
        override val sessionId: String,
        val frame: TelemetryFrame1Hz,
        val maxStorageMb: Int,
      ) : DataOp

      data class Imu20HzChunk(
        override val sessionId: String,
        val samples: List<ImuSample20Hz>,
        val maxStorageMb: Int,
      ) : DataOp

      data class Burst20Hz(
        override val sessionId: String,
        val burst: ImuBurstWindow,
        val maxStorageMb: Int,
      ) : DataOp
    }

    companion object {
      private const val COLLECTOR_CLIENT_ID = "telemetry_recorder"
      private const val DATA_CHANNEL_CAPACITY = 256
      private const val TICK_INTERVAL_MS = 1_000L
      private const val FLUSH_INTERVAL_MS = 10_000L
      private const val FLUSH_FRAMES_THRESHOLD = 10
      private const val FLUSH_IMU_THRESHOLD = 200
      private const val IMU_BATCH_SIZE = 20
      private const val PRE_BURST_SAMPLES = 300
      private const val POST_BURST_SAMPLES = 300
      private const val MAX_CONCURRENT_BURSTS = 4
      private const val POST_RESUME_SEEK_WINDOW_MS = 180_000L
      private const val THROTTLE_BATTERY_PERCENT = 15
      private const val UNKNOWN_BOOK_ID = "unknown"

      fun shouldThrottleContinuousImu(
        isPowerSaveMode: Boolean,
        batteryPercent: Int,
        isCharging: Boolean,
      ): Boolean = isPowerSaveMode && batteryPercent <= THROTTLE_BATTERY_PERCENT && !isCharging
    }
  }
