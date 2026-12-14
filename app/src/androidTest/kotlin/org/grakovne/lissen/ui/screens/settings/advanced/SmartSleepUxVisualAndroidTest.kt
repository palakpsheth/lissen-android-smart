package org.grakovne.lissen.ui.screens.settings.advanced

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.ui.screens.player.composable.TimerComposable
import org.grakovne.lissen.ui.screens.settings.composable.GitHubLinkComposable
import org.grakovne.lissen.ui.screens.settings.composable.LicenseFooterComposable
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepAmbientTailBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepSignalMultipliersBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTelemetryBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTravelContextBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTuningBottomSheet
import org.grakovne.lissen.ui.theme.LissenTheme
import org.grakovne.lissen.viewmodel.PlaybackSettingsViewModel
import org.grakovne.lissen.viewmodel.SmartSleepOptimizationStatus
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

@OptIn(ExperimentalTestApi::class)
class SmartSleepUxVisualAndroidTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  @After
  fun resetDeviceDisplayState() {
    setSystemFontScale(1.0f)
  }

  private fun execShell(cmd: String) {
    val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val pfd = uiAutomation.executeShellCommand(cmd)
    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
      val buffer = ByteArray(1024)
      while (stream.read(buffer) != -1) {
        // Drain shell output completely before returning.
      }
    }
  }

  private fun setSystemFontScale(scale: Float) {
    execShell("settings put system font_scale $scale")
    val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
    val deadline = System.currentTimeMillis() + 5_000L
    while (System.currentTimeMillis() < deadline) {
      if (abs(targetContext.resources.configuration.fontScale - scale) < 0.05f) {
        return
      }
      Thread.sleep(100L)
    }
    val actual = targetContext.resources.configuration.fontScale
    assertTrue("Expected system font_scale $scale within 5s, got $actual", abs(actual - scale) < 0.05f)
  }

  private fun withThemedActivity(
    fontScale: Float = 1.0f,
    orientation: Int = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
    initialScheme: ColorScheme = ColorScheme.LIGHT,
    content: @Composable () -> Unit,
    assertions: (MutableState<ColorScheme>) -> Unit,
  ) {
    setSystemFontScale(fontScale)
    val schemeState = mutableStateOf(initialScheme)
    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
      val expectedOrientation =
        if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
          Configuration.ORIENTATION_LANDSCAPE
        } else {
          Configuration.ORIENTATION_PORTRAIT
        }
      scenario.onActivity { activity ->
        activity.requestedOrientation = orientation
      }
      var matched = false
      val deadline = System.currentTimeMillis() + 5_000L
      while (System.currentTimeMillis() < deadline) {
        scenario.onActivity { activity ->
          matched = activity.resources.configuration.orientation == expectedOrientation
        }
        if (matched) break
        Thread.sleep(100L)
      }
      assertTrue("Expected orientation $expectedOrientation within 5s", matched)
      scenario.onActivity { activity ->
        activity.setContent {
          LissenTheme(
            colorSchemePreference = schemeState.value,
            materialYouEnabled = false,
          ) {
            Surface(modifier = Modifier.fillMaxSize()) {
              content()
            }
          }
        }
      }
      composeRule.waitForIdle()
      assertions(schemeState)
    }
  }

  private fun switchScheme(
    schemeState: MutableState<ColorScheme>,
    scheme: ColorScheme,
  ) {
    composeRule.runOnIdle { schemeState.value = scheme }
    composeRule.waitForIdle()
  }

  private val sampleLearned =
    SmartSleepLearnedState(
      scheduleStartMinutes = 22 * 60 + 30,
      scheduleEndMinutes = 6 * 60 + 45,
      nightstandBaseMinutes = 28,
      mattressStillnessMinutes = 18,
      darkLuxThreshold = 3.5f,
      brightLuxThreshold = 35.0f,
      canaryFadeSeconds = 45,
      shakeThresholdMs2 = 5.8f,
      extraPreFadeRewindMinutes = 3,
      trainedSessionsCount = 9,
      lastOptimizedAtEpochMs = 1765584000000L,
      lastReplayLoss = 41.2f,
    )

  private val sampleStats =
    TelemetryStorageStats(
      sessionCount = 12,
      labeledSessionCount = 9,
      rawWaveformHours = 4.6f,
      usedBytes = (42.3 * 1024 * 1024).toLong(),
      budgetBytes = 250L * 1024L * 1024L,
      lastOptimizedAtEpochMs = 1765584000000L,
      lastReplayLoss = 41.2f,
    )

  private fun viewModelWith(
    defaultTimerOption: TimerOption? = SmartTimerOption,
    sleepTimerSettings: SleepTimerSettings =
      SleepTimerSettings.Default.copy(
        ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
        ambientSoundMinutes = 15,
      ),
    learnedState: SmartSleepLearnedState = sampleLearned,
    telemetryStats: TelemetryStorageStats = sampleStats,
    status: SmartSleepOptimizationStatus = SmartSleepOptimizationStatus.Success(sessions = 9, knobs = 7),
  ): PlaybackSettingsViewModel {
    val viewModel = mockk<PlaybackSettingsViewModel>(relaxed = true)
    every { viewModel.sleepTimerFade } returns MutableStateFlow(30)
    every { viewModel.defaultTimerOption } returns MutableStateFlow(defaultTimerOption)
    every { viewModel.sleepTimerSettings } returns MutableStateFlow(sleepTimerSettings)
    every { viewModel.smartSleepLearnedState } returns MutableStateFlow(learnedState)
    every { viewModel.telemetryStats } returns MutableStateFlow(telemetryStats)
    every { viewModel.isOptimizingKnobs } returns MutableStateFlow(false)
    every { viewModel.lastOptimizationStatus } returns MutableStateFlow(status)
    every { viewModel.shouldPromptSmartSleepPermissionsOnce() } returns false
    every { viewModel.liveSignals } returns MutableStateFlow(null)
    every { viewModel.startLiveSignals() } just Runs
    every { viewModel.stopLiveSignals() } just Runs
    return viewModel
  }

  private fun captureScreenshot(name: String) {
    composeRule.waitForIdle()
    Thread.sleep(250L)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val bitmap = instrumentation.uiAutomation.takeScreenshot()
    assertNotNull("uiAutomation.takeScreenshot() returned null for $name", bitmap)
    val dir = File(instrumentation.targetContext.getExternalFilesDir("ui-audit"), "screenshots")
    dir.mkdirs()
    val outFile = File(dir, "$name.png")
    FileOutputStream(outFile).use { stream ->
      assertTrue("Failed to compress $name.png", bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
    }
    assertTrue("Screenshot $name.png missing or tiny (${outFile.length()} bytes)", outFile.exists() && outFile.length() > 1024L)
  }

  @Test
  fun audit01_forkAttributionFooterAndGitHubLinks_lightAndDark() {
    withThemedActivity(
      content = {
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .verticalScroll(rememberScrollState())
              .padding(vertical = 16.dp),
        ) {
          GitHubLinkComposable()
          LicenseFooterComposable()
        }
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "01_attribution_light",
        ColorScheme.DARK to "01_attribution_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        composeRule.onNodeWithText("Fork of GrakovNe/lissen-android").assertIsDisplayed()
        composeRule.onNodeWithText("© 2024-2027 Max Grakov. MIT License").assertIsDisplayed()
        composeRule.onNodeWithText("Upstream project (Fork of Lissen)").assertIsDisplayed()
        captureScreenshot(filename)
      }
    }
  }

  @Test
  fun audit02_sleepTimerSettingsOverview_lightDarkAndFont130() {
    val viewModel = viewModelWith()
    val assertOverview: () -> Unit = {
      composeRule.onNodeWithText("Smart sleep timer").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Bedtime schedule & Smart sleep").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Signal multipliers").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("signals learning", substring = true).performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Ambient tail").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Driving, flight & steps").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("On-device telemetry & optimizer").performScrollTo().assertIsDisplayed()
    }

    withThemedActivity(
      fontScale = 1.0f,
      content = {
        SleepTimerSettingsScreenContent(
          viewModel = viewModel,
          libraryType = LibraryType.LIBRARY,
          onBack = {},
        )
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "02_sleep_timer_overview_light",
        ColorScheme.DARK to "02_sleep_timer_overview_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        assertOverview()
        captureScreenshot(filename)
      }
    }

    withThemedActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.LIGHT,
      content = {
        SleepTimerSettingsScreenContent(
          viewModel = viewModel,
          libraryType = LibraryType.LIBRARY,
          onBack = {},
        )
      },
    ) {
      assertOverview()
      captureScreenshot("02_sleep_timer_overview_font130")
    }
  }

  @Test
  fun audit03_tuningSheetAndResetConfirmDialog_lightDarkAndFont130() {
    var resetConfirmed = false
    val sheetContent: @Composable () -> Unit = {
      SmartSleepTuningBottomSheet(
        settings = SleepTimerSettings.Default,
        learned = sampleLearned,
        onScheduleEnabledChange = {},
        onShakeToExtendChange = {},
        onCreateBookmarkChange = {},
        onUpdateInt = { _, _, _ -> },
        onUpdateFloat = { _, _, _ -> },
        onSetThresholdsLearnEnabled = { _, _ -> },
        onResetThreshold = {},
        onResetThresholds = { resetConfirmed = true },
        onDismissRequest = {},
      )
    }

    val assertBulkButtons = {
      composeRule.waitUntilAtLeastOneExists(hasText("Learn all"), WAIT_MS)
      listOf("Learn all", "Manual all", "Reset learned").forEach { label ->
        val node = composeRule.onNodeWithText(label)
        node.assertIsDisplayed()
        node.assertWidthIsAtLeast(64.dp)
        node.assertHeightIsAtLeast(36.dp)
      }
    }

    withThemedActivity(fontScale = 1.0f, content = sheetContent) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "03_sheet_tuning_light",
        ColorScheme.DARK to "03_sheet_tuning_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        assertBulkButtons()
        captureScreenshot(filename)
      }

      switchScheme(schemeState, ColorScheme.LIGHT)
      composeRule.onNodeWithText("Reset learned").performClick()
      composeRule.waitUntilAtLeastOneExists(hasText("Reset learned values?"), WAIT_MS)
      captureScreenshot("04_dialog_reset_learned_confirm")
      composeRule.onNodeWithText("Reset").performClick()
      composeRule.waitForIdle()
      assertTrue("Reset confirmation callback did not fire", resetConfirmed)
    }

    withThemedActivity(fontScale = 1.3f, initialScheme = ColorScheme.LIGHT, content = sheetContent) {
      assertBulkButtons()
      captureScreenshot("03_sheet_tuning_font130")
    }
  }

  @Test
  fun audit05_signalMultipliersSheet_lightAndDark() {
    withThemedActivity(
      content = {
        SmartSleepSignalMultipliersBottomSheet(
          settings = SleepTimerSettings.Default,
          learned = sampleLearned,
          onUpdateFloat = { _, _, _ -> },
          onSetThresholdsLearnEnabled = { _, _ -> },
          onResetThreshold = {},
          onResetThresholds = {},
          onDismissRequest = {},
        )
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "05_sheet_multipliers_light",
        ColorScheme.DARK to "05_sheet_multipliers_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasText("Dark room boost"), WAIT_MS)
        composeRule.onNodeWithText("Dark room boost").assertIsDisplayed()
        captureScreenshot(filename)
      }
    }
  }

  @Test
  fun audit06_ambientTailSheet_lightAndDark() {
    withThemedActivity(
      content = {
        SmartSleepAmbientTailBottomSheet(
          settings =
            SleepTimerSettings.Default.copy(
              ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
              ambientSoundMinutes = 15,
              ambientSoundVolume = 0.20f,
            ),
          onModeChange = {},
          onMinutesChange = {},
          onVolumeChange = {},
          onDismissRequest = {},
        )
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "06_sheet_ambient_light",
        ColorScheme.DARK to "06_sheet_ambient_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasText("Brown noise"), WAIT_MS)
        composeRule.onNodeWithText("Brown noise").assertIsDisplayed()
        composeRule.onNodeWithText("Soft rain").assertIsDisplayed()
        captureScreenshot(filename)
      }
    }
  }

  @Test
  fun audit07_travelContextSheet_lightAndDark() {
    withThemedActivity(
      content = {
        SmartSleepTravelContextBottomSheet(
          settings = SleepTimerSettings.Default,
          learned = sampleLearned,
          hasLocationPermission = false,
          hasActivityRecognitionPermission = true,
          onSuppressInAndroidAutoChange = {},
          onSuppressAboveSpeedChange = {},
          onStepDetectorChange = {},
          onLocationPermissionResult = {},
          onPermissionsUpdated = {},
          onUpdateFloat = { _, _, _ -> },
          onResetThreshold = {},
          onDismissRequest = {},
        )
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "07_sheet_travel_light",
        ColorScheme.DARK to "07_sheet_travel_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasText("Driving, flight & steps"), WAIT_MS)
        composeRule.onNodeWithText("Driving, flight & steps").assertIsDisplayed()
        captureScreenshot(filename)
      }
    }
  }

  @Test
  fun audit08_telemetryOptimizerSheet_lightDarkAndFont130() {
    var optimizedClicked = false
    val sheetContent: @Composable () -> Unit = {
      SmartSleepTelemetryBottomSheet(
        settings = SleepTimerSettings.Default,
        stats = sampleStats,
        isOptimizing = false,
        lastOptimizationStatus = SmartSleepOptimizationStatus.Success(sessions = 9, knobs = 7),
        onLocalTelemetryEnabledChange = {},
        onRawImuEnabledChange = {},
        onAutoOptimizeEnabledChange = {},
        onMaxStorageMbChange = {},
        onOptimizeNow = { optimizedClicked = true },
        onExportDataset = { null },
        onWipeTelemetry = {},
        onDismissRequest = {},
      )
    }

    val assertTelemetry: () -> Unit = {
      composeRule.waitUntilAtLeastOneExists(hasText("Optimize Now"), WAIT_MS)
      composeRule.onNodeWithText("Optimize Now").performScrollTo().assertIsDisplayed()
      composeRule.onNodeWithText("Wipe Local Telemetry").performScrollTo().assertIsDisplayed()
    }

    withThemedActivity(fontScale = 1.0f, content = sheetContent) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "08_sheet_telemetry_light",
        ColorScheme.DARK to "08_sheet_telemetry_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        assertTelemetry()
        captureScreenshot(filename)
      }

      switchScheme(schemeState, ColorScheme.LIGHT)
      composeRule.onNodeWithText("Optimize Now").performScrollTo().performClick()
      composeRule.waitForIdle()
      assertTrue("Optimize Now callback did not fire", optimizedClicked)
    }

    withThemedActivity(fontScale = 1.3f, initialScheme = ColorScheme.LIGHT, content = sheetContent) {
      assertTelemetry()
      captureScreenshot("08_sheet_telemetry_font130")
    }
  }

  @Test
  fun audit09_playerTimerSheet_lightDarkAndFont130() {
    val onSelect = mockk<(TimerOption?) -> Unit>(relaxed = true)
    val sheetContent: @Composable () -> Unit = {
      TimerComposable(
        currentOption = SmartTimerOption,
        libraryType = LibraryType.LIBRARY,
        onOptionSelected = onSelect,
        onDismissRequest = {},
      )
    }

    val smartButtonMatcher =
      hasText("Smart sleep") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    withThemedActivity(fontScale = 1.0f, content = sheetContent) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "09_player_timer_light",
        ColorScheme.DARK to "09_player_timer_dark",
      ).forEach { (scheme, filename) ->
        switchScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(smartButtonMatcher, WAIT_MS)
        composeRule.onNode(smartButtonMatcher).assertIsDisplayed()
        captureScreenshot(filename)
      }

      switchScheme(schemeState, ColorScheme.LIGHT)
      composeRule.onNode(smartButtonMatcher).performClick()
      verify { onSelect(SmartTimerOption) }
    }

    withThemedActivity(fontScale = 1.3f, initialScheme = ColorScheme.LIGHT, content = sheetContent) {
      composeRule.waitUntilAtLeastOneExists(smartButtonMatcher, WAIT_MS)
      composeRule.onNode(smartButtonMatcher).assertIsDisplayed()
      captureScreenshot("09_player_timer_font130")
    }
  }

  @Test
  fun audit10_landscapeOledBlackFont130_tuningTelemetryAndPlayerTimer() {
    withThemedActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = {
        SmartSleepTuningBottomSheet(
          settings = SleepTimerSettings.Default,
          learned = sampleLearned,
          onScheduleEnabledChange = {},
          onShakeToExtendChange = {},
          onCreateBookmarkChange = {},
          onUpdateInt = { _, _, _ -> },
          onUpdateFloat = { _, _, _ -> },
          onSetThresholdsLearnEnabled = { _, _ -> },
          onResetThreshold = {},
          onResetThresholds = {},
          onDismissRequest = {},
        )
      },
    ) {
      composeRule.waitUntilAtLeastOneExists(hasText("Learn all"), WAIT_MS)
      composeRule.onNodeWithText("Learn all").assertIsDisplayed()
      composeRule.onNodeWithText("Manual all").assertIsDisplayed()
      composeRule.onNodeWithText("Reset learned").assertIsDisplayed()
      captureScreenshot("10_tuning_landscape_black_font130")
    }

    withThemedActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = {
        SmartSleepTelemetryBottomSheet(
          settings = SleepTimerSettings.Default,
          stats = sampleStats,
          isOptimizing = false,
          lastOptimizationStatus = SmartSleepOptimizationStatus.Success(sessions = 9, knobs = 7),
          onLocalTelemetryEnabledChange = {},
          onRawImuEnabledChange = {},
          onAutoOptimizeEnabledChange = {},
          onMaxStorageMbChange = {},
          onOptimizeNow = {},
          onExportDataset = { null },
          onWipeTelemetry = {},
          onDismissRequest = {},
        )
      },
    ) {
      composeRule.waitUntilAtLeastOneExists(hasText("Optimize Now"), WAIT_MS)
      composeRule.onNodeWithText("Optimize Now").performScrollTo().assertIsDisplayed()
      captureScreenshot("11_telemetry_landscape_black_font130")
    }

    val smartButtonMatcher =
      hasText("Smart sleep") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
    withThemedActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = {
        TimerComposable(
          currentOption = SmartTimerOption,
          libraryType = LibraryType.LIBRARY,
          onOptionSelected = {},
          onDismissRequest = {},
        )
      },
    ) {
      composeRule.waitUntilAtLeastOneExists(smartButtonMatcher, WAIT_MS)
      composeRule.onNode(smartButtonMatcher).performScrollTo().assertIsDisplayed()
      captureScreenshot("12_player_timer_landscape_black_font130")
    }
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
