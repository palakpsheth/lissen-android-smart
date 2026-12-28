package org.grakovne.lissen.ui.screens.settings.advanced

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.ChaptersTimerOption
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.ui.screens.player.composable.TimerComposable
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepAmbientTailBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepResetChimeBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepSignalMultipliersBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTelemetryBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTravelContextBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTuningBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.formatMinuteOfDay
import org.grakovne.lissen.viewmodel.PlaybackSettingsViewModel
import org.grakovne.lissen.viewmodel.SmartSleepOptimizationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalTestApi::class)
class SmartSleepCombinatorialAndroidTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val fullyLearnedState =
    SmartSleepLearnedState(
      scheduleStartMinutes = 23 * 60 + 45,
      scheduleEndMinutes = 6 * 60 + 15,
      nightstandBaseMinutes = 28,
      mattressStillnessMinutes = 18,
      mattressTossThresholdMs2 = 0.24f,
      handheldTremorRmsMs2 = 0.45f,
      gyroHandheldThresholdRadS = 0.09f,
      darkLuxThreshold = 3.5f,
      brightLuxThreshold = 35.0f,
      canaryFadeSeconds = 45,
      shakeThresholdMs2 = 5.5f,
      extraPreFadeRewindMinutes = 3,
      quietVolumeThreshold = 0.25f,
      dimScreenThreshold = 0.08f,
      alarmProximityMaxHours = 9,
      lockDurationRampMinutes = 12,
      speedThresholdKmh = 28.0f,
      cabinPressureThresholdHpa = 830.0f,
      darkLuxBoost = 1.35f,
      brightLuxSlowdown = 0.70f,
      circadianNightBoost = 1.25f,
      daytimeSlowdown = 0.80f,
      chargingBoost = 1.20f,
      dndBoost = 1.15f,
      nextAlarmBoost = 1.15f,
      faceDownBoost = 1.10f,
      quietDimBoost = 1.10f,
      lockDurationBoost = 1.15f,
      wifiFlightBoost = 1.10f,
      cellularSlowdown = 0.85f,
      bluetoothAudioBoost = 1.10f,
      speakerLoudSlowdown = 0.80f,
      trainedSessionsCount = 10,
      lastOptimizedAtEpochMs = 1765584000000L,
      lastReplayLoss = 38.4f,
    )

  private fun mockViewModel(
    defaultTimerFlow: MutableStateFlow<TimerOption?>,
    settingsFlow: MutableStateFlow<SleepTimerSettings>,
    learnedFlow: MutableStateFlow<SmartSleepLearnedState>,
    statsFlow: MutableStateFlow<TelemetryStorageStats>,
    hasLocationPermission: () -> Boolean = { true },
    hasActivityPermission: () -> Boolean = { true },
  ): PlaybackSettingsViewModel {
    val vm = mockk<PlaybackSettingsViewModel>(relaxed = true)
    every { vm.sleepTimerFade } returns MutableStateFlow(30)
    every { vm.defaultTimerOption } returns defaultTimerFlow
    every { vm.sleepTimerSettings } returns settingsFlow
    every { vm.smartSleepLearnedState } returns learnedFlow
    every { vm.telemetryStats } returns statsFlow
    every { vm.isOptimizingKnobs } returns MutableStateFlow(false)
    every { vm.lastOptimizationStatus } returns MutableStateFlow(SmartSleepOptimizationStatus.Idle)
    every { vm.shouldPromptSmartSleepPermissionsOnce() } returns false
    every { vm.hasLocationPermission() } answers { hasLocationPermission() }
    every { vm.hasActivityRecognitionPermission() } answers { hasActivityPermission() }
    every { vm.liveSignals } returns MutableStateFlow(null)
    every { vm.startLiveSignals() } just Runs
    every { vm.stopLiveSignals() } just Runs
    return vm
  }

  @Test
  fun overview_dynamicSummariesCoverAllTimerTypesScheduleAmbientTravelAndTelemetryCombinations() {
    val previousLocale = Locale.getDefault()
    Locale.setDefault(Locale.US)
    try {
      val defaultTimer = MutableStateFlow<TimerOption?>(null)
      val settings = MutableStateFlow(SleepTimerSettings.Default)
      val learned = MutableStateFlow(SmartSleepLearnedState.Empty)
      val stats =
        MutableStateFlow(
          TelemetryStorageStats(
            sessionCount = 12,
            labeledSessionCount = 9,
            rawWaveformHours = 4.6f,
            usedBytes = (42.3 * 1024 * 1024).toLong(),
            budgetBytes = 250L * 1024L * 1024L,
          ),
        )
      var libraryType by mutableStateOf(LibraryType.LIBRARY)
      var hasActivityPerm by mutableStateOf(true)

      val vm =
        mockViewModel(
          defaultTimerFlow = defaultTimer,
          settingsFlow = settings,
          learnedFlow = learned,
          statsFlow = stats,
          hasActivityPermission = { hasActivityPerm },
        )

      composeRule.setContent {
        key(hasActivityPerm) {
          SleepTimerSettingsScreenContent(
            viewModel = vm,
            libraryType = libraryType,
            onBack = {},
          )
        }
      }

      // 1) Disabled + defaults + 0 learned multipliers + Ambient Off + Chime default + all 3 travel guards + Telemetry enabled
      composeRule.onNodeWithText("Disabled").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("14 of 14 signals learning").performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Ambient tail") and hasText("Off")).performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Fade-reset chime") and hasText("Soft chime · 35%")).performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Android Auto · > 16 mph · Steps on").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("12 sessions · 42.3 MB / 250 MB local-only").performScrollTo().assertIsDisplayed()

      // 2) DurationTimerOption + Schedule OFF + 3 learned multipliers + Brown noise + Warm bell chime + Telemetry paused
      defaultTimer.value = DurationTimerOption(15)
      settings.value =
        SleepTimerSettings.Default.copy(
          scheduleEnabled = false,
          ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
          ambientSoundMinutes = 20,
          ambientSoundVolume = 0.35f,
          resetChimeSound = ResetChimeSound.WARM_BELL,
          resetChimeVolume = 0.60f,
          suppressInAndroidAuto = false,
          suppressAboveSpeedEnabled = false,
          stepDetectorEnabled = false,
          localTelemetryEnabled = false,
        )
      learned.value =
        SmartSleepLearnedState(
          darkLuxBoost = 1.30f,
          chargingBoost = 1.25f,
          bluetoothAudioBoost = 1.15f,
        )
      composeRule.waitForIdle()

      composeRule.onNodeWithText("15 minutes").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Schedule off · Nightstand 20 min").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("14 of 14 signals learning · 3 learned").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Brown noise · 20 min · 35%").performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Fade-reset chime") and hasText("Warm bell · 60%")).performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Driving & step guards off").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Paused · 12 sessions · 42.3 MB / 250 MB local-only").performScrollTo().assertIsDisplayed()

      // 3) ChaptersTimerOption(1) LIBRARY vs PODCAST + Soft rain + Wood tap chime
      defaultTimer.value = ChaptersTimerOption(1)
      settings.value =
        settings.value.copy(
          ambientSoundMode = AmbientSoundMode.SOFT_RAIN,
          ambientSoundMinutes = 10,
          ambientSoundVolume = 0.15f,
          resetChimeSound = ResetChimeSound.WOOD_TAP,
          resetChimeVolume = 0.20f,
        )
      composeRule.waitForIdle()
      composeRule.onNodeWithText("At the end of the chapter").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Soft rain · 10 min · 15%").performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Fade-reset chime") and hasText("Wood tap · 20%")).performScrollTo().assertIsDisplayed()

      composeRule.runOnIdle { libraryType = LibraryType.PODCAST }
      composeRule.waitForIdle()
      composeRule.onNodeWithText("At the end of the episode").performScrollTo().assertIsDisplayed()

      // 4) SmartTimerOption + Activity permission missing drops "Steps on" + both Ambient tail & Fade-reset chime Off
      defaultTimer.value = SmartTimerOption
      composeRule.runOnIdle { hasActivityPerm = false }
      settings.value =
        SleepTimerSettings.Default.copy(
          resetChimeEnabled = false,
          suppressInAndroidAuto = true,
          suppressAboveSpeedEnabled = true,
          stepDetectorEnabled = true,
        )
      composeRule.waitForIdle()
      composeRule.onNodeWithText("Smart sleep timer").performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Ambient tail") and hasText("Off")).performScrollTo().assertIsDisplayed()
      composeRule.onNode(hasText("Fade-reset chime") and hasText("Off")).performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Android Auto · > 16 mph").performScrollTo().assertIsDisplayed()
    } finally {
      Locale.setDefault(previousLocale)
    }
  }

  @Test
  fun tuningSheet_all16KnobsTogglesTimePickersAndScopedBulkActions() {
    var currentSettings by mutableStateOf(SleepTimerSettings.Default)
    var currentLearned by mutableStateOf(fullyLearnedState)
    val resetKeys = mutableListOf<SmartSleepThresholdKey>()
    val bulkLearnEvents = mutableListOf<Pair<Set<SmartSleepThresholdKey>, Boolean>>()
    val bulkResetEvents = mutableListOf<Set<SmartSleepThresholdKey>>()
    val intUpdates = mutableListOf<Triple<SmartSleepThresholdKey, Int?, Boolean?>>()

    composeRule.setContent {
      SmartSleepTuningBottomSheet(
        settings = currentSettings,
        learned = currentLearned,
        onScheduleEnabledChange = { currentSettings = currentSettings.copy(scheduleEnabled = it) },
        onShakeToExtendChange = { currentSettings = currentSettings.copy(shakeToExtendInFade = it) },
        onCreateBookmarkChange = { currentSettings = currentSettings.copy(createLastAwakeBookmark = it) },
        onUpdateInt = { key, value, learn ->
          intUpdates += Triple(key, value, learn)
          if (key == SmartSleepThresholdKey.SCHEDULE_START_MINUTES && value != null) {
            currentSettings = currentSettings.copy(scheduleStartMinutes = currentSettings.scheduleStartMinutes.copy(manualValue = value))
          }
        },
        onUpdateFloat = { _, _, _ -> },
        onSetThresholdsLearnEnabled = { keys, enabled -> bulkLearnEvents += keys to enabled },
        onResetThreshold = { key ->
          resetKeys += key
          currentLearned = currentLearned.clearKey(key)
        },
        onResetThresholds = { keys ->
          bulkResetEvents += keys
          currentLearned = keys.fold(currentLearned) { acc, key -> acc.clearKey(key) }
        },
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Learn all"), WAIT_MS)

    // Toggle all 3 switches
    composeRule.onNodeWithText("Bedtime schedule").performScrollTo().performClick()
    composeRule.onNodeWithText("Shake to extend during fade").performScrollTo().performClick()
    composeRule.onNodeWithText("Create Last Awake bookmark").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertFalse(currentSettings.scheduleEnabled)
    assertFalse(currentSettings.shakeToExtendInFade)
    assertFalse(currentSettings.createLastAwakeBookmark)

    // Time picker: Cancel leaves unchanged, Set invokes callback (Schedule start & Schedule end)
    composeRule.onNodeWithText("Schedule start").performScrollTo().assertIsDisplayed()
    val startMatcher24 =
      hasText(formatMinuteOfDay(currentSettings.scheduleStartMinutes.manualValue, is24Hour = true)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    val startMatcher12 =
      hasText(formatMinuteOfDay(currentSettings.scheduleStartMinutes.manualValue, is24Hour = false)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    val pickerTrigger =
      if (composeRule.onAllNodes(startMatcher24).fetchSemanticsNodes().isNotEmpty()) {
        startMatcher24
      } else {
        startMatcher12
      }
    composeRule.onNode(pickerTrigger).performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Cancel"), WAIT_MS)
    composeRule.onNodeWithText("Cancel").performClick()
    composeRule.waitForIdle()
    assertTrue("Cancel must not emit manual update", intUpdates.isEmpty())

    composeRule.onNode(pickerTrigger).performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Set"), WAIT_MS)
    composeRule.onNodeWithText("Set").performClick()
    composeRule.waitForIdle()
    assertTrue(
      "Set must emit SCHEDULE_START_MINUTES update",
      intUpdates.any { it.first == SmartSleepThresholdKey.SCHEDULE_START_MINUTES && it.second != null },
    )

    val endMatcher24 =
      hasText(formatMinuteOfDay(currentSettings.scheduleEndMinutes.manualValue, is24Hour = true)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    val endMatcher12 =
      hasText(formatMinuteOfDay(currentSettings.scheduleEndMinutes.manualValue, is24Hour = false)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    val endTrigger =
      if (composeRule.onAllNodes(endMatcher24).fetchSemanticsNodes().isNotEmpty()) {
        endMatcher24
      } else {
        endMatcher12
      }
    composeRule.onNode(endTrigger).performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Set"), WAIT_MS)
    composeRule.onNodeWithText("Set").performClick()
    composeRule.waitForIdle()
    assertTrue(
      "Set must emit SCHEDULE_END_MINUTES update",
      intUpdates.any { it.first == SmartSleepThresholdKey.SCHEDULE_END_MINUTES && it.second != null },
    )

    // Verify all 16 tuning knobs render and individual reset button clears each learned knob
    val expected16Knobs =
      listOf(
        "Schedule start" to SmartSleepThresholdKey.SCHEDULE_START_MINUTES,
        "Schedule end" to SmartSleepThresholdKey.SCHEDULE_END_MINUTES,
        "Nightstand base stillness" to SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
        "Mattress stillness window" to SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES,
        "Mattress toss sensitivity" to SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2,
        "Handheld tremor threshold" to SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2,
        "Gyroscope handheld threshold" to SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S,
        "Dark room threshold" to SmartSleepThresholdKey.DARK_LUX_THRESHOLD,
        "Bright room threshold" to SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD,
        "Canary fade duration" to SmartSleepThresholdKey.CANARY_FADE_SECONDS,
        "Shake rescue threshold" to SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2,
        "Extra pre-fade rewind" to SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES,
        "Quiet volume threshold" to SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD,
        "Dim screen threshold" to SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD,
        "Wake alarm window" to SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS,
        "Screen-lock ramp duration" to SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES,
      )
    assertEquals(16, expected16Knobs.size)

    expected16Knobs.forEach { (label, key) ->
      composeRule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
      val resetDesc = "Reset learned value for $label"
      composeRule.onNodeWithContentDescription(resetDesc).performScrollTo().performClick()
      composeRule.waitForIdle()
      assertTrue("Individual reset for $label did not fire $key", key in resetKeys)
      assertTrue(
        "Reset icon for $label should vanish once cleared",
        composeRule.onAllNodesWithContentDescription(resetDesc).fetchSemanticsNodes().isEmpty(),
      )
    }

    // Scoped bulk actions: Manual all / Learn all / Reset learned (Cancel then Reset)
    composeRule.onNodeWithText("Manual all").performScrollTo().performClick()
    composeRule.onNodeWithText("Learn all").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(2, bulkLearnEvents.size)
    assertEquals(16, bulkLearnEvents[0].first.size)
    assertFalse(bulkLearnEvents[0].second)
    assertEquals(16, bulkLearnEvents[1].first.size)
    assertTrue(bulkLearnEvents[1].second)

    composeRule.onNodeWithText("Reset learned").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Reset learned values?"), WAIT_MS)
    composeRule.onNodeWithText("Cancel").performClick()
    composeRule.waitForIdle()
    assertTrue("Cancel must not trigger bulk reset", bulkResetEvents.isEmpty())

    composeRule.onNodeWithText("Reset learned").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Reset learned values?"), WAIT_MS)
    composeRule.onNodeWithText("Reset").performClick()
    composeRule.waitForIdle()
    assertEquals(1, bulkResetEvents.size)
    assertEquals(16, bulkResetEvents[0].size)
  }

  @Test
  fun signalMultipliersSheet_all14MultipliersIndividualResetAndScopedBulkActions() {
    var currentLearned by mutableStateOf(fullyLearnedState)
    val resetKeys = mutableListOf<SmartSleepThresholdKey>()
    val bulkLearnEvents = mutableListOf<Pair<Set<SmartSleepThresholdKey>, Boolean>>()
    val bulkResetEvents = mutableListOf<Set<SmartSleepThresholdKey>>()

    composeRule.setContent {
      SmartSleepSignalMultipliersBottomSheet(
        settings = SleepTimerSettings.Default,
        learned = currentLearned,
        onUpdateFloat = { _, _, _ -> },
        onSetThresholdsLearnEnabled = { keys, enabled -> bulkLearnEvents += keys to enabled },
        onResetThreshold = { key ->
          resetKeys += key
          currentLearned = currentLearned.clearKey(key)
        },
        onResetThresholds = { keys -> bulkResetEvents += keys },
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Dark room boost"), WAIT_MS)

    val expected14Multipliers =
      listOf(
        "Dark room boost" to SmartSleepThresholdKey.DARK_LUX_BOOST,
        "Bright room slowdown" to SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
        "Core night boost" to SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
        "Daytime slowdown" to SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
        "Charging boost" to SmartSleepThresholdKey.CHARGING_BOOST,
        "Do Not Disturb boost" to SmartSleepThresholdKey.DND_BOOST,
        "Upcoming alarm boost" to SmartSleepThresholdKey.NEXT_ALARM_BOOST,
        "Face-down boost" to SmartSleepThresholdKey.FACE_DOWN_BOOST,
        "Quiet & dim boost" to SmartSleepThresholdKey.QUIET_DIM_BOOST,
        "Long lock duration boost" to SmartSleepThresholdKey.LOCK_DURATION_BOOST,
        "Wi-Fi / flight boost" to SmartSleepThresholdKey.WIFI_FLIGHT_BOOST,
        "Cellular slowdown" to SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
        "Headphones / Bluetooth boost" to SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
        "Loud speaker slowdown" to SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
      )
    assertEquals(14, expected14Multipliers.size)

    expected14Multipliers.forEach { (label, key) ->
      composeRule.onNodeWithText(label).performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithContentDescription("Reset learned value for $label").performScrollTo().performClick()
      composeRule.waitForIdle()
      assertTrue("Individual multiplier reset for $label did not fire $key", key in resetKeys)
    }

    composeRule.onNodeWithText("Manual all").performScrollTo().performClick()
    composeRule.onNodeWithText("Learn all").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(14, bulkLearnEvents[0].first.size)
    assertFalse(bulkLearnEvents[0].second)
    assertEquals(14, bulkLearnEvents[1].first.size)
    assertTrue(bulkLearnEvents[1].second)

    composeRule.onNodeWithText("Reset learned").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Reset learned values?"), WAIT_MS)
    composeRule.onNodeWithText("Cancel").performClick()
    composeRule.waitForIdle()
    assertTrue(bulkResetEvents.isEmpty())

    composeRule.onNodeWithText("Reset learned").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Reset learned values?"), WAIT_MS)
    composeRule.onNodeWithText("Reset").performClick()
    composeRule.waitForIdle()
    assertEquals(14, bulkResetEvents.single().size)
  }

  @Test
  fun ambientTailSheet_modesAndMinMaxBoundariesRenderAndDispatch() {
    val selectedModes = mutableListOf<AmbientSoundMode>()
    var currentSettings by mutableStateOf(
      SleepTimerSettings.Default.copy(
        ambientSoundMode = AmbientSoundMode.OFF,
        ambientSoundMinutes = SleepTimerSettings.MIN_AMBIENT_SOUND_MINUTES,
        ambientSoundVolume = SleepTimerSettings.MIN_AMBIENT_SOUND_VOLUME,
      ),
    )

    composeRule.setContent {
      SmartSleepAmbientTailBottomSheet(
        settings = currentSettings,
        onModeChange = { mode ->
          selectedModes += mode
          currentSettings = currentSettings.copy(ambientSoundMode = mode)
        },
        onMinutesChange = {},
        onVolumeChange = {},
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Brown noise"), WAIT_MS)
    composeRule.onNodeWithText("1 min").performScrollTo().assertIsDisplayed()
    composeRule
      .onAllNodesWithText("5%")
      .onFirst()
      .performScrollTo()
      .assertIsDisplayed()

    composeRule.onNodeWithText("Brown noise").performScrollTo().performClick()
    composeRule.onNodeWithText("Soft rain").performScrollTo().performClick()
    composeRule.onNodeWithText("Off").performScrollTo().performClick()
    composeRule.waitForIdle()

    assertEquals(
      listOf(AmbientSoundMode.BROWN_NOISE, AmbientSoundMode.SOFT_RAIN, AmbientSoundMode.OFF),
      selectedModes,
    )

    composeRule.runOnIdle {
      currentSettings =
        currentSettings.copy(
          ambientSoundMinutes = SleepTimerSettings.MAX_AMBIENT_SOUND_MINUTES,
          ambientSoundVolume = SleepTimerSettings.MAX_AMBIENT_SOUND_VOLUME,
        )
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("60 min").performScrollTo().assertIsDisplayed()
    composeRule
      .onAllNodesWithText("50%")
      .onFirst()
      .performScrollTo()
      .assertIsDisplayed()
  }

  @Test
  fun resetChimeSheet_toggleAllSoundsPreviewAndDisposeStopRenderAndDispatch() {
    var sheetVisible by mutableStateOf(true)
    var currentSettings by mutableStateOf(
      SleepTimerSettings.Default.copy(
        resetChimeEnabled = true,
        resetChimeSound = ResetChimeSound.SOFT_CHIME,
        resetChimeVolume = SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
      ),
    )
    val enabledChanges = mutableListOf<Boolean>()
    val selectedSounds = mutableListOf<ResetChimeSound>()
    val volumeChanges = mutableListOf<Float>()
    val previews = mutableListOf<Pair<ResetChimeSound?, Float?>>()
    var stopPreviewCalls = 0

    composeRule.setContent {
      if (sheetVisible) {
        SmartSleepResetChimeBottomSheet(
          settings = currentSettings,
          onEnabledChange = { enabled ->
            enabledChanges += enabled
            currentSettings = currentSettings.copy(resetChimeEnabled = enabled)
          },
          onSoundChange = { sound ->
            selectedSounds += sound
            currentSettings = currentSettings.copy(resetChimeSound = sound)
          },
          onVolumeChange = { volume ->
            volumeChanges += volume
            currentSettings = currentSettings.copy(resetChimeVolume = volume)
          },
          onPreview = { sound, volume ->
            previews += sound to volume
          },
          onStopPreview = { stopPreviewCalls += 1 },
          onDismissRequest = {},
        )
      }
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Play chime on fade reset"), WAIT_MS)
    composeRule
      .onAllNodesWithText("5%")
      .onFirst()
      .performScrollTo()
      .assertIsDisplayed()

    // Toggle off and verify sound controls stay visible and interactive while disabled
    composeRule.onNodeWithText("Play chime on fade reset").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(listOf(false), enabledChanges)
    assertFalse(currentSettings.resetChimeEnabled)

    composeRule.onNodeWithText("Warm bell").performScrollTo().performClick()
    composeRule.waitForIdle()

    // Toggle back on and exercise the remaining sound options
    composeRule.onNodeWithText("Play chime on fade reset").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(listOf(false, true), enabledChanges)
    assertTrue(currentSettings.resetChimeEnabled)

    composeRule.onNodeWithText("Wood tap").performScrollTo().performClick()
    composeRule.onNodeWithText("Soft chime").performScrollTo().performClick()
    composeRule.waitForIdle()

    assertEquals(
      listOf(ResetChimeSound.WARM_BELL, ResetChimeSound.WOOD_TAP, ResetChimeSound.SOFT_CHIME),
      selectedSounds,
    )
    assertEquals(
      listOf(
        ResetChimeSound.WARM_BELL to null,
        ResetChimeSound.WOOD_TAP to null,
        ResetChimeSound.SOFT_CHIME to null,
      ),
      previews,
    )

    // Max volume boundary (100%) + Preview chime button dispatches persisted-default preview (null, null)
    composeRule.runOnIdle {
      currentSettings =
        currentSettings.copy(
          resetChimeSound = ResetChimeSound.WARM_BELL,
          resetChimeVolume = SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
        )
    }
    composeRule.waitForIdle()
    composeRule
      .onAllNodesWithText("100%")
      .onFirst()
      .performScrollTo()
      .assertIsDisplayed()

    composeRule
      .onNode(hasText("Preview chime") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
      .performScrollTo()
      .performClick()
    composeRule.waitForIdle()
    assertEquals(4, previews.size)
    assertNull(previews[3].first)
    assertNull(previews[3].second)

    // Drag chime volume slider and verify onVolumeChange emits 5% stepped values within 0.05..1.00
    val maxVolumeSliderMatcher = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100%")
    composeRule.waitUntilAtLeastOneExists(maxVolumeSliderMatcher, WAIT_MS)
    volumeChanges.clear()
    val volumeSlider = composeRule.onNode(maxVolumeSliderMatcher)
    volumeSlider.performScrollTo().assertIsDisplayed()
    volumeSlider.performTouchInput {
      swipe(
        start = Offset(width * 0.25f, centerY),
        end = Offset(width * 0.75f, centerY),
        durationMillis = 300L,
      )
    }
    composeRule.waitUntil(WAIT_MS) { volumeChanges.isNotEmpty() }
    composeRule.waitForIdle()
    assertTrue("Dragging chime volume slider must emit at least one stepped volume", volumeChanges.isNotEmpty())
    volumeChanges.forEach { emitted ->
      assertTrue(
        "Emitted chime volume $emitted must be in 0.05..1.00",
        emitted in SleepTimerSettings.MIN_RESET_CHIME_VOLUME..SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
      )
      val percent = (emitted * 100f).roundToInt()
      assertEquals("Emitted chime volume $emitted must be a multiple of 5%", 0, percent % 5)
      assertEquals(percent / 100f, emitted, 0.0001f)
    }
    assertTrue(
      "Dragging right from 100% must lower chime volume (got ${volumeChanges.last()})",
      volumeChanges.last() < SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
    )

    // Leaving composition invokes onStopPreview via DisposableEffect
    assertEquals(0, stopPreviewCalls)
    composeRule.runOnIdle { sheetVisible = false }
    composeRule.waitForIdle()
    assertEquals(1, stopPreviewCalls)
  }

  @Test
  fun travelContextSheet_allFourPermissionStatesTogglesAndCabinFloorRender() {
    var hasLocation by mutableStateOf(false)
    var hasActivity by mutableStateOf(false)
    var settings by mutableStateOf(
      SleepTimerSettings.Default.copy(
        cabinPressureThresholdHpa =
          SleepTimerSettings.Default.cabinPressureThresholdHpa.copy(
            manualValue = SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          ),
      ),
    )
    val resetKeys = mutableListOf<SmartSleepThresholdKey>()

    composeRule.setContent {
      SmartSleepTravelContextBottomSheet(
        settings = settings,
        learned = fullyLearnedState,
        hasLocationPermission = hasLocation,
        hasActivityRecognitionPermission = hasActivity,
        onSuppressInAndroidAutoChange = { settings = settings.copy(suppressInAndroidAuto = it) },
        onSuppressAboveSpeedChange = { settings = settings.copy(suppressAboveSpeedEnabled = it) },
        onStepDetectorChange = { settings = settings.copy(stepDetectorEnabled = it) },
        onLocationPermissionResult = {},
        onPermissionsUpdated = {},
        onUpdateFloat = { _, _, _ -> },
        onResetThreshold = { resetKeys += it },
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Driving, flight & steps"), WAIT_MS)

    // (false, false)
    composeRule.onNodeWithText("Grant location permission").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Grant activity permission").performScrollTo().assertIsDisplayed()

    // (true, false)
    composeRule.runOnIdle {
      hasLocation = true
      hasActivity = false
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Location permission: Granted").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Grant location permission").assertDoesNotExist()
    composeRule.onNodeWithText("Grant activity permission").performScrollTo().assertIsDisplayed()

    // (false, true)
    composeRule.runOnIdle {
      hasLocation = false
      hasActivity = true
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Grant location permission").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Activity recognition: Granted").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Grant activity permission").assertDoesNotExist()

    // (true, true) + toggle all 3 switches + 700 hPa cabin floor + individual resets
    composeRule.runOnIdle {
      hasLocation = true
      hasActivity = true
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Location permission: Granted").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Activity recognition: Granted").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Grant location permission").assertDoesNotExist()
    composeRule.onNodeWithText("Grant activity permission").assertDoesNotExist()

    composeRule.onNodeWithText("Suppress in Android Auto").performScrollTo().performClick()
    composeRule.onNodeWithText("Suppress above driving speed").performScrollTo().performClick()
    composeRule.onNodeWithText("Walking & step detection").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertFalse(settings.suppressInAndroidAuto)
    assertFalse(settings.suppressAboveSpeedEnabled)
    assertFalse(settings.stepDetectorEnabled)

    composeRule.onNodeWithText("Driving speed threshold").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithContentDescription("Reset learned value for Driving speed threshold").performScrollTo().performClick()
    composeRule.onNodeWithText("Flight cabin pressure threshold").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("700 hPa").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithContentDescription("Reset learned value for Flight cabin pressure threshold").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertEquals(
      listOf(SmartSleepThresholdKey.SPEED_THRESHOLD_KMH, SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA),
      resetKeys,
    )
  }

  @Test
  fun telemetrySheet_allOptimizationStatusesOptimizingExportRecoveryAndWipeDialog() {
    var settings by mutableStateOf(SleepTimerSettings.Default)
    var isOptimizing by mutableStateOf(false)
    var status by mutableStateOf<SmartSleepOptimizationStatus>(SmartSleepOptimizationStatus.Idle)
    var rawImuToggled = false
    var autoOptToggled = false
    var exportInvocations = 0
    var wipedCacheDir: File? = null

    composeRule.setContent {
      SmartSleepTelemetryBottomSheet(
        settings = settings,
        stats =
          TelemetryStorageStats(
            sessionCount = 5,
            labeledSessionCount = 4,
            rawWaveformHours = 1.5f,
            usedBytes = (10 * 1024 * 1024).toLong(),
            budgetBytes = 250L * 1024L * 1024L,
          ),
        isOptimizing = isOptimizing,
        lastOptimizationStatus = status,
        onLocalTelemetryEnabledChange = { settings = settings.copy(localTelemetryEnabled = it) },
        onRawImuEnabledChange = { rawImuToggled = true },
        onAutoOptimizeEnabledChange = { autoOptToggled = true },
        onMaxStorageMbChange = {},
        onOptimizeNow = {},
        onExportDataset = {
          exportInvocations += 1
          null
        },
        onWipeTelemetry = { wipedCacheDir = it },
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Optimize Now"), WAIT_MS)

    // InsufficientSessions
    composeRule.runOnIdle { status = SmartSleepOptimizationStatus.InsufficientSessions }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Not enough labeled sessions yet (record at least 3 nights)").performScrollTo().assertIsDisplayed()

    // Success
    composeRule.runOnIdle { status = SmartSleepOptimizationStatus.Success(sessions = 9, knobs = 7) }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Evaluated 9 sessions · Updated 7 knobs").performScrollTo().assertIsDisplayed()

    // Failed with detail & blank fallback
    composeRule.runOnIdle { status = SmartSleepOptimizationStatus.Failed("disk full") }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Optimization failed: disk full").performScrollTo().assertIsDisplayed()

    composeRule.runOnIdle { status = SmartSleepOptimizationStatus.Failed("") }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("Optimization failed: unknown error").performScrollTo().assertIsDisplayed()

    // Optimizing spinner disables Optimize Now
    composeRule.runOnIdle { isOptimizing = true }
    composeRule.waitForIdle()
    val optimizingButton =
      composeRule.onNode(hasText("Optimizing…") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    optimizingButton.performScrollTo().assertIsDisplayed()
    optimizingButton.assertIsNotEnabled()
    composeRule.runOnIdle { isOptimizing = false }
    composeRule.waitForIdle()

    // Disabling Local telemetry disables child toggles
    composeRule.onNodeWithText("Local sensor telemetry").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertFalse(settings.localTelemetryEnabled)
    composeRule.onNodeWithText("20 Hz raw IMU flight recorder").performScrollTo().performClick()
    composeRule.onNodeWithText("Auto-optimize knobs from history").performScrollTo().performClick()
    composeRule.waitForIdle()
    assertFalse("Disabled raw IMU toggle should not fire", rawImuToggled)
    assertFalse("Disabled auto-optimize toggle should not fire", autoOptToggled)

    // Export failure recovers button to enabled via try/finally
    val exportBtn =
      composeRule.onNode(
        hasText("Export Local Dataset (.zip)") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
      )
    exportBtn.performScrollTo().performClick()
    composeRule.waitUntil(WAIT_MS) { exportInvocations == 1 }
    composeRule.waitForIdle()
    exportBtn.assertIsEnabled()

    // Wipe confirmation: Cancel vs Wipe
    composeRule.onNodeWithText("Wipe Local Telemetry").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Wipe local telemetry?"), WAIT_MS)
    composeRule.onNodeWithText("Cancel").performClick()
    composeRule.waitForIdle()
    assertNull("Cancel must not invoke wipe", wipedCacheDir)

    composeRule.onNodeWithText("Wipe Local Telemetry").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Wipe local telemetry?"), WAIT_MS)
    composeRule.onNodeWithText("Wipe").performClick()
    composeRule.waitForIdle()
    assertTrue("Wipe callback must receive cacheDir", wipedCacheDir != null)
  }

  @Test
  fun playerTimerSheet_libraryVsPodcastPresetsAndSmartSleepPill() {
    var option by mutableStateOf<TimerOption?>(ChaptersTimerOption(1))
    var libraryType by mutableStateOf(LibraryType.LIBRARY)
    val selections = mutableListOf<TimerOption?>()

    composeRule.setContent {
      TimerComposable(
        currentOption = option,
        libraryType = libraryType,
        maxChapters = 10,
        onOptionSelected = {
          selections += it
          option = it
        },
        onDismissRequest = {},
      )
    }

    composeRule.waitUntilAtLeastOneExists(hasText("Sleep Timer"), WAIT_MS)
    composeRule.onNodeWithText("At the end of the chapter").assertIsDisplayed()

    composeRule.runOnIdle { libraryType = LibraryType.PODCAST }
    composeRule.waitForIdle()
    composeRule.onNodeWithText("At the end of the episode").assertIsDisplayed()

    // Switch to the duration half so the numeric presets are the duration presets
    composeRule.runOnIdle { option = DurationTimerOption(10) }
    composeRule.waitForIdle()

    // Tap all numeric presets + Smart sleep pill
    listOf("10" to 10, "15" to 15, "30" to 30, "60" to 60).forEach { (label, expectedMin) ->
      composeRule
        .onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        .performClick()
      composeRule.waitForIdle()
      assertEquals(expectedMin, (option as? DurationTimerOption)?.duration)
    }

    composeRule
      .onNode(hasText("Smart sleep") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
      .performClick()
    composeRule.waitForIdle()
    assertEquals(SmartTimerOption, option)
    assertTrue(selections.contains(SmartTimerOption))
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
