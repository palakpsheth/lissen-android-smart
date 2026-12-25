package org.grakovne.lissen.ui.screens.player.composable

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.player.PlayerArtworkAndControlsWide
import org.grakovne.lissen.viewmodel.PlayerViewModel
import org.junit.Rule
import org.junit.Test

class TrackDetailsComposableTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val imageLoader = ImageLoader.Builder(context).build()
  private val navController = mockk<AppNavigationService>(relaxed = true)

  private fun book(
    series: List<BookSeries>,
    libraryType: LibraryType = LibraryType.LIBRARY,
  ) = DetailedItem(
    id = "b1",
    title = "Dune Messiah",
    subtitle = null,
    author = "Frank Herbert",
    narrator = null,
    publisher = null,
    series = series,
    year = null,
    abstract = null,
    files = emptyList(),
    chapters = emptyList(),
    progress = null,
    libraryId = "lib-1",
    libraryType = libraryType,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )

  private fun mockViewModel(playingBook: DetailedItem?) =
    mockk<PlayerViewModel>(relaxed = true) {
      every { book } returns MutableStateFlow(playingBook)
      every { currentChapterIndex } returns MutableStateFlow(0)
      every { currentChapterPosition } returns MutableStateFlow(0.0)
      every { currentChapterDuration } returns MutableStateFlow(100.0)
      every { isPlaying } returns MutableStateFlow(false)
    }

  @Test
  fun portraitSeriesLinkOpensSeriesScreen() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")))
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      TrackDetailsComposable(
        libraryType = LibraryType.LIBRARY,
        viewModel = viewModel,
        navController = navController,
        imageLoader = imageLoader,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    verify(exactly = 1) { navController.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY) }
    verify(exactly = 0) { navController.showLinkedSearch(any()) }
  }

  @Test
  fun portraitSeriesWithoutIdFallsBackToLinkedSearch() {
    val item = book(listOf(BookSeries("2", "Dune", null)))
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      TrackDetailsComposable(
        libraryType = LibraryType.LIBRARY,
        viewModel = viewModel,
        navController = navController,
        imageLoader = imageLoader,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun portraitPodcastHidesSeriesLinks() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")), libraryType = LibraryType.PODCAST)
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      TrackDetailsComposable(
        libraryType = LibraryType.PODCAST,
        viewModel = viewModel,
        navController = navController,
        imageLoader = imageLoader,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertDoesNotExist()
  }

  @Test
  fun wideSeriesLinkOpensSeriesScreen() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")))
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      PlayerArtworkAndControlsWide(
        isPlaybackReady = true,
        playingBook = item,
        bookTitle = item.title,
        playerViewModel = viewModel,
        navController = navController,
        libraryType = LibraryType.LIBRARY,
        imageLoader = imageLoader,
        seekTime = SeekTime.Default,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    verify(exactly = 1) { navController.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY) }
    verify(exactly = 0) { navController.showLinkedSearch(any()) }
  }

  @Test
  fun wideSeriesWithoutIdFallsBackToLinkedSearch() {
    val item = book(listOf(BookSeries("2", "Dune", null)))
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      PlayerArtworkAndControlsWide(
        isPlaybackReady = true,
        playingBook = item,
        bookTitle = item.title,
        playerViewModel = viewModel,
        navController = navController,
        libraryType = LibraryType.LIBRARY,
        imageLoader = imageLoader,
        seekTime = SeekTime.Default,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed().performClick()
    composeRule.waitForIdle()

    verify(exactly = 1) { navController.showLinkedSearch("Dune") }
    verify(exactly = 0) { navController.showSeries(any(), any(), any(), any()) }
  }

  @Test
  fun widePodcastHidesSeriesLinks() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")), libraryType = LibraryType.PODCAST)
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      PlayerArtworkAndControlsWide(
        isPlaybackReady = true,
        playingBook = item,
        bookTitle = item.title,
        playerViewModel = viewModel,
        navController = navController,
        libraryType = LibraryType.PODCAST,
        imageLoader = imageLoader,
        seekTime = SeekTime.Default,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertDoesNotExist()
  }

  @Test
  fun wideNotReadyHidesSeriesLinks() {
    val item = book(listOf(BookSeries("2", "Dune", "ser-1")))
    val viewModel = mockViewModel(item)

    composeRule.setContent {
      PlayerArtworkAndControlsWide(
        isPlaybackReady = false,
        playingBook = item,
        bookTitle = item.title,
        playerViewModel = viewModel,
        navController = navController,
        libraryType = LibraryType.LIBRARY,
        imageLoader = imageLoader,
        seekTime = SeekTime.Default,
      )
    }

    composeRule.onNodeWithTag("playerSeriesLink_0").assertDoesNotExist()
  }
}
