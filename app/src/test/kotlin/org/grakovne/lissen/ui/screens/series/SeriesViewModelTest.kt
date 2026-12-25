package org.grakovne.lissen.ui.screens.series

import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CatalogSeries
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeriesViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val downloadQueueRepository = mockk<DownloadQueueRepository>(relaxed = true)
  private val downloadCoordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val progressNotifier = ProgressChangeNotifier()
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)

  private val queueFlow = MutableStateFlow<List<DownloadQueueItem>>(emptyList())
  private val coordinatorStatuses = MutableStateFlow<Map<String, CacheState>>(emptyMap())

  private lateinit var viewModel: SeriesViewModel

  private fun book(
    id: String,
    series: String,
    author: String? = "Author",
  ) = Book(
    id = id,
    subtitle = null,
    series = series,
    title = "Title $id",
    author = author,
  )

  private fun queueItem(
    id: String,
    state: DownloadQueueState,
    bytesDone: Long = 0L,
    bytesTotal: Long = 100L,
    lastError: String? = null,
  ) = DownloadQueueItem(
    itemId = id,
    title = "Title $id",
    seriesId = "ser-1",
    seriesTitle = "Saga",
    option = AllItemsDownloadOption,
    currentPosition = 0.0,
    libraryId = "lib-1",
    libraryType = LibraryType.LIBRARY,
    state = state,
    sequential = true,
    bytesDone = bytesDone,
    bytesTotal = bytesTotal,
    attempts = 0,
    lastError = lastError,
    enqueuedAt = 1_000L,
    updatedAt = 1_000L,
  )

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { downloadQueueRepository.observeAll() } returns queueFlow
    every { downloadCoordinator.statuses } returns coordinatorStatuses
    every { libraryPreferences.isForceCache() } returns false
    every { libraryPreferences.getPreferredLibrary() } returns Library("lib-1", "Books", LibraryType.LIBRARY)
    every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
    coEvery { catalogRepository.fetchSeries(any()) } returns null
    coEvery { catalogRepository.fetchDurations(any()) } returns emptyMap()
    coEvery { localCacheRepository.fetchDownloadedIds(any()) } returns emptySet()
    coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns emptyMap()
    coEvery { localCacheRepository.fetchBook(any()) } returns null
    coEvery { pendingActionRepository.pendingBookIds() } returns emptySet()
    coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(emptyList())
    coEvery { mediaChannel.revalidating(any<suspend () -> Any?>()) } coAnswers {
      firstArg<suspend () -> Any?>().invoke()
    }

    viewModel =
      SeriesViewModel(
        mediaChannel = mediaChannel,
        localCacheRepository = localCacheRepository,
        catalogRepository = catalogRepository,
        downloadQueueRepository = downloadQueueRepository,
        downloadCoordinator = downloadCoordinator,
        progressChangeNotifier = progressNotifier,
        pendingActionRepository = pendingActionRepository,
        libraryPreferences = libraryPreferences,
      )
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `catalogue books render before the network answers and are sorted by sequence`() =
    runTest {
      val deferred = CompletableDeferred<OperationResult<List<Book>>>()
      coEvery { catalogRepository.fetchSeries("ser-1") } returns
        CatalogSeries(
          id = "ser-1",
          name = "Saga",
          author = "Series Author",
          bookCount = 2,
          coverItemIds = listOf("b1", "b2"),
          description = null,
        )
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(book("b2", "Saga #2"), book("b1", "Saga #01"))
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0, "b2" to 100.0)
      coEvery {
        mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true)
      } coAnswers { deferred.await() }

      val job = launch { viewModel.open("ser-1", "Saga", null, null) }
      testScheduler.runCurrent()

      assertEquals("ser-1", viewModel.state.value.seriesId)
      assertEquals("Series Author", viewModel.state.value.author)
      assertEquals(
        listOf("b1", "b2"),
        viewModel.state.value.books
          .map { it.book.id },
      )
      assertTrue(viewModel.state.value.loading)

      deferred.complete(OperationResult.Success(emptyList()))
      job.join()
      testScheduler.advanceUntilIdle()

      assertFalse(viewModel.state.value.loading)
      assertEquals(
        listOf("b1", "b2"),
        viewModel.state.value.books
          .map { it.book.id },
      )
    }

  @Test
  fun `network books are sorted by sequence and use the latest local progress`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0, "b2" to 100.0, "b3" to 100.0)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b3", "Saga #10"), book("b1", "Saga #01"), book("b2", "Saga #2")))
      coEvery { mediaChannel.fetchMediaProgress() } returns
        OperationResult.Success(
          listOf(
            BookProgress("b2", 10.0, 0.2, false, 1_000L),
            BookProgress("b3", 50.0, 0.5, false, 1_500L),
          ),
        )
      coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns
        mapOf("b2" to BookProgress("b2", 0.0, 0.0, true, 2_000L))

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      val books = viewModel.state.value.books
      assertEquals(listOf("b1", "b2", "b3"), books.map { it.book.id })
      assertEquals(listOf("01", "2", "10"), books.map { it.sequence })
      assertEquals(BookProgressState.NotStarted, books[0].progressState)
      assertEquals(BookProgressState.Finished, books[1].progressState)
      assertEquals(BookProgressState.InProgress(50), books[2].progressState)
      assertEquals(0.5, books[2].progress, 0.001)
    }

  @Test
  fun `network failure keeps catalogue data`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(book("b1", "Saga #01"))
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Error(OperationError.NetworkError)

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      assertEquals(
        listOf("b1"),
        viewModel.state.value.books
          .map { it.book.id },
      )
      assertFalse(viewModel.state.value.error)
      assertFalse(viewModel.state.value.loading)
    }

  @Test
  fun `network failure without catalogue shows error`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Error(OperationError.NetworkError)

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      assertTrue(viewModel.state.value.error)
      assertFalse(viewModel.state.value.loading)
    }

  @Test
  fun `force cache reads only downloaded series books with local progress and durations and skips the network`() =
    runTest {
      every { libraryPreferences.isForceCache() } returns true
      coEvery { localCacheRepository.fetchSeriesItems("lib-1", "ser-1", includeFinished = true) } returns
        OperationResult.Success(listOf(book("b2", "Saga #2"), book("b1", "Saga #01")))
      coEvery { localCacheRepository.fetchDownloadedIds(any()) } returns setOf("b1", "b2")
      coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns
        mapOf(
          "b1" to BookProgress("b1", 100.0, 1.0, true, 1_000L),
          "b2" to BookProgress("b2", 40.0, 0.0, false, 2_000L),
        )
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0, "b2" to 100.0)

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      val books = viewModel.state.value.books
      assertEquals(listOf("b1", "b2"), books.map { it.book.id })
      assertEquals(BookProgressState.Finished, books[0].progressState)
      assertEquals(BookProgressState.InProgress(40), books[1].progressState)
      assertTrue(books[0].isDownloaded)
      assertEquals(CacheStatus.Completed, books[0].downloadState.status)
      coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any(), any(), any()) }
      coVerify(exactly = 0) { mediaChannel.fetchMediaProgress() }
    }

  @Test
  fun `missing library id sets error without calling network`() =
    runTest {
      every { libraryPreferences.getPreferredLibrary() } returns null

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      assertTrue(viewModel.state.value.error)
      assertFalse(viewModel.state.value.loading)
      coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any(), any(), any()) }
    }

  @Test
  fun `queue and coordinator updates reflect download states live`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1"), book("b2", "Saga #2"), book("b3", "Saga #3")))
      coEvery { localCacheRepository.fetchDownloadedIds(any()) } returns setOf("b1")

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()

      assertEquals(
        CacheStatus.Completed,
        viewModel.state.value.books[0]
          .downloadState.status,
      )
      assertEquals(
        CacheStatus.Idle,
        viewModel.state.value.books[1]
          .downloadState.status,
      )

      queueFlow.value =
        listOf(
          queueItem("b2", DownloadQueueState.PAUSED, bytesDone = 30L, bytesTotal = 100L),
          queueItem("b3", DownloadQueueState.ERROR, lastError = "HTTP 500"),
        )
      testScheduler.advanceUntilIdle()

      assertEquals(
        CacheStatus.Paused,
        viewModel.state.value.books[1]
          .downloadState.status,
      )
      assertEquals(
        0.3,
        viewModel.state.value.books[1]
          .downloadState.progress,
        0.001,
      )
      assertEquals(
        CacheStatus.Error,
        viewModel.state.value.books[2]
          .downloadState.status,
      )
      assertEquals(
        "HTTP 500",
        viewModel.state.value.books[2]
          .downloadState.message,
      )

      coordinatorStatuses.value = mapOf("b2" to CacheState(CacheStatus.Caching, progress = 0.75))
      testScheduler.advanceUntilIdle()

      assertEquals(
        CacheStatus.Caching,
        viewModel.state.value.books[1]
          .downloadState.status,
      )
      assertEquals(
        0.75,
        viewModel.state.value.books[1]
          .downloadState.progress,
        0.001,
      )
    }

  @Test
  fun `progress change notifier reloads local progress for visible books`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))

      viewModel.open("ser-1", "Saga", null, null)
      testScheduler.advanceUntilIdle()
      assertEquals(
        BookProgressState.NotStarted,
        viewModel.state.value.books[0]
          .progressState,
      )

      coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns
        mapOf("b1" to BookProgress("b1", 0.0, 0.0, true, 5_000L))
      progressNotifier.notify(setOf("b1"))
      testScheduler.advanceUntilIdle()

      assertEquals(
        BookProgressState.Finished,
        viewModel.state.value.books[0]
          .progressState,
      )
    }

  @Test
  fun `refresh reloads series using last open parameters`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Error(OperationError.NetworkError)

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()
      assertTrue(viewModel.state.value.error)

      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))
      viewModel.refresh()
      testScheduler.advanceUntilIdle()

      assertFalse(viewModel.state.value.error)
      assertEquals(
        listOf("b1"),
        viewModel.state.value.books
          .map { it.book.id },
      )
    }

  @Test
  fun `refresh on offline network error keeps existing books and refreshes local progress`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()
      assertEquals(
        BookProgressState.NotStarted,
        viewModel.state.value.books[0]
          .progressState,
      )

      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Error(OperationError.NetworkError)
      coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns
        mapOf("b1" to BookProgress("b1", 60.0, 0.0, false, 9_000L))
      viewModel.refresh()
      testScheduler.advanceUntilIdle()

      assertFalse(viewModel.state.value.error)
      assertFalse(viewModel.state.value.loading)
      assertEquals(
        BookProgressState.InProgress(60),
        viewModel.state.value.books[0]
          .progressState,
      )
    }

  @Test
  fun `empty network success without catalogue renders empty non-error state`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(emptyList())

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      assertFalse(viewModel.state.value.loading)
      assertFalse(viewModel.state.value.error)
      assertTrue(
        viewModel.state.value.books
          .isEmpty(),
      )
    }

  @Test
  fun `queued row preserves partial download progress`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      queueFlow.value = listOf(queueItem("b1", DownloadQueueState.QUEUED, bytesDone = 40L, bytesTotal = 100L))
      testScheduler.advanceUntilIdle()

      assertEquals(
        0.4,
        viewModel.state.value.books[0]
          .downloadState.progress,
        0.001,
      )
    }

  @Test
  fun `network load persists remote progress via catalogRepository`() =
    runTest {
      val remote =
        listOf(
          BookProgress("b1", 50.0, 0.5, false, 1_000L, progressId = "p1"),
          BookProgress("other-book", 10.0, 0.1, false, 1_000L, progressId = "p2"),
        )
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))
      coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(remote)

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 1) {
        catalogRepository.applyRemoteProgress("lib-1", remote, emptySet())
      }
    }

  @Test
  fun `pending outbox book excludes stale remote progress even under lagging local clock`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))
      coEvery { mediaChannel.fetchMediaProgress() } returns
        OperationResult.Success(
          listOf(BookProgress("b1", currentTime = 50.0, progress = 0.5, isFinished = false, lastUpdate = 9_000L)),
        )
      coEvery { pendingActionRepository.pendingBookIds() } returns setOf("b1")
      coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns
        mapOf("b1" to BookProgress("b1", currentTime = 0.0, progress = 0.0, isFinished = true, lastUpdate = 1_000L))

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      assertEquals(
        BookProgressState.Finished,
        viewModel.state.value.books[0]
          .progressState,
      )
      coVerify(exactly = 1) {
        catalogRepository.applyRemoteProgress("lib-1", any(), setOf("b1"))
      }
    }

  @Test
  fun `refresh wraps network calls in mediaChannel revalidating while open does not`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 0) { mediaChannel.revalidating(any<suspend () -> Any?>()) }

      viewModel.refresh()
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 1) { mediaChannel.revalidating(any<suspend () -> Any?>()) }
    }

  @Test
  fun `does not collect stateChanges and refreshes downloaded ids only on series Completed or Idle transitions`() =
    runTest {
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("b1", "Saga #1")))

      viewModel.open("ser-1", "Saga", "lib-1", LibraryType.LIBRARY)
      testScheduler.advanceUntilIdle()

      verify(exactly = 0) { downloadCoordinator.stateChanges }

      clearMocks(localCacheRepository, answers = false, recordedCalls = true)

      coordinatorStatuses.value = mapOf("other-book" to CacheState(CacheStatus.Completed, progress = 1.0))
      coordinatorStatuses.value = mapOf("b1" to CacheState(CacheStatus.Caching, progress = 0.25))
      coordinatorStatuses.value = mapOf("b1" to CacheState(CacheStatus.Caching, progress = 0.5))
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 0) { localCacheRepository.fetchDownloadedIds(any()) }

      coEvery { localCacheRepository.fetchDownloadedIds(listOf("b1")) } returns setOf("b1")
      coordinatorStatuses.value = mapOf("b1" to CacheState(CacheStatus.Completed, progress = 1.0))
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 1) { localCacheRepository.fetchDownloadedIds(listOf("b1")) }
      assertTrue(
        viewModel.state.value.books[0]
          .isDownloaded,
      )

      coEvery { localCacheRepository.fetchDownloadedIds(listOf("b1")) } returns emptySet()
      coordinatorStatuses.value = emptyMap()
      testScheduler.advanceUntilIdle()

      coVerify(exactly = 2) { localCacheRepository.fetchDownloadedIds(listOf("b1")) }
      assertFalse(
        viewModel.state.value.books[0]
          .isDownloaded,
      )
    }
}
