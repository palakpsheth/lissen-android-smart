package org.grakovne.lissen.ui.screens.common

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.grakovne.lissen.domain.SeriesActionTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class SeriesActionSheetTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val target =
    SeriesActionTarget(
      seriesId = "ser-1",
      seriesName = "Dune",
      libraryId = "lib-1",
      bookIds = listOf("b1", "b2", "b3"),
    )

  private fun show(
    isForceCache: Boolean = false,
    callbacks: MutableMap<String, Int> = mutableMapOf(),
  ) {
    composeRule.setContent {
      SeriesActionSheet(
        target = target,
        isForceCache = isForceCache,
        onDismissRequest = { callbacks.merge("dismiss", 1, Int::plus) },
        onOpenSeries = { callbacks.merge("open", 1, Int::plus) },
        onDownloadSeries = { callbacks.merge("download", 1, Int::plus) },
        onPauseDownloads = { callbacks.merge("pause", 1, Int::plus) },
        onResumeDownloads = { callbacks.merge("resume", 1, Int::plus) },
        onStopDownloads = { callbacks.merge("stop", 1, Int::plus) },
        onRemoveDownloads = { callbacks.merge("remove", 1, Int::plus) },
        onMarkCompleted = { callbacks.merge("completed", 1, Int::plus) },
        onMarkNew = { callbacks.merge("new", 1, Int::plus) },
      )
    }
  }

  @Test
  fun seriesActionsAreShown() {
    show()

    composeRule.onNodeWithTag("seriesActionSheet").assertExists()
    composeRule.onNodeWithTag("actionOpenSeries").assertExists()
    composeRule.onNodeWithTag("actionDownloadSeries").assertExists()
    composeRule.onNodeWithTag("actionPauseSeriesDownloads").assertExists()
    composeRule.onNodeWithTag("actionResumeSeriesDownloads").assertExists()
    composeRule.onNodeWithTag("actionStopSeriesDownloads").assertExists()
    composeRule.onNodeWithTag("actionRemoveSeriesDownloads").assertExists()
    composeRule.onNodeWithTag("actionMarkSeriesCompleted").assertExists()
    composeRule.onNodeWithTag("actionMarkSeriesNew").assertExists()
  }

  @Test
  fun forceCacheHidesSeriesDownloadActions() {
    show(isForceCache = true)

    composeRule.onNodeWithTag("actionOpenSeries").assertExists()
    composeRule.onNodeWithTag("actionMarkSeriesCompleted").assertExists()
    composeRule.onNodeWithTag("actionMarkSeriesNew").assertExists()
    composeRule.onNodeWithTag("actionDownloadSeries").assertDoesNotExist()
    composeRule.onNodeWithTag("actionPauseSeriesDownloads").assertDoesNotExist()
    composeRule.onNodeWithTag("actionResumeSeriesDownloads").assertDoesNotExist()
    composeRule.onNodeWithTag("actionStopSeriesDownloads").assertDoesNotExist()
    composeRule.onNodeWithTag("actionRemoveSeriesDownloads").assertDoesNotExist()
  }

  @Test
  fun confirmationIsRequiredForMarkCompleted() {
    val callbacks = mutableMapOf<String, Int>()
    show(callbacks = callbacks)

    composeRule.onNodeWithTag("actionMarkSeriesCompleted").performClick()

    assertNull(callbacks["completed"])
    composeRule.onNodeWithTag("actionConfirmMarkSeriesCompleted").assertExists()
  }

  @Test
  fun confirmationIsRequiredForMarkNew() {
    val callbacks = mutableMapOf<String, Int>()
    show(callbacks = callbacks)

    composeRule.onNodeWithTag("actionMarkSeriesNew").performClick()

    assertNull(callbacks["new"])
    composeRule.onNodeWithTag("actionConfirmMarkSeriesNew").assertExists()
  }

  @Test
  fun confirmationIsRequiredForRemoveDownloads() {
    val callbacks = mutableMapOf<String, Int>()
    show(callbacks = callbacks)

    composeRule.onNodeWithTag("actionRemoveSeriesDownloads").performClick()

    assertNull(callbacks["remove"])
    composeRule.onNodeWithTag("actionConfirmRemoveSeriesDownloads").assertExists()
  }

  @Test
  fun confirmCallsCallback() {
    val callbacks = mutableMapOf<String, Int>()
    show(callbacks = callbacks)

    composeRule.onNodeWithTag("actionMarkSeriesCompleted").performClick()
    composeRule.onNodeWithTag("actionConfirmMarkSeriesCompleted").performClick()

    assertEquals(1, callbacks["completed"])
  }

  @Test
  fun dismissDoesNotCallCallback() {
    val callbacks = mutableMapOf<String, Int>()
    show(callbacks = callbacks)

    composeRule.onNodeWithTag("actionRemoveSeriesDownloads").performClick()
    composeRule.onNodeWithTag("actionCancelConfirmation").performClick()

    assertNull(callbacks["remove"])
    composeRule.onNodeWithTag("actionRemoveSeriesDownloads").assertExists()
  }
}
