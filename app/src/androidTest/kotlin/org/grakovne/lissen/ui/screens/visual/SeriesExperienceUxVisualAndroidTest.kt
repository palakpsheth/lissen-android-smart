package org.grakovne.lissen.ui.screens.visual

import android.content.pm.ActivityInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SeriesActionTarget
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.ui.captureUiAuditScreenshot
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.common.BookActionSheet
import org.grakovne.lissen.ui.screens.common.SeriesActionSheet
import org.grakovne.lissen.ui.screens.library.composables.ContinueListeningComposable
import org.grakovne.lissen.ui.screens.player.PlayerArtworkAndControlsWide
import org.grakovne.lissen.ui.screens.player.composable.DownloadsComposable
import org.grakovne.lissen.ui.screens.player.composable.MediaDetailComposable
import org.grakovne.lissen.ui.screens.player.composable.TrackDetailsComposable
import org.grakovne.lissen.ui.screens.series.SeriesBookUi
import org.grakovne.lissen.ui.screens.series.SeriesScreenContent
import org.grakovne.lissen.ui.screens.series.SeriesUiState
import org.grakovne.lissen.ui.setSystemFontScale
import org.grakovne.lissen.ui.switchAuditScheme
import org.grakovne.lissen.ui.withThemedAuditActivity
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.grakovne.lissen.viewmodel.PlayerViewModel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SeriesExperienceUxVisualAndroidTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  private val targetContext
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private val imageLoader by lazy { ImageLoader.Builder(targetContext).build() }

  @After
  fun resetDeviceDisplayState() {
    setSystemFontScale(1.0f)
  }

  private fun sampleSeriesState(): SeriesUiState =
    SeriesUiState(
      seriesId = "series-ef",
      loading = false,
      title = "Expeditionary Force",
      author = "Craig Alanson",
      coverItemIds = listOf("b1", "b2", "b3", "b4", "b5"),
      books =
        listOf(
          SeriesBookUi(
            book = Book("b1", null, "Expeditionary Force #1", "Columbus Day", "Craig Alanson"),
            sequence = "1",
            progressState = BookProgressState.Finished,
            progress = 1.0,
            isDownloaded = true,
            downloadState = CacheState(CacheStatus.Completed, progress = 1.0),
          ),
          SeriesBookUi(
            book = Book("b2", null, "Expeditionary Force #2", "SpecOps", "Craig Alanson"),
            sequence = "2",
            progressState = BookProgressState.InProgress(62),
            progress = 0.62,
            isDownloaded = false,
            downloadState = CacheState(CacheStatus.Caching, progress = 0.45),
          ),
          SeriesBookUi(
            book = Book("b3", null, "Expeditionary Force #3.5", "Trouble on Paradise", "Craig Alanson"),
            sequence = "3.5",
            progressState = BookProgressState.InProgress(18),
            progress = 0.18,
            isDownloaded = false,
            downloadState = CacheState(CacheStatus.Paused, progress = 0.35),
          ),
          SeriesBookUi(
            book = Book("b4", null, "Expeditionary Force #10", "Critical Mass", "Craig Alanson"),
            sequence = "10",
            progressState = BookProgressState.NotStarted,
            progress = 0.0,
            isDownloaded = false,
            downloadState = CacheState(CacheStatus.Error, message = "Not enough free space"),
          ),
          SeriesBookUi(
            book = Book("b5", null, "Expeditionary Force #11", "Brushfire", "Craig Alanson"),
            sequence = "11",
            progressState = BookProgressState.NotStarted,
            progress = 0.0,
            isDownloaded = false,
            downloadState = CacheState(CacheStatus.Idle),
          ),
        ),
    )

  private fun sampleContinueListening(): ContinueListening {
    val activeBook =
      RecentBook(
        id = "b1",
        title = "Black Ops",
        subtitle = "Expeditionary Force #4",
        author = "Craig Alanson",
        listenedPercentage = 42,
        listenedLastUpdate = 2_000L,
        seriesName = "Expeditionary Force #4",
      )
    val standaloneBook =
      RecentBook(
        id = "b2",
        title = "Project Hail Mary",
        subtitle = null,
        author = "Andy Weir",
        listenedPercentage = 71,
        listenedLastUpdate = 1_500L,
      )
    val nextBook =
      RecentBook(
        id = "b3",
        title = "Zero Hour",
        subtitle = null,
        author = "Craig Alanson",
        listenedPercentage = null,
        listenedLastUpdate = null,
      )
    val fredBook =
      RecentBook(
        id = "b6",
        title = "The Utterly Uninteresting Tales of Fred",
        subtitle = null,
        author = "Drew Hayes",
        listenedPercentage = 15,
        listenedLastUpdate = 1_000L,
        seriesName = "Fred, the Vampire Accountant #01",
      )
    return ContinueListening(
      books = listOf(activeBook, standaloneBook),
      series =
        listOf(
          SeriesInProgress(
            seriesId = "ser-ef",
            seriesName = "Expeditionary Force",
            sequence = "4",
            book = activeBook,
            kind = SeriesInProgressKind.CURRENT,
          ),
          SeriesInProgress(
            seriesId = "ser-bob",
            seriesName = "Bobiverse",
            sequence = "5",
            book = nextBook,
            kind = SeriesInProgressKind.NEXT,
          ),
          SeriesInProgress(
            seriesId = "ser-fred",
            seriesName = "Fred, the Vampire Accountant",
            sequence = "01",
            book = fredBook,
            kind = SeriesInProgressKind.CURRENT,
          ),
        ),
    )
  }

  private fun sampleDualSeriesBook(): DetailedItem =
    DetailedItem(
      id = "book-7",
      title = "Night Fall",
      subtitle = "A Secret Histories and Nightside Novel",
      author = "Simon R. Green",
      narrator = "Gideon Emery",
      publisher = "Recorded Books",
      series =
        listOf(
          BookSeries("12", "Secret Histories (Eddie Drood)", "series-eddie-drood"),
          BookSeries("13", "Nightside", "series-nightside"),
        ),
      year = "2018",
      abstract =
        "Eddie Drood steps into the hidden heart of London to confront an ancient conspiracy " +
          "spanning both the Secret Histories and the Nightside.",
      files = emptyList(),
      chapters =
        List(12) { index ->
          PlayingChapter(
            available = true,
            start = index * 1800.0,
            end = (index + 1) * 1800.0,
            title = "Chapter ${index + 1}",
            duration = 1800.0,
            id = "ch-$index",
            podcastEpisodeState = null,
          )
        },
      progress = null,
      libraryId = "lib-1",
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  private fun mockPlayerViewModel(bookItem: DetailedItem): PlayerViewModel =
    mockk(relaxed = true) {
      every { book } returns MutableStateFlow(bookItem)
      every { currentChapterIndex } returns MutableStateFlow(3)
      every { currentChapterPosition } returns MutableStateFlow(640.0)
      every { currentChapterDuration } returns MutableStateFlow(1800.0)
      every { totalPosition } returns MutableStateFlow(6040.0)
      every { isPlaying } returns MutableStateFlow(true)
    }

  private fun mockLibraryViewModel(): LibraryViewModel =
    mockk(relaxed = true) {
      every { fetchPreferredLibraryType() } returns LibraryType.LIBRARY
    }

  @Test
  fun audit18_seriesScreen_lightDarkBlackFont130AndLandscape() {
    val state = sampleSeriesState()
    val content: @Composable () -> Unit = {
      SeriesScreenContent(
        state = state,
        imageLoader = imageLoader,
        onBack = {},
        onRetry = {},
        onBookClick = {},
        onBookLongClick = {},
        onSeriesLongClick = {},
        onSeriesActionsClick = {},
      )
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "18_series_screen_light",
        ColorScheme.DARK to "18_series_screen_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Expeditionary Force")).assertIsDisplayed()
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("1 of 5 listened")).assertIsDisplayed()
        composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
        composeRule.onNodeWithTag("seriesBookDownloadBadge_b1").assertIsDisplayed()
        composeRule.onNodeWithTag("seriesBookDownloadBadge_b2").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.onNodeWithTag("seriesHeaderTitle").assertIsDisplayed()
      composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
      composeRule.onNodeWithTag("seriesBookState_b2").assert(hasText("62%")).assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("18_series_screen_black_font130")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.onNodeWithTag("seriesHeaderTitle").assertIsDisplayed()
      composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("18_series_screen_landscape_black_font130")
    }
  }

  @Test
  fun audit19_continueListeningSplit_lightDarkAndBlackFont130() {
    val navController = mockk<AppNavigationService>(relaxed = true)
    val libraryViewModel = mockLibraryViewModel()
    val feed = sampleContinueListening()
    val content: @Composable () -> Unit = {
      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
      ) {
        ContinueListeningComposable(
          navController = navController,
          continueListening = feed,
          imageLoader = imageLoader,
          libraryViewModel = libraryViewModel,
        )
      }
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "19_continue_listening_light",
        ColorScheme.DARK to "19_continue_listening_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
        composeRule.onNodeWithTag("seriesInProgressHeader").assertIsDisplayed()
        composeRule.onNodeWithTag("bookInProgress_b1").assertIsDisplayed()
        composeRule.onNodeWithTag("seriesInProgress_ser-ef").assertIsDisplayed()
        composeRule.onNodeWithTag("seriesInProgress_ser-bob").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
      composeRule.onNodeWithTag("seriesInProgressHeader").assertIsDisplayed()
      composeRule.onNodeWithTag("seriesInProgress_ser-ef").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("19_continue_listening_black_font130")
    }
  }

  @Test
  fun audit20_bookActionSheet_lightDarkAndBlackFont130() {
    val target =
      BookActionTarget(
        bookId = "b2",
        title = "SpecOps",
        author = "Craig Alanson",
        libraryId = "lib-1",
        seriesId = "series-ef",
        seriesName = "Expeditionary Force",
        seriesSequence = "2",
      )
    val state =
      BookActionState(
        progressState = BookProgressState.InProgress(42),
        downloadState = CacheState(CacheStatus.Paused, progress = 0.42),
        isDownloaded = false,
        queueState = DownloadQueueState.PAUSED,
        pendingSync = true,
      )
    val content: @Composable () -> Unit = {
      BookActionSheet(
        target = target,
        state = state,
        isForceCache = false,
        onDismissRequest = {},
        onOpenSeries = {},
        onRetrySync = {},
      )
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "20_book_action_sheet_light",
        ColorScheme.DARK to "20_book_action_sheet_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), WAIT_MS)
        composeRule.onNodeWithTag("actionMarkCompleted").assertIsDisplayed().assertHeightIsAtLeast(44.dp)
        composeRule.onNodeWithTag("actionMarkNew").assertIsDisplayed()
        composeRule.onNodeWithTag("actionResumeDownload").assertIsDisplayed()
        composeRule.onNodeWithTag("actionStopDownload").assertIsDisplayed()
        composeRule.onNodeWithTag("actionOpenSeries").assertIsDisplayed()
        composeRule.onNodeWithTag("actionRetrySync").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), WAIT_MS)
      composeRule.onNodeWithTag("actionMarkCompleted").assertIsDisplayed()
      composeRule.onNodeWithTag("actionResumeDownload").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("20_book_action_sheet_black_font130")
      composeRule.onNodeWithTag("actionRetrySync").performScrollTo().assertIsDisplayed()
    }
  }

  @Test
  fun audit21_seriesActionSheetAndConfirm_lightDarkAndBlackFont130() {
    val target =
      SeriesActionTarget(
        seriesId = "series-ef",
        seriesName = "Expeditionary Force",
        libraryId = "lib-1",
        bookIds = listOf("b1", "b2", "b3", "b4", "b5", "b6"),
      )
    val content: @Composable () -> Unit = {
      SeriesActionSheet(
        target = target,
        isForceCache = false,
        onDismissRequest = {},
        bookCount = 6,
      )
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "21_series_action_sheet_light",
        ColorScheme.DARK to "21_series_action_sheet_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), WAIT_MS)
        composeRule.onNodeWithTag("actionOpenSeries").assertIsDisplayed()
        composeRule.onNodeWithTag("actionDownloadSeries").assertIsDisplayed()
        composeRule.onNodeWithTag("actionMarkSeriesCompleted").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), WAIT_MS)
      composeRule.onNodeWithTag("actionMarkSeriesCompleted").performScrollTo().performClick()
      composeRule.waitUntilAtLeastOneExists(hasTestTag("actionConfirmMarkSeriesCompleted"), WAIT_MS)
      composeRule.onNodeWithText("Mark all 6 books in this series as completed?").assertIsDisplayed()
      composeRule.onNodeWithTag("actionConfirmMarkSeriesCompleted").assertIsDisplayed()
      composeRule.onNodeWithTag("actionCancelConfirmation").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("21_series_action_sheet_confirm_black_font130")
    }
  }

  @Test
  fun audit22_downloadControlsCaching_lightDarkAndBlackFont130() {
    val cachingState =
      CacheState(
        status = CacheStatus.Caching,
        progress = 0.42,
        bytesDone = 42_000_000L,
        bytesTotal = 100_000_000L,
        bytesPerSecond = 2_400_000L,
        etaSeconds = 95L,
      )
    val content: @Composable () -> Unit = {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = false,
        cachingInProgress = true,
        downloadState = cachingState,
        chaptersCount = 2,
        maxChaptersCount = 12,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onDismissRequest = {},
        seriesAvailable = true,
      )
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "22_download_controls_caching_light",
        ColorScheme.DARK to "22_download_controls_caching_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadProgressText"), WAIT_MS)
        composeRule
          .onNodeWithTag("downloadProgressText")
          .assertIsDisplayed()
          .assertTextContains("42%", substring = true)
          .assertTextContains("2.4 MB/s", substring = true)
        composeRule.onNodeWithTag("downloadPauseButton").assertIsDisplayed()
        composeRule.onNodeWithTag("downloadOptionEntireSeries").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadProgressText"), WAIT_MS)
      composeRule.onNodeWithTag("downloadProgressText").assertIsDisplayed()
      composeRule.onNodeWithTag("downloadPauseButton").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("22_download_controls_caching_black_font130")
    }
  }

  @Test
  fun audit23_downloadControlsPausedAndError_lightDarkAndLandscapeBlackFont130() {
    val pausedContent: @Composable () -> Unit = {
      DownloadsComposable(
        isForceCache = false,
        libraryType = LibraryType.LIBRARY,
        hasCachedEpisodes = false,
        cachingInProgress = false,
        downloadState = CacheState(CacheStatus.Paused, progress = 0.42),
        chaptersCount = 1,
        maxChaptersCount = 12,
        onChaptersCountChanged = {},
        onRequestedDownload = {},
        onRequestedStop = {},
        onRequestedDrop = {},
        onDismissRequest = {},
        seriesAvailable = true,
      )
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.0f,
      initialScheme = ColorScheme.LIGHT,
      content = pausedContent,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadResumeButton"), WAIT_MS)
      composeRule.onNodeWithTag("downloadProgressText").assertTextContains("Paused · 42%", substring = true)
      composeRule.onNodeWithTag("downloadResumeButton").assertIsDisplayed()
      composeRule.onNodeWithTag("downloadDeleteButton").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("23_download_controls_paused_light")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.0f,
      initialScheme = ColorScheme.DARK,
      content = {
        DownloadsComposable(
          isForceCache = false,
          libraryType = LibraryType.LIBRARY,
          hasCachedEpisodes = false,
          cachingInProgress = false,
          downloadState = CacheState(CacheStatus.Error, message = "Not enough free space"),
          chaptersCount = 1,
          maxChaptersCount = 12,
          onChaptersCountChanged = {},
          onRequestedDownload = {},
          onRequestedStop = {},
          onRequestedDrop = {},
          onDismissRequest = {},
          seriesAvailable = true,
        )
      },
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadRetryButton"), WAIT_MS)
      composeRule
        .onNodeWithTag("downloadProgressText")
        .assertIsDisplayed()
        .assertTextContains("Not enough free space", substring = true)
      composeRule.onNodeWithTag("downloadRetryButton").assertIsDisplayed()
      composeRule.onNodeWithTag("downloadDeleteButton").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("23_download_controls_error_dark")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = pausedContent,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadResumeButton"), WAIT_MS)
      val sheetBounds = composeRule.onNodeWithTag("bottomSheetContent").getUnclippedBoundsInRoot()
      val resumeBounds = composeRule.onNodeWithTag("downloadResumeButton").getUnclippedBoundsInRoot()
      val deleteBounds = composeRule.onNodeWithTag("downloadDeleteButton").getUnclippedBoundsInRoot()
      assertTrue("Resume button overflowed sheet: $resumeBounds > $sheetBounds", resumeBounds.right <= sheetBounds.right)
      assertTrue("Delete button overflowed sheet: $deleteBounds > $sheetBounds", deleteBounds.right <= sheetBounds.right)
      composeRule.captureUiAuditScreenshot("23_download_controls_paused_landscape_black_font130")
    }
  }

  @Test
  fun audit24_playerSeriesLinks_lightDarkAndBlackFont130() {
    val bookItem = sampleDualSeriesBook()
    val playerViewModel = mockPlayerViewModel(bookItem)
    val navController = mockk<AppNavigationService>(relaxed = true)
    val content: @Composable () -> Unit = {
      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        TrackDetailsComposable(
          libraryType = LibraryType.LIBRARY,
          viewModel = playerViewModel,
          navController = navController,
          imageLoader = imageLoader,
        )
      }
    }

    val assertLinksNonOverlapping = {
      val link0 = composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed().getUnclippedBoundsInRoot()
      val link1 = composeRule.onNodeWithTag("playerSeriesLink_1").assertIsDisplayed().getUnclippedBoundsInRoot()
      val chapter = composeRule.onNodeWithTag("playerChapterNumber").assertIsDisplayed().getUnclippedBoundsInRoot()
      assertTrue("Series links overlap: link0=$link0 link1=$link1", link0.bottom <= link1.top + 1.dp)
      assertTrue("Series link overlaps chapter label: link1=$link1 chapter=$chapter", link1.bottom <= chapter.top + 1.dp)
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "24_player_series_links_light",
        ColorScheme.DARK to "24_player_series_links_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        assertLinksNonOverlapping()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      assertLinksNonOverlapping()
      composeRule.captureUiAuditScreenshot("24_player_series_links_black_font130")
    }
  }

  @Test
  fun audit25_playerWideLandscapeAndInfoSheetSeriesLinks_darkAndBlackFont130() {
    val bookItem = sampleDualSeriesBook()
    val playerViewModel = mockPlayerViewModel(bookItem)
    val navController = mockk<AppNavigationService>(relaxed = true)

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = {
        Row(
          modifier =
            Modifier
              .fillMaxSize()
              .systemBarsPadding(),
        ) {
          PlayerArtworkAndControlsWide(
            isPlaybackReady = true,
            playingBook = bookItem,
            bookTitle = bookItem.title,
            playerViewModel = playerViewModel,
            navController = navController,
            libraryType = LibraryType.LIBRARY,
            imageLoader = imageLoader,
            seekTime = SeekTime.Default,
            modifier =
              Modifier
                .weight(0.45f)
                .fillMaxHeight()
                .padding(horizontal = 8.dp, vertical = 12.dp),
          )
          Box(
            modifier =
              Modifier
                .weight(0.55f)
                .fillMaxHeight(),
          )
        }
      },
    ) {
      composeRule.onNodeWithTag("playerSeriesLink_0").assertIsDisplayed()
      composeRule.onNodeWithTag("playerSeriesLink_1").assertIsDisplayed()
      composeRule.onNodeWithTag("playerChapterNumber").assertIsDisplayed()
      composeRule.onNodeWithTag("trackControls").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("25_player_wide_series_links_landscape_black_font130")
    }

    val infoSheetContent: @Composable () -> Unit = {
      MediaDetailComposable(
        playingBook = bookItem,
        onDismissRequest = {},
        playingViewModel = playerViewModel,
        libraryType = LibraryType.LIBRARY,
        navController = navController,
      )
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.0f,
      initialScheme = ColorScheme.DARK,
      content = infoSheetContent,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("linkedSearchSeries"), WAIT_MS)
      composeRule.onAllNodesWithTag("linkedSearchSeries").assertCountEquals(2)
      composeRule.onNodeWithText("Secret Histories (Eddie Drood) #12").assertIsDisplayed()
      composeRule.onNodeWithText("Nightside #13").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("25_player_info_series_sheet_dark")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = infoSheetContent,
    ) {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("linkedSearchSeries"), WAIT_MS)
      composeRule.onAllNodesWithTag("linkedSearchSeries").assertCountEquals(2)
      composeRule.onNodeWithText("Secret Histories (Eddie Drood) #12").assertIsDisplayed()
      composeRule.onNodeWithText("Nightside #13").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("25_player_info_series_sheet_black_font130")
    }
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
