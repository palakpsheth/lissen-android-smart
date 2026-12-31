package org.grakovne.lissen.ui.screens.series

import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesBookActionInitialStateTest {
  private fun seriesBook(
    id: String,
    progressState: BookProgressState,
    isDownloaded: Boolean = false,
    downloadState: CacheState = CacheState(CacheStatus.Idle),
  ) = SeriesBookUi(
    book = Book(id, null, "Series #1", "Title $id", "Author"),
    sequence = "1",
    progressState = progressState,
    progress = 0.5,
    isDownloaded = isDownloaded,
    downloadState = downloadState,
  )

  @Test
  fun `finished downloaded book seeds progress and download state`() {
    val completed = CacheState(CacheStatus.Completed, progress = 1.0)
    val state =
      initialBookActionState(
        books = listOf(seriesBook("book-1", BookProgressState.Finished, isDownloaded = true, downloadState = completed)),
        bookId = "book-1",
      )

    assertEquals(BookProgressState.Finished, state.progressState)
    assertTrue(state.isDownloaded)
    assertEquals(completed, state.downloadState)
  }

  @Test
  fun `in progress book seeds percentage`() {
    val state =
      initialBookActionState(
        books = listOf(seriesBook("book-2", BookProgressState.InProgress(50))),
        bookId = "book-2",
      )

    assertEquals(BookProgressState.InProgress(50), state.progressState)
  }

  @Test
  fun `unknown book id falls back to default BookActionState`() {
    val state =
      initialBookActionState(
        books = listOf(seriesBook("book-1", BookProgressState.Finished, isDownloaded = true)),
        bookId = "missing",
      )

    assertEquals(BookActionState(), state)
  }
}
