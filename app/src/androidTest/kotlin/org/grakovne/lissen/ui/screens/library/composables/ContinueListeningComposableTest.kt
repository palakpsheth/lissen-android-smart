package org.grakovne.lissen.ui.screens.library.composables

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ContinueListeningComposableTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()
  private val navController = mockk<AppNavigationService>(relaxed = true)
  private val libraryViewModel =
    mockk<LibraryViewModel>(relaxed = true) {
      every { fetchPreferredLibraryType() } returns LibraryType.LIBRARY
    }

  private val book = RecentBook("b1", "Black Ops", null, "Author", 35, 1000L)
  private val nextBook = RecentBook("b2", "Zero Hour", null, "Author", 50, 2000L)
  private val currentSeries =
    SeriesInProgress(
      seriesId = "s1",
      seriesName = "Expeditionary Force",
      sequence = "4",
      book = book,
      kind = SeriesInProgressKind.CURRENT,
    )
  private val nextSeries =
    SeriesInProgress(
      seriesId = "s2",
      seriesName = "Bobiverse",
      sequence = "5",
      book = nextBook,
      kind = SeriesInProgressKind.NEXT,
    )

  private fun show(
    feed: ContinueListening,
    onBookLongClick: (RecentBook) -> Unit = {},
    onSeriesLongClick: (SeriesInProgress) -> Unit = {},
  ) {
    composeRule.setContent {
      ContinueListeningComposable(
        navController = navController,
        continueListening = feed,
        imageLoader = imageLoader,
        libraryViewModel = libraryViewModel,
        onBookLongClick = onBookLongClick,
        onSeriesLongClick = onSeriesLongClick,
      )
    }
  }

  @Test
  fun showsBothSectionHeadingsAndSeriesCardLabel() {
    show(ContinueListening(books = listOf(book), series = listOf(currentSeries)))

    composeRule.onNodeWithText("Books in progress").assertExists()
    composeRule.onNodeWithText("Series in progress").assertExists()
    composeRule.onNodeWithText("Expeditionary Force").assertExists()
    composeRule.onNodeWithText("Book 4").assertExists()
    composeRule.onNodeWithText("Book 4 · 35%").assertDoesNotExist()
  }

  @Test
  fun showsPercentageInSeriesSubtitleWhenProgressBarIsHidden() {
    every { libraryViewModel.fetchPreferredLibraryType() } returns LibraryType.PODCAST
    show(ContinueListening(series = listOf(currentSeries)))

    composeRule.onNodeWithText("Book 4 · 35%").assertExists()
  }

  @Test
  fun hidesTheSeriesSectionWhenEmpty() {
    show(ContinueListening(books = listOf(book)))

    composeRule.onNodeWithText("Books in progress").assertExists()
    composeRule.onNodeWithText("Series in progress").assertDoesNotExist()
  }

  @Test
  fun hidesTheBooksSectionWhenEmpty() {
    show(ContinueListening(series = listOf(currentSeries)))

    composeRule.onNodeWithText("Books in progress").assertDoesNotExist()
    composeRule.onNodeWithText("Series in progress").assertExists()
  }

  @Test
  fun tappingASeriesCardOpensItsBook() {
    show(ContinueListening(series = listOf(currentSeries)))

    composeRule.onNodeWithTag("seriesInProgress_s1").performClick()

    verify { navController.showPlayer("b1", "Black Ops", null) }
  }

  @Test
  fun longPressingASeriesCardCallsTheCallback() {
    var pressed: String? = null
    show(ContinueListening(series = listOf(currentSeries)), onSeriesLongClick = { pressed = it.seriesName })

    composeRule.onNodeWithTag("seriesInProgress_s1").performTouchInput { longClick() }

    assertEquals("Expeditionary Force", pressed)
  }

  @Test
  fun longPressingABookCardCallsTheCallback() {
    var pressed: String? = null
    show(ContinueListening(books = listOf(book)), onBookLongClick = { pressed = it.id })

    composeRule.onNodeWithTag("bookInProgress_b1").performTouchInput { longClick() }

    assertEquals("b1", pressed)
  }

  @Test
  fun nextSeriesCardShowsNextLabelAndOmitsProgressBar() {
    show(ContinueListening(series = listOf(currentSeries, nextSeries)))

    composeRule.onNodeWithText("Next: Zero Hour").assertExists()
    composeRule.onNodeWithText("35%").assertExists()
    composeRule.onNodeWithText("50%").assertDoesNotExist()
  }
}
