package org.grakovne.lissen.ui.screens.settings.advanced

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepSignalMultipliersBottomSheet
import org.grakovne.lissen.ui.theme.LissenTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SmartSleepSignalControlsAndroidTest {
  @get:Rule
  val composeRule = createComposeRule()

  private fun liveSnapshot(lux: Float) =
    SmartSleepSignalSnapshot(
      elapsedRealtimeMs = 0L,
      localMinuteOfDay = 22 * 60 + 41,
      screenInteractive = true,
      linearAccelRms3s = 0f,
      linearAccelP9560s = 0f,
      linearAccelPeak = 0f,
      lux = lux,
    )

  private fun setSheet(
    settings: SleepTimerSettings = SleepTimerSettings.Default,
    liveSignals: SmartSleepSignalSnapshot? = null,
    onSetThresholdEnabled: (SmartSleepThresholdKey, Boolean) -> Unit = { _, _ -> },
  ) {
    composeRule.setContent {
      LissenTheme(colorSchemePreference = ColorScheme.FOLLOW_SYSTEM, materialYouEnabled = false) {
        SmartSleepSignalMultipliersBottomSheet(
          settings = settings,
          learned = SmartSleepLearnedState.Empty,
          liveSignals = liveSignals,
          onSetThresholdEnabled = onSetThresholdEnabled,
          onUpdateFloat = { _, _, _ -> },
          onSetThresholdsLearnEnabled = { _, _ -> },
          onResetThreshold = {},
          onResetThresholds = {},
          onDismissRequest = {},
        )
      }
    }
  }

  @Test
  fun everySignalHasSeparateEnabledAndLearnToggles() {
    setSheet()
    composeRule.waitUntilAtLeastOneExists(hasText("Dark room boost"), WAIT_MS)

    composeRule.onAllNodes(isToggleable()).assertCountEquals(28)
    composeRule.onAllNodesWithText("Enabled").assertCountEquals(14)
    composeRule.onAllNodesWithText("Learn").assertCountEquals(14)
    composeRule.onAllNodes(hasText("Learn") and isToggleable()).assertCountEquals(14)
  }

  @Test
  fun enabledToggleReportsTheSignalKeyItBelongsTo() {
    var recorded: Pair<SmartSleepThresholdKey, Boolean>? = null
    setSheet(onSetThresholdEnabled = { key, enabled -> recorded = key to enabled })
    composeRule.waitUntilAtLeastOneExists(hasText("Dark room boost"), WAIT_MS)

    composeRule.onAllNodes(isToggleable())[0].performClick()

    assertEquals(SmartSleepThresholdKey.DARK_LUX_BOOST to false, recorded)
  }

  @Test
  fun learnToggleIsDisabledWhenTheSignalIsOff() {
    setSheet(settings = SleepTimerSettings.Default.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, false))
    composeRule.waitUntilAtLeastOneExists(hasText("Dark room boost"), WAIT_MS)

    composeRule.onAllNodes(isToggleable() and isNotEnabled()).assertCountEquals(1)
  }

  @Test
  fun liveReadingsRenderForAvailableSignals() {
    setSheet(liveSignals = liveSnapshot(lux = 12.4f))
    composeRule.waitUntilAtLeastOneExists(hasText("Live: 12 lx"), WAIT_MS)

    composeRule.onAllNodesWithText("Live: 12 lx").assertCountEquals(2)
  }

  private companion object {
    const val WAIT_MS = 5_000L
  }
}
