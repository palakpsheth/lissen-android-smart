package org.grakovne.lissen.ui.screens.player

import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.BookAuthor
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.FinishedSuggestionSource
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.player.composable.SeriesLink
import org.grakovne.lissen.ui.screens.player.composable.openSeriesLink
import org.junit.jupiter.api.Test

class PlayerSeriesNavigationTest {
  private val navController = mockk<AppNavigationService>(relaxed = true)

  private fun book(
    series: List<BookSeries>,
    authors: List<BookAuthor> = listOf(BookAuthor("a1", "Frank Herbert")),
    libraryId: String? = "lib-1",
    libraryType: LibraryType? = LibraryType.LIBRARY,
  ) = DetailedItem(
    id = "b1",
    title = "Dune Messiah",
    subtitle = null,
    author = "Frank Herbert",
    authors = authors,
    narrator = null,
    publisher = null,
    series = series,
    year = null,
    abstract = null,
    files = emptyList(),
    chapters = emptyList(),
    progress = null,
    libraryId = libraryId,
    libraryType = libraryType,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )

  @Test
  fun `openSeriesLink opens series screen when id is present`() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")))

    openSeriesLink(
      link = SeriesLink(id = "ser-1", name = "Dune", label = "Dune #2"),
      book = item,
      navController = navController,
    )

    verify(exactly = 1) { navController.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY) }
    verify(exactly = 0) { navController.showLinkedSearch(any()) }
  }

  @Test
  fun `openSeriesLink falls back to linked search when id is null or blank`() {
    val item = book(listOf(BookSeries("2", "Dune", null)))

    openSeriesLink(
      link = SeriesLink(id = null, name = "Dune", label = "Dune #2"),
      book = item,
      navController = navController,
    )
    openSeriesLink(
      link = SeriesLink(id = "   ", name = "Foundation", label = "Foundation"),
      book = item,
      navController = navController,
    )

    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 1) { navController.showLinkedSearch("Foundation") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun `finished see all for series opens series screen when a series has an id`() {
    val item =
      book(
        series =
          listOf(
            BookSeries("1", "   ", "ser-blank"),
            BookSeries("1", "No Id", null),
            BookSeries("2", " Dune ", " ser-2 "),
          ),
      )

    navigateFinishedSeeAll(item, FinishedSuggestionSource.SERIES, navController)

    verify(exactly = 1) { navController.showSeries("ser-2", "Dune", "lib-1", LibraryType.LIBRARY) }
    verify(exactly = 0) { navController.showLinkedSearch(any()) }
  }

  @Test
  fun `finished see all for series falls back to linked search when no series has an id`() {
    val item =
      book(
        series =
          listOf(
            BookSeries("1", "Dune", null),
            BookSeries("2", "Chronicles", "   "),
          ),
      )

    navigateFinishedSeeAll(item, FinishedSuggestionSource.SERIES, navController)

    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun `finished see all for author opens linked search for primary author`() {
    val item = book(series = emptyList())

    navigateFinishedSeeAll(item, FinishedSuggestionSource.AUTHOR, navController)

    verify(exactly = 1) { navController.showLinkedSearch("Frank Herbert") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun `finished see all for library opens library`() {
    val item = book(series = emptyList())

    navigateFinishedSeeAll(item, FinishedSuggestionSource.LIBRARY, navController)

    verify(exactly = 1) { navController.showLibrary() }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }
}
