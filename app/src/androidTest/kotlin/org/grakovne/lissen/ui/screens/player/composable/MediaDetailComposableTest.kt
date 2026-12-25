package org.grakovne.lissen.ui.screens.player.composable

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.PlayerViewModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MediaDetailComposableTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val navController = mockk<AppNavigationService>(relaxed = true)
  private val viewModel =
    mockk<PlayerViewModel>(relaxed = true) {
      every { totalPosition } returns MutableStateFlow(0.0)
    }

  private var dismissals = 0

  private fun book(series: List<BookSeries>) =
    DetailedItem(
      id = "b1",
      title = "Book",
      subtitle = null,
      author = "Author",
      narrator = null,
      publisher = null,
      series = series,
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "lib-1",
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  private fun show(
    series: List<BookSeries>,
    libraryType: LibraryType = LibraryType.LIBRARY,
  ) {
    composeRule.setContent {
      MediaDetailComposable(
        playingBook = book(series),
        onDismissRequest = { dismissals++ },
        playingViewModel = viewModel,
        libraryType = libraryType,
        navController = navController,
      )
    }
  }

  @Test
  fun seriesLinkOpensSeriesScreen() {
    show(listOf(BookSeries("2", "Dune", "ser-1")))

    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    composeRule.waitForIdle()

    assertEquals(1, dismissals)
    verify(exactly = 1) { navController.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY) }
    verify(exactly = 0) { navController.showLinkedSearch(any()) }
  }

  @Test
  fun seriesWithoutIdFallsBackToLinkedSearch() {
    show(listOf(BookSeries("2", "Dune", null)))

    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    composeRule.waitForIdle()

    assertEquals(1, dismissals)
    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun seriesWithBlankIdFallsBackToLinkedSearch() {
    show(listOf(BookSeries("2", "Dune", "   ")))

    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    composeRule.waitForIdle()

    assertEquals(1, dismissals)
    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun podcastHidesSeriesLinks() {
    show(listOf(BookSeries("2", "Dune", "ser-1")), LibraryType.PODCAST)

    composeRule.onNodeWithTag("linkedSearchSeries").assertDoesNotExist()
  }
}
