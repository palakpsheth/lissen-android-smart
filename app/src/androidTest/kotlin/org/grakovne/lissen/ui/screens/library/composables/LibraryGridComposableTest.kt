package org.grakovne.lissen.ui.screens.library.composables

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.domain.PlaylistItem
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.library.composables.placeholder.LibraryGridItemPlaceholderComposable
import org.grakovne.lissen.viewmodel.LibraryGroupsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

class LibraryGridComposableTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()
  private val navController = mockk<AppNavigationService>(relaxed = true)
  private val series = LibraryEntry.SeriesEntry("dune", "Dune", "Frank Herbert", 2, listOf("1", "2"))
  private val before = LibraryEntry.BookEntry(book("before"))
  private val after = LibraryEntry.BookEntry(book("after"))

  private fun book(id: String) = Book(id, null, "Dune #$id", "Book $id", "Frank Herbert")

  /** Wires the grid the way LibraryScreen does: library tiles, and the opened group after its row. */
  private fun showGrid(
    entries: List<LibraryEntry>,
    books: List<Book> = listOf(book("1"), book("2")),
    groupId: String = series.id,
    columns: Int = 3,
    animated: Boolean = false,
    size: DpSize = DpSize(360.dp, 540.dp),
    fontScale: Float = 1f,
    onBeforeToggle: (GroupRevealState) -> Unit = {},
  ): GroupRevealState {
    val pager = flowOf(PagingData.from(entries))
    var groups by mutableStateOf(LibraryGroupsState(books = mapOf(groupId to books)))
    val grid = LibraryViewSettings(LibraryViewType.GRID)
    var revealRef: GroupRevealState? = null

    composeRule.setContent {
      val library = pager.collectAsLazyPagingItems()
      val state = rememberLazyGridState()
      val reveal = rememberGroupRevealState()
      revealRef = reveal

      fun toggle(
        id: String,
        index: Int,
        expansion: GridExpansion?,
      ) {
        val wasExpanded = id in groups.expanded
        if (!wasExpanded) state.keepTileInPlace("library_item_$index", index, expansion)
        onBeforeToggle(reveal)
        reveal.onToggle(id, wasExpanded)
        if (!animated) reveal.reset()
        groups = groups.copy(expanded = if (wasExpanded) emptySet() else setOf(id))
      }

      CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
        LazyVerticalGrid(
          columns = GridCells.Fixed(columns),
          state = state,
          modifier = Modifier.testTag("libraryGrid").width(size.width).height(size.height),
          contentPadding = PaddingValues(horizontal = 16.dp),
          horizontalArrangement = Arrangement.spacedBy(LibraryGridSpacing),
        ) {
          items(2, span = { GridItemSpan(maxLineSpan) }) {}
          val expansion = library.gridExpansion(groups.expanded.singleOrNull() ?: reveal.collapsingGroupId, columns, groups)

          fun libraryEntries(
            from: Int,
            until: Int,
          ) = items(count = until - from, key = { "library_item_${from + it}" }) { offset ->
            val index = from + offset
            when (val entry = library[index] ?: return@items) {
              is LibraryEntry.BookEntry -> {
                BookComposable(entry.book, imageLoader, navController, viewSettings = grid)
              }

              is LibraryEntry.SeriesEntry -> {
                SeriesComposable(
                  series = entry,
                  expanded = entry.id in groups.expanded,
                  loading = false,
                  books = groups.books[entry.id].orEmpty(),
                  imageLoader = imageLoader,
                  navController = navController,
                  onToggle = { toggle(entry.id, index, expansion) },
                  onPrefetch = {},
                  viewSettings = grid,
                )
              }

              is LibraryEntry.AuthorEntry -> {
                AuthorComposable(
                  author = entry,
                  expanded = entry.id in groups.expanded,
                  loading = false,
                  books = groups.books[entry.id].orEmpty(),
                  imageLoader = imageLoader,
                  navController = navController,
                  onToggle = { toggle(entry.id, index, expansion) },
                  onPrefetch = {},
                  viewSettings = grid,
                )
              }

              is LibraryEntry.PlaylistEntry -> {
                PlaylistComposable(
                  entry,
                  entry.id in groups.expanded,
                  imageLoader,
                  navController,
                  { toggle(entry.id, index, expansion) },
                  grid,
                )
              }

              else -> {
                Unit
              }
            }
          }

          libraryEntries(0, expansion?.rowEnd ?: library.itemCount)
          expansion?.let {
            expandedGroup(it, columns, groups, state, reveal, imageLoader, navController, onCollapse = { toggle(it.groupId, it.index, it) })
            libraryEntries(it.rowEnd, library.itemCount)
          }
        }
      }
    }
    return checkNotNull(revealRef)
  }

  @Test
  fun expandsBelowTheWholeRowAndKeepsTheNextRowSeparate() {
    val next = LibraryEntry.BookEntry(book("next"))
    showGrid(listOf(before, series, after, next))

    val neighbor = composeRule.onNodeWithTag("bookItem_after")
    val original = neighbor.getUnclippedBoundsInRoot()
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    val first = composeRule.onNodeWithTag("bookItem_1").getUnclippedBoundsInRoot()
    val second = composeRule.onNodeWithTag("bookItem_2").getUnclippedBoundsInRoot()

    assertEquals(original, neighbor.getUnclippedBoundsInRoot())
    assertTrue(first.top > original.bottom)
    assertEquals(first.top, second.top)
    assertEquals(first.left, composeRule.onNodeWithTag("bookItem_before").getUnclippedBoundsInRoot().left)
    assertTrue(composeRule.onNodeWithTag("bookItem_next").getUnclippedBoundsInRoot().top > first.bottom)
    composeRule.onAllNodesWithText("Dune").assertCountEquals(1)
    composeRule.onAllNodesWithText("Frank Herbert").assertCountEquals(6)
    composeRule.onNodeWithText("1. Book 1").performClick()
    verify { navController.showPlayer("1", "Book 1", null) }

    composeRule.onNodeWithTag("collapseGroup_dune").performClick()
    composeRule.onNodeWithTag("bookItem_1").assertDoesNotExist()
    neighbor.assertIsDisplayed()
  }

  @Test
  fun incompleteRowWithSeveralAuthorsShowsTheirNamesAndSeriesPositions() {
    showGrid(listOf(series), books = listOf(book("1.5"), book("4").copy(author = "Other author")))
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.onNodeWithText("1.5. Book 1.5").assertIsDisplayed()
    composeRule.onNodeWithText("Other author").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.onNodeWithText("Other author").assertDoesNotExist()
  }

  @Test
  fun longSeriesCanBeCollapsedFromThePinnedHeader() {
    showGrid(listOf(before, series, after), books = (1..50).map { book(it.toString()) })
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_40"))
    composeRule.onNodeWithTag("seriesItem_dune").assertDoesNotExist()
    composeRule.onNodeWithText("Dune").assertIsDisplayed()
    composeRule.onNodeWithTag("collapseGroup_dune").performClick()
    composeRule.onNodeWithTag("seriesItem_dune").assertIsDisplayed()
  }

  @Test
  fun switchingFromTheLastRowOfALongSeriesKeepsTheNewStackVisible() {
    val next = series.copy(id = "other", title = "Other series", coverItemIds = listOf("3"))
    val tail = (1..60).map { LibraryEntry.BookEntry(book("tail$it")) }
    showGrid(listOf(before, series, after, next) + tail, books = (1..30).map { book(it.toString()) })

    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    // Scrolling to the tile, not to the last book: the tile has to be on screen for the tap to land.
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("seriesItem_other"))
    composeRule.onNodeWithTag("bookItem_30").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesItem_other").performClick()

    composeRule.onNodeWithTag("seriesItem_other").assertIsDisplayed()
    composeRule.onNodeWithTag("collapseGroup_other").assertIsDisplayed()
    composeRule.onNodeWithTag("collapseGroup_dune").assertDoesNotExist()
  }

  @Test
  fun switchingGroupsKeepsTheTappedTileInPlace() {
    val other = series.copy(id = "other", title = "Other series", coverItemIds = listOf("3"))
    val head = (1..6).map { LibraryEntry.BookEntry(book("head$it")) }
    val tail = (1..10).map { LibraryEntry.BookEntry(book("tail$it")) }
    showGrid(head + listOf(before, series, after, other) + tail, books = (1..30).map { book(it.toString()) })

    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("seriesItem_other"))
    val tile = composeRule.onNodeWithTag("seriesItem_other")
    val grid = composeRule.onNodeWithTag("libraryGrid").getUnclippedBoundsInRoot()
    val placed = tile.getUnclippedBoundsInRoot()
    // Fully on screen and below the top edge: the tap must land on the tile, and a negative offset only arises below the top.
    assertTrue(placed.top > grid.top && placed.bottom <= grid.bottom)

    val original = placed

    // The tall stack above the tile goes away; the tile must not move under the finger.
    tile.performClick()
    composeRule.waitForIdle()

    assertEquals(original, tile.getUnclippedBoundsInRoot())
  }

  @Test
  fun playlistEpisodesShowTitlesAndOpenTheEpisode() {
    val episode = PlaylistItem.EpisodeItem(book("podcast"), "episode", "A story")
    val playlist = LibraryEntry.PlaylistEntry("playlist", "Stories", listOf(episode))
    showGrid(entries = listOf(before, playlist), columns = 4)
    composeRule.onNodeWithText("Book before").assertIsDisplayed()
    composeRule.onNodeWithText("Stories").performClick()
    composeRule.onNodeWithText("A story").performClick()
    verify { navController.showPlayer("podcast", "Book podcast", null, chapterId = "episode") }
  }

  @Test
  fun expandedBooksLineUpWithTheLibraryCovers() {
    showGrid(listOf(before, series, after))
    composeRule.onNodeWithTag("seriesItem_dune").performClick()

    val expanded = composeRule.onNodeWithTag("bookItem_2").getUnclippedBoundsInRoot()
    val tile = composeRule.onNodeWithTag("seriesItem_dune").getUnclippedBoundsInRoot()
    assertEquals(tile.left.value, expanded.left.value, 1f)
    assertEquals((tile.right - tile.left).value, (expanded.right - expanded.left).value, 1f)
  }

  @Test
  fun openingAStackInTheBottomRowDoesNotMoveTheScreen() {
    val head = (1..6).map { LibraryEntry.BookEntry(book("head$it")) }
    val tail = (1..30).map { LibraryEntry.BookEntry(book("tail$it")) }
    showGrid(head + listOf(before, series, after) + tail)

    val tile = composeRule.onNodeWithTag("seriesItem_dune")
    val original = tile.getUnclippedBoundsInRoot()
    tile.performClick()

    assertEquals(original, tile.getUnclippedBoundsInRoot())
    composeRule.onNodeWithTag("bookItem_head1").assertIsDisplayed()
  }

  @Test
  fun auditGridExpandedAndPinnedPortrait() {
    auditGridExpandedAndPinned("14_grid_groupExpanded_pinned_portrait_font130", columns = 3, size = DpSize(360.dp, 540.dp))
  }

  @Test
  fun auditGridExpandedAndPinnedLandscape() {
    // At 360dp width the app always uses 3 columns (wide layout needs 600dp); this audit keeps
    // the short landscape-height viewport for the pinned header, not an impossible 5-column grid.
    auditGridExpandedAndPinned("15_grid_groupExpanded_pinned_landscape_font130", columns = 3, size = DpSize(360.dp, 240.dp))
  }

  private fun auditGridExpandedAndPinned(
    name: String,
    columns: Int,
    size: DpSize,
  ) {
    showGrid(
      entries = listOf(before, series, after),
      books = (1..12).map { book("deep$it") },
      columns = columns,
      size = size,
      fontScale = 1.3f,
    )
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.waitForIdle()
    repeat(3) {
      composeRule.onNodeWithTag("libraryGrid").performTouchInput { swipeUp() }
      composeRule.waitForIdle()
    }
    captureScreenshot(name)
  }

  private fun captureScreenshot(name: String) {
    composeRule.waitForIdle()
    Thread.sleep(250L)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val bitmap = instrumentation.uiAutomation.takeScreenshot()
    assertNotNull("uiAutomation.takeScreenshot() returned null for $name", bitmap)
    val dir = File(instrumentation.targetContext.getExternalFilesDir("ui-audit"), "screenshots")
    dir.mkdirs()
    val outFile = File(dir, "$name.png")
    FileOutputStream(outFile).use { stream ->
      assertTrue("Failed to compress $name.png", bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
    }
    assertTrue("Screenshot $name.png missing or tiny (${outFile.length()} bytes)", outFile.exists() && outFile.length() > 1024L)
  }

  private fun height(tag: String) =
    composeRule
      .onNodeWithTag(tag)
      .fetchSemanticsNode()
      .size.height
      .toFloat()

  private fun openAnimatedStack(): Pair<Float, Float> {
    showGrid(listOf(before, series, after), animated = true)
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.waitForIdle()
    return height("groupBar_dune") to height("groupBooks_dune")
  }

  @Test
  fun barAndBooksOpenTogether() {
    showGrid(listOf(before, series, after), animated = true)
    composeRule.mainClock.autoAdvance = false
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.mainClock.advanceTimeByFrame()
    assertEquals(0f, height("groupBar_dune"), 1f)
    assertEquals(0f, height("groupBooks_dune"), 1f)

    composeRule.mainClock.advanceTimeBy(120)
    val bar = height("groupBar_dune")
    val books = height("groupBooks_dune")

    composeRule.mainClock.advanceTimeBy(2_000)
    val openedBar = bar / height("groupBar_dune")
    assertTrue("opening should be under way, was $openedBar", openedBar in 0.05f..0.95f)
    assertEquals(openedBar, books / height("groupBooks_dune"), 0.02f)
  }

  @Test
  fun barAndBooksCloseAsOnePieceAndNothingIsLeftBehind() {
    val (fullBar, fullBooks) = openAnimatedStack()
    composeRule.mainClock.autoAdvance = false
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.mainClock.advanceTimeBy(120)

    val bar = height("groupBar_dune") / fullBar
    val books = height("groupBooks_dune") / fullBooks
    assertTrue("closing should be under way, was $bar", bar in 0.05f..0.95f)
    assertEquals(bar, books, 0.02f)

    composeRule.mainClock.advanceTimeBy(2_000)
    composeRule.onNodeWithTag("groupBar_dune").assertDoesNotExist()
    composeRule.onNodeWithTag("groupBooks_dune").assertDoesNotExist()
    composeRule.onNodeWithTag("bookItem_1").assertDoesNotExist()
  }

  @Test
  fun tappingAgainWhileClosingOpensFromWhereItIs() {
    var progressAtTap = Float.NaN
    val reveal = showGrid(listOf(before, series, after), animated = true) { progressAtTap = it.progress }
    composeRule.onNodeWithTag("seriesItem_dune").performClick()
    composeRule.waitForIdle()
    val fullBooks = height("groupBooks_dune")

    composeRule.mainClock.autoAdvance = false
    val tile = composeRule.onNodeWithTag("seriesItem_dune")
    tile.performClick()
    composeRule.mainClock.advanceTimeBy(120)
    val closing = height("groupBooks_dune")

    tile.performClick()
    composeRule.mainClock.advanceTimeByFrame()
    // The stack must rise from its height at the tap: neither the closing velocity nor a restart may push it down.
    assertTrue(
      "re-opened below the tap point: ${reveal.progress} after $progressAtTap (was closing to $closing)",
      reveal.progress >= progressAtTap,
    )

    composeRule.mainClock.advanceTimeBy(2_000)
    assertEquals(fullBooks, height("groupBooks_dune"), 1f)
    composeRule.onNodeWithTag("bookItem_1").assertIsDisplayed()
  }

  @Test
  fun placeholderTakesTheSameSpaceAsATile() {
    composeRule.setContent {
      Row(Modifier.width(240.dp)) {
        Box(Modifier.weight(1f).testTag("tile")) {
          LibraryGridItemComposable("Dune", "Frank Herbert", "tileItem", onClick = {}) { Box(it.aspectRatio(1f)) }
        }
        Box(Modifier.weight(1f).testTag("placeholder")) { LibraryGridItemPlaceholderComposable() }
      }
    }

    val tile = composeRule.onNodeWithTag("tile").fetchSemanticsNode().size
    val placeholder = composeRule.onNodeWithTag("placeholder").fetchSemanticsNode().size
    assertEquals(tile, placeholder)
  }

  @Test
  fun authorGroupingListShowsYearAndSeriesMetadataAndPreservesOtherGroupings() {
    val cotBook =
      Book(
        id = "cot1",
        subtitle = null,
        series = "Children of Time #01",
        title = "Children of Time",
        author = "Adrian Tchaikovsky",
        publishedYear = "2017-05-14",
      )
    val duneBook =
      Book(
        id = "dune1",
        subtitle = null,
        series = "Dune #01",
        title = "Dune",
        author = "Frank Herbert",
        publishedYear = "1965",
      )
    val standaloneWithYear =
      Book(
        id = "wta",
        subtitle = null,
        series = null,
        title = "Walking to Aldebaran",
        author = "Adrian Tchaikovsky",
        publishedYear = "2019",
      )
    val seriesWithoutYear =
      Book(
        id = "duneNoYear",
        subtitle = null,
        series = "Dune #02",
        title = "Dune Messiah",
        author = "Frank Herbert",
        publishedYear = "Unknown",
      )
    val noYearNoSeries =
      Book(
        id = "bare",
        subtitle = null,
        series = null,
        title = "Cage of Souls",
        author = "Adrian Tchaikovsky",
        publishedYear = "0",
      )

    var activeGrouping by mutableStateOf(LibraryGrouping.AUTHOR)
    composeRule.setContent {
      Column {
        BookComposable(cotBook, imageLoader, navController, grouping = activeGrouping)
        BookComposable(duneBook, imageLoader, navController, grouping = activeGrouping)
        BookComposable(standaloneWithYear, imageLoader, navController, grouping = activeGrouping)
        BookComposable(seriesWithoutYear, imageLoader, navController, grouping = activeGrouping)
        BookComposable(noYearNoSeries, imageLoader, navController, grouping = activeGrouping)
      }
    }

    composeRule.onNodeWithText("2017 · Children of Time #01").assertIsDisplayed()
    composeRule.onNodeWithText("1965 · Dune #01").assertIsDisplayed()
    composeRule.onNodeWithText("2019").assertIsDisplayed()
    composeRule.onNodeWithText("Dune #02").assertIsDisplayed()
    composeRule.onNodeWithText("Cage of Souls").assertIsDisplayed()
    composeRule.onAllNodesWithText("Adrian Tchaikovsky").assertCountEquals(0)
    composeRule.onAllNodesWithText("Frank Herbert").assertCountEquals(0)

    activeGrouping = LibraryGrouping.NONE
    composeRule.waitForIdle()
    composeRule.onAllNodesWithText("2017 · Children of Time #01").assertCountEquals(0)
    composeRule.onNodeWithText("Children of Time #01").assertIsDisplayed()
    composeRule.onAllNodesWithText("Adrian Tchaikovsky").assertCountEquals(3)
    composeRule.onAllNodesWithText("Frank Herbert").assertCountEquals(2)

    activeGrouping = LibraryGrouping.SERIES
    composeRule.waitForIdle()
    composeRule.onAllNodesWithText("Children of Time #01").assertCountEquals(0)
    composeRule.onAllNodesWithText("2017").assertCountEquals(0)
    composeRule.onAllNodesWithText("Adrian Tchaikovsky").assertCountEquals(3)
  }

  @Test
  fun authorGroupingGridShowsPublishedYearSubtitlesInExpandedStack() {
    val author = LibraryEntry.AuthorEntry("aut-tchaikovsky", "Adrian Tchaikovsky", 3)
    val authorBooks =
      listOf(
        Book("cot1", null, "Children of Time #01", "Children of Time", "Adrian Tchaikovsky", publishedYear = "2017"),
        Book("wta", null, null, "Walking to Aldebaran", "Adrian Tchaikovsky", publishedYear = "2019"),
        Book("bare", null, null, "Cage of Souls", "Adrian Tchaikovsky", publishedYear = null),
      )

    showGrid(entries = listOf(author), books = authorBooks, groupId = author.id)
    composeRule.onNodeWithTag("authorItem_aut-tchaikovsky").performClick()

    composeRule.onNodeWithText("Children of Time").assertIsDisplayed()
    composeRule.onNodeWithText("2017").assertIsDisplayed()
    composeRule.onNodeWithText("Walking to Aldebaran").assertIsDisplayed()
    composeRule.onNodeWithText("2019").assertIsDisplayed()
    composeRule.onNodeWithText("Cage of Souls").assertIsDisplayed()
    // Only the author tile header itself renders "Adrian Tchaikovsky", never the expanded grid book subtitles
    composeRule.onAllNodesWithText("Adrian Tchaikovsky").assertCountEquals(1)
  }
}
