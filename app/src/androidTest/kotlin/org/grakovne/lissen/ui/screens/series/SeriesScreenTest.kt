package org.grakovne.lissen.ui.screens.series

import android.content.Context
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SeriesScreenTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()

  private fun bookUi(
    id: String,
    title: String,
    state: BookProgressState,
    sequence: String = "1",
    progress: Double = 0.4,
    isDownloaded: Boolean = false,
    downloadState: CacheState = CacheState(CacheStatus.Idle),
  ) = SeriesBookUi(
    book = Book(id, null, "Saga #$sequence", title, "Author"),
    sequence = sequence,
    progressState = state,
    progress = progress,
    isDownloaded = isDownloaded,
    downloadState = downloadState,
  )

  private fun show(
    state: SeriesUiState,
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onBookClick: (Book) -> Unit = {},
    onBookLongClick: (Book) -> Unit = {},
    onSeriesLongClick: () -> Unit = {},
    onSeriesActionsClick: () -> Unit = {},
  ) {
    composeRule.setContent {
      SeriesScreenContent(
        state = state,
        imageLoader = imageLoader,
        onBack = onBack,
        onRetry = onRetry,
        onBookClick = onBookClick,
        onBookLongClick = onBookLongClick,
        onSeriesLongClick = onSeriesLongClick,
        onSeriesActionsClick = onSeriesActionsClick,
      )
    }
  }

  @Test
  fun rendersHeaderAuthorSummaryAndBookStates() {
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        author = "Series Author",
        coverItemIds = listOf("b1", "b2", "b3"),
        books =
          listOf(
            bookUi("b1", "Book One", BookProgressState.Finished, sequence = "1", progress = 1.0),
            bookUi("b2", "Book Two", BookProgressState.InProgress(40), sequence = "2", progress = 0.4),
            bookUi("b3", "Book Three", BookProgressState.NotStarted, sequence = "3", progress = 0.0),
          ),
      ),
    )

    composeRule.onNodeWithTag("seriesHeaderTitle").assertTextEquals("Saga").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesHeaderAuthor").assertTextEquals("Series Author").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesHeaderBookCount").assertTextEquals("3 books").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesHeaderSummary").assertTextEquals("1 of 3 listened").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookState_b1").assert(hasText("Finished")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookState_b2").assert(hasText("40%")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookState_b3").assert(hasText("Not started")).assertIsDisplayed()
  }

  @Test
  fun rendersBooksInSequenceOrder() {
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        books =
          listOf(
            bookUi("b1", "First Book", BookProgressState.NotStarted, sequence = "1"),
            bookUi("b2", "Second Book", BookProgressState.NotStarted, sequence = "2"),
            bookUi("b3", "Tenth Book", BookProgressState.NotStarted, sequence = "10"),
          ),
      ),
    )

    val top1 = composeRule.onNodeWithTag("seriesBook_b1").getUnclippedBoundsInRoot().top
    val top2 = composeRule.onNodeWithTag("seriesBook_b2").getUnclippedBoundsInRoot().top
    val top3 = composeRule.onNodeWithTag("seriesBook_b3").getUnclippedBoundsInRoot().top

    assertTrue("Expected b1 above b2 ($top1 < $top2)", top1 < top2)
    assertTrue("Expected b2 above b3 ($top2 < $top3)", top2 < top3)
  }

  @Test
  fun rendersDownloadBadgeWhenDownloadedOrActive() {
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        books =
          listOf(
            bookUi(
              id = "b1",
              title = "Downloaded Book",
              state = BookProgressState.NotStarted,
              sequence = "1",
              isDownloaded = true,
              downloadState = CacheState(CacheStatus.Completed, progress = 1.0),
            ),
            bookUi(
              id = "b2",
              title = "Caching Book",
              state = BookProgressState.NotStarted,
              sequence = "2",
              isDownloaded = false,
              downloadState = CacheState(CacheStatus.Caching, progress = 0.5),
            ),
            bookUi(
              id = "b3",
              title = "Remote Book",
              state = BookProgressState.NotStarted,
              sequence = "3",
              isDownloaded = false,
              downloadState = CacheState(CacheStatus.Idle),
            ),
          ),
      ),
    )

    composeRule.onNodeWithTag("seriesBookDownloadBadge_b1").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookDownloadBadge_b2").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookDownloadBadge_b3").assertDoesNotExist()
  }

  @Test
  fun tappingABookCallsOnBookClick() {
    var clicked: String? = null
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted)),
      ),
      onBookClick = { clicked = it.id },
    )

    composeRule.onNodeWithTag("seriesBook_b1").performClick()

    assertEquals("b1", clicked)
  }

  @Test
  fun longPressingABookCallsOnBookLongClick() {
    var longClicked: String? = null
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted)),
      ),
      onBookLongClick = { longClicked = it.id },
    )

    composeRule.onNodeWithTag("seriesBook_b1").performTouchInput { longClick() }

    assertEquals("b1", longClicked)
  }

  @Test
  fun longPressingTheHeaderCallsOnSeriesLongClick() {
    var calls = 0
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = false,
        title = "Saga",
        books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted)),
      ),
      onSeriesLongClick = { calls++ },
    )

    composeRule.onNodeWithTag("seriesHeader").performTouchInput { longClick() }

    assertEquals(1, calls)
  }

  @Test
  fun overflowButtonCallsOnSeriesActionsClick() {
    var calls = 0
    show(
      SeriesUiState(seriesId = "ser-1", loading = false, title = "Saga"),
      onSeriesActionsClick = { calls++ },
    )

    composeRule.onNodeWithTag("seriesActionsButton").performClick()

    assertEquals(1, calls)
  }

  @Test
  fun backButtonCallsOnBack() {
    var calls = 0
    show(
      SeriesUiState(seriesId = "ser-1", loading = false, title = "Saga"),
      onBack = { calls++ },
    )

    composeRule.onNodeWithTag("seriesBackButton").performClick()

    assertEquals(1, calls)
  }

  @Test
  fun loadingWithoutBooksShowsProgressIndicator() {
    composeRule.mainClock.autoAdvance = false
    show(SeriesUiState(seriesId = "ser-1", loading = true, title = "Saga"))
    composeRule.mainClock.advanceTimeBy(100)

    composeRule.onNodeWithTag("seriesLoading").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBookList").assertDoesNotExist()
  }

  @Test
  fun loadingWithCatalogueBooksKeepsBooksVisible() {
    composeRule.mainClock.autoAdvance = false
    show(
      SeriesUiState(
        seriesId = "ser-1",
        loading = true,
        title = "Saga",
        books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted)),
      ),
    )
    composeRule.mainClock.advanceTimeBy(100)

    composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesRefreshingIndicator").assertIsDisplayed()
  }

  @Test
  fun emptySeriesShowsEmptyMessage() {
    show(SeriesUiState(seriesId = "ser-1", loading = false, title = "Saga", books = emptyList()))

    composeRule.onNodeWithTag("seriesEmpty").assertIsDisplayed()
    composeRule.onNodeWithText("No books found in this series").assertIsDisplayed()
  }

  @Test
  fun errorShowsRetryAndCallsOnRetry() {
    var retries = 0
    show(
      SeriesUiState(seriesId = "ser-1", loading = false, title = "Saga", error = true),
      onRetry = { retries++ },
    )

    composeRule.onNodeWithText("Unable to load this series").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesErrorRetry").assertIsDisplayed().performClick()

    assertEquals(1, retries)
  }
}
