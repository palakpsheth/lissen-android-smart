package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.SeriesActionTarget
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContentActionsViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val downloadCoordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val downloadQueueRepository = mockk<DownloadQueueRepository>(relaxed = true)
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)
  private val pendingActionProcessor = mockk<PendingActionProcessor>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val progressChangeNotifier = ProgressChangeNotifier()
  private val mediaRepository = mockk<MediaRepository>(relaxed = true)
  private val playbackSynchronizationService = mockk<PlaybackSynchronizationService>(relaxed = true)
  private val playingBook = MutableStateFlow<DetailedItem?>(null)
  private val forceCacheFlow = MutableStateFlow(false)
  private val coordinatorStatuses = MutableStateFlow<Map<String, CacheState>>(emptyMap())

  private lateinit var viewModel: ContentActionsViewModel

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { mediaRepository.playingBook } returns playingBook
    every { libraryPreferences.forceCacheFlow } returns forceCacheFlow
    every { libraryPreferences.isForceCache() } returns false
    every { libraryPreferences.getPreferredLibrary() } returns Library("lib-1", "Audiobooks", LibraryType.LIBRARY)
    every { downloadQueueRepository.observeById(any()) } returns flowOf(null)
    every { downloadCoordinator.statuses } returns coordinatorStatuses
    every { pendingActionRepository.observeCount(any()) } returns flowOf(0)
    every { localCacheRepository.observeMediaProgress(any()) } returns flowOf(null)
    every { localCacheRepository.observeFinishedMark(any()) } returns flowOf(null)
    every { downloadCoordinator.statusOf(any()) } returns CacheState(CacheStatus.Idle)
    coEvery { pendingActionRepository.fetchById(any()) } returns null
    coEvery { localCacheRepository.fetchFinishedMark(any()) } returns null

    viewModel =
      ContentActionsViewModel(
        mediaChannel = mediaChannel,
        localCacheRepository = localCacheRepository,
        downloadCoordinator = downloadCoordinator,
        downloadQueueRepository = downloadQueueRepository,
        pendingActionRepository = pendingActionRepository,
        pendingActionProcessor = pendingActionProcessor,
        catalogRepository = catalogRepository,
        libraryPreferences = libraryPreferences,
        progressChangeNotifier = progressChangeNotifier,
        mediaRepository = mediaRepository,
        playbackSynchronizationService = playbackSynchronizationService,
      )
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `markBookCompleted updates local progress, enqueues outbox without currentTime, triggers drain and notifies`() =
    runTest {
      viewModel.markBookCompleted(BookActionTarget(bookId = "b1", title = "Dune"))

      coVerify {
        localCacheRepository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = true,
          outboxPayloads = listOf(ProgressUpdatePayload(libraryItemId = "b1", isFinished = true)),
          now = any(),
        )
      }
      verify { pendingActionProcessor.requestDrain() }
    }

  @Test
  fun `markBookNew uses deleteProgressId when known, splits finished vs in-progress fallbacks, and skips NotStarted books`() =
    runTest {
      coEvery { localCacheRepository.fetchBookProgressMap(listOf("b1", "b2", "b3", "b4", "b5")) } returns
        mapOf(
          "b1" to BookProgress("b1", currentTime = 120.0, progress = 0.5, isFinished = false, lastUpdate = 10L, progressId = "prog-1"),
          "b2" to BookProgress("b2", currentTime = 0.0, progress = 1.0, isFinished = true, lastUpdate = 20L, progressId = null),
          "b3" to BookProgress("b3", currentTime = 45.0, progress = 0.25, isFinished = false, lastUpdate = 30L, progressId = null),
          "b4" to BookProgress("b4", currentTime = 0.0, progress = 0.0, isFinished = false, lastUpdate = 40L, progressId = null),
        )

      viewModel.applyProgressMark(listOf("b1", "b2", "b3", "b4", "b5"), isFinished = false)

      coVerify {
        localCacheRepository.applyProgressMark(
          bookIds = listOf("b1", "b2", "b3"),
          isFinished = false,
          outboxPayloads =
            listOf(
              ProgressUpdatePayload(libraryItemId = "b1", deleteProgressId = "prog-1"),
              ProgressUpdatePayload(libraryItemId = "b2", isFinished = false),
              ProgressUpdatePayload(libraryItemId = "b3", currentTime = 0.0, progress = 0.0),
            ),
          now = any(),
        )
      }
      verify { pendingActionProcessor.requestDrain() }
    }

  @Test
  fun `markSeriesNew skips NotStarted books and avoids phantom writes when no books have progress`() =
    runTest {
      val target =
        SeriesActionTarget(
          seriesId = "s1",
          seriesName = "Long Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          bookIds = listOf("b1", "b2", "b3"),
        )
      coEvery { localCacheRepository.fetchBookProgressMap(listOf("b1", "b2", "b3")) } returns emptyMap()
      coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      viewModel.markSeriesNew(target)

      coVerify(exactly = 0) { localCacheRepository.applyProgressMark(any(), any(), any<List<ProgressUpdatePayload>>(), any()) }
      verify(exactly = 0) { pendingActionProcessor.requestDrain() }
    }

  @Test
  fun `markBookNew resolves remote progressId when local room progress lacks it`() =
    runTest {
      coEvery { localCacheRepository.fetchBookProgressMap(listOf("b1")) } returns
        mapOf("b1" to BookProgress("b1", currentTime = 90.0, progress = 0.4, isFinished = false, lastUpdate = 20L))
      coEvery { mediaChannel.fetchMediaProgress() } returns
        OperationResult.Success(
          listOf(
            BookProgress("b1", currentTime = 80.0, progress = 0.35, isFinished = false, lastUpdate = 10L, progressId = "remote-prog-1"),
          ),
        )

      viewModel.applyProgressMark(listOf("b1"), isFinished = false)

      coVerify {
        localCacheRepository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = false,
          outboxPayloads = listOf(ProgressUpdatePayload(libraryItemId = "b1", deleteProgressId = "remote-prog-1")),
          now = any(),
        )
      }
    }

  @Test
  fun `marking the playing book resets sync and restarts playback before persisting progress and draining outbox`() =
    runTest {
      playingBook.value = detailedItem("b1")

      viewModel.applyProgressMark(listOf("b1"), isFinished = true)

      coVerifyOrder {
        playbackSynchronizationService.resetForManualMark("b1")
        mediaRepository.restartFromBeginning(isFinished = true)
        localCacheRepository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = true,
          outboxPayloads = listOf(ProgressUpdatePayload(libraryItemId = "b1", isFinished = true)),
          now = any(),
        )
        pendingActionProcessor.requestDrain()
      }
    }

  @Test
  fun `switching playing book during applyProgressMark skips sync reset and restart`() =
    runTest {
      playingBook.value = detailedItem("b1")
      coEvery { localCacheRepository.fetchBookProgressMap(listOf("b1")) } returns
        mapOf("b1" to BookProgress("b1", currentTime = 50.0, progress = 0.5, isFinished = false, lastUpdate = 10L))
      coEvery { mediaChannel.fetchMediaProgress() } coAnswers {
        playingBook.value = detailedItem("b2")
        OperationResult.Success(emptyList())
      }

      viewModel.applyProgressMark(listOf("b1"), isFinished = false)

      verify(exactly = 0) { playbackSynchronizationService.resetForManualMark(any()) }
      verify(exactly = 0) { mediaRepository.restartFromBeginning(any()) }
      verify(exactly = 1) { pendingActionProcessor.requestDrain() }
    }

  @Test
  fun `marking another book leaves playback untouched`() =
    runTest {
      playingBook.value = detailedItem("b2")

      viewModel.applyProgressMark(listOf("b1"), isFinished = false)

      verify(exactly = 0) { playbackSynchronizationService.resetForManualMark(any()) }
      verify(exactly = 0) { mediaRepository.restartFromBeginning(any()) }
    }

  @Test
  fun `markSeriesCompleted and markSeriesNew resolve series books when target bookIds are empty`() =
    runTest {
      val target = SeriesActionTarget(seriesId = "s1", seriesName = "Dune Saga", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "s1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(
          listOf(
            Book(id = "b1", subtitle = null, series = "Dune Saga #1", title = "Dune", author = "Frank Herbert"),
            Book(id = "b2", subtitle = null, series = "Dune Saga #2", title = "Dune Messiah", author = "Frank Herbert"),
          ),
        )

      viewModel.markSeriesCompleted(target)

      coVerify {
        localCacheRepository.applyProgressMark(
          bookIds = listOf("b1", "b2"),
          isFinished = true,
          outboxPayloads =
            listOf(
              ProgressUpdatePayload(libraryItemId = "b1", isFinished = true),
              ProgressUpdatePayload(libraryItemId = "b2", isFinished = true),
            ),
          now = any(),
        )
      }
    }

  @Test
  fun `book download controls route through DownloadCoordinator`() =
    runTest {
      val target = BookActionTarget(bookId = "b1", title = "Dune", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)

      viewModel.downloadBook(target)
      viewModel.pauseDownload("b1")
      viewModel.resumeDownload("b1")
      viewModel.stopDownload("b1")
      viewModel.removeDownload("b1")
      viewModel.retryDownload("b1")

      coVerifyOrder {
        downloadCoordinator.enqueueBook(target, AllItemsDownloadOption, 0.0)
        downloadCoordinator.pause("b1")
        downloadCoordinator.resume("b1")
        downloadCoordinator.stop("b1")
        downloadCoordinator.remove("b1")
        downloadCoordinator.retry("b1")
      }
    }

  @Test
  fun `downloadSeries sorts by series sequence and filters out finished, downloaded and queued books`() =
    runTest {
      val target = SeriesActionTarget(seriesId = "s1", seriesName = "Saga", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)
      val b1 = Book(id = "b1", subtitle = null, series = "Saga #1", title = "One", author = null)
      val b2 = Book(id = "b2", subtitle = null, series = "Saga #2", title = "Two", author = null)
      val b3 = Book(id = "b3", subtitle = null, series = "Saga #3", title = "Three", author = null)
      val b4 = Book(id = "b4", subtitle = null, series = "Saga #4", title = "Four", author = null)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "s1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(b4, b2, b3, b1))
      coEvery { localCacheRepository.fetchFinishedBookIds(any()) } returns setOf("b1")
      coEvery { localCacheRepository.fetchDownloadedIds(any()) } returns setOf("b2")
      coEvery { downloadQueueRepository.fetchAll() } returns
        listOf(
          DownloadQueueItem(
            itemId = "b3",
            title = "Three",
            seriesId = "s1",
            seriesTitle = "Saga",
            option = AllItemsDownloadOption,
            currentPosition = 0.0,
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            state = DownloadQueueState.QUEUED,
            sequential = true,
            bytesDone = 0L,
            bytesTotal = 0L,
            attempts = 0,
            lastError = null,
            enqueuedAt = 1L,
            updatedAt = 1L,
          ),
        )

      viewModel.downloadSeries(target)

      coVerify(exactly = 1) { downloadCoordinator.enqueueSeries(target, listOf(b4)) }
    }

  @Test
  fun `series download controls route pause, resume, stop and remove including already-downloaded series books`() =
    runTest {
      val target =
        SeriesActionTarget(
          seriesId = "s1",
          seriesName = "Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          bookIds = listOf("b1", "b2"),
        )
      coEvery { localCacheRepository.fetchDownloadedIds(listOf("b1", "b2")) } returns setOf("b1")

      viewModel.pauseSeriesDownloads(target)
      viewModel.resumeSeriesDownloads(target)
      viewModel.stopSeriesDownloads(target)
      viewModel.removeSeriesDownloads(target)

      coVerifyOrder {
        downloadCoordinator.pauseSeries("s1")
        downloadCoordinator.resumeSeries("s1")
        downloadCoordinator.stopSeries("s1")
        downloadCoordinator.removeSeries("s1")
        downloadCoordinator.remove("b1")
      }
      coVerify(exactly = 0) { downloadCoordinator.remove("b2") }
    }

  @Test
  fun `retrySync delegates to PendingActionProcessor retryBlocked`() =
    runTest {
      viewModel.retrySync()

      coVerify(exactly = 1) { pendingActionProcessor.retryBlocked() }
    }

  @Test
  fun `observeBookState reflects progress, download status, queue row and pending sync`() =
    runTest {
      coEvery { localCacheRepository.fetchBookProgressMap(listOf("b1")) } returns
        mapOf("b1" to BookProgress("b1", currentTime = 50.0, progress = 0.25, isFinished = false, lastUpdate = 1L))
      coEvery { catalogRepository.fetchDurations(listOf("b1")) } returns mapOf("b1" to 200.0)
      coEvery { localCacheRepository.fetchDownloadedIds(listOf("b1")) } returns setOf("b1")
      coEvery { pendingActionRepository.fetchById("progress:b1") } returns
        PendingAction(
          id = "progress:b1",
          type = PendingActionType.PROGRESS_UPDATE,
          payload = "{}",
          createdAt = 1L,
          updatedAt = 1L,
          attempts = 1,
          lastError = "Network error",
          state = PendingActionState.BLOCKED,
        )

      val state = viewModel.observeBookState("b1").first()

      assertEquals(BookProgressState.InProgress(25), state.progressState)
      assertTrue(state.isDownloaded)
      assertTrue(state.pendingSync)
      assertTrue(state.syncFailed)
      verify(exactly = 1) { downloadQueueRepository.observeById("b1") }
      verify(exactly = 0) { downloadQueueRepository.observeAll() }
      verify(exactly = 0) { downloadCoordinator.stateChanges }
    }

  @Test
  fun `observeBookState distinguishes pending sync from blocked syncFailed`() =
    runTest {
      coEvery { pendingActionRepository.fetchById("progress:b1") } returns
        PendingAction(
          id = "progress:b1",
          type = PendingActionType.PROGRESS_UPDATE,
          payload = "{}",
          createdAt = 1L,
          updatedAt = 1L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )

      val state = viewModel.observeBookState("b1").first()

      assertTrue(state.pendingSync)
      assertFalse(state.syncFailed)
    }

  @Test
  fun `bookActionState sets pendingSync true for PENDING_CREATE and PENDING_DELETE marks and false for SYNCED`() =
    runTest {
      coEvery { pendingActionRepository.fetchById("progress:b1") } returns null

      coEvery { localCacheRepository.fetchFinishedMark("b1") } returns
        FinishedMark("b1", currentTime = 10.0, duration = 100.0, markedAt = 1L, syncState = FinishedMarkSyncState.PENDING_CREATE)
      val pendingCreate = viewModel.bookActionState("b1")
      assertTrue(pendingCreate.pendingSync)
      assertFalse(pendingCreate.syncFailed)

      coEvery { localCacheRepository.fetchFinishedMark("b1") } returns
        FinishedMark("b1", currentTime = 10.0, duration = 100.0, markedAt = 1L, syncState = FinishedMarkSyncState.PENDING_DELETE)
      val pendingDelete = viewModel.bookActionState("b1")
      assertTrue(pendingDelete.pendingSync)
      assertFalse(pendingDelete.syncFailed)

      coEvery { localCacheRepository.fetchFinishedMark("b1") } returns
        FinishedMark("b1", currentTime = 10.0, duration = 100.0, markedAt = 1L, syncState = FinishedMarkSyncState.SYNCED)
      val synced = viewModel.bookActionState("b1")
      assertFalse(synced.pendingSync)
      assertFalse(synced.syncFailed)
    }

  @Test
  fun `observeBookState re-emits when cached_finished_mark transitions PENDING_CREATE to SYNCED without progressChangeNotifier`() =
    runTest {
      val markFlow =
        MutableStateFlow<FinishedMark?>(
          FinishedMark("b1", currentTime = 10.0, duration = 100.0, markedAt = 1L, syncState = FinishedMarkSyncState.PENDING_CREATE),
        )
      coEvery { downloadQueueRepository.fetchById("b1") } returns null
      every { localCacheRepository.observeFinishedMark("b1") } returns markFlow
      coEvery { localCacheRepository.fetchFinishedMark("b1") } answers { markFlow.value }

      val observedPendingSync = mutableListOf<Boolean>()
      val job =
        launch {
          viewModel.observeBookState("b1").collect { observedPendingSync += it.pendingSync }
        }
      runCurrent()
      assertEquals(listOf(true), observedPendingSync)

      markFlow.value = FinishedMark("b1", currentTime = 10.0, duration = 100.0, markedAt = 1L, syncState = FinishedMarkSyncState.SYNCED)
      runCurrent()
      assertEquals(listOf(true, false), observedPendingSync)

      job.cancel()
    }

  @Test
  fun `seriesBooks falls back to catalogRepository on channel error and resolveSeriesId queries preferred library`() =
    runTest {
      val fallbackBook = Book(id = "b1", subtitle = null, series = "Saga #1", title = "One", author = null)
      coEvery { mediaChannel.fetchSeriesItems("lib-1", "s1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Error(OperationError.NetworkError)
      coEvery { catalogRepository.fetchSeriesBooks("s1") } returns listOf(fallbackBook)
      coEvery { catalogRepository.findSeriesIdByName("lib-1", "Saga") } returns "s1"

      val books = viewModel.seriesBooks(SeriesActionTarget(seriesId = "s1", seriesName = "Saga"))
      val resolvedId = viewModel.resolveSeriesId("Saga")

      assertEquals(listOf(fallbackBook), books)
      assertEquals("s1", resolvedId)
    }

  @Test
  fun `resolveSeriesId falls back to downloaded detailed_books when catalog_series misses`() =
    runTest {
      coEvery { catalogRepository.findSeriesIdByName("lib-1", "Nightside") } returns null
      coEvery { localCacheRepository.fetchDetailedItems(any(), 0) } returns
        OperationResult.Success(
          PagedItems(
            items =
              listOf(
                detailedItem("b1").copy(
                  series =
                    listOf(
                      BookSeries(serialNumber = "12", name = "Secret Histories", id = "ser-1"),
                      BookSeries(serialNumber = "13", name = "Nightside", id = "ser-nightside"),
                    ),
                ),
              ),
            currentPage = 0,
            totalItems = 1,
          ),
        )

      val resolvedId = viewModel.resolveSeriesId("Nightside")

      assertEquals("ser-nightside", resolvedId)
    }

  private fun detailedItem(id: String) =
    DetailedItem(
      id = id,
      title = "Title $id",
      subtitle = null,
      author = "Author",
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "lib-1",
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )
}
