package org.grakovne.lissen.ui.screens.player.composable

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.LibraryType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DownloadsComposableTest {
  @get:Rule
  val composeRule = createComposeRule()

  private var seriesRequests = 0
  private var dismissals = 0

  private fun show(
    seriesAvailable: Boolean,
    libraryType: LibraryType = LibraryType.LIBRARY,
    isForceCache: Boolean = false,
  ) {
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = isForceCache,
        libraryType = libraryType,
        hasCachedEpisodes = false,
        cachingInProgress = false,
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onDismissRequest = { dismissals++ },
        seriesAvailable = seriesAvailable,
        onRequestedSeriesDownload = { seriesRequests++ },
      )
    }
  }

  @Test
  fun entireSeriesOptionRequestsSeriesDownloadAndCloses() {
    show(seriesAvailable = true)

    composeRule.onNodeWithText("Entire series").performClick()
    composeRule.waitForIdle()

    assertEquals(1, seriesRequests)
    assertEquals(1, dismissals)
  }

  @Test
  fun entireSeriesOptionHiddenOutsideSeries() {
    show(seriesAvailable = false)

    composeRule.onNodeWithText("Entire book").assertExists()
    composeRule.onNodeWithTag("downloadOptionEntireSeries").assertDoesNotExist()
  }

  @Test
  fun entireSeriesOptionHiddenForPodcasts() {
    show(seriesAvailable = true, libraryType = LibraryType.PODCAST)

    composeRule.onNodeWithText("Entire podcast").assertExists()
    composeRule.onNodeWithTag("downloadOptionEntireSeries").assertDoesNotExist()
  }

  @Test
  fun entireSeriesOptionDisabledInOfflineMode() {
    show(seriesAvailable = true, isForceCache = true)

    composeRule.onNodeWithTag("downloadOptionEntireSeries").assertIsNotEnabled()
  }

  @Test
  fun cachingStateShowsProgressSpeedEtaAndPauseControl() {
    var paused = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = true,
        cachingInProgress = true,
        downloadState =
          CacheState(
            status = CacheStatus.Caching,
            progress = 0.4,
            bytesPerSecond = 2_500_000L,
            etaSeconds = 95L,
          ),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onRequestedPause = { paused++ },
        onRequestedResume = {},
        onDismissRequest = {},
      )
    }

    composeRule.onNodeWithText("Download book").assertExists()
    composeRule.onNodeWithText("Entire book").assertExists()
    composeRule
      .onNodeWithTag("downloadProgressText")
      .assertExists()
      .assertTextContains("40%", substring = true)
      .assertTextContains("2.5 MB/s", substring = true)
      .assertTextContains("1 min 35 s left", substring = true)
    composeRule.onNodeWithTag("downloadPauseButton").performClick()
    composeRule.onNodeWithTag("downloadResumeButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadRetryButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadDeleteButton").assertDoesNotExist()
    assertEquals(1, paused)
  }

  @Test
  fun pausedStateShowsResumeAndDeleteControls() {
    var resumed = 0
    var stopped = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = false,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Paused, progress = 0.4),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = { stopped++ },
        onRequestedDrop = {},
        onRequestedPause = {},
        onRequestedResume = { resumed++ },
        onDismissRequest = {},
      )
    }

    composeRule
      .onNodeWithTag("downloadProgressText")
      .assertExists()
      .assertTextContains("Paused · 40%", substring = true)
    composeRule.onNodeWithTag("downloadPauseButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadRetryButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadResumeButton").performClick()
    composeRule.onNodeWithTag("downloadDeleteButton").performClick()
    assertEquals(1, resumed)
    assertEquals(1, stopped)
  }

  @Test
  fun errorStateShowsMessageRetryAndDeleteControls() {
    var retried = 0
    var deleted = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = true,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Error, message = "Not enough free space"),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = { deleted++ },
        onRequestedDrop = { deleted++ },
        onRequestedPause = {},
        onRequestedResume = { retried++ },
        onDismissRequest = {},
      )
    }

    composeRule
      .onNodeWithTag("downloadProgressText")
      .assertExists()
      .assertTextContains("Not enough free space", substring = true)
    composeRule.onNodeWithTag("downloadPauseButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadResumeButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadRetryButton").performClick()
    composeRule.onNodeWithTag("downloadDeleteButton").performClick()
    assertEquals(1, retried)
    assertEquals(1, deleted)
  }

  @Test
  fun completedStateShowsDeleteControlOnly() {
    var dropped = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = true,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Completed, progress = 1.0),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = { dropped++ },
        onRequestedPause = {},
        onRequestedResume = {},
        onDismissRequest = {},
      )
    }

    composeRule.onNodeWithTag("downloadProgressText").assertExists()
    composeRule.onNodeWithTag("downloadPauseButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadResumeButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadRetryButton").assertDoesNotExist()
    composeRule.onNodeWithTag("downloadDeleteButton").performClick()
    assertEquals(1, dropped)
  }

  @Test
  fun errorStatePrefersExplicitRetryCallbackWhenProvided() {
    var retried = 0
    var resumed = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = false,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Error, message = "Network error"),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onRequestedPause = {},
        onRequestedResume = { resumed++ },
        onRequestedRetry = { retried++ },
        onDismissRequest = {},
      )
    }

    composeRule.onNodeWithTag("downloadRetryButton").performClick()
    assertEquals(1, retried)
    assertEquals(0, resumed)
  }

  @Test
  fun pausedStateInOfflineModeDisablesResumeAndKeepsDeleteEnabled() {
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = true,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = true,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Paused, progress = 0.5),
        chaptersCount = 1,
        maxChaptersCount = 5,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onRequestedPause = {},
        onRequestedResume = {},
        onDismissRequest = {},
      )
    }

    composeRule.onNodeWithTag("downloadResumeButton").assertIsNotEnabled()
    composeRule.onNodeWithTag("downloadDeleteButton").assertIsEnabled()
  }
}
