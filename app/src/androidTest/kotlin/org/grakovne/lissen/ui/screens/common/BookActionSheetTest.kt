package org.grakovne.lissen.ui.screens.common

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadQueueState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BookActionSheetTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val target = BookActionTarget("b1", "Dune", libraryId = "lib-1")

  private fun show(
    state: BookActionState,
    bookTarget: BookActionTarget = target,
    isForceCache: Boolean = false,
    callbacks: MutableMap<String, Int> = mutableMapOf(),
    onOpenSeries: (() -> Unit)? = { callbacks.merge("series", 1, Int::plus) },
  ) {
    composeRule.setContent {
      BookActionSheet(
        target = bookTarget,
        state = state,
        isForceCache = isForceCache,
        onDismissRequest = { callbacks.merge("dismiss", 1, Int::plus) },
        onMarkCompleted = { callbacks.merge("completed", 1, Int::plus) },
        onMarkNew = { callbacks.merge("new", 1, Int::plus) },
        onDownload = { callbacks.merge("download", 1, Int::plus) },
        onPauseDownload = { callbacks.merge("pause", 1, Int::plus) },
        onResumeDownload = { callbacks.merge("resume", 1, Int::plus) },
        onStopDownload = { callbacks.merge("stop", 1, Int::plus) },
        onRemoveDownload = { callbacks.merge("remove", 1, Int::plus) },
        onRetryDownload = { callbacks.merge("retry", 1, Int::plus) },
        onOpenSeries = onOpenSeries,
      )
    }
  }

  @Test
  fun notStartedBookShowsMarkCompletedAndDownload() {
    show(BookActionState(progressState = BookProgressState.NotStarted))

    composeRule.onNodeWithTag("bookActionSheet").assertExists()
    composeRule.onNodeWithTag("actionMarkCompleted").assertExists()
    composeRule.onNodeWithTag("actionMarkNew").assertDoesNotExist()
    composeRule.onNodeWithTag("actionDownload").assertExists()
    composeRule.onNodeWithTag("actionOpenSeries").assertDoesNotExist()
  }

  @Test
  fun pausedDownloadShowsResumeStopAndHidesPause() {
    show(
      BookActionState(
        downloadState = CacheState(CacheStatus.Paused, 0.4),
        queueState = DownloadQueueState.PAUSED,
      ),
    )

    composeRule.onNodeWithTag("actionResumeDownload").assertExists()
    composeRule.onNodeWithTag("actionStopDownload").assertExists()
    composeRule.onNodeWithTag("actionPauseDownload").assertDoesNotExist()
  }

  @Test
  fun forceCacheHidesDownloadActions() {
    show(BookActionState(progressState = BookProgressState.NotStarted), isForceCache = true)

    composeRule.onNodeWithTag("actionDownload").assertDoesNotExist()
    composeRule.onNodeWithTag("actionMarkCompleted").assertExists()
  }

  @Test
  fun errorDownloadShowsRetry() {
    show(BookActionState(downloadState = CacheState(CacheStatus.Error, message = "HTTP 500")))

    composeRule.onNodeWithTag("actionRetryDownload").assertExists()
  }

  @Test
  fun bookInSeriesShowsOpenSeriesAndCallsCallback() {
    val callbacks = mutableMapOf<String, Int>()
    show(
      state = BookActionState(progressState = BookProgressState.Finished),
      bookTarget = target.copy(seriesId = "ser-1", seriesName = "Dune"),
      callbacks = callbacks,
    )

    composeRule.onNodeWithTag("actionMarkCompleted").assertDoesNotExist()
    composeRule.onNodeWithTag("actionMarkNew").assertExists()
    composeRule.onNodeWithTag("actionOpenSeries").performClick()

    assertEquals(1, callbacks["series"])
  }

  @Test
  fun actionClickCallsCallback() {
    val callbacks = mutableMapOf<String, Int>()
    show(BookActionState(progressState = BookProgressState.InProgress(40)), callbacks = callbacks)

    composeRule.onNodeWithTag("actionMarkCompleted").performClick()

    assertEquals(1, callbacks["completed"])
  }

  @Test
  fun blockedSyncDisplaysSyncFailedLabel() {
    show(BookActionState(pendingSync = true, syncFailed = true))

    composeRule.onNodeWithText("Sync failed").assertExists()
    composeRule.onNodeWithText("Waiting to sync").assertDoesNotExist()
  }

  @Test
  fun pendingSyncWithoutFailureDisplaysWaitingToSyncLabel() {
    show(BookActionState(pendingSync = true, syncFailed = false))

    composeRule.onNodeWithText("Waiting to sync").assertExists()
    composeRule.onNodeWithText("Sync failed").assertDoesNotExist()
  }
}
