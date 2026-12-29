package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.defaultOrdering
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CatalogSyncService
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlaylistItem
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val preferences = mockk<LibraryPreferences>(relaxed = true)
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val progressChangeNotifier = ProgressChangeNotifier()
  private val catalogSyncService = mockk<CatalogSyncService>(relaxed = true)
  private val finishedChanges = MutableStateFlow(3L)
  private lateinit var viewModel: LibraryViewModel

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { mediaChannel.finishedChanges } returns finishedChanges
    every { preferences.getLibraryOrdering(any()) } answers { firstArg<LibraryGrouping>().defaultOrdering() }
    viewModel =
      LibraryViewModel(
        mediaChannel = mediaChannel,
        preferences = preferences,
        session = mockk(relaxed = true),
        progressChangeNotifier = progressChangeNotifier,
        catalogSyncService = catalogSyncService,
      )
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `the library is refreshed once per finished change`() =
    runTest {
      every { preferences.getPreferredLibrary() } returns Library(id = "lib-1", title = "Books", type = LibraryType.LIBRARY)
      val updatingDuringRefresh = mutableListOf<Boolean>()
      coEvery { mediaChannel.fetchContinueListening("lib-1") } coAnswers {
        updatingDuringRefresh += viewModel.recentBookUpdating.value
        OperationResult.Success(ContinueListening())
      }

      var refreshes = 0
      viewModel.refreshOnFinishedChange { refreshes++ }
      assertEquals(0, refreshes)
      assertEquals(3L, viewModel.finishedChanges.value)

      finishedChanges.value++
      runCurrent()
      repeat(2) { viewModel.refreshOnFinishedChange { refreshes++ } }

      assertEquals(4L, viewModel.finishedChanges.value)
      assertEquals(1, refreshes)
      assertEquals(listOf(false), updatingDuringRefresh)
      assertFalse(viewModel.recentBookUpdating.value)
      coVerify(exactly = 1) { mediaChannel.fetchContinueListening("lib-1") }
    }

  @Test
  fun `progressChangeNotifier bumps merged finishedChanges silently without recentBookUpdating flicker or concurrent double calls`() =
    runTest {
      every { preferences.getPreferredLibrary() } returns Library(id = "lib-1", title = "Books", type = LibraryType.LIBRARY)
      val firstGate = CompletableDeferred<OperationResult<ContinueListening>>()
      val secondFeed = ContinueListening(books = listOf(RecentBook("b2", "Book 2", null, "Author", 10, 2_000L)))
      var calls = 0
      var firstCancelled = false
      val observedUpdating = mutableListOf<Boolean>()
      val updatingCollector = launch { viewModel.recentBookUpdating.collect { observedUpdating += it } }

      coEvery { mediaChannel.fetchContinueListening("lib-1") } coAnswers {
        calls++
        if (calls == 1) {
          try {
            firstGate.await()
          } catch (e: CancellationException) {
            firstCancelled = true
            throw e
          }
        } else {
          OperationResult.Success(secondFeed)
        }
      }

      var pagingRefreshes = 0
      progressChangeNotifier.notify(setOf("b1"))
      runCurrent()
      assertEquals(4L, viewModel.finishedChanges.value)
      viewModel.refreshOnFinishedChange { pagingRefreshes++ }
      assertEquals(1, pagingRefreshes)

      // A second change cancels the in-flight continue-listening call instead of running a concurrent duplicate
      finishedChanges.value++
      runCurrent()
      assertEquals(5L, viewModel.finishedChanges.value)
      assertTrue(firstCancelled)
      assertEquals(secondFeed, viewModel.continueListening.value)
      repeat(2) { viewModel.refreshOnFinishedChange { pagingRefreshes++ } }
      assertEquals(2, pagingRefreshes)
      assertEquals(listOf(false), observedUpdating)
      assertFalse(viewModel.recentBookUpdating.value)

      updatingCollector.cancel()
    }

  @Test
  fun `a finished mark emitting finishedChanges and fromFinishedMark notification refreshes once`() =
    runTest {
      every { preferences.getPreferredLibrary() } returns Library(id = "lib-1", title = "Books", type = LibraryType.LIBRARY)
      coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(ContinueListening())

      var pagingRefreshes = 0
      finishedChanges.value++
      progressChangeNotifier.notify(setOf("b1"), fromFinishedMark = true)
      runCurrent()
      viewModel.refreshOnFinishedChange { pagingRefreshes++ }

      assertEquals(4L, viewModel.finishedChanges.value)
      assertEquals(1, pagingRefreshes)
      coVerify(exactly = 1) { mediaChannel.fetchContinueListening("lib-1") }
    }

  @Nested
  inner class SearchState {
    @Test
    fun `requestSearch sets searchRequested to true`() {
      viewModel.requestSearch()
      assertTrue(viewModel.searchRequested.value == true)
    }

    @Test
    fun `dismissSearch sets searchRequested to false`() {
      viewModel.requestSearch()
      viewModel.dismissSearch()
      assertFalse(viewModel.searchRequested.value == true)
    }

    @Test
    fun `searchRequested is initially false`() {
      assertFalse(viewModel.searchRequested.value == true)
    }

    @Test
    fun `searchToken is initially empty`() {
      assertEquals("", viewModel.searchToken.value)
    }

    @Test
    fun `applyLinkedSearch enables search and sets token`() {
      viewModel.applyLinkedSearch("The Stormlight Archive")

      assertTrue(viewModel.searchRequested.value == true)
      assertEquals("The Stormlight Archive", viewModel.searchToken.value)
    }

    @Test
    fun `dismissSearch clears token applied by linked search`() {
      viewModel.applyLinkedSearch("Mistborn")
      viewModel.dismissSearch()

      assertFalse(viewModel.searchRequested.value == true)
      assertEquals("", viewModel.searchToken.value)
    }
  }

  @Nested
  inner class PreferredLibrary {
    @Test
    fun `fetchPreferredLibraryTitle returns null when no library set`() {
      every { preferences.getPreferredLibrary() } returns null
      assertNull(viewModel.fetchPreferredLibraryTitle())
    }

    @Test
    fun `fetchPreferredLibraryTitle returns library title when library exists`() {
      val library = Library(id = "lib-1", title = "My Library", type = LibraryType.LIBRARY)
      every { preferences.getPreferredLibrary() } returns library
      assertEquals("My Library", viewModel.fetchPreferredLibraryTitle())
    }

    @Test
    fun `fetchPreferredLibraryType delegates to preferences`() {
      every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
      assertEquals(LibraryType.LIBRARY, viewModel.fetchPreferredLibraryType())
    }

    @Test
    fun `fetchPreferredLibraryType returns the stored library type`() {
      every { preferences.getPreferredLibraryType() } returns LibraryType.PODCAST
      assertEquals(LibraryType.PODCAST, viewModel.fetchPreferredLibraryType())
    }
  }

  @Nested
  inner class RecentListening {
    private val library = Library(id = "lib-1", title = "Books", type = LibraryType.LIBRARY)

    @Test
    fun `fetchRecentListening does nothing when no preferred library`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns null

        viewModel.fetchRecentListening()

        assertFalse(viewModel.recentBookUpdating.value == true)
      }

    @Test
    fun `fetchRecentListening updates continueListening on success`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library

        val book =
          RecentBook(
            id = "book-1",
            title = "Book One",
            subtitle = null,
            author = "Author",
            listenedPercentage = 50,
            listenedLastUpdate = 1000L,
          )
        val feed =
          ContinueListening(
            books = listOf(book),
            series = listOf(SeriesInProgress("ser-1", "Dune", "1", book, SeriesInProgressKind.CURRENT)),
          )
        coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(feed)

        viewModel.fetchRecentListening()

        assertEquals(feed, viewModel.continueListening.value)
        assertFalse(viewModel.recentBookUpdating.value == true)
      }

    @Test
    fun `fetchRecentListening keeps the previous state on failure`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        val feed =
          ContinueListening(
            books = listOf(RecentBook("1", "Title", null, null, 50, 1000L)),
          )
        coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(feed)
        viewModel.fetchRecentListening()
        coEvery { mediaChannel.fetchContinueListening("lib-1") } returns
          OperationResult.Error(OperationError.NetworkError)

        viewModel.fetchRecentListening()

        assertEquals(feed, viewModel.continueListening.value)
        assertFalse(viewModel.recentBookUpdating.value == true)
      }

    @Test
    fun `fetchRecentListening remains updating until the request completes`() =
      runTest {
        val lib2 = Library(id = "lib-2", title = "Books", type = LibraryType.LIBRARY)
        every { preferences.getPreferredLibrary() } returns lib2
        val response = CompletableDeferred<OperationResult<ContinueListening>>()
        coEvery { mediaChannel.fetchContinueListening("lib-2") } coAnswers { response.await() }

        val request = async { viewModel.fetchRecentListening() }
        runCurrent()

        assertTrue(viewModel.recentBookUpdating.value)
        assertFalse(request.isCompleted)

        response.complete(OperationResult.Success(ContinueListening()))
        request.await()

        assertFalse(viewModel.recentBookUpdating.value)
      }

    @Test
    fun `fetchRecentListening stops updating when the request is cancelled`() =
      runTest {
        val lib2 = Library(id = "lib-2", title = "Books", type = LibraryType.LIBRARY)
        every { preferences.getPreferredLibrary() } returns lib2
        coEvery { mediaChannel.fetchContinueListening("lib-2") } coAnswers { awaitCancellation() }

        val request = launch { viewModel.fetchRecentListening() }
        runCurrent()

        assertTrue(viewModel.recentBookUpdating.value)

        request.cancelAndJoin()

        assertFalse(viewModel.recentBookUpdating.value)
      }

    @Test
    fun `progress change notification refreshes continueListening silently`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        val updated =
          ContinueListening(
            books = listOf(RecentBook("book-2", "Book Two", null, "Author", 25, 2000L)),
          )
        coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(updated)

        progressChangeNotifier.notify(setOf("book-1"))
        runCurrent()

        assertEquals(updated, viewModel.continueListening.value)
        assertFalse(viewModel.recentBookUpdating.value)
      }

    @Test
    fun `revalidating delegates to mediaChannel`() =
      runTest {
        coEvery { mediaChannel.revalidating<String>(any()) } coAnswers {
          firstArg<suspend () -> String>().invoke()
        }

        val value = viewModel.revalidating { "refreshed" }

        assertEquals("refreshed", value)
        coVerify(exactly = 1) { mediaChannel.revalidating<String>(any()) }
      }

    @Test
    fun `requestCatalogSync forces catalog sync`() {
      viewModel.requestCatalogSync()

      verify(exactly = 1) { catalogSyncService.requestSync(force = true) }
    }
  }

  @Nested
  inner class SeriesExpansion {
    private val library = Library(id = "lib-1", title = "Books", type = LibraryType.LIBRARY)

    private fun series(id: String = "ser-1") =
      LibraryEntry.SeriesEntry(
        id = id,
        title = "Dune",
        author = "Frank Herbert",
        bookCount = 3,
        coverItemIds = listOf("b1", "b2", "b3"),
      )

    private fun author(id: String = "aut-1") = LibraryEntry.AuthorEntry(id = id, name = "Frank Herbert", bookCount = 6)

    private fun book(id: String) = Book(id = id, subtitle = null, series = "Dune", title = "Title $id", author = "Frank Herbert")

    private fun seqBook(sequence: String) =
      Book(id = sequence, subtitle = null, series = "Dune #$sequence", title = "Title $sequence", author = "Frank Herbert")

    private fun stubSeriesBooks() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", any()) } returns OperationResult.Success(listOf(book("b1")))
    }

    @Test
    fun `grid keeps one group open and reuses books after collapse`() {
      stubSeriesBooks()

      viewModel.toggleGroup(series("first"), exclusive = true)
      viewModel.toggleGroup(series("second"), exclusive = true)
      assertEquals(setOf("second"), viewModel.groups.value.expanded)

      viewModel.toggleGroup(series("second"), exclusive = true)
      assertTrue(
        viewModel.groups.value.expanded
          .isEmpty(),
      )
      viewModel.toggleGroup(series("first"), exclusive = true)
      coVerify(exactly = 1) { mediaChannel.fetchSeriesItems("lib-1", "first") }
    }

    @Test
    fun `list supports several open groups and changing layout only collapses them`() {
      stubSeriesBooks()

      viewModel.toggleGroup(series("first"))
      viewModel.toggleGroup(series("second"))
      assertEquals(setOf("first", "second"), viewModel.groups.value.expanded)

      viewModel.collapseGroups()
      assertTrue(
        viewModel.groups.value.expanded
          .isEmpty(),
      )
      assertEquals(setOf("first", "second"), viewModel.groups.value.books.keys)
    }

    @Test
    fun `series books are exposed sorted by ascending series index`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(seqBook("22"), seqBook("2"), seqBook("1")))

      viewModel.toggleGroup(series())

      assertEquals(
        listOf("1", "2", "22"),
        viewModel.groups.value.books["ser-1"]
          ?.map { it.id },
      )
    }

    @Test
    fun `toggleGroup expands an author and loads via fetchAuthorBooks`() {
      every { preferences.getPreferredLibrary() } returns library
      val b1968 = book("b1968").copy(publishedYear = "1968")
      val b2012 = book("b2012").copy(publishedYear = "2012")
      coEvery { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) } returns
        OperationResult.Success(listOf(b2012, b1968))

      viewModel.toggleGroup(author())

      assertTrue("aut-1" in viewModel.groups.value.expanded)
      assertEquals(
        listOf("b1968", "b2012"),
        viewModel.groups.value.books["aut-1"]
          ?.map { it.id },
      )
      coVerify(exactly = 1) { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) }
    }

    @Test
    fun `toggleGroup expands a genre and loads via fetchGenreBooks`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchGenreBooks("lib-1", "Fantasy") } returns OperationResult.Success(listOf(book("b1")))

      viewModel.toggleGroup(LibraryEntry.GenreEntry(id = "Fantasy", name = "Fantasy", bookCount = 1))

      assertTrue("Fantasy" in viewModel.groups.value.expanded)
      assertEquals(
        listOf("b1"),
        viewModel.groups.value.books["Fantasy"]
          ?.map { it.id },
      )
    }

    @Test
    fun `toggleGroup expands a narrator and loads via fetchNarratorBooks`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchNarratorBooks("lib-1", "Jim Dale") } returns OperationResult.Success(listOf(book("b1")))

      viewModel.toggleGroup(LibraryEntry.NarratorEntry(id = "Jim Dale", name = "Jim Dale", bookCount = 1))

      assertTrue("Jim Dale" in viewModel.groups.value.expanded)
      assertEquals(
        listOf("b1"),
        viewModel.groups.value.books["Jim Dale"]
          ?.map { it.id },
      )
    }

    @Test
    fun `toggleGroup expands a playlist without fetching because its rows come with the entry`() {
      every { preferences.getPreferredLibrary() } returns library
      val playlist =
        LibraryEntry.PlaylistEntry(
          id = "pl-1",
          name = "Commute",
          items = listOf(PlaylistItem.BookItem(book("b2")), PlaylistItem.BookItem(book("b1"))),
        )

      viewModel.toggleGroup(playlist)

      assertTrue("pl-1" in viewModel.groups.value.expanded)
      assertNull(viewModel.groups.value.books["pl-1"])
      assertTrue(
        viewModel.groups.value.loading
          .isEmpty(),
      )
      coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any()) }
    }

    @Test
    fun `toggleGroup expands and loads the series books`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1"), book("b2")))

      viewModel.toggleGroup(series())

      assertTrue("ser-1" in viewModel.groups.value.expanded)
      assertEquals(
        listOf("b1", "b2"),
        viewModel.groups.value.books["ser-1"]
          ?.map { it.id },
      )
      assertTrue(
        viewModel.groups.value.loading
          .isEmpty(),
      )
    }

    @Test
    fun `toggleGroup collapses on the second call`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1")))

      viewModel.toggleGroup(series())
      viewModel.toggleGroup(series())

      assertFalse("ser-1" in viewModel.groups.value.expanded)
    }

    @Test
    fun `re-expanding a series reuses cached books without refetching`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1")))

      viewModel.toggleGroup(series())
      viewModel.toggleGroup(series())
      viewModel.toggleGroup(series())

      assertTrue("ser-1" in viewModel.groups.value.expanded)
      coVerify(exactly = 1) { mediaChannel.fetchSeriesItems("lib-1", "ser-1") }
    }

    @Test
    fun `toggleGroup does not fetch when no preferred library`() {
      every { preferences.getPreferredLibrary() } returns null

      viewModel.toggleGroup(series())

      coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any()) }
    }

    @Test
    fun `prefetchGroup loads books into cache without expanding the row`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1"), book("b2")))

      viewModel.prefetchGroup(series())

      assertEquals(
        listOf("b1", "b2"),
        viewModel.groups.value.books["ser-1"]
          ?.map { it.id },
      )
      assertFalse("ser-1" in viewModel.groups.value.expanded)
    }

    @Test
    fun `expanding a prefetched series does not trigger a second fetch`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1")))

      viewModel.prefetchGroup(series())
      viewModel.toggleGroup(series())

      assertTrue("ser-1" in viewModel.groups.value.expanded)
      coVerify(exactly = 1) { mediaChannel.fetchSeriesItems("lib-1", "ser-1") }
    }

    @Test
    fun `prefetchGroup does not fetch when no preferred library`() {
      every { preferences.getPreferredLibrary() } returns null

      viewModel.prefetchGroup(series())

      coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any()) }
    }

    @Test
    fun `resetGroupExpansion clears expansion state`() {
      every { preferences.getPreferredLibrary() } returns library
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(book("b1")))

      viewModel.toggleGroup(series())
      viewModel.resetGroupExpansion()

      assertEquals(LibraryGroupsState(), viewModel.groups.value)
    }

    @Test
    fun `group state exposes loading until books are available`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        val response = CompletableDeferred<OperationResult<List<Book>>>()
        coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } coAnswers { response.await() }

        viewModel.toggleGroup(series())
        runCurrent()

        assertEquals(
          LibraryGroupsState(expanded = setOf("ser-1"), loading = setOf("ser-1")),
          viewModel.groups.value,
        )

        response.complete(OperationResult.Success(listOf(book("b1"))))
        runCurrent()

        assertEquals(
          LibraryGroupsState(
            expanded = setOf("ser-1"),
            books = mapOf("ser-1" to listOf(book("b1"))),
            groupMeta = mapOf("ser-1" to LibraryGroupMeta.Series("Dune")),
          ),
          viewModel.groups.value,
        )
      }

    @Test
    fun `reorderLoadedGroups re-sorts loaded author and series groups in place without refetching`() {
      every { preferences.getPreferredLibrary() } returns library
      val b1968 = Book("b1968", null, "Pern #1", "Dragonflight", "Anne McCaffrey", publishedYear = "1968")
      val b2012 = Book("b2012", null, "Pern #29", "Sky Dragons", "Anne McCaffrey", publishedYear = "2012")
      coEvery { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) } returns
        OperationResult.Success(listOf(b2012, b1968))
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
        OperationResult.Success(listOf(seqBook("2"), seqBook("1")))

      viewModel.toggleGroup(author())
      viewModel.toggleGroup(series())
      assertEquals(
        listOf("b1968", "b2012"),
        viewModel.groups.value.books["aut-1"]
          ?.map { it.id },
      )
      assertEquals(
        listOf("1", "2"),
        viewModel.groups.value.books["ser-1"]
          ?.map { it.id },
      )

      every { preferences.getLibraryOrdering(LibraryGrouping.AUTHOR) } returns
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      every { preferences.getLibraryOrdering(LibraryGrouping.SERIES) } returns
        LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING)

      viewModel.reorderLoadedGroups()

      assertEquals(
        listOf("b2012", "b1968"),
        viewModel.groups.value.books["aut-1"]
          ?.map { it.id },
      )
      assertEquals(
        listOf("2", "1"),
        viewModel.groups.value.books["ser-1"]
          ?.map { it.id },
      )
      coVerify(exactly = 1) { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) }
      coVerify(exactly = 1) { mediaChannel.fetchSeriesItems("lib-1", "ser-1") }
    }

    @Test
    fun `resetGroupExpansion drops stale in-flight fetchGroupBooks completion via groupEpoch`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        val deferred = CompletableDeferred<OperationResult<List<Book>>>()
        coEvery { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) } coAnswers {
          deferred.await()
        }

        viewModel.toggleGroup(author())
        runCurrent()
        assertTrue("aut-1" in viewModel.groups.value.loading)

        viewModel.resetGroupExpansion()
        assertEquals(LibraryGroupsState(), viewModel.groups.value)

        deferred.complete(OperationResult.Success(listOf(book("stale"))))
        runCurrent()

        assertEquals(LibraryGroupsState(), viewModel.groups.value)
      }

    @Test
    fun `concurrent reorderLoadedGroups while fetchGroupBooks is in flight sorts completion with latest preference`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        val b1968 = Book("b1968", null, "Pern #1", "Dragonflight", "Anne McCaffrey", publishedYear = "1968")
        val b2012 = Book("b2012", null, "Pern #29", "Sky Dragons", "Anne McCaffrey", publishedYear = "2012")
        val deferred = CompletableDeferred<OperationResult<List<Book>>>()
        coEvery { mediaChannel.fetchAuthorBooks("lib-1", "aut-1", "Frank Herbert", LibraryType.LIBRARY) } coAnswers {
          deferred.await()
        }

        viewModel.toggleGroup(author())
        runCurrent()

        // User flips AUTHOR sort to DESCENDING while fetch is still in flight
        every { preferences.getLibraryOrdering(LibraryGrouping.AUTHOR) } returns
          LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
        viewModel.reorderLoadedGroups()

        deferred.complete(OperationResult.Success(listOf(b1968, b2012)))
        runCurrent()

        assertEquals(
          listOf("b2012", "b1968"),
          viewModel.groups.value.books["aut-1"]
            ?.map { it.id },
        )
      }

    @Test
    fun `failed group load clears loading while keeping the group expanded`() =
      runTest {
        every { preferences.getPreferredLibrary() } returns library
        coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1") } returns
          OperationResult.Error(OperationError.NetworkError)

        viewModel.toggleGroup(series())
        runCurrent()

        assertEquals(LibraryGroupsState(expanded = setOf("ser-1")), viewModel.groups.value)
      }
  }

  @Nested
  inner class Search {
    @Test
    fun `updateSearch emits the new token`() {
      viewModel.updateSearch("dune")

      assertEquals("dune", viewModel.searchToken.value)
    }
  }
}
