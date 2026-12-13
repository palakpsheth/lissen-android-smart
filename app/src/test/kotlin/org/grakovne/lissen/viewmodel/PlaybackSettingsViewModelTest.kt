package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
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
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.ReplayableSessionRecord
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.EqualizerBandProvider
import org.grakovne.lissen.playback.EqualizerCapabilities
import org.grakovne.lissen.playback.smart.ReplayOptimizationResult
import org.grakovne.lissen.playback.smart.SmartSleepReplayOptimizer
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
  private val fixedClock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC)

  private lateinit var settingsFlow: MutableStateFlow<SleepTimerSettings>
  private lateinit var learnedStateFlow: MutableStateFlow<SmartSleepLearnedState>
  private lateinit var viewModel: PlaybackSettingsViewModel

  private fun buildViewModel(): PlaybackSettingsViewModel =
    PlaybackSettingsViewModel(
      playback = playback,
      equalizerBandProvider = equalizerBandProvider,
      telemetryStore = telemetryStore,
      replayOptimizer = replayOptimizer,
      travelContextProvider = travelContextProvider,
      clock = fixedClock,
      ioDispatcher = testDispatcher,
      computeDispatcher = testDispatcher,
    )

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
    every { playback.getRewindOnPause() } returns RewindOnPauseSettings.Default
    every { playback.getEqualizer() } returns EqualizerSettings.Default
    every { playback.getSoftwareCodecsEnabled() } returns false
    every { playback.wasSmartSleepPermissionsPromptedOnce() } returns false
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
    fun `resetLearnedThreshold and resetAllLearnedThresholds delegate to preferences`() {
      viewModel.resetLearnedThreshold(SmartSleepThresholdKey.DARK_LUX_THRESHOLD)
      verify { playback.resetLearnedThreshold(SmartSleepThresholdKey.DARK_LUX_THRESHOLD) }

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
    fun `optimizeAllKnobsNow runs replay optimizer persists learned state and refreshes stats`() {
      val sessions = emptyList<ReplayableSessionRecord>()
      val optimizedState =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 24,
          trainedSessionsCount = 6,
          lastOptimizedAtEpochMs = fixedClock.millis(),
          lastReplayLoss = 1.25f,
        )
      every { telemetryStore.loadReplayableSessions(any()) } returns sessions
      every {
        replayOptimizer.optimize(
          settings = any(),
          currentLearned = any(),
          sessions = sessions,
          nowEpochMs = fixedClock.millis(),
        )
      } returns
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 3.5f,
          finalLoss = 1.25f,
          sessionsEvaluated = 6,
          optimizedKnobsCount = 3,
        )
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

      viewModel.optimizeAllKnobsNow()

      verify { playback.saveSmartSleepLearnedState(optimizedState) }
      assertEquals(optimizedState, viewModel.smartSleepLearnedState.value)
      assertFalse(viewModel.isOptimizingKnobs.value)
      assertEquals(6, viewModel.telemetryStats.value.sessionCount)
      assertEquals(fixedClock.millis(), viewModel.telemetryStats.value.lastOptimizedAtEpochMs)
      assertNotNull(viewModel.lastOptimizationMessage.value)
    }

    @Test
    fun `exportLocalTelemetryZip writes dataset zip in cacheDir and refreshes stats`(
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
      verify(atLeast = 2) { telemetryStore.getStorageStats(any(), any(), any()) }
    }

    @Test
    fun `wipeLocalTelemetry deletes telemetry store data and refreshes stats`() {
      viewModel.wipeLocalTelemetry()

      verify { telemetryStore.wipeAll() }
      verify(atLeast = 2) { telemetryStore.getStorageStats(any(), any(), any()) }
      assertEquals(0, viewModel.telemetryStats.value.sessionCount)
    }

    @Test
    fun `optimizeAllKnobsNow clears optimizing state and reports message on failure`() {
      every { telemetryStore.loadReplayableSessions(any()) } throws IllegalStateException("corrupt")

      viewModel.optimizeAllKnobsNow()

      assertFalse(viewModel.isOptimizingKnobs.value)
      assertTrue(viewModel.lastOptimizationMessage.value?.contains("corrupt") == true)
    }

    @Test
    fun `six-argument Hilt constructor initializes default state cleanly`() {
      val hiltVm =
        PlaybackSettingsViewModel(
          playback = playback,
          equalizerBandProvider = equalizerBandProvider,
          telemetryStore = telemetryStore,
          replayOptimizer = replayOptimizer,
          travelContextProvider = travelContextProvider,
          clock = fixedClock,
        )

      assertEquals(SleepTimerSettings.Default, hiltVm.sleepTimerSettings.value)
      assertEquals(SmartSleepLearnedState.Empty, hiltVm.smartSleepLearnedState.value)
    }
  }
}
