package org.grakovne.lissen.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.ReplayableSessionRecord
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.persistence.preferences.FakeSharedPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.playback.EqualizerBandProvider
import org.grakovne.lissen.playback.EqualizerCapabilities
import org.grakovne.lissen.playback.smart.ReplayOptimizationResult
import org.grakovne.lissen.playback.smart.SmartSleepChimePlayer
import org.grakovne.lissen.playback.smart.SmartSleepReplayOptimizer
import org.grakovne.lissen.playback.smart.SmartSleepSignalCollector
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSettingsViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val playback = mockk<PlaybackPreferences>(relaxed = true)
  private val equalizerBandProvider = mockk<EqualizerBandProvider>(relaxed = true)
  private val telemetryStore = mockk<SmartSleepTelemetryStore>(relaxed = true)
  private val replayOptimizer = mockk<SmartSleepReplayOptimizer>(relaxed = true)
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val chimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
  private val fixedClock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)

  private lateinit var settingsFlow: MutableStateFlow<SleepTimerSettings>
  private lateinit var learnedStateFlow: MutableStateFlow<SmartSleepLearnedState>
  private lateinit var viewModel: PlaybackSettingsViewModel

  private fun buildViewModel(
    playback: PlaybackPreferences = this.playback,
    signalCollector: SmartSleepSignalCollector = mockk(relaxed = true),
    chimePlayer: SmartSleepChimePlayer = this.chimePlayer,
    elapsedRealtimeProvider: () -> Long = { 0L },
  ): PlaybackSettingsViewModel =
    PlaybackSettingsViewModel(
      playback = playback,
      equalizerBandProvider = equalizerBandProvider,
      telemetryStore = telemetryStore,
      replayOptimizer = replayOptimizer,
      travelContextProvider = travelContextProvider,
      signalCollector = signalCollector,
      chimePlayer = chimePlayer,
      clock = fixedClock,
      ioDispatcher = testDispatcher,
      computeDispatcher = testDispatcher,
      elapsedRealtimeProvider = elapsedRealtimeProvider,
    )

  private fun buildRealPreferencesViewModel(
    initialSettings: SleepTimerSettings = SleepTimerSettings.Default,
    initialLearned: SmartSleepLearnedState = SmartSleepLearnedState.Empty,
    signalCollector: SmartSleepSignalCollector = mockk(relaxed = true),
    chimePlayer: SmartSleepChimePlayer = this.chimePlayer,
    elapsedRealtimeProvider: () -> Long = { 0L },
  ): Pair<PlaybackPreferences, PlaybackSettingsViewModel> {
    val fakePrefs = FakeSharedPreferences()
    val fakeContext = mockk<Context>(relaxed = true)
    every { fakeContext.getSharedPreferences(any(), any()) } returns fakePrefs
    val store = SecurePreferenceStore(fakeContext)
    val realPlayback = PlaybackPreferences(store, LibraryPreferences(store))
    realPlayback.saveSleepTimerSettings(initialSettings)
    realPlayback.saveSmartSleepLearnedState(initialLearned)
    val realViewModel =
      PlaybackSettingsViewModel(
        playback = realPlayback,
        equalizerBandProvider = equalizerBandProvider,
        telemetryStore = telemetryStore,
        replayOptimizer = replayOptimizer,
        travelContextProvider = travelContextProvider,
        signalCollector = signalCollector,
        chimePlayer = chimePlayer,
        clock = fixedClock,
        ioDispatcher = testDispatcher,
        computeDispatcher = testDispatcher,
        elapsedRealtimeProvider = elapsedRealtimeProvider,
      )
    return realPlayback to realViewModel
  }

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)

    settingsFlow = MutableStateFlow(SleepTimerSettings.Default)
    learnedStateFlow = MutableStateFlow(SmartSleepLearnedState.Empty)

    every { playback.getPlaybackVolumeBoost() } returns 0
    every { playback.getSeekTime() } returns SeekTime.Default
    every { playback.getSleepTimerSettings() } answers { settingsFlow.value }
    every { playback.sleepTimerSettingsFlow } returns settingsFlow
    every { playback.saveSleepTimerSettings(any()) } answers {
      settingsFlow.value = firstArg<SleepTimerSettings>().clamped()
    }
    every { playback.getSmartSleepLearnedState() } answers { learnedStateFlow.value }
    every { playback.smartSleepLearnedStateFlow } returns learnedStateFlow
    every { playback.saveSmartSleepLearnedState(any()) } answers {
      learnedStateFlow.value = firstArg<SmartSleepLearnedState>().clamped()
    }
    every { playback.updateSmartSleepLearnedState(any()) } answers {
      val transform = firstArg<(SmartSleepLearnedState) -> SmartSleepLearnedState>()
      val updated = transform(learnedStateFlow.value).clamped()
      learnedStateFlow.value = updated
      updated
    }
    every { playback.commitOptimizedLearnedState(any(), any(), any()) } answers {
      val optimized = secondArg<SmartSleepLearnedState>()
      val latest = learnedStateFlow.value
      val merged =
        optimized
          .copy(
            trainedSessionsCount = maxOf(latest.trainedSessionsCount, optimized.trainedSessionsCount),
            lastOptimizedAtEpochMs = optimized.lastOptimizedAtEpochMs ?: latest.lastOptimizedAtEpochMs,
            lastReplayLoss = optimized.lastReplayLoss ?: latest.lastReplayLoss,
            lastUnrescuedExpiry = latest.lastUnrescuedExpiry,
          ).clamped()
      learnedStateFlow.value = merged
      merged
    }
    every { playback.resetLearnedThresholds(any()) } answers {
      val keys = firstArg<Iterable<SmartSleepThresholdKey>>()
      learnedStateFlow.value = keys.fold(learnedStateFlow.value) { acc, key -> acc.clearKey(key) }
    }
    every { playback.getRewindOnPause() } returns RewindOnPauseSettings.Default
    every { playback.getEqualizer() } returns EqualizerSettings.Default
    every { playback.getSoftwareCodecsEnabled() } returns false
    every { playback.wasSmartSleepPermissionsPromptedOnce() } returns false
    var nextChimeToken = 0L
    every { chimePlayer.play(any(), any()) } answers { ++nextChimeToken }
    coEvery { equalizerBandProvider.getCapabilities() } returns EqualizerCapabilities.Unavailable
    every { telemetryStore.getStorageStats(any(), any(), any()) } answers {
      TelemetryStorageStats(
        sessionCount = 0,
        labeledSessionCount = 0,
        rawWaveformHours = 0f,
        usedBytes = 0L,
        budgetBytes = firstArg<Int>().toLong() * 1024L * 1024L,
        lastOptimizedAtEpochMs = secondArg(),
        lastReplayLoss = thirdArg(),
      )
    }

    viewModel = buildViewModel()
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Nested
  inner class VolumeBoost {
    @Test
    fun `preferPlaybackVolumeBoost updates StateFlow`() {
      viewModel.preferPlaybackVolumeBoost(12)
      assertEquals(12, viewModel.preferredPlaybackVolumeBoost.value)
    }

    @Test
    fun `preferPlaybackVolumeBoost saves to preferences`() {
      viewModel.preferPlaybackVolumeBoost(6)
      verify { playback.savePlaybackVolumeBoost(6) }
    }
  }

  @Nested
  inner class Equalizer {
    @Test
    fun `preferEqualizerGain grows the gains up to the band and persists`() {
      viewModel.preferEqualizerGain(band = 2, db = 3)

      assertEquals(listOf(0, 0, 3), viewModel.equalizer.value.gains)
      verify { playback.saveEqualizer(EqualizerSettings.Default.copy(gains = listOf(0, 0, 3))) }
    }

    @Test
    fun `resetEqualizer clears the gains and persists`() {
      viewModel.preferEqualizerGain(band = 0, db = 5)

      viewModel.resetEqualizer()

      assertTrue(
        viewModel.equalizer.value.gains
          .isEmpty(),
      )
      verify { playback.saveEqualizer(EqualizerSettings.Default.copy(gains = emptyList())) }
    }
  }

  @Nested
  inner class SeekTimePreference {
    @Test
    fun `preferForward updates seek forward`() {
      viewModel.preferForward(60)
      assertEquals(60, viewModel.seekTime.value.forward)
    }

    @Test
    fun `preferRewind updates seek rewind`() {
      viewModel.preferRewind(30)
      assertEquals(30, viewModel.seekTime.value.rewind)
    }

    @Test
    fun `preferForward preserves rewind value`() {
      viewModel.preferForward(60)
      assertEquals(SeekTime.Default.rewind, viewModel.seekTime.value.rewind)
    }

    @Test
    fun `preferRewind preserves forward value`() {
      viewModel.preferRewind(10)
      assertEquals(SeekTime.Default.forward, viewModel.seekTime.value.forward)
    }
  }

  @Nested
  inner class RewindOnPausePreference {
    @Test
    fun `rewind on pause is initialized from preferences`() {
      every { playback.getRewindOnPause() } returns RewindOnPauseSettings(enabled = true, seconds = 10)

      assertEquals(10, buildViewModel().rewindOnPause.value)
    }

    @Test
    fun `a stored rewind that is off reads as none`() {
      assertNull(viewModel.rewindOnPause.value)
    }

    @Test
    fun `preferRewindOnPause switches on with the seconds and persists`() {
      viewModel.preferRewindOnPause(10)

      assertEquals(10, viewModel.rewindOnPause.value)
      verify { playback.saveRewindOnPause(RewindOnPauseSettings(enabled = true, seconds = 10)) }
    }

    @Test
    fun `preferRewindOnPause off persists as disabled`() {
      every { playback.getRewindOnPause() } returns RewindOnPauseSettings(enabled = true, seconds = 10)

      viewModel.preferRewindOnPause(null)

      assertNull(viewModel.rewindOnPause.value)
      verify { playback.saveRewindOnPause(RewindOnPauseSettings(enabled = false, seconds = 10)) }
    }
  }

  @Nested
  inner class SleepTimerFadePreference {
    @Test
    fun `fade state is initialized from preferences`() {
      settingsFlow.value = SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45)

      assertEquals(45, buildViewModel().sleepTimerFade.value)
    }

    @Test
    fun `a stored fade that is off reads as none`() {
      assertNull(viewModel.sleepTimerFade.value)
    }

    @Test
    fun `preferSleepTimerFade switches on with the seconds and persists`() {
      viewModel.preferSleepTimerFade(45)

      assertEquals(45, viewModel.sleepTimerFade.value)
      verify { playback.saveSleepTimerSettings(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45)) }
    }

    @Test
    fun `preferSleepTimerFade off persists as disabled`() {
      settingsFlow.value = SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45)

      viewModel.preferSleepTimerFade(null)

      assertNull(viewModel.sleepTimerFade.value)
      verify { playback.saveSleepTimerSettings(SleepTimerSettings(fadeEnabled = false, fadeSeconds = 45)) }
    }
  }

  @Nested
  inner class ProjectionCap {
    @Test
    fun `prefer max projection clamps and persists`() {
      viewModel.preferMaxProjection(null)
      verify { playback.saveSleepTimerSettings(match { !it.maxProjectionEnabled && it.maxProjectionMinutes == 120 }) }

      viewModel.preferMaxProjection(240)
      verify { playback.saveSleepTimerSettings(match { it.maxProjectionEnabled && it.maxProjectionMinutes == 240 }) }

      viewModel.preferMaxProjection(5)
      verify { playback.saveSleepTimerSettings(match { it.maxProjectionMinutes == 15 }) }

      viewModel.preferMaxProjection(10_000)
      verify { playback.saveSleepTimerSettings(match { it.maxProjectionMinutes == 480 }) }
    }
  }

  @Nested
  inner class Toggles {
    @Test
    fun `saveDefaultTimerOption updates StateFlow and preferences`() {
      val option = DurationTimerOption(600)

      viewModel.saveDefaultTimerOption(option)

      assertEquals(option, viewModel.defaultTimerOption.value)
      verify { playback.saveDefaultTimerOption(option) }
    }

    @Test
    fun `saveDefaultTimerOption supports SmartTimerOption`() {
      viewModel.saveDefaultTimerOption(SmartTimerOption)

      assertEquals(SmartTimerOption, viewModel.defaultTimerOption.value)
      verify { playback.saveDefaultTimerOption(SmartTimerOption) }
    }

    @Test
    fun `preferAudioFocusLossPolicy updates StateFlow and preferences`() {
      viewModel.preferAudioFocusLossPolicy(AudioFocusLossPolicy.LOWER_VOLUME)

      assertEquals(AudioFocusLossPolicy.LOWER_VOLUME, viewModel.audioFocusLossPolicy.value)
      verify { playback.saveAudioFocusLossPolicy(AudioFocusLossPolicy.LOWER_VOLUME) }
    }

    @Test
    fun `preferSoftwareCodecsEnabled updates StateFlow and preferences`() {
      viewModel.preferSoftwareCodecsEnabled(true)

      assertTrue(viewModel.softwareCodecsEnabled.value)
      assertFalse(viewModel.softwareCodecsEnabledOnStart)
      verify { playback.saveSoftwareCodecsEnabled(true) }
    }
  }

  @Nested
  inner class SmartSleepReactiveFlows {
    @Test
    fun `sleepTimerSettings reacts live to preference flow emissions`() {
      val updated = SleepTimerSettings.Default.copy(scheduleEnabled = false, ambientSoundMode = AmbientSoundMode.SOFT_RAIN)

      settingsFlow.value = updated

      assertEquals(updated, viewModel.sleepTimerSettings.value)
    }

    @Test
    fun `smartSleepLearnedState reacts live to background learner updates`() {
      val learned = SmartSleepLearnedState(nightstandBaseMinutes = 26, darkLuxBoost = 1.35f, trainedSessionsCount = 7)

      learnedStateFlow.value = learned

      assertEquals(learned, viewModel.smartSleepLearnedState.value)
    }
  }

  @Nested
  inner class LiveSignalPreview {
    @Test
    fun `startLiveSignals publishes a snapshot then stop releases the collector lease`() {
      val collector = mockk<SmartSleepSignalCollector>(relaxed = true)
      val snapshot =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = 0L,
          localMinuteOfDay = 0,
          screenInteractive = true,
          linearAccelRms3s = 0f,
          linearAccelP9560s = 0f,
          linearAccelPeak = 0f,
        )
      val collected = mockk<SmartSleepSignalCollector.CollectedSignals>()
      every { collected.snapshot } returns snapshot
      every { collector.collectSignals(any(), any(), any(), any()) } returns collected
      val vm = buildViewModel(signalCollector = collector, elapsedRealtimeProvider = { 0L })

      vm.startLiveSignals()
      testDispatcher.scheduler.runCurrent()

      verify(exactly = 1) { collector.start("settings-live-preview") }
      verify {
        collector.collectSignals(
          elapsedRealtimeMs = 0L,
          resolved = any(),
          nowZoned = any(),
          consumerId = "settings-live-preview",
        )
      }
      assertEquals(snapshot, vm.liveSignals.value)

      vm.stopLiveSignals()
      testDispatcher.scheduler.runCurrent()

      verify(exactly = 1) { collector.stop("settings-live-preview") }
      assertNull(vm.liveSignals.value)

      vm.startLiveSignals()
      testDispatcher.scheduler.runCurrent()

      verify(exactly = 2) { collector.start("settings-live-preview") }
      assertEquals(snapshot, vm.liveSignals.value)
    }
  }

  @Nested
  inner class SmartSleepSettingsMutations {
    @Test
    fun `behavior preference toggles read-modify-save latest settings`() {
      viewModel.preferScheduleEnabled(false)
      viewModel.preferShakeToExtendInFade(false)
      viewModel.preferCreateLastAwakeBookmark(false)
      viewModel.preferSuppressInAndroidAuto(false)
      viewModel.preferSuppressAboveSpeedEnabled(false)
      viewModel.preferStepDetectorEnabled(false)
      viewModel.preferAmbientSoundMode(AmbientSoundMode.BROWN_NOISE)
      viewModel.preferAmbientSoundMinutes(25)
      viewModel.preferAmbientSoundVolume(0.35f)
      viewModel.preferLocalTelemetryEnabled(false)
      viewModel.preferRawWaveformFlightRecorderEnabled(false)
      viewModel.preferAutoReplayOptimizationEnabled(false)

      val latest = viewModel.sleepTimerSettings.value
      assertFalse(latest.scheduleEnabled)
      assertFalse(latest.shakeToExtendInFade)
      assertFalse(latest.createLastAwakeBookmark)
      assertFalse(latest.suppressInAndroidAuto)
      assertFalse(latest.suppressAboveSpeedEnabled)
      assertFalse(latest.stepDetectorEnabled)
      assertEquals(AmbientSoundMode.BROWN_NOISE, latest.ambientSoundMode)
      assertEquals(25, latest.ambientSoundMinutes)
      assertEquals(0.35f, latest.ambientSoundVolume, 0.001f)
      assertFalse(latest.localTelemetryEnabled)
      assertFalse(latest.rawWaveformFlightRecorderEnabled)
      assertFalse(latest.autoReplayOptimizationEnabled)
    }

    @Test
    fun `preferLocalTelemetryMaxStorageMb saves cap prunes store and refreshes stats`() {
      viewModel.preferLocalTelemetryMaxStorageMb(500)

      assertEquals(500, viewModel.sleepTimerSettings.value.localTelemetryMaxStorageMb)
      verify { telemetryStore.pruneToBudget(500) }
      assertEquals(500L * 1024L * 1024L, viewModel.telemetryStats.value.budgetBytes)
    }

    @Test
    fun `updateLearnableInt updates manualValue and learnEnabled with clamping`() {
      viewModel.updateLearnableInt(
        key = SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
        manualValue = 35,
        learnEnabled = false,
      )
      assertEquals(LearnableInt(35, false), viewModel.sleepTimerSettings.value.nightstandBaseMinutes)

      viewModel.updateLearnableInt(
        key = SmartSleepThresholdKey.CANARY_FADE_SECONDS,
        manualValue = 999,
        learnEnabled = true,
      )
      assertEquals(
        LearnableInt(SleepTimerSettings.MAX_CANARY_FADE_SECONDS, true),
        viewModel.sleepTimerSettings.value.canaryFadeSeconds,
      )
    }

    @Test
    fun `updateLearnableFloat updates manualValue and learnEnabled across thresholds and multipliers`() {
      viewModel.updateLearnableFloat(
        key = SmartSleepThresholdKey.SPEED_THRESHOLD_KMH,
        manualValue = 40.0f,
        learnEnabled = false,
      )
      assertEquals(LearnableFloat(40.0f, false), viewModel.sleepTimerSettings.value.speedThresholdKmh)

      viewModel.updateLearnableFloat(
        key = SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
        manualValue = 1.45f,
        learnEnabled = false,
      )
      assertEquals(LearnableFloat(1.45f, false), viewModel.sleepTimerSettings.value.bluetoothAudioBoost)

      viewModel.updateLearnableFloat(
        key = SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
        manualValue = 0.65f,
        learnEnabled = true,
      )
      assertEquals(LearnableFloat(0.65f, true), viewModel.sleepTimerSettings.value.speakerLoudSlowdown)
    }

    @Test
    fun `updateLearnableInt and updateLearnableFloat support all 32 SmartSleepThresholdKey entries`() {
      val intKeys =
        setOf(
          SmartSleepThresholdKey.SCHEDULE_START_MINUTES,
          SmartSleepThresholdKey.SCHEDULE_END_MINUTES,
          SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
          SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES,
          SmartSleepThresholdKey.CANARY_FADE_SECONDS,
          SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES,
          SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS,
          SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES,
        )

      SmartSleepThresholdKey.entries.forEach { key ->
        if (key in intKeys) {
          viewModel.updateLearnableInt(key = key, learnEnabled = false)
        } else {
          viewModel.updateLearnableFloat(key = key, learnEnabled = false)
        }
      }

      val s = viewModel.sleepTimerSettings.value
      val allLearnFlags =
        listOf(
          s.scheduleStartMinutes.learnEnabled,
          s.scheduleEndMinutes.learnEnabled,
          s.nightstandBaseMinutes.learnEnabled,
          s.mattressStillnessMinutes.learnEnabled,
          s.mattressTossThresholdMs2.learnEnabled,
          s.handheldTremorRmsMs2.learnEnabled,
          s.gyroHandheldThresholdRadS.learnEnabled,
          s.darkLuxThreshold.learnEnabled,
          s.brightLuxThreshold.learnEnabled,
          s.canaryFadeSeconds.learnEnabled,
          s.shakeThresholdMs2.learnEnabled,
          s.extraPreFadeRewindMinutes.learnEnabled,
          s.quietVolumeThreshold.learnEnabled,
          s.dimScreenThreshold.learnEnabled,
          s.alarmProximityMaxHours.learnEnabled,
          s.lockDurationRampMinutes.learnEnabled,
          s.speedThresholdKmh.learnEnabled,
          s.cabinPressureThresholdHpa.learnEnabled,
          s.darkLuxBoost.learnEnabled,
          s.brightLuxSlowdown.learnEnabled,
          s.circadianNightBoost.learnEnabled,
          s.daytimeSlowdown.learnEnabled,
          s.chargingBoost.learnEnabled,
          s.dndBoost.learnEnabled,
          s.nextAlarmBoost.learnEnabled,
          s.faceDownBoost.learnEnabled,
          s.quietDimBoost.learnEnabled,
          s.lockDurationBoost.learnEnabled,
          s.wifiFlightBoost.learnEnabled,
          s.cellularSlowdown.learnEnabled,
          s.bluetoothAudioBoost.learnEnabled,
          s.speakerLoudSlowdown.learnEnabled,
        )
      assertEquals(32, SmartSleepThresholdKey.entries.size)
      assertTrue(allLearnFlags.all { !it })
    }

    @Test
    fun `setAllThresholdsLearnEnabled toggles all 32 learnable knobs`() {
      viewModel.setAllThresholdsLearnEnabled(false)
      val manualOnly = viewModel.sleepTimerSettings.value
      assertFalse(manualOnly.scheduleStartMinutes.learnEnabled)
      assertFalse(manualOnly.nightstandBaseMinutes.learnEnabled)
      assertFalse(manualOnly.speedThresholdKmh.learnEnabled)
      assertFalse(manualOnly.bluetoothAudioBoost.learnEnabled)
      assertFalse(manualOnly.speakerLoudSlowdown.learnEnabled)

      viewModel.setAllThresholdsLearnEnabled(true)
      val learnAll = viewModel.sleepTimerSettings.value
      assertTrue(learnAll.scheduleStartMinutes.learnEnabled)
      assertTrue(learnAll.nightstandBaseMinutes.learnEnabled)
      assertTrue(learnAll.speedThresholdKmh.learnEnabled)
      assertTrue(learnAll.bluetoothAudioBoost.learnEnabled)
      assertTrue(learnAll.speakerLoudSlowdown.learnEnabled)
    }

    @Test
    fun `setThresholdsLearnEnabled updates only the requested subset of keys`() {
      val subset =
        setOf(
          SmartSleepThresholdKey.DARK_LUX_BOOST,
          SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
        )

      viewModel.setThresholdsLearnEnabled(subset, enabled = false)

      val updated = viewModel.sleepTimerSettings.value
      assertFalse(updated.darkLuxBoost.learnEnabled)
      assertFalse(updated.cellularSlowdown.learnEnabled)
      assertTrue(updated.nightstandBaseMinutes.learnEnabled)
      assertTrue(updated.scheduleStartMinutes.learnEnabled)
      assertTrue(updated.speedThresholdKmh.learnEnabled)
      assertTrue(updated.bluetoothAudioBoost.learnEnabled)

      viewModel.setThresholdsLearnEnabled(subset, enabled = true)
      val restored = viewModel.sleepTimerSettings.value
      assertTrue(restored.darkLuxBoost.learnEnabled)
      assertTrue(restored.cellularSlowdown.learnEnabled)
    }

    @Test
    fun `setThresholdEnabled persists only the named multiplier`() {
      val (realPlayback, viewModel) = buildRealPreferencesViewModel()

      viewModel.setThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, false)

      val saved = realPlayback.getSleepTimerSettings()
      assertFalse(saved.dndBoost.enabled)
      assertTrue(saved.chargingBoost.enabled)
      assertTrue(saved.darkLuxThreshold.enabled)
    }

    @Test
    fun `resetLearnedThreshold resetLearnedThresholds and resetAllLearnedThresholds delegate to preferences`() {
      viewModel.resetLearnedThreshold(SmartSleepThresholdKey.DARK_LUX_THRESHOLD)
      verify { playback.resetLearnedThreshold(SmartSleepThresholdKey.DARK_LUX_THRESHOLD) }

      learnedStateFlow.value =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 25,
          darkLuxBoost = 1.4f,
          speedThresholdKmh = 35f,
        )
      val multiplierKeys = setOf(SmartSleepThresholdKey.DARK_LUX_BOOST)
      viewModel.resetLearnedThresholds(multiplierKeys)
      verify { playback.resetLearnedThresholds(multiplierKeys) }
      assertNull(viewModel.smartSleepLearnedState.value.darkLuxBoost)
      assertEquals(25, viewModel.smartSleepLearnedState.value.nightstandBaseMinutes)
      assertEquals(35f, viewModel.smartSleepLearnedState.value.speedThresholdKmh)

      viewModel.resetAllLearnedThresholds()
      verify { playback.resetAllLearnedThresholds() }
    }
  }

  @Nested
  inner class SmartSleepPermissions {
    @Test
    fun `permission queries delegate to travelContextProvider`() {
      every { travelContextProvider.hasLocationPermission() } returns true
      every { travelContextProvider.hasActivityRecognitionPermission() } returns false

      assertTrue(viewModel.hasLocationPermission())
      assertFalse(viewModel.hasActivityRecognitionPermission())
    }

    @Test
    fun `shouldPromptSmartSleepPermissionsOnce is true only once when any permission is missing`() {
      every { playback.wasSmartSleepPermissionsPromptedOnce() } returns false
      every { travelContextProvider.hasLocationPermission() } returns false
      every { travelContextProvider.hasActivityRecognitionPermission() } returns true
      assertTrue(viewModel.shouldPromptSmartSleepPermissionsOnce())

      every { travelContextProvider.hasLocationPermission() } returns true
      every { travelContextProvider.hasActivityRecognitionPermission() } returns true
      assertFalse(viewModel.shouldPromptSmartSleepPermissionsOnce())

      every { travelContextProvider.hasLocationPermission() } returns false
      every { playback.wasSmartSleepPermissionsPromptedOnce() } returns true
      assertFalse(viewModel.shouldPromptSmartSleepPermissionsOnce())
    }

    @Test
    fun `markSmartSleepPermissionsPromptedOnce persists flag`() {
      viewModel.markSmartSleepPermissionsPromptedOnce()
      verify { playback.setSmartSleepPermissionsPromptedOnce(true) }
    }

    @Test
    fun `onLocationPermissionResult disables speed suppression cleanly when denied`() {
      assertTrue(viewModel.sleepTimerSettings.value.suppressAboveSpeedEnabled)

      viewModel.onLocationPermissionResult(granted = false)

      assertFalse(viewModel.sleepTimerSettings.value.suppressAboveSpeedEnabled)
    }

    @Test
    fun `onLocationPermissionResult preserves speed suppression when granted`() {
      viewModel.preferSuppressAboveSpeedEnabled(true)

      viewModel.onLocationPermissionResult(granted = true)

      assertTrue(viewModel.sleepTimerSettings.value.suppressAboveSpeedEnabled)
    }
  }

  @Nested
  inner class TelemetryAndOptimizer {
    @Test
    fun `optimizeAllKnobsNow persists atomically preserving concurrent lastUnrescuedExpiry and reports Success`() {
      val sessions = emptyList<ReplayableSessionRecord>()
      val concurrentExpiry =
        LastUnrescuedExpiry(
          bookId = "book-1",
          expiryEpochMs = fixedClock.millis() - 5_000L,
          rewoundToBookSeconds = 420.0,
          appliedExtraRewindMinutes = 2,
          surface = SmartSleepSurface.MATTRESS,
        )
      val optimizedState =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 24,
          trainedSessionsCount = 6,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.25f,
          lastUnrescuedExpiry = null,
        )
      every { telemetryStore.loadReplayableSessions(any()) } returns sessions
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = any(),
          sessions = sessions,
          nowEpochMs = fixedClock.millis(),
        )
      } answers {
        // Simulate a concurrent expiry written while optimization was running.
        learnedStateFlow.value = learnedStateFlow.value.copy(lastUnrescuedExpiry = concurrentExpiry)
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 3.5f,
          finalLoss = 1.25f,
          sessionsEvaluated = 6,
          optimizedKnobsCount = 3,
        )
      }
      every {
        telemetryStore.getStorageStats(
          maxStorageMb = any(),
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.25f,
        )
      } returns
        TelemetryStorageStats(
          sessionCount = 6,
          labeledSessionCount = 6,
          rawWaveformHours = 1.5f,
          usedBytes = 4L * 1024L * 1024L,
          budgetBytes = 250L * 1024L * 1024L,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.25f,
        )

      assertEquals(SmartSleepOptimizationStatus.Idle, viewModel.lastOptimizationStatus.value)

      viewModel.optimizeAllKnobsNow()

      verify {
        playback.commitOptimizedLearnedState(
          baseline = SmartSleepLearnedState.Empty,
          optimized = optimizedState,
          latestSettings = SleepTimerSettings.Default,
        )
      }
      assertEquals(optimizedState.copy(lastUnrescuedExpiry = concurrentExpiry), viewModel.smartSleepLearnedState.value)
      assertFalse(viewModel.isOptimizingKnobs.value)
      assertEquals(6, viewModel.telemetryStats.value.sessionCount)
      assertEquals(fixedClock.millis(), viewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertEquals(
        SmartSleepOptimizationStatus.Success(sessions = 6, knobs = 3),
        viewModel.lastOptimizationStatus.value,
      )
    }

    @Test
    fun `optimizeAllKnobsNow reports InsufficientSessions when optimizer evaluates zero sessions and knobs`() {
      every { telemetryStore.loadReplayableSessions(any()) } returns emptyList()
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = any(),
          sessions = any(),
          nowEpochMs = fixedClock.millis(),
        )
      } returns
        ReplayOptimizationResult(
          updatedState = SmartSleepLearnedState.Empty,
          initialLoss = 0f,
          finalLoss = 0f,
          sessionsEvaluated = 0,
          optimizedKnobsCount = 0,
        )

      viewModel.optimizeAllKnobsNow()

      assertEquals(SmartSleepOptimizationStatus.InsufficientSessions, viewModel.lastOptimizationStatus.value)
      assertFalse(viewModel.isOptimizingKnobs.value)
    }

    @Test
    fun `optimizeAllKnobsNow rethrows CancellationException without setting Failed status`() {
      every { telemetryStore.loadReplayableSessions(any()) } throws CancellationException("cancelled")

      viewModel.optimizeAllKnobsNow()

      assertFalse(viewModel.isOptimizingKnobs.value)
      assertEquals(SmartSleepOptimizationStatus.Idle, viewModel.lastOptimizationStatus.value)
      verify(exactly = 0) { playback.commitOptimizedLearnedState(any(), any(), any()) }
      verify(exactly = 0) { playback.updateSmartSleepLearnedState(any()) }
    }

    @Test
    fun `exportLocalTelemetryZip writes dataset zip in cacheDir without redundant stats refresh`(
      @TempDir tempDir: File,
    ) {
      val targetSlot = slot<File>()
      every {
        telemetryStore.exportDatasetZip(
          targetZipFile = capture(targetSlot),
          settings = any(),
          learnedState = any(),
        )
      } answers {
        targetSlot.captured.apply { writeText("zip-bytes") }
      }

      val exported = viewModel.exportLocalTelemetryZip(tempDir)

      assertNotNull(exported)
      assertEquals(File(tempDir, "lissen_smart_sleep_dataset.zip"), exported)
      verify(exactly = 1) { telemetryStore.getStorageStats(any(), any(), any()) }
    }

    @Test
    fun `wipeLocalTelemetry deletes telemetry store data cached export zip and refreshes stats`(
      @TempDir tempDir: File,
    ) {
      val cachedExport =
        File(tempDir, PlaybackSettingsViewModel.EXPORT_DATASET_FILE_NAME).apply {
          writeText("stale-zip")
        }
      assertTrue(cachedExport.exists())

      viewModel.wipeLocalTelemetry(tempDir)

      verify { telemetryStore.wipeAll() }
      assertFalse(cachedExport.exists())
      verify(atLeast = 2) { telemetryStore.getStorageStats(any(), any(), any()) }
      assertEquals(0, viewModel.telemetryStats.value.sessionCount)
    }

    @Test
    fun `optimizeAllKnobsNow clears optimizing state and reports Failed status on error`() {
      every { telemetryStore.loadReplayableSessions(any()) } throws IllegalStateException("corrupt")

      viewModel.optimizeAllKnobsNow()

      assertFalse(viewModel.isOptimizingKnobs.value)
      assertEquals(SmartSleepOptimizationStatus.Failed("corrupt"), viewModel.lastOptimizationStatus.value)
    }

    @Test
    fun `inject constructor initializes default state cleanly`() {
      val hiltVm =
        PlaybackSettingsViewModel(
          playback = playback,
          equalizerBandProvider = equalizerBandProvider,
          telemetryStore = telemetryStore,
          replayOptimizer = replayOptimizer,
          travelContextProvider = travelContextProvider,
          signalCollector = mockk(relaxed = true),
          chimePlayer = chimePlayer,
          clock = fixedClock,
        )

      assertEquals(SleepTimerSettings.Default, hiltVm.sleepTimerSettings.value)
      assertEquals(SmartSleepLearnedState.Empty, hiltVm.smartSleepLearnedState.value)
    }

    @Test
    fun `optimizeAllKnobsNow does not overwrite a knob reset by the user mid-optimization`() {
      val baseline =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 25,
          mattressStillnessMinutes = 18,
          darkLuxBoost = 1.30f,
          trainedSessionsCount = 4,
        )
      val (realPlayback, realViewModel) = buildRealPreferencesViewModel(initialLearned = baseline)
      val optimizedState =
        baseline.copy(
          nightstandBaseMinutes = 31,
          mattressStillnessMinutes = 21,
          darkLuxBoost = 1.42f,
          trainedSessionsCount = 6,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.1f,
        )

      every { telemetryStore.loadReplayableSessions(any()) } returns emptyList()
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = baseline,
          sessions = emptyList(),
          nowEpochMs = fixedClock.millis(),
        )
      } answers {
        // User resets nightstandBaseMinutes while background optimization is in flight.
        realViewModel.resetLearnedThreshold(SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES)
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 2.8f,
          finalLoss = 1.1f,
          sessionsEvaluated = 6,
          optimizedKnobsCount = 3,
        )
      }

      realViewModel.optimizeAllKnobsNow()

      val persisted = realPlayback.getSmartSleepLearnedState()
      assertNull(persisted.nightstandBaseMinutes)
      assertEquals(21, persisted.mattressStillnessMinutes)
      assertEquals(1.42f, persisted.darkLuxBoost)
      assertEquals(persisted, realViewModel.smartSleepLearnedState.value)
      assertEquals(fixedClock.millis(), realViewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertEquals(1.1f, realViewModel.telemetryStats.value.lastReplayLoss)
      assertEquals(
        SmartSleepOptimizationStatus.Success(sessions = 6, knobs = 3),
        realViewModel.lastOptimizationStatus.value,
      )
      assertFalse(realViewModel.isOptimizingKnobs.value)
    }

    @Test
    fun `optimizeAllKnobsNow skips committing knobs toggled to learnEnabled false mid-optimization`() {
      val baseline =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 25,
          darkLuxBoost = 1.30f,
          canaryFadeSeconds = 35,
          trainedSessionsCount = 5,
        )
      val (realPlayback, realViewModel) = buildRealPreferencesViewModel(initialLearned = baseline)
      val optimizedState =
        baseline.copy(
          nightstandBaseMinutes = 33,
          darkLuxBoost = 1.48f,
          canaryFadeSeconds = 45,
          trainedSessionsCount = 7,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 0.95f,
        )

      every { telemetryStore.loadReplayableSessions(any()) } returns emptyList()
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = baseline,
          sessions = emptyList(),
          nowEpochMs = fixedClock.millis(),
        )
      } answers {
        // User disables learning on two knobs while background optimization is running.
        realViewModel.updateLearnableInt(
          key = SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
          learnEnabled = false,
        )
        realViewModel.updateLearnableFloat(
          key = SmartSleepThresholdKey.DARK_LUX_BOOST,
          learnEnabled = false,
        )
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 2.4f,
          finalLoss = 0.95f,
          sessionsEvaluated = 7,
          optimizedKnobsCount = 3,
        )
      }

      realViewModel.optimizeAllKnobsNow()

      val persisted = realPlayback.getSmartSleepLearnedState()
      assertEquals(25, persisted.nightstandBaseMinutes)
      assertEquals(1.30f, persisted.darkLuxBoost)
      assertEquals(45, persisted.canaryFadeSeconds)
      assertEquals(persisted, realViewModel.smartSleepLearnedState.value)
      assertEquals(fixedClock.millis(), realViewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertEquals(0.95f, realViewModel.telemetryStats.value.lastReplayLoss)
      assertFalse(realViewModel.isOptimizingKnobs.value)
    }

    @Test
    fun `optimizeAllKnobsNow preserves concurrent online learning updates while committing unchanged learnEnabled knobs`() {
      val baseline =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 25,
          mattressStillnessMinutes = 18,
          canaryFadeSeconds = 35,
          darkLuxBoost = 1.30f,
          trainedSessionsCount = 5,
        )
      val concurrentExpiry =
        LastUnrescuedExpiry(
          bookId = "book-42",
          expiryEpochMs = fixedClock.millis() - 3_000L,
          rewoundToBookSeconds = 600.0,
          appliedExtraRewindMinutes = 3,
          surface = SmartSleepSurface.MATTRESS,
        )
      val (realPlayback, realViewModel) = buildRealPreferencesViewModel(initialLearned = baseline)
      val optimizedState =
        baseline.copy(
          nightstandBaseMinutes = 30,
          mattressStillnessMinutes = 22,
          canaryFadeSeconds = 45,
          darkLuxBoost = 1.44f,
          trainedSessionsCount = 6,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.05f,
          lastUnrescuedExpiry = null,
        )

      every { telemetryStore.loadReplayableSessions(any()) } returns emptyList()
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = baseline,
          sessions = emptyList(),
          nowEpochMs = fixedClock.millis(),
        )
      } answers {
        // Simulate concurrent online learning updating two knobs and recording a new expiry.
        realPlayback.updateSmartSleepLearnedState { latest ->
          latest.copy(
            mattressStillnessMinutes = 14,
            darkLuxBoost = 1.22f,
            trainedSessionsCount = 8,
            lastUnrescuedExpiry = concurrentExpiry,
          )
        }
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 3.1f,
          finalLoss = 1.05f,
          sessionsEvaluated = 6,
          optimizedKnobsCount = 4,
        )
      }

      realViewModel.optimizeAllKnobsNow()

      val persisted = realPlayback.getSmartSleepLearnedState()
      assertEquals(30, persisted.nightstandBaseMinutes)
      assertEquals(45, persisted.canaryFadeSeconds)
      assertEquals(14, persisted.mattressStillnessMinutes)
      assertEquals(1.22f, persisted.darkLuxBoost)
      assertEquals(8, persisted.trainedSessionsCount)
      assertEquals(concurrentExpiry, persisted.lastUnrescuedExpiry)
      assertEquals(fixedClock.millis(), persisted.lastOptimizedAtEpochMs)
      assertEquals(1.05f, persisted.lastReplayLoss)
      assertEquals(persisted, realViewModel.smartSleepLearnedState.value)
      assertEquals(fixedClock.millis(), realViewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertEquals(1.05f, realViewModel.telemetryStats.value.lastReplayLoss)
      assertFalse(realViewModel.isOptimizingKnobs.value)
    }

    @Test
    fun `optimizeAllKnobsNow refreshes telemetryStats from committed state when optimizer returns null metadata`() {
      val previousOptimizedAt = fixedClock.millis() - 86_400_000L
      val baseline =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 25,
          trainedSessionsCount = 5,
          lastOptimizedAtEpochMs = previousOptimizedAt,
          lastReplayLoss = 1.75f,
        )
      val (realPlayback, realViewModel) = buildRealPreferencesViewModel(initialLearned = baseline)

      every { telemetryStore.loadReplayableSessions(any()) } returns emptyList()
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = baseline,
          sessions = emptyList(),
          nowEpochMs = fixedClock.millis(),
        )
      } returns
        ReplayOptimizationResult(
          updatedState = SmartSleepLearnedState.Empty,
          initialLoss = 0f,
          finalLoss = 0f,
          sessionsEvaluated = 0,
          optimizedKnobsCount = 0,
        )

      realViewModel.optimizeAllKnobsNow()

      val persisted = realPlayback.getSmartSleepLearnedState()
      assertEquals(previousOptimizedAt, persisted.lastOptimizedAtEpochMs)
      assertEquals(1.75f, persisted.lastReplayLoss)
      assertEquals(previousOptimizedAt, realViewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertEquals(1.75f, realViewModel.telemetryStats.value.lastReplayLoss)
      assertEquals(SmartSleepOptimizationStatus.InsufficientSessions, realViewModel.lastOptimizationStatus.value)
    }
  }

  @Nested
  inner class ResetChimePreferences {
    @Test
    fun `preferResetChimeEnabled disables chime and stops active preview token`() {
      viewModel.previewResetChime()
      viewModel.preferResetChimeEnabled(false)

      assertFalse(viewModel.sleepTimerSettings.value.resetChimeEnabled)
      verify(exactly = 1) { chimePlayer.stopIfCurrent(1L) }
      verify(exactly = 0) { chimePlayer.stop() }
    }

    @Test
    fun `preferResetChimeEnabled disables chime without unconditionally stopping external chimes`() {
      viewModel.preferResetChimeEnabled(false)

      assertFalse(viewModel.sleepTimerSettings.value.resetChimeEnabled)
      verify(exactly = 1) { chimePlayer.stopIfCurrent(0L) }
      verify(exactly = 0) { chimePlayer.stop() }
      verify(exactly = 0) { chimePlayer.play(any(), any()) }
    }

    @Test
    fun `preferResetChimeEnabled enables chime without stopping or playing preview`() {
      settingsFlow.value = SleepTimerSettings.Default.copy(resetChimeEnabled = false)

      viewModel.preferResetChimeEnabled(true)

      assertTrue(viewModel.sleepTimerSettings.value.resetChimeEnabled)
      verify(exactly = 0) { chimePlayer.stopIfCurrent(any()) }
      verify(exactly = 0) { chimePlayer.stop() }
      verify(exactly = 0) { chimePlayer.play(any(), any()) }
    }

    @Test
    fun `preferResetChimeSound is pure persistence with no audio side effects`() {
      viewModel.preferResetChimeSound(ResetChimeSound.WARM_BELL)

      assertEquals(ResetChimeSound.WARM_BELL, viewModel.sleepTimerSettings.value.resetChimeSound)
      verify(exactly = 0) { chimePlayer.play(any(), any()) }
      verify(exactly = 0) { chimePlayer.stopIfCurrent(any()) }
      verify(exactly = 0) { chimePlayer.stop() }
    }

    @Test
    fun `preferResetChimeVolume clamps finite out-of-range and non-finite values`() {
      viewModel.preferResetChimeVolume(0.65f)
      assertEquals(0.65f, viewModel.sleepTimerSettings.value.resetChimeVolume, 0.0001f)

      viewModel.preferResetChimeVolume(Float.NaN)
      assertEquals(
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      viewModel.preferResetChimeVolume(Float.POSITIVE_INFINITY)
      assertEquals(
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      viewModel.preferResetChimeVolume(Float.NEGATIVE_INFINITY)
      assertEquals(
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      viewModel.preferResetChimeVolume(-0.5f)
      assertEquals(
        SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      viewModel.preferResetChimeVolume(0.0f)
      assertEquals(
        SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      viewModel.preferResetChimeVolume(2.5f)
      assertEquals(
        SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
        viewModel.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )
    }

    @Test
    fun `previewResetChime reads synchronously from preferences even when StateFlow lags`() {
      val laggingFlow = MutableStateFlow(SleepTimerSettings.Default)
      var stored = SleepTimerSettings.Default
      val laggingPlayback = mockk<PlaybackPreferences>(relaxed = true)
      every { laggingPlayback.getSleepTimerSettings() } answers { stored }
      every { laggingPlayback.sleepTimerSettingsFlow } returns laggingFlow
      every { laggingPlayback.saveSleepTimerSettings(any()) } answers {
        // Deliberately do NOT emit to laggingFlow to simulate SharedPreferences listener lag.
        stored = firstArg<SleepTimerSettings>().clamped()
      }
      every { laggingPlayback.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty
      every { laggingPlayback.smartSleepLearnedStateFlow } returns learnedStateFlow
      every { laggingPlayback.getRewindOnPause() } returns RewindOnPauseSettings.Default
      every { laggingPlayback.getEqualizer() } returns EqualizerSettings.Default
      every { laggingPlayback.getSeekTime() } returns SeekTime.Default
      val localChimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
      val vm = buildViewModel(playback = laggingPlayback, chimePlayer = localChimePlayer)

      vm.preferResetChimeSound(ResetChimeSound.WOOD_TAP)
      vm.preferResetChimeVolume(0.80f)

      // StateFlow still holds stale defaults, confirming preview does not read sleepTimerSettings.value.
      assertEquals(ResetChimeSound.SOFT_CHIME, vm.sleepTimerSettings.value.resetChimeSound)
      assertEquals(
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        vm.sleepTimerSettings.value.resetChimeVolume,
        0.0001f,
      )

      vm.previewResetChime()

      verify(exactly = 1) { localChimePlayer.play(ResetChimeSound.WOOD_TAP, 0.80f) }
    }

    @Test
    fun `previewResetChime immediately after real preference writes plays latest persisted values even when disabled`() {
      val localChimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
      val (_, realVm) =
        buildRealPreferencesViewModel(
          initialSettings = SleepTimerSettings.Default.copy(resetChimeEnabled = false),
          chimePlayer = localChimePlayer,
        )

      realVm.preferResetChimeSound(ResetChimeSound.WARM_BELL)
      realVm.preferResetChimeVolume(0.70f)
      realVm.previewResetChime()

      verify(exactly = 1) { localChimePlayer.play(ResetChimeSound.WARM_BELL, 0.70f) }
    }

    @Test
    fun `previewResetChime honors explicit sound and volume overrides`() {
      viewModel.preferResetChimeSound(ResetChimeSound.SOFT_CHIME)
      viewModel.preferResetChimeVolume(0.25f)

      viewModel.previewResetChime(sound = ResetChimeSound.WOOD_TAP, volume = 0.90f)
      verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WOOD_TAP, 0.90f) }

      viewModel.previewResetChime(sound = ResetChimeSound.WARM_BELL)
      verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WARM_BELL, 0.25f) }

      viewModel.previewResetChime(volume = 0.55f)
      verify(exactly = 1) { chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.55f) }
    }

    @Test
    fun `stopResetChimePreview stops current preview token and resets token to zero`() {
      viewModel.previewResetChime()
      viewModel.stopResetChimePreview()
      viewModel.stopResetChimePreview()

      verify(exactly = 1) { chimePlayer.stopIfCurrent(1L) }
      verify(exactly = 1) { chimePlayer.stopIfCurrent(0L) }
      verify(exactly = 0) { chimePlayer.stop() }
    }

    @Test
    fun `onCleared without preview stops token zero and never kills live chimes`() {
      val localChimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
      val vm = buildViewModel(chimePlayer = localChimePlayer)
      val store = ViewModelStore()
      val factory =
        object : ViewModelProvider.Factory {
          override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(vm))
        }
      ViewModelProvider.create(store, factory)[PlaybackSettingsViewModel::class.java]

      store.clear()

      verify(exactly = 1) { localChimePlayer.stopIfCurrent(0L) }
      verify(exactly = 0) { localChimePlayer.stop() }
    }

    @Test
    fun `onCleared after preview stops active preview token`() {
      val localChimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
      every { localChimePlayer.play(any(), any()) } returns 1L
      val vm = buildViewModel(chimePlayer = localChimePlayer)
      val store = ViewModelStore()
      val factory =
        object : ViewModelProvider.Factory {
          override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(vm))
        }
      ViewModelProvider.create(store, factory)[PlaybackSettingsViewModel::class.java]

      vm.previewResetChime()
      store.clear()

      verify(exactly = 1) { localChimePlayer.stopIfCurrent(1L) }
      verify(exactly = 0) { localChimePlayer.stop() }
    }
  }
}
