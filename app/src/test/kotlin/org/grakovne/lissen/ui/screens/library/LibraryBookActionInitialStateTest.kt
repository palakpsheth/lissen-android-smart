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
    listenedLastUpdate: Long? = null,
  ) = RecentBook(
    id = id,
    title = "Book $id",
    subtitle = null,
    author = "Author",
    listenedPercentage = listenedPercentage,
    listenedLastUpdate = listenedLastUpdate,
  )

  @Test
  fun `unknown bookId returns default state`() {
    val result = initialLibraryBookActionState(listOf(recentBook("b1", 42)), "missing")
    assertEquals(BookActionState(), result)
  }

  @Test
  fun `null zero or negative listenedPercentage returns NotStarted`() {
    assertEquals(
      BookProgressState.NotStarted,
      initialLibraryBookActionState(listOf(recentBook("b1", null)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.NotStarted,
      initialLibraryBookActionState(listOf(recentBook("b1", 0)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.NotStarted,
      initialLibraryBookActionState(listOf(recentBook("b1", -5)), "b1").progressState,
    )
  }

  @Test
  fun `positive percentage maps to InProgress clamped to 100`() {
    assertEquals(
      BookProgressState.InProgress(1),
      initialLibraryBookActionState(listOf(recentBook("b1", 1)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.InProgress(42),
      initialLibraryBookActionState(listOf(recentBook("b1", 42)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.InProgress(99),
      initialLibraryBookActionState(listOf(recentBook("b1", 99)), "b1").progressState,
    )
    assertEquals(
      BookProgressState.InProgress(100),
      initialLibraryBookActionState(listOf(recentBook("b1", 100)), "b1").progressState,
    )
    // RecentListeningResponseConverter or legacy cached rows may still supply Int.MAX_VALUE on duration == 0.0.
    assertEquals(
      BookProgressState.InProgress(100),
      initialLibraryBookActionState(listOf(recentBook("b1", Int.MAX_VALUE)), "b1").progressState,
    )
  }

  @Test
  fun `duplicate entries pick newest non-null listenedLastUpdate`() {
    val books =
      listOf(
        recentBook("b1", null, listenedLastUpdate = 300L),
        recentBook("b1", 40, listenedLastUpdate = 100L),
        recentBook("b1", 65, listenedLastUpdate = 200L),
      )
    assertEquals(
      BookProgressState.InProgress(65),
      initialLibraryBookActionState(books, "b1").progressState,
    )
  }
}
