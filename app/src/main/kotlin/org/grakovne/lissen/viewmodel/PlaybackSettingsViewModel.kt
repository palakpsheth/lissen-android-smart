package org.grakovne.lissen.viewmodel

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.EqualizerBandProvider
import org.grakovne.lissen.playback.EqualizerCapabilities
import org.grakovne.lissen.playback.smart.SmartSleepChimePlayer
import org.grakovne.lissen.playback.smart.SmartSleepReplayOptimizer
import org.grakovne.lissen.playback.smart.SmartSleepSignalCollector
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import timber.log.Timber
import java.io.File
import java.time.Clock
import java.time.ZonedDateTime
import javax.inject.Inject

sealed interface SmartSleepOptimizationStatus {
  data object Idle : SmartSleepOptimizationStatus

  data object InsufficientSessions : SmartSleepOptimizationStatus

  data class Success(
    val sessions: Int,
    val knobs: Int,
  ) : SmartSleepOptimizationStatus

  data class Failed(
    val detail: String?,
  ) : SmartSleepOptimizationStatus
}

@HiltViewModel
class PlaybackSettingsViewModel internal constructor(
  private val playback: PlaybackPreferences,
  private val equalizerBandProvider: EqualizerBandProvider,
  private val telemetryStore: SmartSleepTelemetryStore,
  private val replayOptimizer: SmartSleepReplayOptimizer,
  private val travelContextProvider: TravelContextProvider,
  private val signalCollector: SmartSleepSignalCollector,
  private val chimePlayer: SmartSleepChimePlayer,
  private val clock: Clock,
  private val ioDispatcher: CoroutineDispatcher,
  private val computeDispatcher: CoroutineDispatcher,
  private val elapsedRealtimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {
  @Inject
  constructor(
    playback: PlaybackPreferences,
    equalizerBandProvider: EqualizerBandProvider,
    telemetryStore: SmartSleepTelemetryStore,
    replayOptimizer: SmartSleepReplayOptimizer,
    travelContextProvider: TravelContextProvider,
    signalCollector: SmartSleepSignalCollector,
    chimePlayer: SmartSleepChimePlayer,
    clock: Clock,
  ) : this(
    playback = playback,
    equalizerBandProvider = equalizerBandProvider,
    telemetryStore = telemetryStore,
    replayOptimizer = replayOptimizer,
    travelContextProvider = travelContextProvider,
    signalCollector = signalCollector,
    chimePlayer = chimePlayer,
    clock = clock,
    ioDispatcher = Dispatchers.IO,
    computeDispatcher = Dispatchers.Default,
  )

  private val _preferredPlaybackVolumeBoost = MutableStateFlow(playback.getPlaybackVolumeBoost())
  val preferredPlaybackVolumeBoost: StateFlow<Int> = _preferredPlaybackVolumeBoost.asStateFlow()

  private val _equalizer = MutableStateFlow(playback.getEqualizer())
  val equalizer: StateFlow<EqualizerSettings> = _equalizer.asStateFlow()

  val equalizerCapabilities: StateFlow<EqualizerCapabilities?> =
    flow { emit(equalizerBandProvider.getCapabilities()) }
      .stateIn(viewModelScope, SharingStarted.Lazily, null)

  private val _seekTime = MutableStateFlow(playback.getSeekTime())
  val seekTime: StateFlow<SeekTime> = _seekTime.asStateFlow()

  private val _rewindOnPause = MutableStateFlow(playback.getRewindOnPause().secondsOrNull())
  val rewindOnPause: StateFlow<Int?> = _rewindOnPause.asStateFlow()

  private val _defaultTimerOption = MutableStateFlow<TimerOption?>(playback.getDefaultTimerOption())
  val defaultTimerOption: StateFlow<TimerOption?> = _defaultTimerOption.asStateFlow()

  val sleepTimerSettings: StateFlow<SleepTimerSettings> =
    playback.sleepTimerSettingsFlow
      .stateIn(viewModelScope, SharingStarted.Eagerly, playback.getSleepTimerSettings())

  val smartSleepLearnedState: StateFlow<SmartSleepLearnedState> =
    playback.smartSleepLearnedStateFlow
      .stateIn(viewModelScope, SharingStarted.Eagerly, playback.getSmartSleepLearnedState())

  private val _sleepTimerFade = MutableStateFlow(playback.getSleepTimerSettings().fadeSecondsOrNull())
  val sleepTimerFade: StateFlow<Int?> = _sleepTimerFade.asStateFlow()

  private val _telemetryStats =
    MutableStateFlow(
      TelemetryStorageStats(
        budgetBytes = playback.getSleepTimerSettings().localTelemetryMaxStorageMb.toLong() * BYTES_PER_MB,
      ),
    )
  val telemetryStats: StateFlow<TelemetryStorageStats> = _telemetryStats.asStateFlow()

  private val _isOptimizingKnobs = MutableStateFlow(false)
  val isOptimizingKnobs: StateFlow<Boolean> = _isOptimizingKnobs.asStateFlow()

  private val _lastOptimizationStatus =
    MutableStateFlow<SmartSleepOptimizationStatus>(SmartSleepOptimizationStatus.Idle)
  val lastOptimizationStatus: StateFlow<SmartSleepOptimizationStatus> = _lastOptimizationStatus.asStateFlow()

  private val _liveSignals = MutableStateFlow<SmartSleepSignalSnapshot?>(null)
  val liveSignals: StateFlow<SmartSleepSignalSnapshot?> = _liveSignals.asStateFlow()
  private var liveSignalsJob: Job? = null
  private var liveSignalsGeneration = 0
  private var previewToken: Long = 0L

  private val _softwareCodecsEnabled = MutableStateFlow(playback.getSoftwareCodecsEnabled())
  val softwareCodecsEnabled: StateFlow<Boolean> = _softwareCodecsEnabled.asStateFlow()
  val softwareCodecsEnabledOnStart: Boolean = playback.getSoftwareCodecsEnabled()

  private val _audioFocusLossPolicy = MutableStateFlow(playback.getAudioFocusLossPolicy())
  val audioFocusLossPolicy: StateFlow<AudioFocusLossPolicy> = _audioFocusLossPolicy.asStateFlow()

  init {
    viewModelScope.launch {
      sleepTimerSettings.collect { settings ->
        _sleepTimerFade.value = settings.fadeSecondsOrNull()
      }
    }
    refreshTelemetryStats()
  }

  fun preferPlaybackVolumeBoost(db: Int) {
    Timber.d("User action: preferPlaybackVolumeBoost $db dB")
    _preferredPlaybackVolumeBoost.value = db
    playback.savePlaybackVolumeBoost(db)
  }

  fun preferEqualizerGain(
    band: Int,
    db: Int,
  ) {
    Timber.d("User action: preferEqualizerGain band=$band $db dB")
    val current = _equalizer.value
    val size = maxOf(current.gains.size, band + 1)
    val gains = List(size) { index -> if (index == band) db else current.gains.getOrElse(index) { 0 } }

    saveEqualizer(current.copy(gains = gains))
  }

  fun resetEqualizer() {
    Timber.d("User action: resetEqualizer")
    saveEqualizer(_equalizer.value.copy(gains = emptyList()))
  }

  private fun saveEqualizer(settings: EqualizerSettings) {
    _equalizer.value = settings
    playback.saveEqualizer(settings)
  }

  fun preferForward(seconds: Int) {
    Timber.d("User action: preferForward $seconds")
    saveSeekTime(_seekTime.value.copy(forward = seconds))
  }

  fun preferRewind(seconds: Int) {
    Timber.d("User action: preferRewind $seconds")
    saveSeekTime(_seekTime.value.copy(rewind = seconds))
  }

  private fun saveSeekTime(seekTime: SeekTime) {
    playback.saveSeekTime(seekTime)
    _seekTime.value = seekTime
  }

  fun preferRewindOnPause(seconds: Int?) {
    Timber.d("User action: preferRewindOnPause $seconds")
    _rewindOnPause.value = seconds

    val current = playback.getRewindOnPause()
    playback.saveRewindOnPause(current.copy(enabled = seconds != null, seconds = seconds ?: current.seconds))
  }

  fun saveDefaultTimerOption(option: TimerOption?) {
    Timber.d("User action: saveDefaultTimerOption option=$option")
    _defaultTimerOption.value = option
    playback.saveDefaultTimerOption(option)
  }

  fun preferSleepTimerFade(seconds: Int?) {
    Timber.d("User action: preferSleepTimerFade $seconds")
    _sleepTimerFade.value = seconds

    updateSleepTimerSettings { current ->
      current.copy(fadeEnabled = seconds != null, fadeSeconds = seconds ?: current.fadeSeconds)
    }
  }

  fun preferMaxProjection(minutes: Int?) {
    // the StateFlow lags the synchronous commit: read the store itself for the no-op check
    val current = playback.getSleepTimerSettings()
    val enabled = minutes != null
    val value =
      (minutes ?: current.maxProjectionMinutes).coerceIn(
        SleepTimerSettings.MIN_MAX_PROJECTION_MINUTES,
        SleepTimerSettings.MAX_MAX_PROJECTION_MINUTES,
      )
    if (current.maxProjectionEnabled == enabled && current.maxProjectionMinutes == value) return
    Timber.d("User action: preferMaxProjection enabled=$enabled minutes=$value")
    updateSleepTimerSettings { it.copy(maxProjectionEnabled = enabled, maxProjectionMinutes = value) }
  }

  fun preferScheduleEnabled(enabled: Boolean) {
    Timber.d("User action: preferScheduleEnabled $enabled")
    updateSleepTimerSettings { it.copy(scheduleEnabled = enabled) }
  }

  fun preferShakeToExtendInFade(enabled: Boolean) {
    Timber.d("User action: preferShakeToExtendInFade $enabled")
    updateSleepTimerSettings { it.copy(shakeToExtendInFade = enabled) }
  }

  fun preferCreateLastAwakeBookmark(enabled: Boolean) {
    Timber.d("User action: preferCreateLastAwakeBookmark $enabled")
    updateSleepTimerSettings { it.copy(createLastAwakeBookmark = enabled) }
  }

  fun preferSuppressInAndroidAuto(enabled: Boolean) {
    Timber.d("User action: preferSuppressInAndroidAuto $enabled")
    updateSleepTimerSettings { it.copy(suppressInAndroidAuto = enabled) }
  }

  fun preferSuppressAboveSpeedEnabled(enabled: Boolean) {
    Timber.d("User action: preferSuppressAboveSpeedEnabled $enabled")
    updateSleepTimerSettings { it.copy(suppressAboveSpeedEnabled = enabled) }
  }

  fun preferStepDetectorEnabled(enabled: Boolean) {
    Timber.d("User action: preferStepDetectorEnabled $enabled")
    updateSleepTimerSettings { it.copy(stepDetectorEnabled = enabled) }
  }

  fun preferAmbientSoundMode(mode: AmbientSoundMode) {
    Timber.d("User action: preferAmbientSoundMode $mode")
    updateSleepTimerSettings { it.copy(ambientSoundMode = mode) }
  }

  fun preferAmbientSoundMinutes(minutes: Int) {
    Timber.d("User action: preferAmbientSoundMinutes $minutes")
    updateSleepTimerSettings { it.copy(ambientSoundMinutes = minutes) }
  }

  fun preferAmbientSoundVolume(volume: Float) {
    Timber.d("User action: preferAmbientSoundVolume $volume")
    updateSleepTimerSettings { it.copy(ambientSoundVolume = volume) }
  }

  fun preferResetChimeEnabled(enabled: Boolean) {
    Timber.d("User action: preferResetChimeEnabled $enabled")
    updateSleepTimerSettings { it.copy(resetChimeEnabled = enabled) }
    if (!enabled) {
      stopResetChimePreview()
    }
  }

  fun preferResetChimeSound(sound: ResetChimeSound) {
    Timber.d("User action: preferResetChimeSound $sound")
    updateSleepTimerSettings { it.copy(resetChimeSound = sound) }
  }

  fun preferResetChimeVolume(volume: Float) {
    Timber.d("User action: preferResetChimeVolume $volume")
    updateSleepTimerSettings { it.copy(resetChimeVolume = volume) }
  }

  fun previewResetChime(
    sound: ResetChimeSound? = null,
    volume: Float? = null,
  ) {
    val current = playback.getSleepTimerSettings().clamped()
    val targetSound = sound ?: current.resetChimeSound
    val targetVolume = volume ?: current.resetChimeVolume
    Timber.d("User action: previewResetChime sound=$targetSound volume=$targetVolume")
    previewToken = chimePlayer.play(targetSound, targetVolume)
  }

  fun stopResetChimePreview() {
    Timber.d("User action: stopResetChimePreview")
    chimePlayer.stopIfCurrent(previewToken)
    previewToken = 0L
  }

  fun preferLocalTelemetryEnabled(enabled: Boolean) {
    Timber.d("User action: preferLocalTelemetryEnabled $enabled")
    updateSleepTimerSettings { it.copy(localTelemetryEnabled = enabled) }
  }

  fun preferRawWaveformFlightRecorderEnabled(enabled: Boolean) {
    Timber.d("User action: preferRawWaveformFlightRecorderEnabled $enabled")
    updateSleepTimerSettings { it.copy(rawWaveformFlightRecorderEnabled = enabled) }
  }

  fun preferAutoReplayOptimizationEnabled(enabled: Boolean) {
    Timber.d("User action: preferAutoReplayOptimizationEnabled $enabled")
    updateSleepTimerSettings { it.copy(autoReplayOptimizationEnabled = enabled) }
  }

  fun preferLocalTelemetryMaxStorageMb(maxMb: Int) {
    Timber.d("User action: preferLocalTelemetryMaxStorageMb $maxMb")
    val clampedMb =
      maxMb.coerceIn(
        SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB,
        SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB,
      )
    updateSleepTimerSettings { it.copy(localTelemetryMaxStorageMb = clampedMb) }
    viewModelScope.launch(ioDispatcher) {
      telemetryStore.pruneToBudget(clampedMb)
      refreshTelemetryStatsInternal()
    }
  }

  fun updateLearnableInt(
    key: SmartSleepThresholdKey,
    manualValue: Int? = null,
    learnEnabled: Boolean? = null,
  ) {
    Timber.d("User action: updateLearnableInt key=$key manualValue=$manualValue learnEnabled=$learnEnabled")
    updateSleepTimerSettings { current ->
      when (key) {
        SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> {
          current.copy(scheduleStartMinutes = current.scheduleStartMinutes.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> {
          current.copy(scheduleEndMinutes = current.scheduleEndMinutes.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
          current.copy(nightstandBaseMinutes = current.nightstandBaseMinutes.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
          current.copy(mattressStillnessMinutes = current.mattressStillnessMinutes.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.CANARY_FADE_SECONDS -> {
          current.copy(canaryFadeSeconds = current.canaryFadeSeconds.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> {
          current.copy(extraPreFadeRewindMinutes = current.extraPreFadeRewindMinutes.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
          current.copy(alarmProximityMaxHours = current.alarmProximityMaxHours.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
          current.copy(lockDurationRampMinutes = current.lockDurationRampMinutes.merged(manualValue, learnEnabled))
        }

        else -> {
          current
        }
      }
    }
  }

  fun updateLearnableFloat(
    key: SmartSleepThresholdKey,
    manualValue: Float? = null,
    learnEnabled: Boolean? = null,
  ) {
    Timber.d("User action: updateLearnableFloat key=$key manualValue=$manualValue learnEnabled=$learnEnabled")
    updateSleepTimerSettings { current ->
      when (key) {
        SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
          current.copy(mattressTossThresholdMs2 = current.mattressTossThresholdMs2.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
          current.copy(handheldTremorRmsMs2 = current.handheldTremorRmsMs2.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
          current.copy(gyroHandheldThresholdRadS = current.gyroHandheldThresholdRadS.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
          current.copy(darkLuxThreshold = current.darkLuxThreshold.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
          current.copy(brightLuxThreshold = current.brightLuxThreshold.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> {
          current.copy(shakeThresholdMs2 = current.shakeThresholdMs2.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
          current.copy(quietVolumeThreshold = current.quietVolumeThreshold.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
          current.copy(dimScreenThreshold = current.dimScreenThreshold.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
          current.copy(speedThresholdKmh = current.speedThresholdKmh.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
          current.copy(cabinPressureThresholdHpa = current.cabinPressureThresholdHpa.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.DARK_LUX_BOOST -> {
          current.copy(darkLuxBoost = current.darkLuxBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> {
          current.copy(brightLuxSlowdown = current.brightLuxSlowdown.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> {
          current.copy(circadianNightBoost = current.circadianNightBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> {
          current.copy(daytimeSlowdown = current.daytimeSlowdown.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.CHARGING_BOOST -> {
          current.copy(chargingBoost = current.chargingBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.DND_BOOST -> {
          current.copy(dndBoost = current.dndBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.NEXT_ALARM_BOOST -> {
          current.copy(nextAlarmBoost = current.nextAlarmBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.FACE_DOWN_BOOST -> {
          current.copy(faceDownBoost = current.faceDownBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.QUIET_DIM_BOOST -> {
          current.copy(quietDimBoost = current.quietDimBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.LOCK_DURATION_BOOST -> {
          current.copy(lockDurationBoost = current.lockDurationBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> {
          current.copy(wifiFlightBoost = current.wifiFlightBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> {
          current.copy(cellularSlowdown = current.cellularSlowdown.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> {
          current.copy(bluetoothAudioBoost = current.bluetoothAudioBoost.merged(manualValue, learnEnabled))
        }

        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
          current.copy(speakerLoudSlowdown = current.speakerLoudSlowdown.merged(manualValue, learnEnabled))
        }

        else -> {
          current
        }
      }
    }
  }

  fun setThresholdsLearnEnabled(
    keys: Set<SmartSleepThresholdKey>,
    enabled: Boolean,
  ) {
    if (keys.isEmpty()) return
    Timber.d("User action: setThresholdsLearnEnabled count=${keys.size} enabled=$enabled")
    updateSleepTimerSettings { current ->
      keys.fold(current) { acc, key -> acc.withThresholdLearnEnabled(key, enabled) }
    }
  }

  fun setThresholdEnabled(
    key: SmartSleepThresholdKey,
    enabled: Boolean,
  ) {
    Timber.d("User action: setThresholdEnabled key=$key enabled=$enabled")
    updateSleepTimerSettings { it.withThresholdEnabled(key, enabled) }
  }

  fun setAllThresholdsLearnEnabled(enabled: Boolean) {
    Timber.d("User action: setAllThresholdsLearnEnabled $enabled")
    updateSleepTimerSettings { it.withAllLearnEnabled(enabled) }
  }

  fun resetLearnedThreshold(key: SmartSleepThresholdKey) {
    Timber.d("User action: resetLearnedThreshold $key")
    playback.resetLearnedThreshold(key)
  }

  fun resetLearnedThresholds(keys: Set<SmartSleepThresholdKey>) {
    if (keys.isEmpty()) return
    Timber.d("User action: resetLearnedThresholds count=${keys.size}")
    playback.resetLearnedThresholds(keys)
  }

  fun resetAllLearnedThresholds() {
    Timber.d("User action: resetAllLearnedThresholds")
    playback.resetAllLearnedThresholds()
    refreshTelemetryStats()
  }

  fun startLiveSignals() {
    if (liveSignalsJob?.isActive == true) return
    val generation = ++liveSignalsGeneration
    liveSignalsJob =
      viewModelScope.launch {
        try {
          signalCollector.start(LIVE_SIGNAL_CLIENT_ID)
          while (isActive) {
            val settings = sleepTimerSettings.value
            val learned = smartSleepLearnedState.value
            _liveSignals.value =
              withContext(ioDispatcher) {
                signalCollector
                  .collectSignals(
                    elapsedRealtimeMs = elapsedRealtimeProvider(),
                    resolved = settings.resolve(learned),
                    nowZoned = ZonedDateTime.now(clock),
                    consumerId = LIVE_SIGNAL_CLIENT_ID,
                  ).snapshot
              }
            delay(LIVE_SIGNAL_TICK_MS)
          }
        } catch (ex: CancellationException) {
          throw ex
        } catch (ex: Exception) {
          Timber.w(ex, "Live signal preview stopped")
        } finally {
          if (generation == liveSignalsGeneration) {
            signalCollector.stop(LIVE_SIGNAL_CLIENT_ID)
            _liveSignals.value = null
            liveSignalsJob = null
          }
        }
      }
  }

  fun stopLiveSignals() {
    liveSignalsGeneration++
    liveSignalsJob?.cancel()
    liveSignalsJob = null
    signalCollector.stop(LIVE_SIGNAL_CLIENT_ID)
    _liveSignals.value = null
  }

  fun hasLocationPermission(): Boolean = travelContextProvider.hasLocationPermission()

  fun hasActivityRecognitionPermission(): Boolean = travelContextProvider.hasActivityRecognitionPermission()

  fun shouldPromptSmartSleepPermissionsOnce(): Boolean =
    !playback.wasSmartSleepPermissionsPromptedOnce() &&
      (!hasLocationPermission() || !hasActivityRecognitionPermission())

  fun markSmartSleepPermissionsPromptedOnce() {
    Timber.d("Smart sleep permissions prompted once")
    playback.setSmartSleepPermissionsPromptedOnce(true)
  }

  fun onLocationPermissionResult(granted: Boolean) {
    Timber.d("Smart sleep location permission result: granted=$granted")
    if (!granted && playback.getSleepTimerSettings().suppressAboveSpeedEnabled) {
      updateSleepTimerSettings { it.copy(suppressAboveSpeedEnabled = false) }
    }
  }

  fun refreshTelemetryStats() {
    viewModelScope.launch(ioDispatcher) {
      refreshTelemetryStatsInternal()
    }
  }

  fun optimizeAllKnobsNow() {
    if (_isOptimizingKnobs.value) return
    Timber.d("User action: optimizeAllKnobsNow")
    viewModelScope.launch {
      _isOptimizingKnobs.value = true
      try {
        val settings = playback.getSleepTimerSettings()
        val learned = playback.getSmartSleepLearnedState()
        val result =
          withContext(computeDispatcher) {
            val sessions = telemetryStore.loadReplayableSessions()
            replayOptimizer.optimize(
              settings = settings,
              currentLearned = learned,
              sessions = sessions,
              nowEpochMs = clock.millis(),
            )
          }
        val latestSettings = playback.getSleepTimerSettings()
        val committed =
          playback.commitOptimizedLearnedState(
            baseline = learned,
            optimized = result.updatedState,
            latestSettings = latestSettings,
          )
        _telemetryStats.value =
          withContext(ioDispatcher) {
            telemetryStore.getStorageStats(
              maxStorageMb = latestSettings.localTelemetryMaxStorageMb,
              lastOptimizedAtEpochMs = committed.lastOptimizedAtEpochMs,
              lastReplayLoss = committed.lastReplayLoss,
            )
          }
        _lastOptimizationStatus.value =
          if (result.sessionsEvaluated == 0 && result.optimizedKnobsCount == 0) {
            SmartSleepOptimizationStatus.InsufficientSessions
          } else {
            SmartSleepOptimizationStatus.Success(
              sessions = result.sessionsEvaluated,
              knobs = result.optimizedKnobsCount,
            )
          }
      } catch (ex: CancellationException) {
        throw ex
      } catch (ex: Exception) {
        Timber.w(ex, "Unable to optimize smart sleep knobs")
        _lastOptimizationStatus.value = SmartSleepOptimizationStatus.Failed(ex.message)
      } finally {
        _isOptimizingKnobs.value = false
      }
    }
  }

  fun exportLocalTelemetryZip(cacheDir: File): File? {
    Timber.d("User action: exportLocalTelemetryZip")
    val targetZip = File(cacheDir, EXPORT_DATASET_FILE_NAME)
    val settings = playback.getSleepTimerSettings()
    val learned = playback.getSmartSleepLearnedState()
    return telemetryStore.exportDatasetZip(
      targetZipFile = targetZip,
      settings = settings,
      learnedState = learned,
    )
  }

  fun wipeLocalTelemetry(cacheDir: File? = null) {
    Timber.d("User action: wipeLocalTelemetry")
    viewModelScope.launch(ioDispatcher) {
      telemetryStore.wipeAll()
      cacheDir?.let { dir ->
        val cachedZip = File(dir, EXPORT_DATASET_FILE_NAME)
        if (cachedZip.exists() && !cachedZip.delete()) {
          Timber.w("Unable to delete cached telemetry export zip: ${cachedZip.name}")
        }
      }
      refreshTelemetryStatsInternal()
    }
  }

  fun preferSoftwareCodecsEnabled(value: Boolean) {
    Timber.d("User action: preferSoftwareCodecsEnabled $value")
    _softwareCodecsEnabled.value = value
    playback.saveSoftwareCodecsEnabled(value)
  }

  fun preferAudioFocusLossPolicy(policy: AudioFocusLossPolicy) {
    Timber.d("User action: preferAudioFocusLossPolicy $policy")
    _audioFocusLossPolicy.value = policy
    playback.saveAudioFocusLossPolicy(policy)
  }

  override fun onCleared() {
    super.onCleared()
    stopResetChimePreview()
  }

  private inline fun updateSleepTimerSettings(transform: (SleepTimerSettings) -> SleepTimerSettings) {
    val updated = transform(playback.getSleepTimerSettings()).clamped()
    playback.saveSleepTimerSettings(updated)
  }

  private fun refreshTelemetryStatsInternal() {
    val settings = playback.getSleepTimerSettings()
    val learned = playback.getSmartSleepLearnedState()
    _telemetryStats.value =
      telemetryStore.getStorageStats(
        maxStorageMb = settings.localTelemetryMaxStorageMb,
        lastOptimizedAtEpochMs = learned.lastOptimizedAtEpochMs,
        lastReplayLoss = learned.lastReplayLoss,
      )
  }

  companion object {
    const val EXPORT_DATASET_FILE_NAME = "lissen_smart_sleep_dataset.zip"
    const val LIVE_SIGNAL_CLIENT_ID = "settings-live-preview"
    const val LIVE_SIGNAL_TICK_MS = 1_000L
    private const val BYTES_PER_MB = 1024L * 1024L
  }
}

private fun RewindOnPauseSettings.secondsOrNull(): Int? = seconds.takeIf { enabled }

private fun SleepTimerSettings.fadeSecondsOrNull(): Int? = fadeSeconds.takeIf { fadeEnabled }

private fun LearnableInt.merged(
  manualValue: Int?,
  learnEnabled: Boolean?,
): LearnableInt =
  copy(
    manualValue = manualValue ?: this.manualValue,
    learnEnabled = learnEnabled ?: this.learnEnabled,
  )

private fun LearnableFloat.merged(
  manualValue: Float?,
  learnEnabled: Boolean?,
): LearnableFloat =
  copy(
    manualValue = manualValue ?: this.manualValue,
    learnEnabled = learnEnabled ?: this.learnEnabled,
  )

private fun SleepTimerSettings.withThresholdLearnEnabled(
  key: SmartSleepThresholdKey,
  enabled: Boolean,
): SleepTimerSettings =
  when (key) {
    SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> {
      copy(scheduleStartMinutes = scheduleStartMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> {
      copy(scheduleEndMinutes = scheduleEndMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
      copy(nightstandBaseMinutes = nightstandBaseMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
      copy(mattressStillnessMinutes = mattressStillnessMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
      copy(mattressTossThresholdMs2 = mattressTossThresholdMs2.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
      copy(handheldTremorRmsMs2 = handheldTremorRmsMs2.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
      copy(gyroHandheldThresholdRadS = gyroHandheldThresholdRadS.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
      copy(darkLuxThreshold = darkLuxThreshold.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
      copy(brightLuxThreshold = brightLuxThreshold.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.CANARY_FADE_SECONDS -> {
      copy(canaryFadeSeconds = canaryFadeSeconds.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> {
      copy(shakeThresholdMs2 = shakeThresholdMs2.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> {
      copy(extraPreFadeRewindMinutes = extraPreFadeRewindMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
      copy(quietVolumeThreshold = quietVolumeThreshold.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
      copy(dimScreenThreshold = dimScreenThreshold.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
      copy(alarmProximityMaxHours = alarmProximityMaxHours.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
      copy(lockDurationRampMinutes = lockDurationRampMinutes.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
      copy(speedThresholdKmh = speedThresholdKmh.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
      copy(cabinPressureThresholdHpa = cabinPressureThresholdHpa.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.DARK_LUX_BOOST -> {
      copy(darkLuxBoost = darkLuxBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> {
      copy(brightLuxSlowdown = brightLuxSlowdown.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> {
      copy(circadianNightBoost = circadianNightBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> {
      copy(daytimeSlowdown = daytimeSlowdown.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.CHARGING_BOOST -> {
      copy(chargingBoost = chargingBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.DND_BOOST -> {
      copy(dndBoost = dndBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.NEXT_ALARM_BOOST -> {
      copy(nextAlarmBoost = nextAlarmBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.FACE_DOWN_BOOST -> {
      copy(faceDownBoost = faceDownBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.QUIET_DIM_BOOST -> {
      copy(quietDimBoost = quietDimBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.LOCK_DURATION_BOOST -> {
      copy(lockDurationBoost = lockDurationBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> {
      copy(wifiFlightBoost = wifiFlightBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> {
      copy(cellularSlowdown = cellularSlowdown.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> {
      copy(bluetoothAudioBoost = bluetoothAudioBoost.copy(learnEnabled = enabled))
    }

    SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
      copy(speakerLoudSlowdown = speakerLoudSlowdown.copy(learnEnabled = enabled))
    }
  }
