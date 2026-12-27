package org.grakovne.lissen.ui.screens.settings.advanced

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import io.mockk.mockk
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.playback.EqualizerBandProvider
import org.grakovne.lissen.playback.smart.ChargingType
import org.grakovne.lissen.playback.smart.SmartSleepChimePlayer
import org.grakovne.lissen.playback.smart.SmartSleepReplayOptimizer
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.grakovne.lissen.viewmodel.PlaybackSettingsViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Clock
import java.util.zip.ZipFile
import javax.inject.Inject
import kotlin.math.sin

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SmartSleepLiveLearningAndroidTest {
  @get:Rule(order = 0)
  val grantPermissionsRule: GrantPermissionRule =
    GrantPermissionRule.grant(
      android.Manifest.permission.POST_NOTIFICATIONS,
      android.Manifest.permission.ACCESS_FINE_LOCATION,
      android.Manifest.permission.ACCESS_COARSE_LOCATION,
      android.Manifest.permission.ACTIVITY_RECOGNITION,
    )

  @get:Rule(order = 1)
  val hiltRule = HiltAndroidRule(this)

  @get:Rule(order = 2)
  val composeRule = createComposeRule()

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var securePreferenceStore: SecurePreferenceStore

  @Inject
  lateinit var playbackPreferences: PlaybackPreferences

  @Inject
  lateinit var equalizerBandProvider: EqualizerBandProvider

  @Inject
  lateinit var telemetryStore: SmartSleepTelemetryStore

  @Inject
  lateinit var replayOptimizer: SmartSleepReplayOptimizer

  @Inject
  lateinit var travelContextProvider: TravelContextProvider

  @Inject
  lateinit var chimePlayer: SmartSleepChimePlayer

  @Inject
  lateinit var clock: Clock

  @Before
  fun setUp() {
    hiltRule.inject()
    securePreferenceStore.preferences
      .edit()
      .clear()
      .commit()
    preferencesReset.clearAll()
    telemetryStore.wipeAll()
    File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, PlaybackSettingsViewModel.EXPORT_DATASET_FILE_NAME).delete()
  }

  @After
  fun tearDown() {
    telemetryStore.wipeAll()
    File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, PlaybackSettingsViewModel.EXPORT_DATASET_FILE_NAME).delete()
    securePreferenceStore.preferences
      .edit()
      .clear()
      .commit()
    preferencesReset.clearAll()
  }

  @Test
  fun liveSimulatedMultiNightLearning_optimizeNowUpdatesUiSummariesIndividualResetAndExportZipOnDevice() {
    val nowMs = clock.millis()
    val viewModel =
      PlaybackSettingsViewModel(
        playback = playbackPreferences,
        equalizerBandProvider = equalizerBandProvider,
        telemetryStore = telemetryStore,
        replayOptimizer = replayOptimizer,
        travelContextProvider = travelContextProvider,
        signalCollector = mockk(relaxed = true),
        chimePlayer = chimePlayer,
        clock = clock,
      )

    // Phase 0: Empty store (N = 0) -> Optimize Now reports insufficient sessions
    viewModel.refreshTelemetryStats()

    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModel,
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("On-device telemetry & optimizer").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Optimize Now"), WAIT_MS)
    composeRule.onNodeWithText("Optimize Now").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(
      hasText("Not enough labeled sessions yet (record at least 3 nights)"),
      WAIT_MS,
    )

    // Phase 1: Cold-start (N = 2 nights < 3 threshold burn-in, 2 bursts >= 2 burst burn-in)
    seedSimulatedNight(index = 1, nowMs = nowMs)
    seedSimulatedNight(index = 2, nowMs = nowMs)
    viewModel.refreshTelemetryStats()
    composeRule.waitUntilAtLeastOneExists(hasText("2 sessions", substring = true), WAIT_MS)

    composeRule.onNodeWithText("Optimize Now").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Evaluated 2 sessions · Updated", substring = true), WAIT_MS)
    val learnedColdStart = playbackPreferences.getSmartSleepLearnedState()
    assertNull("Threshold burn-in must hold nightstandBaseMinutes null at N=2", learnedColdStart.nightstandBaseMinutes)
    assertNotNull("Burst burn-in (N_min=2) should learn shakeThresholdMs2 at N=2", learnedColdStart.shakeThresholdMs2)

    // Phase 2: Seed 6 more simulated nights (total N = 8 labeled nights with bursts + unlocks + rewinds)
    for (idx in 3..8) {
      seedSimulatedNight(index = idx, nowMs = nowMs)
    }
    viewModel.refreshTelemetryStats()
    composeRule.waitUntilAtLeastOneExists(hasText("8 sessions", substring = true), WAIT_MS)

    composeRule.onNodeWithText("Optimize Now").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Evaluated 8 sessions · Updated", substring = true), WAIT_MS)

    val learnedAfterOpt = playbackPreferences.getSmartSleepLearnedState()
    assertNotNull("Expected nightstandBaseMinutes to be learned", learnedAfterOpt.nightstandBaseMinutes)
    assertTrue(
      "Expected nightstandBaseMinutes > default 20 for 35m sleeper, got ${learnedAfterOpt.nightstandBaseMinutes}",
      learnedAfterOpt.nightstandBaseMinutes!! > SleepTimerSettings.DEFAULT_NIGHTSTAND_BASE_MINUTES,
    )
    assertEquals("Expected scheduleEndMinutes 07:30 (450)", 450, learnedAfterOpt.scheduleEndMinutes)
    assertEquals("Expected extraPreFadeRewindMinutes 5", 5, learnedAfterOpt.extraPreFadeRewindMinutes)
    assertNotNull("Expected shakeThresholdMs2 to be learned from 20Hz bursts", learnedAfterOpt.shakeThresholdMs2)
    assertTrue(
      "Expected gentle shakeThresholdMs2 < default, got ${learnedAfterOpt.shakeThresholdMs2}",
      learnedAfterOpt.shakeThresholdMs2!! < SleepTimerSettings.DEFAULT_SHAKE_THRESHOLD_MS2,
    )
    val learnedMultiplierCount =
      listOf(
        learnedAfterOpt.darkLuxBoost,
        learnedAfterOpt.chargingBoost,
        learnedAfterOpt.bluetoothAudioBoost,
        learnedAfterOpt.circadianNightBoost,
        learnedAfterOpt.wifiFlightBoost,
      ).count { it != null }
    assertTrue("Expected at least 1 signal multiplier learned across 8 nights", learnedMultiplierCount >= 1)

    // Dismiss telemetry sheet and assert overview reflects learned multipliers
    Espresso.pressBack()
    composeRule.waitUntilDoesNotExist(hasText("Optimize Now"), WAIT_MS)
    composeRule
      .onNode(hasText("signals learning", substring = true) and hasText("learned", substring = true))
      .performScrollTo()
      .assertIsDisplayed()

    // Open Tuning sheet -> verify Learned subtitle + individual reset clears ONLY nightstandBaseMinutes
    composeRule.onNodeWithText("Bedtime schedule & Smart sleep").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Learn all"), WAIT_MS)
    composeRule.onNodeWithText("Nightstand base stillness").performScrollTo().assertIsDisplayed()
    composeRule
      .onNodeWithText("Learned: ${learnedAfterOpt.nightstandBaseMinutes} min", substring = true)
      .performScrollTo()
      .assertIsDisplayed()
    composeRule.onNodeWithContentDescription("Reset learned value for Nightstand base stillness").performScrollTo().performClick()

    composeRule.waitUntil(WAIT_MS) {
      playbackPreferences.getSmartSleepLearnedState().nightstandBaseMinutes == null
    }
    val afterSingleReset = playbackPreferences.getSmartSleepLearnedState()
    assertNull(afterSingleReset.nightstandBaseMinutes)
    assertNotNull("Individual reset must preserve scheduleEndMinutes", afterSingleReset.scheduleEndMinutes)
    assertNotNull("Individual reset must preserve extraPreFadeRewindMinutes", afterSingleReset.extraPreFadeRewindMinutes)

    // Dismiss Tuning sheet
    Espresso.pressBack()
    composeRule.waitUntilDoesNotExist(hasText("Learn all"), WAIT_MS)

    // Verify on-device dataset .zip export contains valid sanitized entries
    val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    val exportedZip = viewModel.exportLocalTelemetryZip(cacheDir)
    assertNotNull("Expected local dataset zip export to succeed", exportedZip)
    assertTrue("Exported zip should be non-empty", exportedZip!!.length() > 1_024L)
    ZipFile(exportedZip).use { zip ->
      val names = zip.entries().toList().map { it.name }
      assertTrue("settings_snapshot.json" in names)
      assertTrue("learned_state.json" in names)
      assertTrue("schema_readme.json" in names)
      assertTrue(names.any { it.startsWith("sessions/") && it.endsWith("frames_1hz.bin") })
      names
        .filter { it.endsWith(".json") || it.endsWith(".jsonl") }
        .forEach { entryName ->
          val text = zip.getInputStream(zip.getEntry(entryName)).bufferedReader().readText()
          assertFalse("Raw book ID leaked in $entryName", text.contains("live-book-1"))
        }
    }

    // Wipe via UI confirmation dialog -> assert 0 sessions + exported cache zip deleted
    composeRule.onNodeWithText("On-device telemetry & optimizer").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Wipe Local Telemetry"), WAIT_MS)
    composeRule.onNodeWithText("Wipe Local Telemetry").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Wipe local telemetry?"), WAIT_MS)
    composeRule.onNodeWithText("Wipe").performClick()

    composeRule.waitUntil(WAIT_MS) {
      telemetryStore.getStorageStats(250).sessionCount == 0
    }
    assertEquals(0, telemetryStore.getStorageStats(250).sessionCount)
    assertFalse("Wipe must delete cached dataset export zip", File(cacheDir, PlaybackSettingsViewModel.EXPORT_DATASET_FILE_NAME).exists())
  }

  private fun seedSimulatedNight(
    index: Int,
    nowMs: Long,
  ) {
    val dayMs = 86_400_000L
    val baseDayMidnight = ((nowMs - (12 - index) * dayMs) / dayMs) * dayMs
    val startEpoch = baseDayMidnight + 23L * 3_600_000L
    val durationSec = 2_400 // 40 min
    val trueSleepSec = 35 * 60
    val sid = "live-sim-$index"

    telemetryStore.openSession(
      sessionId = sid,
      startedAtEpochMs = startEpoch,
      bookId = "live-book-1",
      smartTimerActive = true,
      activationSource = TimerActivationSource.MANUAL,
    )

    val frames =
      (0 until durationSec).map { sec ->
        TelemetryFrame1Hz(
          elapsedMs = sec * 1_000L,
          lux = 0.8f,
          linearAccelRms1s = 0.01f,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.02f,
          gyroRms1s = null,
          gyroRms3s = null,
          gravityZ = 9.81f,
          isFaceDown = false,
          chargingTypeOrdinal = ChargingType.AC.ordinal,
          batteryPercent = 85,
          batteryTempDeciC = 280,
          dndActive = false,
          minutesToNextAlarm = null,
          localMinuteOfDay = (23 * 60 + sec / 60) % 1_440,
          dayOfWeek = 1,
          utcOffsetMinutes = 0,
          volumeFraction = 0.4f,
          audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
          screenInteractive = false,
          deviceLocked = true,
          screenBrightness = null,
          secondsSinceUnlock = 0,
          networkTransport = NetworkTransport.WIFI,
          airplaneMode = false,
          pressureHpa = 1012.0f,
          inCarMode = false,
          speedKmh = 0.0f,
          playbackSpeed = 1.0f,
          stepCountDelta = 0,
          readiness = 0f,
          phase = SmartSleepPhase.CALIBRATING,
          surface = SmartSleepSurface.UNKNOWN,
        )
      }
    telemetryStore.appendFrames1Hz(sid, frames)

    val shakeSamples =
      (0 until 30).map { i ->
        val ax = if (i in 10..20) (sin(i * 1.6) * 4_600.0).toInt().toShort() else 0
        ImuSample20Hz(50, ax, 0, 9807, 0, 0, 0, 9807, 0)
      }
    telemetryStore.appendEvent(sid, TelemetryDiscreteEvent(1_000_000L, startEpoch + 1_000_000L, SmartSleepEventType.CANARY_FADE_START))
    telemetryStore.appendEvent(sid, TelemetryDiscreteEvent(1_055_000L, startEpoch + 1_055_000L, SmartSleepEventType.SHAKE_RESCUE))
    telemetryStore.appendBurst20Hz(
      sid,
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
        startElapsedMs = 1_000_000L,
        samples = shakeSamples,
      ),
    )

    telemetryStore.markUnrescuedExpiry(sid, appliedExtraRewindMinutes = 0)
    val endEpoch = startEpoch + durationSec * 1_000L
    telemetryStore.closeSession(sid, endEpoch, SmartSleepSurface.NIGHTSTAND)

    val morningUnlockEpoch = baseDayMidnight + dayMs + (7 * 60 + 30) * 60_000L
    telemetryStore.recordMorningUnlock(morningUnlockEpoch)
    telemetryStore.recordPostResumeManualSeek(
      bookId = "live-book-1",
      resumeEpochMs = morningUnlockEpoch + 120_000L,
      netSeekSecondsWithin3Min = (trueSleepSec - durationSec).toDouble(),
      alreadyRewoundSeconds = 0.0,
    )
  }

  private companion object {
    const val WAIT_MS = 15_000L
  }
}
