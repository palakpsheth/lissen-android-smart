package org.grakovne.lissen.ui.screens.library

import android.content.Context
import android.os.Build
import android.view.KeyEvent
import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import coil3.ImageLoader
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CatalogSyncService
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.domain.page
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.ui.navigation.ARG_BOOK_ID
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.navigation.ROUTE_LIBRARY
import org.grakovne.lissen.ui.navigation.ROUTE_PLAYER_PATTERN
import org.grakovne.lissen.ui.screens.common.localNetworkPermission
import org.grakovne.lissen.viewmodel.CachingModelView
import org.grakovne.lissen.viewmodel.ContentActionsViewModel
import org.grakovne.lissen.viewmodel.LibrarySettingsViewModel
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.grakovne.lissen.viewmodel.PlayerViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalTestApi::class)
class LibraryGridScreenTest {
  @get:Rule(order = 0)
  val grantPermissionsRule =
    GrantPermissionRule.grant(
      *buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(android.Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) add(localNetworkPermission())
      }.toTypedArray(),
    )

  @get:Rule(order = 1)
  val composeRule = createComposeRule()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val storage = context.getSharedPreferences("library_grid_test", Context.MODE_PRIVATE)
  private val store = SecurePreferenceStore(mockk<Context> { every { getSharedPreferences(any(), any()) } returns storage })
  private val preferences = LibraryPreferences(store)

  private val finishedChanges = MutableStateFlow(0L)
  private val catalogUpdated = MutableSharedFlow<String>(extraBufferCapacity = 4)

  @Volatile
  private var markedFinished = emptySet<String>()
  private val libraryLoads = AtomicInteger()

  @After
  fun clearPreferences() {
    storage.edit().clear().commit()
  }

  private fun showLibrary(
    type: LibraryViewType,
    grouping: LibraryGrouping,
    continueListening: ContinueListening = ContinueListening(),
    resolvedSeriesId: String? = null,
    customEntries: List<LibraryEntry>? = null,
    authorBooks: Map<String, List<Book>> = emptyMap(),
    seriesBooks: Map<String, List<Book>>? = null,
    searchResults: List<Book>? = null,
    initialWaitTag: String? = "bookItem_b1",
    fetchContinueListeningBlock: (suspend () -> OperationResult<ContinueListening>)? = null,
  ) {
    val library = Library("lib", "Books", LibraryType.LIBRARY)
    preferences.savePreferredLibrary(library)
    preferences.saveLibraryGrouping(library.id, grouping)
    preferences.saveLibraryViewSettings(LibraryViewSettings(type))
    val series = LibraryEntry.SeriesEntry("s", "Series", "Author", 50, listOf("1"))
    val entries =
      customEntries
        ?: (1..80).map {
          if (it == 20) series else LibraryEntry.BookEntry(Book("b$it", null, null, "Title $it", "Author"))
        }
    val volumes = (1..50).map { Book("v$it", null, "Series #$it", "Volume $it", "Author") }
    val media = mockk<LissenMediaProvider>()
    coEvery { media.fetchCachedLibraries() } returns listOf(library)
    coEvery { media.fetchLibraries() } returns OperationResult.Success(listOf(library))
    coEvery { media.fetchLocalContinueListening("lib") } returns ContinueListening()
    coEvery { media.fetchContinueListening("lib") } coAnswers {
      fetchContinueListeningBlock?.invoke() ?: OperationResult.Success(continueListening)
    }
    coEvery { media.fetchLocalSeriesItems("lib", any(), any()) } returns emptyList()
    coEvery { media.fetchLocalAuthorBooks("lib", any(), any()) } returns emptyList()
    coEvery { media.fetchLocalGenreBooks("lib", any()) } returns emptyList()
    coEvery { media.fetchLocalNarratorBooks("lib", any()) } returns emptyList()
    coEvery { media.revalidating<Any?>(any()) } coAnswers { firstArg<suspend () -> Any?>().invoke() }
    every { media.finishedChanges } returns finishedChanges
    coEvery { media.fetchUnsentFinishedIds() } answers { markedFinished }
    // the server has not heard of the marks: it keeps returning every book
    coEvery { media.fetchLibrary("lib", any(), any()) } coAnswers {
      libraryLoads.incrementAndGet()
      OperationResult.Success(entries.page(secondArg(), thirdArg()))
    }
    coEvery { media.fetchSeriesItems("lib", any()) } answers {
      val requestedId = secondArg<String>()
      OperationResult.Success(seriesBooks?.get(requestedId) ?: volumes)
    }
    coEvery { media.fetchAuthorBooks("lib", any(), any(), any()) } answers {
      OperationResult.Success(authorBooks[secondArg<String>()].orEmpty())
    }
    coEvery { media.searchBooks("lib", any(), any()) } returns
      OperationResult.Success(searchResults ?: listOf(Book("result", null, null, "Match", "Writer")))
    coEvery { media.searchBooksByAuthors("lib", any(), any(), any()) } returns
      OperationResult.Success(emptyList())

    val session = mockk<SessionPreferences> { every { hasCredentials() } returns true }
    val progressChangeNotifier = ProgressChangeNotifier()
    val catalogSyncService =
      mockk<CatalogSyncService>(relaxed = true) {
        every { catalogUpdated } returns this@LibraryGridScreenTest.catalogUpdated
      }
    val viewModel = LibraryViewModel(media, preferences, session, progressChangeNotifier, catalogSyncService)
    val settingsViewModel = LibrarySettingsViewModel(media, preferences)
    val player =
      mockk<PlayerViewModel>(relaxed = true) {
        every { book } returns MutableStateFlow(null)
        every { preparingError } returns MutableStateFlow(false)
      }
    val cache =
      mockk<CachingModelView> {
        every { forceCache } returns preferences.forceCacheFlow
        every { localCacheUsing() } returns false
        coEvery { fetchLatestUpdate(any()) } returns null
      }
    val actionsViewModel =
      mockk<ContentActionsViewModel>(relaxed = true) {
        every { isForceCache } returns MutableStateFlow(false)
        every { observeBookState(any()) } returns flowOf(BookActionState())
        coEvery { resolveSeriesId(any(), any()) } returns resolvedSeriesId
      }
    val network = mockk<NetworkService> { every { isNetworkAvailable() } returns true }
    val loader = ImageLoader.Builder(context).build()
    composeRule.setContent {
      val controller = rememberNavController()
      NavHost(controller, startDestination = ROUTE_LIBRARY) {
        composable(ROUTE_LIBRARY) {
          LibraryScreen(
            navController = AppNavigationService(controller),
            libraryViewModel = viewModel,
            playerViewModel = player,
            settingsViewModel = settingsViewModel,
            cachingModelView = cache,
            imageLoader = loader,
            networkService = network,
            contentActionsViewModel = actionsViewModel,
          )
        }
        composable(ROUTE_PLAYER_PATTERN) { Text("Playing " + it.arguments?.getString(ARG_BOOK_ID)) }
      }
    }
    initialWaitTag?.let(::waitFor)
  }

  private fun mark(vararg ids: String) {
    markedFinished = ids.toSet()
    finishedChanges.value++
  }

  private fun waitUntilGone(tag: String) = composeRule.waitUntilDoesNotExist(hasTestTag(tag), 5_000)

  private fun openPlayer(id: String) {
    composeRule.onNodeWithTag("bookItem_$id").performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Playing $id"), 5_000)
  }

  @Test
  fun aBookMarkedInThePlayerLeavesTheFilteredLibraryWithoutMovingIt() {
    preferences.saveHideCompleted(true)
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_b46"))
    composeRule.onNodeWithTag("bookItem_b45").assertIsDisplayed()

    openPlayer("b45")
    mark("b45")
    back()

    waitFor("bookItem_b46")
    waitUntilGone("bookItem_b45")
    composeRule.onNodeWithTag("bookItem_b46").assertIsDisplayed()
  }

  @Test
  fun marksChangedOnTheLibraryScreenAreShownAtOnce() {
    preferences.saveHideCompleted(true)
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)

    mark("b3")
    waitUntilGone("bookItem_b3")
    mark()
    waitFor("bookItem_b3")
  }

  @Test
  fun aFirstPageOfMarkedBooksIsSkipped() {
    preferences.saveHideCompleted(true)
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)

    mark(*(1..20).map { "b$it" }.toTypedArray())
    waitUntilGone("bookItem_b1")
    waitFor("bookItem_b21")
  }

  @Test
  fun aMarkedBookStaysWithoutTheFilter() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    val loads = libraryLoads.get()

    openPlayer("b3")
    mark("b3")
    back()

    waitFor("bookItem_b3")
    composeRule.waitUntil(5_000) { libraryLoads.get() > loads }
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("bookItem_b3").assertIsDisplayed()
  }

  @Test
  fun returningFromThePlayerWithoutAChangeLoadsNothing() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.waitForIdle()
    val loads = libraryLoads.get()

    openPlayer("b3")
    back()
    waitFor("bookItem_b3")
    composeRule.waitForIdle()

    assertEquals(loads, libraryLoads.get())
  }

  @Test
  fun aMarkSetFromTheSearchIsSeenAfterItIsClosed() {
    preferences.saveHideCompleted(true)
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_search)).performClick()
    composeRule.onNodeWithTag("librarySearchField").performTextInput("mat")
    waitFor("bookItem_result")

    mark("b3")
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_back)).performClick()

    waitFor("bookItem_b4")
    waitUntilGone("bookItem_b3")
  }

  private fun waitFor(tag: String) = composeRule.waitUntilAtLeastOneExists(hasTestTag(tag), 5_000)

  private fun back() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

  @Test
  fun pagedSeriesSurvivesPlayerReturnAndBackRestoresItsStack() {
    showLibrary(LibraryViewType.GRID, LibraryGrouping.SERIES)
    val grid = composeRule.onNodeWithTag("libraryGrid")
    grid.performScrollToIndex(20)
    waitFor("bookItem_b21")
    composeRule.onNodeWithTag("seriesItem_s").performClick()
    waitFor("bookItem_v1")
    grid.performScrollToNode(hasTestTag("bookItem_v28"))
    composeRule.onNodeWithTag("bookItem_v28").performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Playing v28"), 5_000)
    back()
    waitFor("bookItem_v28")
    composeRule.onNodeWithTag("collapseGroup_s").assertIsDisplayed()
    back()
    waitFor("seriesItem_s")
    composeRule.onNodeWithTag("collapseGroup_s").assertDoesNotExist()
    composeRule.onNodeWithTag("bookItem_b21").assertIsDisplayed()
  }

  private fun chooseViewType(type: LibraryViewType) {
    val option = if (type == LibraryViewType.GRID) R.string.library_view_grid else R.string.library_view_list
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_menu)).performClick()
    composeRule.onNodeWithText(context.getString(R.string.hide_completed_items)).assertIsDisplayed()
    composeRule.onNodeWithText(context.getString(R.string.library_view_title)).performClick()
    composeRule.onNodeWithText(context.getString(option)).performClick()
    composeRule.waitUntil(5_000) { preferences.getLibraryViewSettings().type == type }
    back()
    composeRule.waitUntilDoesNotExist(hasTestTag("librarySettingsSheet"), 5_000)
  }

  private fun enableGrid() = chooseViewType(LibraryViewType.GRID)

  @Test
  fun switchingBackToTheListClosesTheOpenStack() {
    showLibrary(LibraryViewType.GRID, LibraryGrouping.SERIES)
    composeRule.onNodeWithTag("libraryGrid").performScrollToIndex(20)
    composeRule.onNodeWithTag("seriesItem_s").performClick()
    waitFor("bookItem_v1")

    chooseViewType(LibraryViewType.LIST)
    composeRule.onNodeWithTag("collapseGroup_s").assertDoesNotExist()
    composeRule.onNodeWithTag("bookItem_v1").assertDoesNotExist()
    composeRule.onNodeWithTag("seriesItem_s").assertIsDisplayed()
  }

  @Test
  fun enablingGridInsideAnExpandedListRowKeepsTheSeriesVisible() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.SERIES)
    val grid = composeRule.onNodeWithTag("libraryGrid")
    grid.performScrollToIndex(21)
    composeRule.onNodeWithTag("seriesItem_s").performClick()
    waitFor("bookItem_v1")
    grid.performTouchInput { swipeUp() }
    composeRule.onNodeWithTag("seriesItem_s").assertIsNotDisplayed()
    enableGrid()
    composeRule.onNodeWithTag("seriesItem_s").assertIsDisplayed()
    composeRule.onNodeWithTag("collapseGroup_s").assertDoesNotExist()
  }

  @Test
  fun searchShowsResultsInListAndGrid() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.AUTHOR)

    fun search() {
      composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_search)).performClick()
      composeRule.onNodeWithTag("librarySearchField").performTextInput("mat")
      waitFor("bookItem_result")
      composeRule.onNodeWithText("Match").assertIsDisplayed()
    }

    search()
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_back)).performClick()
    waitFor("bookItem_b1")
    enableGrid()
    composeRule.onNodeWithText("Title 1").assertIsDisplayed()
    search()
    assertTrue(preferences.getLibraryViewSettings().type == LibraryViewType.GRID)
  }

  @Test
  fun longPressOnBookOpensBookActionSheet() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.onNodeWithTag("bookItem_b1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), 5_000)
    composeRule.onNodeWithTag("bookActionSheet").assertIsDisplayed()
  }

  @Test
  fun longPressOnGridBookOpensBookActionSheet() {
    showLibrary(LibraryViewType.GRID, LibraryGrouping.NONE)
    composeRule.onNodeWithTag("bookItem_b1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), 5_000)
    composeRule.onNodeWithTag("bookActionSheet").assertIsDisplayed()
  }

  @Test
  fun longPressOnSeriesEntryOpensSeriesActionSheet() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.SERIES)
    composeRule.onNodeWithTag("libraryGrid").performScrollToIndex(21)
    waitFor("seriesItem_s")
    composeRule.onNodeWithTag("seriesItem_s").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), 5_000)
    composeRule.onNodeWithTag("seriesActionSheet").assertIsDisplayed()
  }

  @Test
  fun longPressOnRecentBookOpensBookActionSheet() {
    val recent = RecentBook("rb1", "Recent One", null, "Author", 40, 1000L, "Saga #1")
    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.NONE,
      continueListening = ContinueListening(books = listOf(recent)),
    )
    waitFor("bookInProgress_rb1")
    composeRule.onNodeWithTag("bookInProgress_rb1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), 5_000)
    composeRule.onNodeWithTag("bookActionSheet").assertIsDisplayed()
    composeRule.onNodeWithTag("actionOpenSeries").assertIsDisplayed()
  }

  @Test
  fun longPressOnUnresolvedSeriesInProgressFallsBackToBookActionSheet() {
    val book = RecentBook("sb1", "Orphan Series Book", null, "Author", 20, 1000L, "Unknown Saga #1")
    val entry =
      SeriesInProgress(
        seriesId = null,
        seriesName = "Unknown Saga",
        sequence = "1",
        book = book,
        kind = SeriesInProgressKind.CURRENT,
      )
    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.NONE,
      continueListening = ContinueListening(series = listOf(entry)),
      resolvedSeriesId = null,
    )
    waitFor("seriesInProgress_unknown_saga")
    composeRule.onNodeWithTag("seriesInProgress_unknown_saga").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), 5_000)
    composeRule.onNodeWithTag("bookActionSheet").assertIsDisplayed()
  }

  @Test
  fun longPressOnResolvedSeriesInProgressOpensSeriesActionSheet() {
    val book = RecentBook("sb2", "Known Series Book", null, "Author", 20, 1000L, "Known Saga #1")
    val entry =
      SeriesInProgress(
        seriesId = null,
        seriesName = "Known Saga",
        sequence = "1",
        book = book,
        kind = SeriesInProgressKind.CURRENT,
      )
    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.NONE,
      continueListening = ContinueListening(series = listOf(entry)),
      resolvedSeriesId = "ser-resolved",
    )
    waitFor("seriesInProgress_known_saga")
    composeRule.onNodeWithTag("seriesInProgress_known_saga").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), 5_000)
    composeRule.onNodeWithTag("seriesActionSheet").assertIsDisplayed()
  }

  @Test
  fun authorGroupingUnlocksSortPickerDefaultsToPublishedYearReordersInPlaceAndIsolatesSearch() {
    val anne = LibraryEntry.AuthorEntry("aut-anne", "Anne McCaffrey", 2)
    val pernBooks =
      listOf(
        Book("p29", null, "Dragonriders of Pern #29", "Sky Dragons", "Anne McCaffrey", publishedYear = "2012"),
        Book("p1", null, "Dragonriders of Pern #1", "Dragonflight", "Anne McCaffrey", publishedYear = "1968"),
      )
    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.AUTHOR,
      customEntries = listOf(anne),
      authorBooks = mapOf("aut-anne" to pernBooks),
      searchResults = listOf(Book("result", null, null, "Match", "Writer", publishedYear = "2019")),
      initialWaitTag = "authorItem_aut-anne",
    )

    composeRule.onNodeWithTag("authorItem_aut-anne").performClick()
    waitFor("bookItem_p1")
    waitFor("bookItem_p29")
    val p1TopAsc = composeRule.onNodeWithTag("bookItem_p1").getUnclippedBoundsInRoot().top
    val p29TopAsc = composeRule.onNodeWithTag("bookItem_p29").getUnclippedBoundsInRoot().top
    assertTrue("Expected 1968 book above 2012 book in Published year ASC", p1TopAsc < p29TopAsc)

    val loadsBeforeFlip = libraryLoads.get()
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_menu)).performClick()
    waitFor("libraryQuickSettingsSortPicker")
    composeRule.onNodeWithText(context.getString(R.string.settings_screen_library_ordering_published_year_option)).assertIsDisplayed()
    composeRule.onNodeWithTag("libraryQuickSettingsSortPicker").performClick()
    waitFor("sortOption_PUBLISHED_YEAR")
    composeRule.onNodeWithTag("sortOption_AUTHOR").assertIsNotEnabled()
    composeRule
      .onNodeWithTag("sortOption_PUBLISHED_YEAR")
      .assertIsEnabled()
      .assertIsSelected()
      .performClick()
    back()
    waitUntilGone("librarySettingsSheet")

    val p29TopDesc = composeRule.onNodeWithTag("bookItem_p29").getUnclippedBoundsInRoot().top
    val p1TopDesc = composeRule.onNodeWithTag("bookItem_p1").getUnclippedBoundsInRoot().top
    assertTrue("Expected 2012 book above 1968 book after flipping to Published year DESC", p29TopDesc < p1TopDesc)
    assertEquals("Flipping AUTHOR sort must not reload top-level authors pager", loadsBeforeFlip, libraryLoads.get())

    // Search results pass LibraryGrouping.NONE so multi-author results show author name even when active grouping is AUTHOR
    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_search)).performClick()
    composeRule.onNodeWithTag("librarySearchField").performTextInput("mat")
    waitFor("bookItem_result")
    composeRule.onNodeWithText("Writer").assertIsDisplayed()
  }

  @Test
  fun seriesGroupingReordersExpandedBooksOnPublishedYearAndPreservesIndependentGroupingSorts() {
    val sota = LibraryEntry.SeriesEntry("sota", "Shadows of the Apt", "Adrian Tchaikovsky", 2, listOf("s1", "s2"))
    val sotaBooks =
      listOf(
        Book("s1", null, "Shadows of the Apt #01", "Empire in Black and Gold", "Adrian Tchaikovsky", publishedYear = "2020"),
        Book("s2", null, "Shadows of the Apt #02", "Dragonfly Falling", "Adrian Tchaikovsky", publishedYear = "2009"),
      )
    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.SERIES,
      customEntries = listOf(sota),
      seriesBooks = mapOf("sota" to sotaBooks),
      initialWaitTag = "seriesItem_sota",
    )

    composeRule.onNodeWithTag("seriesItem_sota").performClick()
    waitFor("bookItem_s1")
    waitFor("bookItem_s2")
    assertTrue(
      composeRule.onNodeWithTag("bookItem_s1").getUnclippedBoundsInRoot().top <
        composeRule.onNodeWithTag("bookItem_s2").getUnclippedBoundsInRoot().top,
    )

    composeRule.onNodeWithContentDescription(context.getString(R.string.a11y_menu)).performClick()
    waitFor("libraryQuickSettingsSortPicker")
    composeRule.onNodeWithTag("libraryQuickSettingsSortPicker").performClick()
    waitFor("sortOption_PUBLISHED_YEAR")
    composeRule.onNodeWithTag("sortOption_PUBLISHED_YEAR").performClick()
    back()
    waitUntilGone("librarySettingsSheet")

    assertTrue(
      "Expected 2009 volume above 2020 volume after sorting SERIES by Published year ASC",
      composeRule.onNodeWithTag("bookItem_s2").getUnclippedBoundsInRoot().top <
        composeRule.onNodeWithTag("bookItem_s1").getUnclippedBoundsInRoot().top,
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.SERIES),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.AUTHOR),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.NONE),
    )
  }

  @Test
  fun catalogUpdateSilentlyRefreshesLibraryWithoutBlocking() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.waitForIdle()
    val loadsBeforeSync = libraryLoads.get()

    catalogUpdated.tryEmit("lib")

    composeRule.waitUntil(5_000) { libraryLoads.get() > loadsBeforeSync }
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("bookItem_b1").assertIsDisplayed()
  }

  @Test
  fun catalogUpdateDuringInitialContinueListeningFetchKeepsContinueListeningDisplayedAtTop() {
    val continueGate = CompletableDeferred<OperationResult<ContinueListening>>()
    val recentBook = RecentBook("book-1", "Sleepy Hollow", null, "Irving", 25, 1_000L, "Midnight Tales #1")
    val nextBook = RecentBook("book-3", "Pathological Chapters", null, "Fixture Author", null, 2_000L, "Midnight Tales II #1")
    val feed =
      ContinueListening(
        books = listOf(recentBook),
        series =
          listOf(
            SeriesInProgress("series-2", "Midnight Tales II", "1", nextBook, SeriesInProgressKind.NEXT),
          ),
      )

    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.NONE,
      initialWaitTag = null,
      fetchContinueListeningBlock = { continueGate.await() },
    )
    composeRule.waitUntil(5_000) { libraryLoads.get() >= 1 }
    composeRule.waitForIdle()

    // Background catalog sync completing while initial fetchContinueListening is still in flight
    // must not drop placeholders early or strand recent_books off-screen above library_title.
    catalogUpdated.tryEmit("lib")
    composeRule.waitForIdle()

    continueGate.complete(OperationResult.Success(feed))
    waitFor("booksInProgressHeader")
    composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesInProgress_series-2").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesInProgress_series-2").performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Playing book-3"), 5_000)
  }

  @Test
  fun continueListeningArrivingAfterEmptyInitialLoadRendersVisibleAtTopOfGrid() {
    val recentBook = RecentBook("book-1", "Sleepy Hollow", null, "Irving", 25, 1_000L, "Midnight Tales #1")
    val nextBook = RecentBook("book-3", "Pathological Chapters", null, "Fixture Author", null, 2_000L, "Midnight Tales II #1")
    val populatedFeed =
      ContinueListening(
        books = listOf(recentBook),
        series =
          listOf(
            SeriesInProgress("series-2", "Midnight Tales II", "1", nextBook, SeriesInProgressKind.NEXT),
          ),
      )

    val currentFeed = AtomicReference(ContinueListening())

    showLibrary(
      type = LibraryViewType.LIST,
      grouping = LibraryGrouping.NONE,
      fetchContinueListeningBlock = { OperationResult.Success(currentFeed.get()) },
    )
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("booksInProgressHeader").assertDoesNotExist()

    currentFeed.set(populatedFeed)
    catalogUpdated.tryEmit("lib")

    waitFor("booksInProgressHeader")
    composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesInProgress_series-2").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesInProgress_series-2").performClick()
    composeRule.waitUntilAtLeastOneExists(hasText("Playing book-3"), 5_000)
  }
}
