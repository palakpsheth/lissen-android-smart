package org.grakovne.lissen.ui.screens.common

import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadQueueState
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BookActionVisibilityTest {
  private val baseTarget = BookActionTarget(bookId = "b1", title = "Dune", libraryId = "lib-1")

  @Test
  fun `not started book shows mark completed and download only`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(progressState = BookProgressState.NotStarted),
        isForceCache = false,
        hasOpenSeriesHandler = true,
        hasRetrySyncHandler = false,
      )

    assertTrue(visibility.showMarkCompleted)
    assertFalse(visibility.showMarkNew)
    assertTrue(visibility.showDownload)
    assertFalse(visibility.showPauseDownload)
    assertFalse(visibility.showResumeDownload)
    assertFalse(visibility.showStopDownload)
    assertFalse(visibility.showRemoveDownload)
    assertFalse(visibility.showRetryDownload)
    assertFalse(visibility.showOpenSeries)
    assertFalse(visibility.showRetrySync)
  }

  @Test
  fun `in progress book shows both mark completed and mark new`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(progressState = BookProgressState.InProgress(40)),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertTrue(visibility.showMarkCompleted)
    assertTrue(visibility.showMarkNew)
  }

  @Test
  fun `finished book shows mark new and hides mark completed`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(progressState = BookProgressState.Finished),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showMarkCompleted)
    assertTrue(visibility.showMarkNew)
  }

  @Test
  fun `active download shows pause and stop`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state =
          BookActionState(
            downloadState = CacheState(CacheStatus.Caching, 0.5),
            queueState = DownloadQueueState.ACTIVE,
          ),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showDownload)
    assertTrue(visibility.showPauseDownload)
    assertFalse(visibility.showResumeDownload)
    assertTrue(visibility.showStopDownload)
    assertFalse(visibility.showRetryDownload)
  }

  @Test
  fun `queued download shows stop without pause or resume`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(queueState = DownloadQueueState.QUEUED),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showDownload)
    assertFalse(visibility.showPauseDownload)
    assertFalse(visibility.showResumeDownload)
    assertTrue(visibility.showStopDownload)
  }

  @Test
  fun `paused download shows resume and stop`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state =
          BookActionState(
            downloadState = CacheState(CacheStatus.Paused, 0.4),
            queueState = DownloadQueueState.PAUSED,
          ),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showDownload)
    assertFalse(visibility.showPauseDownload)
    assertTrue(visibility.showResumeDownload)
    assertTrue(visibility.showStopDownload)
  }

  @Test
  fun `error download shows retry even when queueState is null`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(downloadState = CacheState(CacheStatus.Error, message = "HTTP 500")),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showDownload)
    assertTrue(visibility.showRetryDownload)
    assertTrue(visibility.showStopDownload)
  }

  @Test
  fun `downloaded book shows remove and hides download`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(isDownloaded = true, downloadState = CacheState(CacheStatus.Completed, 1.0)),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertFalse(visibility.showDownload)
    assertTrue(visibility.showRemoveDownload)
  }

  @Test
  fun `forceCache hides all download actions while keeping mark and open series`() {
    val visibility =
      resolveBookActionVisibility(
        target = baseTarget.copy(seriesId = "s1", seriesName = "Dune"),
        state = BookActionState(progressState = BookProgressState.InProgress(25), isDownloaded = true),
        isForceCache = true,
        hasOpenSeriesHandler = true,
        hasRetrySyncHandler = false,
      )

    assertTrue(visibility.showMarkCompleted)
    assertTrue(visibility.showMarkNew)
    assertTrue(visibility.showOpenSeries)
    assertFalse(visibility.showDownload)
    assertFalse(visibility.showPauseDownload)
    assertFalse(visibility.showResumeDownload)
    assertFalse(visibility.showStopDownload)
    assertFalse(visibility.showRemoveDownload)
    assertFalse(visibility.showRetryDownload)
  }

  @Test
  fun `open series requires handler and series id or name`() {
    val withSeriesAndHandler =
      resolveBookActionVisibility(
        target = baseTarget.copy(seriesName = "Dune"),
        state = BookActionState(),
        isForceCache = false,
        hasOpenSeriesHandler = true,
        hasRetrySyncHandler = false,
      )
    val withSeriesNoHandler =
      resolveBookActionVisibility(
        target = baseTarget.copy(seriesId = "s1", seriesName = "Dune"),
        state = BookActionState(),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertTrue(withSeriesAndHandler.showOpenSeries)
    assertFalse(withSeriesNoHandler.showOpenSeries)
  }

  @Test
  fun `pending sync shows retry sync only when handler is provided`() {
    val withHandler =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(pendingSync = true),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = true,
      )
    val withoutHandler =
      resolveBookActionVisibility(
        target = baseTarget,
        state = BookActionState(pendingSync = true),
        isForceCache = false,
        hasOpenSeriesHandler = false,
        hasRetrySyncHandler = false,
      )

    assertTrue(withHandler.showRetrySync)
    assertFalse(withoutHandler.showRetrySync)
  }
}
