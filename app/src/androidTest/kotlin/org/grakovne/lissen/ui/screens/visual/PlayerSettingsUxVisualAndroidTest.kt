package org.grakovne.lissen.ui.screens.visual

import android.content.pm.ActivityInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.mockk.mockk
import org.grakovne.lissen.R
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.ui.captureUiAuditScreenshot
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.player.composable.PlayerSettingsComposable
import org.grakovne.lissen.ui.setSystemFontScale
import org.grakovne.lissen.ui.switchAuditScheme
import org.grakovne.lissen.ui.withThemedAuditActivity
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlayerSettingsUxVisualAndroidTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  private val markFinishedLabel: String
    get() =
      InstrumentationRegistry
        .getInstrumentation()
        .targetContext
        .getString(R.string.player_settings_mark_finished)

  @After
  fun resetDeviceDisplayState() {
    setSystemFontScale(1.0f)
  }

  private fun assertPlayerSettingsLayout() {
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerSettingsSheet"), WAIT_MS)
    composeRule.onNodeWithTag("playerSettingsSheet").assertIsDisplayed()
    val sheetBounds = composeRule.onNodeWithTag("bottomSheetContent").getUnclippedBoundsInRoot()
    val autoSkipBounds = composeRule.onNodeWithTag("autoSkipPicker").assertIsDisplayed().getUnclippedBoundsInRoot()
    val toggleNode =
      composeRule
        .onNodeWithTag("markFinishedToggle")
        .assertIsDisplayed()
        .assertTextEquals(markFinishedLabel)
        .assertHeightIsAtLeast(44.dp)
    val toggleBounds = toggleNode.getUnclippedBoundsInRoot()
    composeRule.onNodeWithTag("appSettingsItem").assertIsDisplayed()

    assertTrue(
      "Auto-skip row overlaps mark-finished toggle: autoSkip=$autoSkipBounds toggle=$toggleBounds",
      autoSkipBounds.bottom <= toggleBounds.top + 1.dp,
    )
    assertTrue(
      "Mark-finished toggle overflowed sheet bounds: toggle=$toggleBounds sheet=$sheetBounds",
      toggleBounds.right <= sheetBounds.right + 1.dp,
    )
  }

  private fun playerSettingsSheet(
    finished: () -> Boolean,
    onFinishedChanged: (Boolean) -> Unit = {},
  ): @Composable () -> Unit {
    val navController = mockk<AppNavigationService>(relaxed = true)
    return {
      PlayerSettingsComposable(
        ordering = null,
        orderingVisible = false,
        orderingEnabled = false,
        onOrderingChanged = {},
        autoSkip = AutoSkipConfiguration(introSeconds = 30, outroSeconds = 45),
        onAutoSkipChanged = {},
        finished = finished(),
        finishedVisible = true,
        onFinishedChanged = onFinishedChanged,
        onDismissRequest = {},
        navController = navController,
      )
    }
  }

  @Test
  fun audit27_playerSettings_lightDarkAndBlack() {
    val finishedState = mutableStateOf(false)
    val content =
      playerSettingsSheet(
        finished = { finishedState.value },
        onFinishedChanged = { finishedState.value = it },
      )

    try {
      composeRule.withThemedAuditActivity(
        fontScale = 1.0f,
        orientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        initialScheme = ColorScheme.LIGHT,
        content = content,
      ) { schemeState ->
        assertPlayerSettingsLayout()
        composeRule.captureUiAuditScreenshot("27_player_settings_light")

        composeRule.onNodeWithTag("markFinishedToggle").performClick()
        composeRule.waitForIdle()
        assertTrue("Expected markFinishedToggle click to turn finished ON", finishedState.value)

        composeRule.switchAuditScheme(schemeState, ColorScheme.DARK)
        assertPlayerSettingsLayout()
        composeRule.captureUiAuditScreenshot("27_player_settings_dark")

        composeRule.switchAuditScheme(schemeState, ColorScheme.BLACK)
        assertPlayerSettingsLayout()
        composeRule.captureUiAuditScreenshot("27_player_settings_black")
      }
    } finally {
      setSystemFontScale(1.0f)
    }
  }

  @Test
  fun audit27_playerSettings_font130AndLandscapeBlack() {
    val content = playerSettingsSheet(finished = { true })

    try {
      composeRule.withThemedAuditActivity(
        fontScale = 1.3f,
        orientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        initialScheme = ColorScheme.DARK,
        content = content,
      ) {
        assertPlayerSettingsLayout()
        composeRule.captureUiAuditScreenshot("27_player_settings_font130")
      }

      composeRule.withThemedAuditActivity(
        fontScale = 1.3f,
        orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
        initialScheme = ColorScheme.BLACK,
        content = content,
      ) {
        assertPlayerSettingsLayout()
        composeRule.captureUiAuditScreenshot("27_player_settings_landscape_black_font130")
      }
    } finally {
      setSystemFontScale(1.0f)
    }
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
