package org.grakovne.lissen.ui.screens.library

import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.RecentBook
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LibraryBookActionInitialStateTest {
  private fun recentBook(
    id: String,
    listenedPercentage: Int?,
  ) = RecentBook(
    id = id,
    title = "Book $id",
    subtitle = null,
    author = "Author",
    listenedPercentage = listenedPercentage,
    listenedLastUpdate = null,
  )

  @Test
  fun `unknown bookId returns default state`() {
    val result = initialLibraryBookActionState(listOf(recentBook("b1", 42)), "missing")
    assertEquals(BookActionState(), result)
  }

  @Test
  fun `null or zero listenedPercentage returns NotStarted`() {
    assertEquals(
      BookProgressState.NotStarted,
      initialLibraryBookActionState(listOf(recentBook("b1", null)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.NotStarted,
      initialLibraryBookActionState(listOf(recentBook("b1", 0)), "b1").progressState,
    )
  }

  @Test
  fun `positive percentage below 100 returns InProgress`() {
    assertEquals(
      BookProgressState.InProgress(42),
      initialLibraryBookActionState(listOf(recentBook("b1", 42)), "b1").progressState,
    )
  }

  @Test
  fun `percentage 100 or above returns Finished`() {
    assertEquals(
      BookProgressState.Finished,
      initialLibraryBookActionState(listOf(recentBook("b1", 100)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.Finished,
      initialLibraryBookActionState(listOf(recentBook("b1", 105)), "b1").progressState,
    )
  }

  @Test
  fun `duplicate entries pick first non-null percentage`() {
    val books = listOf(recentBook("b1", null), recentBook("b1", 65), recentBook("b1", 90))
    assertEquals(
      BookProgressState.InProgress(65),
      initialLibraryBookActionState(books, "b1").progressState,
    )
  }
}
