package org.grakovne.lissen.ui.screens.settings.advanced

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.ChaptersTimerOption
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.viewmodel.PlaybackSettingsViewModel
import org.grakovne.lissen.viewmodel.SmartSleepOptimizationStatus
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class SleepTimerSettingsScreenTest {
  @get:Rule
  val composeRule = createComposeRule()

  private fun viewModelWith(
    defaultTimerOption: TimerOption?,
    sleepTimerSettings: SleepTimerSettings = SleepTimerSettings.Default,
    learnedState: SmartSleepLearnedState = SmartSleepLearnedState.Empty,
    telemetryStats: TelemetryStorageStats = TelemetryStorageStats(),
  ): PlaybackSettingsViewModel {
    val viewModel = mockk<PlaybackSettingsViewModel>(relaxed = true)
    every { viewModel.sleepTimerFade } returns MutableStateFlow(30)
    every { viewModel.defaultTimerOption } returns MutableStateFlow(defaultTimerOption)
    every { viewModel.sleepTimerSettings } returns MutableStateFlow(sleepTimerSettings)
    every { viewModel.smartSleepLearnedState } returns MutableStateFlow(learnedState)
    every { viewModel.telemetryStats } returns MutableStateFlow(telemetryStats)
    every { viewModel.isOptimizingKnobs } returns MutableStateFlow(false)
    every { viewModel.lastOptimizationStatus } returns MutableStateFlow(SmartSleepOptimizationStatus.Idle)
    every { viewModel.shouldPromptSmartSleepPermissionsOnce() } returns false
    return viewModel
  }

  @Test
  fun timerSettingsScreen_showsDefaultTimerRowNextToFadeControls() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(null),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Fade out").assertIsDisplayed()
    composeRule.onNodeWithText("30 seconds").assertIsDisplayed()
    composeRule.onNodeWithText("Default sleep timer while playing").assertIsDisplayed()
    composeRule.onNodeWithText("Disabled").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_maxProjectionRowShowsTheCap() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(null, sleepTimerSettings = SleepTimerSettings(maxProjectionMinutes = 120)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Maximum sleep timer estimate").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Capped at 02:00:00").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_maxProjectionRowShowsNoCapWhenOff() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(null, sleepTimerSettings = SleepTimerSettings(maxProjectionEnabled = false)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("No cap").performScrollTo().assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_defaultTimerRowShowsStoredDuration() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(DurationTimerOption(45)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Default sleep timer while playing").assertIsDisplayed()
    composeRule.onNodeWithText("45 minutes").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_defaultTimerRowShowsSingleChapterDescription() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(ChaptersTimerOption(1)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("At the end of the chapter").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_defaultTimerRowShowsNextChapterDescription() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(ChaptersTimerOption(2)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("At the end of the next chapter").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_defaultTimerRowShowsChapterCountDescription() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(ChaptersTimerOption(3)),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("After 3 chapters").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_defaultTimerRowShowsEpisodeDescriptionsForPodcasts() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(ChaptersTimerOption(3)),
        libraryType = LibraryType.PODCAST,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("After 3 episodes").assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_pickingPresetInSheetSavesDefaultTimerOption() {
    val viewModel = viewModelWith(null)

    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModel,
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Default sleep timer while playing").performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Sleep Timer"),
      timeoutMillis = WAIT_MS,
    )

    composeRule
      .onNode(hasText("15") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
      .performClick()

    verify {
      viewModel.saveDefaultTimerOption(
        withArg { option -> assertTrue(option is DurationTimerOption && option.duration == 15) },
      )
    }
  }

  @Test
  fun timerSettingsScreen_showsSmartSleepDrivingAmbientAndTelemetryRows() {
    val stats =
      TelemetryStorageStats(
        sessionCount = 4,
        labeledSessionCount = 3,
        rawWaveformHours = 1.2f,
        usedBytes = (12.5 * 1024 * 1024).toLong(),
        budgetBytes = 250L * 1024L * 1024L,
      )
    val settings =
      SleepTimerSettings.Default.copy(
        ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
        ambientSoundMinutes = 15,
      )

    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel =
          viewModelWith(
            defaultTimerOption = SmartTimerOption,
            sleepTimerSettings = settings,
            telemetryStats = stats,
          ),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Smart sleep timer").assertIsDisplayed()
    composeRule.onNodeWithText("Bedtime schedule & Smart sleep").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Signal multipliers").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Ambient tail").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Brown noise", substring = true).performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("Driving, flight & steps").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("On-device telemetry & optimizer").performScrollTo().assertIsDisplayed()
    composeRule.onNodeWithText("4 sessions", substring = true).performScrollTo().assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_showsLocalizedMphForImperialLocale() {
    val previousLocale = Locale.getDefault()
    Locale.setDefault(Locale.US)
    try {
      composeRule.setContent {
        SleepTimerSettingsScreenContent(
          viewModel = viewModelWith(null),
          libraryType = LibraryType.LIBRARY,
          onBack = {},
        )
      }

      composeRule.onNodeWithText("16 mph", substring = true).performScrollTo().assertIsDisplayed()
    } finally {
      Locale.setDefault(previousLocale)
    }
  }

  @Test
  fun timerSettingsScreen_showsLocalizedKmhForMetricLocale() {
    val previousLocale = Locale.getDefault()
    Locale.setDefault(Locale.GERMANY)
    try {
      composeRule.setContent {
        SleepTimerSettingsScreenContent(
          viewModel = viewModelWith(null),
          libraryType = LibraryType.LIBRARY,
          onBack = {},
        )
      }

      composeRule.onNodeWithText("25 km/h", substring = true).performScrollTo().assertIsDisplayed()
    } finally {
      Locale.setDefault(previousLocale)
    }
  }

  @Test
  fun timerSettingsScreen_pickingSmartSleepPillSavesSmartTimerOption() {
    val viewModel = viewModelWith(null)

    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModel,
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Default sleep timer while playing").performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Smart sleep"),
      timeoutMillis = WAIT_MS,
    )

    composeRule.onNodeWithText("Smart sleep").performClick()

    verify { viewModel.saveDefaultTimerOption(SmartTimerOption) }
  }

  @Test
  fun timerSettingsScreen_showsFadeResetChimeRowWithDefaultSummary() {
    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModelWith(null),
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule
      .onNode(hasText("Fade-reset chime") and hasText("Soft chime · 35%"))
      .performScrollTo()
      .assertIsDisplayed()
  }

  @Test
  fun timerSettingsScreen_fadeResetChimeSheetTogglesSelectsSoundAndPreviews() {
    val settingsFlow = MutableStateFlow(SleepTimerSettings.Default)
    val viewModel = viewModelWith(null)
    every { viewModel.sleepTimerSettings } returns settingsFlow
    every { viewModel.preferResetChimeEnabled(any()) } answers {
      settingsFlow.value = settingsFlow.value.copy(resetChimeEnabled = firstArg())
    }
    every { viewModel.preferResetChimeSound(any()) } answers {
      settingsFlow.value = settingsFlow.value.copy(resetChimeSound = firstArg())
    }

    composeRule.setContent {
      SleepTimerSettingsScreenContent(
        viewModel = viewModel,
        libraryType = LibraryType.LIBRARY,
        onBack = {},
      )
    }

    composeRule.onNodeWithText("Fade-reset chime").performScrollTo().performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Play chime on fade reset"),
      timeoutMillis = WAIT_MS,
    )

    composeRule.onNodeWithText("Play chime on fade reset").performScrollTo().performClick()
    composeRule.waitForIdle()
    verify(exactly = 1) { viewModel.preferResetChimeEnabled(false) }

    composeRule.onNodeWithText("Warm bell").performScrollTo().performClick()
    composeRule.waitForIdle()
    verify(exactly = 1) { viewModel.preferResetChimeSound(ResetChimeSound.WARM_BELL) }
    verify(exactly = 1) {
      viewModel.previewResetChime(ResetChimeSound.WARM_BELL, SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME)
    }

    composeRule.onNodeWithText("Preview chime").performScrollTo().performClick()
    composeRule.waitForIdle()
    verify(exactly = 2) {
      viewModel.previewResetChime(ResetChimeSound.WARM_BELL, SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME)
    }
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
