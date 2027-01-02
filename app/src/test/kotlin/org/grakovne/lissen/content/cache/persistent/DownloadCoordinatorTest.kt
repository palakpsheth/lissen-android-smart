package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.dao.DownloadQueueDao
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadCoordinatorTest {
  private lateinit var fakeDao: StatefulFakeDownloadQueueDao
  private lateinit var queue: DownloadQueueRepository
  private lateinit var manager: ContentCachingManager
  private lateinit var mediaProvider: LissenMediaProvider
  private lateinit var channel: MediaChannel
  private lateinit var notificationService: ContentCachingNotificationService
  private lateinit var localCacheRepository: LocalCacheRepository
  private lateinit var context: Context
  private lateinit var coordinator: DownloadCoordinator

  @BeforeEach
  fun setUp() {
    fakeDao = StatefulFakeDownloadQueueDao()
    queue = DownloadQueueRepository(fakeDao)
    manager = mockk(relaxed = true)
    every { manager.outOfSpaceMessage() } returns "Not enough free space"
    mediaProvider = mockk(relaxed = true)
    channel = mockk(relaxed = true)
    notificationService = mockk(relaxed = true)
    localCacheRepository = mockk(relaxed = true)
    context = mockk(relaxed = true)

    every { mediaProvider.provideChannelFor(any()) } returns channel
    coEvery { mediaProvider.fetchBookFromServer(any(), any(), any()) } answers {
      val id = firstArg<String>()
      OperationResult.Success(detailedItem(id))
    }

    coordinator =
      DownloadCoordinator(
        queue = queue,
        manager = manager,
        mediaProvider = mediaProvider,
        progressBus = ContentCachingProgress(),
        registry = CachingSessionRegistry(),
        notificationService = notificationService,
        localCacheRepository = localCacheRepository,
        context = context,
      ).also {
        it.serviceStarter = { true }
        it.retryDelay = {}
      }
  }

  @AfterEach
  fun tearDown() =
    runBlocking {
      coordinator.stopAllAndJoin(suppressPersist = true)
    }

  @Test
  fun `single-flight runnerMutex prevents duplicate writer jobs when startQueued fires twice concurrently`() =
    runBlocking {
      queue.enqueueBook(
        itemId = "book-1",
        title = "Book 1",
        option = AllItemsDownloadOption,
        currentPosition = 0.0,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )

      val activeExecutions = AtomicInteger(0)
      val maxConcurrent = AtomicInteger(0)
      val totalExecutions = AtomicInteger(0)
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          val current = activeExecutions.incrementAndGet()
          maxConcurrent.updateAndGet { maxOf(it, current) }
          totalExecutions.incrementAndGet()
          emit(CacheState(CacheStatus.Caching, 0.25))
          started.complete(Unit)
          release.await()
          activeExecutions.decrementAndGet()
          emit(CacheState(CacheStatus.Completed, 1.0))
        }
      }

      coroutineScope {
        launch { coordinator.startQueued() }
        launch { coordinator.startQueued() }
      }

      withTimeout(2_000) { started.await() }
      delay(50)
      assertEquals(1, totalExecutions.get())
      assertEquals(1, maxConcurrent.get())

      release.complete(Unit)
      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }

      assertEquals(1, totalExecutions.get())
      assertEquals(CacheStatus.Completed, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `pause pauses only that book, not sibling series books, and cancels its active Call`() =
    runBlocking {
      queue.enqueueSeries(
        seriesId = "series-1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("book-1" to "Book 1", "book-2" to "Book 2"),
      )

      val activeCallBook1 = mockk<Call>(relaxed = true)
      val book1Started = CompletableDeferred<Unit>()
      val book2Completed = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        val onCall = arg<(Call) -> Unit>(5)
        flow {
          when (item.id) {
            "book-1" -> {
              onCall(activeCallBook1)
              emit(CacheState(CacheStatus.Caching, 0.4, bytesDone = 40, bytesTotal = 100))
              book1Started.complete(Unit)
              awaitCancellation()
            }

            "book-2" -> {
              emit(CacheState(CacheStatus.Caching, 0.5))
              emit(CacheState(CacheStatus.Completed, 1.0))
              book2Completed.complete(Unit)
            }
          }
        }
      }

      coordinator.startQueued()
      withTimeout(2_000) { book1Started.await() }

      coordinator.pause("book-1")

      verify { activeCallBook1.cancel() }
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)

      withTimeout(2_000) { book2Completed.await() }
      awaitCondition { queue.fetchById("book-2") == null }
      assertEquals(CacheStatus.Completed, coordinator.statuses.value["book-2"]?.status)
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `stop cancels and joins job before deleting partial files and queue row`() =
    runBlocking {
      val events = CopyOnWriteArrayList<String>()
      val started = CompletableDeferred<Unit>()
      val stillRunning = AtomicBoolean(false)

      every { manager.removePartialFiles("book-1") } answers {
        events += if (stillRunning.get()) "removePartial:whileRunning" else "removePartial:afterJoin"
      }

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          stillRunning.set(true)
          emit(CacheState(CacheStatus.Caching, 0.3))
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              delay(40)
              stillRunning.set(false)
              events += "jobFinished"
            }
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      coordinator.stop("book-1")

      assertEquals(listOf("jobFinished", "removePartial:afterJoin"), events)
      assertNull(queue.fetchById("book-1"))
      assertNull(coordinator.statuses.value["book-1"])
    }

  @Test
  fun `stopAllAndJoin with suppressPersist leaves zero rows after clear`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.2))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      coordinator.stopAllAndJoin(suppressPersist = true)
      queue.clearAll()
      coordinator.clear()

      assertTrue(queue.fetchAll().isEmpty())
      assertTrue(coordinator.statuses.value.isEmpty())
      assertFalse(coordinator.isTransferring())
    }

  @Test
  fun `isTransferring is false when all items are PAUSED`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.5, bytesDone = 50, bytesTotal = 100))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }
      assertTrue(coordinator.isTransferring())

      coordinator.pause("book-1")

      assertFalse(coordinator.isTransferring())
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `late emissions from a cancelled or paused job cannot overwrite PAUSED or IDLE`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val allowLateEmit = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.3))
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            allowLateEmit.await()
            emit(CacheState(CacheStatus.Error, message = "late error"))
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      val pauseJob = launch { coordinator.pause("book-1") }
      delay(20)
      allowLateEmit.complete(Unit)
      pauseJob.join()
      delay(30)

      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)

      // Now verify late emission on stop() cannot overwrite IDLE either:
      val started2 = CompletableDeferred<Unit>()
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.4))
          started2.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            emit(CacheState(CacheStatus.Error, message = "late error after stop"))
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-2", title = "Book 2", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started2.await() }
      coordinator.stop("book-2")

      assertNull(coordinator.statuses.value["book-2"])
      assertEquals(CacheStatus.Idle, coordinator.statusOf("book-2").status)
      assertNull(queue.fetchById("book-2"))
    }

  @Test
  fun `serviceStarter returning false never leaves statuses stuck in active Caching`() =
    runBlocking {
      coordinator.serviceStarter = { false }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "book-1",
          title = "Book 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )

      assertFalse(coordinator.isTransferring())
      assertFalse(coordinator.statusOf("book-1").status is CacheStatus.Caching)
      assertEquals(DownloadQueueState.QUEUED, queue.fetchById("book-1")?.state)

      coordinator.enqueueSeries(
        seriesId = "series-1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("book-2" to "Book 2", "book-3" to "Book 3"),
      )

      assertFalse(coordinator.isTransferring())
      assertFalse(coordinator.statusOf("book-2").status is CacheStatus.Caching)
      assertFalse(coordinator.statusOf("book-3").status is CacheStatus.Caching)

      coordinator.pause("book-1")
      assertEquals(CacheStatus.Paused, coordinator.statusOf("book-1").status)

      coordinator.resume("book-1")
      assertFalse(coordinator.isTransferring())
      assertEquals(CacheStatus.Paused, coordinator.statusOf("book-1").status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)
    }

  @Test
  fun `pause publishes Paused before cancelling job joins worker before writing PAUSED and removes activeCalls by identity`() =
    runBlocking {
      val firstStarted = CompletableDeferred<Unit>()
      val releaseFirstCleanup = CompletableDeferred<Unit>()
      val secondStarted = CompletableDeferred<Unit>()
      val firstCall = mockk<Call>(relaxed = true)
      val secondCall = mockk<Call>(relaxed = true)
      val events = CopyOnWriteArrayList<String>()
      val activeWriters = AtomicInteger(0)
      val maxConcurrentWriters = AtomicInteger(0)
      val invocation = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val onCall = arg<(Call) -> Unit>(5)
        val runNumber = invocation.incrementAndGet()
        flow {
          val writers = activeWriters.incrementAndGet()
          maxConcurrentWriters.updateAndGet { maxOf(it, writers) }
          if (runNumber == 1) {
            onCall(firstCall)
            emit(CacheState(CacheStatus.Caching, 0.25, bytesDone = 25, bytesTotal = 100))
            firstStarted.complete(Unit)
            try {
              awaitCancellation()
            } finally {
              val statusAtCancel = coordinator.statusOf("book-1").status
              events += "cancelObservedStatus:${statusAtCancel::class.simpleName}"
              withContext(NonCancellable) {
                releaseFirstCleanup.await()
                activeWriters.decrementAndGet()
                events += "firstWriterExited"
              }
            }
          } else {
            onCall(secondCall)
            emit(CacheState(CacheStatus.Caching, 0.5, bytesDone = 50, bytesTotal = 100))
            secondStarted.complete(Unit)
            try {
              awaitCancellation()
            } finally {
              activeWriters.decrementAndGet()
            }
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "book-1",
          title = "Book 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      withTimeout(2_000) { firstStarted.await() }

      val pauseCompleted = AtomicBoolean(false)
      val pauseJob =
        launch {
          coordinator.pause("book-1")
          pauseCompleted.set(true)
          events += "pauseReturned"
        }

      delay(40)
      // pause() must still be awaiting cancelAndJoin() while the first writer is cleaning up .part!
      assertFalse(pauseCompleted.get(), "pause() returned before the cancelled worker exited")

      releaseFirstCleanup.complete(Unit)
      withTimeout(2_000) { pauseJob.join() }

      assertEquals(
        listOf("cancelObservedStatus:Paused", "firstWriterExited", "pauseReturned"),
        events,
      )
      verify { firstCall.cancel() }

      // Immediate resume registers secondCall; first job completion must not have evicted secondCall.
      coordinator.resume("book-1")
      withTimeout(2_000) { secondStarted.await() }
      assertEquals(1, maxConcurrentWriters.get())

      coordinator.pause("book-1")
      verify { secondCall.cancel() }
    }

  @Test
  fun `77-book series sequential dispatch launches one book at a time and pauses remaining siblings on OutOfSpace`() =
    runBlocking {
      // Real-data provenance: user ABS library largest series has 77 books (29.51 GB total).
      val books = (1..77).map { idx -> "book-%02d".format(idx) to "Series Book $idx" }
      val activeSequential = AtomicInteger(0)
      val maxConcurrentSequential = AtomicInteger(0)
      val book1Started = CompletableDeferred<Unit>()
      val releaseBook1 = CompletableDeferred<Unit>()
      val book2Finished = CompletableDeferred<Unit>()
      val fetchedBooks = CopyOnWriteArrayList<String>()

      coEvery { mediaProvider.fetchBookFromServer(any(), any(), any()) } answers {
        val id = firstArg<String>()
        fetchedBooks += id
        OperationResult.Success(detailedItem(id))
      }

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          val concurrent = activeSequential.incrementAndGet()
          maxConcurrentSequential.updateAndGet { maxOf(it, concurrent) }
          try {
            when (item.id) {
              "book-01" -> {
                emit(CacheState(CacheStatus.Caching, progress = 0.5, bytesDone = 500, bytesTotal = 1_000))
                book1Started.complete(Unit)
                releaseBook1.await()
                emit(CacheState(CacheStatus.Completed, progress = 1.0, bytesDone = 1_000, bytesTotal = 1_000))
              }

              "book-02" -> {
                emit(CacheState(CacheStatus.Caching, progress = 0.1, bytesDone = 100, bytesTotal = 1_000))
                emit(CacheState(CacheStatus.Error, message = "Not enough free space"))
                book2Finished.complete(Unit)
              }

              else -> {
                emit(CacheState(CacheStatus.Completed, progress = 1.0))
              }
            }
          } finally {
            activeSequential.decrementAndGet()
          }
        }
      }

      coordinator.enqueueSeries(
        seriesId = "series-77",
        seriesTitle = "77 Book Epic",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = books,
      )

      withTimeout(2_000) { book1Started.await() }
      assertEquals(1, maxConcurrentSequential.get())
      assertEquals(CacheStatus.Caching, coordinator.statusOf("book-01").status)
      // Unstarted siblings must remain QUEUED (not active Caching in _statuses), keeping notification percent at 50% instead of 1%.
      assertFalse(coordinator.statusOf("book-02").status is CacheStatus.Caching)
      val formatter = DownloadNotificationFormatter()
      assertEquals(50, formatter.format(coordinator.notificationItems()).percent)

      releaseBook1.complete(Unit)
      withTimeout(2_000) { book2Finished.await() }
      awaitCondition { !coordinator.isTransferring() }

      assertEquals(1, maxConcurrentSequential.get())
      assertEquals(listOf("book-01", "book-02"), fetchedBooks)
      assertEquals(CacheStatus.Error, coordinator.statusOf("book-02").status)
      val remainingStates = (3..77).map { idx -> queue.fetchById("book-%02d".format(idx))?.state }
      assertTrue(remainingStates.all { it == DownloadQueueState.PAUSED })
    }

  @Test
  fun `handleServiceTimeout pauses active and queued items updates detached notification to Paused and stopAll cancels it`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.35, bytesDone = 350, bytesTotal = 1_000))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueSeries(
        seriesId = "series-1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("book-1" to "Book 1", "book-2" to "Book 2"),
      )
      withTimeout(2_000) { started.await() }

      coordinator.handleServiceTimeout().join()

      assertEquals(DownloadStoppingReason.TIMEOUT, coordinator.stoppingReason)
      assertFalse(coordinator.isTransferring())
      assertEquals(CacheStatus.Paused, coordinator.statusOf("book-1").status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-2")?.state)
      verify {
        notificationService.updateCachingNotification(
          match { items -> items.isNotEmpty() && items.all { it.second.status is CacheStatus.Paused } },
          force = true,
        )
      }

      coordinator.stopAll()
      verify { notificationService.cancel() }
    }

  @Test
  fun `removeSeries drops already-downloaded series books via LocalCacheRepository even when queue is empty`() =
    runBlocking {
      coEvery { localCacheRepository.fetchLibraries() } returns
        OperationResult.Success(listOf(Library(id = "lib-1", title = "Audiobooks", type = LibraryType.LIBRARY)))
      coEvery { localCacheRepository.fetchSeriesItems("lib-1", "series-1", includeFinished = true) } returns
        OperationResult.Success(
          listOf(
            Book(id = "cached-1", subtitle = null, series = "Saga #1", title = "Book 1", author = "Author"),
            Book(id = "cached-2", subtitle = null, series = "Saga #2", title = "Book 2", author = "Author"),
          ),
        )

      coordinator.removeSeries("series-1")

      coVerify { manager.dropCache("cached-1") }
      coVerify { manager.dropCache("cached-2") }
    }

  @Test
  fun `shared toCacheState preserves QUEUED progress reportError updates status and formatOperationError uses localized strings`() {
    val queuedItem =
      DownloadQueueItem(
        itemId = "book-q",
        title = "Queued Book",
        seriesId = "s1",
        seriesTitle = "Saga",
        option = AllItemsDownloadOption,
        currentPosition = 0.0,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        state = DownloadQueueState.QUEUED,
        sequential = true,
        bytesDone = 250L,
        bytesTotal = 1_000L,
        attempts = 0,
        lastError = null,
        enqueuedAt = 1L,
        updatedAt = 1L,
      )
    val mapped = queuedItem.toCacheState()
    assertEquals(CacheStatus.Caching, mapped.status)
    assertEquals(0.25, mapped.progress, 0.0001)

    coordinator.reportError("book-err", "Series returned no books")
    assertEquals(CacheState(CacheStatus.Error, message = "Series returned no books"), coordinator.statusOf("book-err"))

    assertEquals("Server error (502)", coordinator.formatOperationError(OperationError.HttpError(502)))
    every { context.getString(R.string.download_error_http, 502) } returns "Error del servidor (502)"
    assertEquals("Error del servidor (502)", coordinator.formatOperationError(OperationError.HttpError(502)))
  }

  @Test
  fun `resume resumeSeries and resumeAll clear pausedIds and populate queuedIds before serviceStarter and roll back on denial`() =
    runBlocking {
      queue.enqueueBook(
        itemId = "book-1",
        title = "Book 1",
        option = AllItemsDownloadOption,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )
      coordinator.pause("book-1")
      assertTrue(coordinator.isPaused("book-1"))
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("book-1"))

      var resumeObservedQueued = false
      var resumeObservedScheduled = false
      var resumeObservedPaused = true
      coordinator.serviceStarter = {
        resumeObservedQueued = coordinator.hasQueuedWork()
        resumeObservedScheduled = coordinator.isScheduled("book-1")
        resumeObservedPaused = coordinator.isPaused("book-1")
        false
      }

      coordinator.resume("book-1")

      assertTrue(resumeObservedQueued)
      assertTrue(resumeObservedScheduled)
      assertFalse(resumeObservedPaused)
      assertTrue(coordinator.isPaused("book-1"))
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("book-1"))
      assertEquals(CacheStatus.Paused, coordinator.statusOf("book-1").status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)

      queue.enqueueSeries(
        seriesId = "series-1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("s1-book-1" to "Saga 1", "s1-book-2" to "Saga 2"),
      )
      coordinator.pauseSeries("series-1")
      assertTrue(coordinator.isPaused("s1-book-1"))
      assertTrue(coordinator.isPaused("s1-book-2"))
      assertFalse(coordinator.hasQueuedWork())

      var seriesObservedQueued = false
      var seriesObservedScheduled = false
      var seriesObservedPaused = true
      coordinator.serviceStarter = {
        seriesObservedQueued = coordinator.hasQueuedWork()
        seriesObservedScheduled =
          coordinator.isScheduled("s1-book-1") && coordinator.isScheduled("s1-book-2")
        seriesObservedPaused =
          coordinator.isPaused("s1-book-1") || coordinator.isPaused("s1-book-2")
        false
      }

      coordinator.resumeSeries("series-1")

      assertTrue(seriesObservedQueued)
      assertTrue(seriesObservedScheduled)
      assertFalse(seriesObservedPaused)
      assertTrue(coordinator.isPaused("s1-book-1"))
      assertTrue(coordinator.isPaused("s1-book-2"))
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("s1-book-1"))
      assertFalse(coordinator.isScheduled("s1-book-2"))
      assertEquals(CacheStatus.Paused, coordinator.statusOf("s1-book-1").status)
      assertEquals(CacheStatus.Paused, coordinator.statusOf("s1-book-2").status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("s1-book-1")?.state)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("s1-book-2")?.state)

      var allObservedQueued = false
      var allObservedScheduled = false
      var allObservedPaused = true
      coordinator.serviceStarter = {
        allObservedQueued = coordinator.hasQueuedWork()
        allObservedScheduled =
          listOf("book-1", "s1-book-1", "s1-book-2").all(coordinator::isScheduled)
        allObservedPaused =
          listOf("book-1", "s1-book-1", "s1-book-2").any(coordinator::isPaused)
        false
      }

      coordinator.resumeAll()

      assertTrue(allObservedQueued)
      assertTrue(allObservedScheduled)
      assertFalse(allObservedPaused)
      assertTrue(listOf("book-1", "s1-book-1", "s1-book-2").all(coordinator::isPaused))
      assertFalse(coordinator.hasQueuedWork())
      assertTrue(listOf("book-1", "s1-book-1", "s1-book-2").none(coordinator::isScheduled))
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("s1-book-1")?.state)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("s1-book-2")?.state)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow { emit(CacheState(CacheStatus.Completed, progress = 1.0)) }
      }
      var allowedResumeObservedQueued = false
      coordinator.serviceStarter = {
        allowedResumeObservedQueued = coordinator.hasQueuedWork()
        true
      }
      coordinator.resumeAll()
      assertTrue(allowedResumeObservedQueued)
      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }
      assertEquals(CacheStatus.Completed, coordinator.statusOf("book-1").status)
      assertEquals(CacheStatus.Completed, coordinator.statusOf("s1-book-1").status)
      assertEquals(CacheStatus.Completed, coordinator.statusOf("s1-book-2").status)
    }

  @Test
  fun `retry and retryErrors preserve ERROR state in Room statuses and detached notification when serviceStarter returns false`() =
    runBlocking {
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          val msg = if (item.id == "err-1") "Disk I/O failure" else "Network timeout"
          emit(CacheState(CacheStatus.Error, message = msg))
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "err-1",
          title = "Error Book 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "err-2",
          title = "Error Book 2",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("err-1")?.state == DownloadQueueState.ERROR &&
          queue.fetchById("err-2")?.state == DownloadQueueState.ERROR
      }

      clearMocks(notificationService, answers = false)

      var retryObservedQueued = false
      var retryObservedScheduled = false
      coordinator.serviceStarter = {
        retryObservedQueued = coordinator.hasQueuedWork()
        retryObservedScheduled = coordinator.isScheduled("err-1")
        false
      }

      coordinator.retry("err-1")

      assertTrue(retryObservedQueued)
      assertTrue(retryObservedScheduled)
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("err-1"))
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-1")?.state)
      assertEquals("Disk I/O failure", queue.fetchById("err-1")?.lastError)
      assertEquals(CacheStatus.Error, coordinator.statusOf("err-1").status)
      assertEquals("Disk I/O failure", coordinator.statusOf("err-1").message)
      verify(exactly = 0) { notificationService.cancel() }
      verify {
        notificationService.updateCachingNotification(
          match { items -> items.any { it.first.id == "err-1" && it.second.status == CacheStatus.Error } },
          force = true,
        )
      }

      clearMocks(notificationService, answers = false)

      var retryErrorsObservedQueued = false
      var retryErrorsObservedScheduled = false
      coordinator.serviceStarter = {
        retryErrorsObservedQueued = coordinator.hasQueuedWork()
        retryErrorsObservedScheduled =
          coordinator.isScheduled("err-1") && coordinator.isScheduled("err-2")
        false
      }

      coordinator.retryErrors()

      assertTrue(retryErrorsObservedQueued)
      assertTrue(retryErrorsObservedScheduled)
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("err-1"))
      assertFalse(coordinator.isScheduled("err-2"))
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-1")?.state)
      assertEquals("Disk I/O failure", queue.fetchById("err-1")?.lastError)
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-2")?.state)
      assertEquals("Network timeout", queue.fetchById("err-2")?.lastError)
      assertEquals(CacheStatus.Error, coordinator.statusOf("err-1").status)
      assertEquals(CacheStatus.Error, coordinator.statusOf("err-2").status)
      verify(exactly = 0) { notificationService.cancel() }
      verify {
        notificationService.updateCachingNotification(
          match { items ->
            items.map { it.first.id }.containsAll(listOf("err-1", "err-2")) &&
              items.all { it.second.status == CacheStatus.Error }
          },
          force = true,
        )
      }

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow { emit(CacheState(CacheStatus.Completed, progress = 1.0)) }
      }
      coordinator.serviceStarter = { true }
      coordinator.retryErrors()
      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }
      assertEquals(CacheStatus.Completed, coordinator.statusOf("err-1").status)
      assertEquals(CacheStatus.Completed, coordinator.statusOf("err-2").status)
    }

  @Test
  fun `enqueueBook and enqueueSeries remove added IDs from queuedIds when serviceStarter returns false`() =
    runBlocking {
      var bookObservedQueued = false
      var bookObservedScheduled = false
      coordinator.serviceStarter = {
        bookObservedQueued = coordinator.hasQueuedWork()
        bookObservedScheduled = coordinator.isScheduled("book-1")
        false
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "book-1",
          title = "Book 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )

      assertTrue(bookObservedQueued)
      assertTrue(bookObservedScheduled)
      assertFalse(coordinator.isScheduled("book-1"))
      assertFalse(coordinator.hasQueuedWork())
      assertEquals(DownloadQueueState.QUEUED, queue.fetchById("book-1")?.state)

      var seriesObservedQueued = false
      var seriesObservedScheduled = false
      coordinator.serviceStarter = {
        seriesObservedQueued = coordinator.hasQueuedWork()
        seriesObservedScheduled =
          coordinator.isScheduled("book-1") && coordinator.isScheduled("book-2")
        false
      }

      val deniedEnqueue =
        coordinator.enqueueSeries(
          seriesId = "series-1",
          seriesTitle = "Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          books = listOf("book-1" to "Book 1", "book-2" to "Book 2"),
        )

      assertEquals(2, deniedEnqueue.size)
      assertTrue(seriesObservedQueued)
      assertTrue(seriesObservedScheduled)
      assertFalse(coordinator.isScheduled("book-1"))
      assertFalse(coordinator.isScheduled("book-2"))
      assertFalse(coordinator.hasQueuedWork())

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow { emit(CacheState(CacheStatus.Completed, progress = 1.0)) }
      }
      coordinator.serviceStarter = { true }

      val allowedEnqueue =
        coordinator.enqueueSeries(
          seriesId = "series-1",
          seriesTitle = "Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          books = listOf("book-1" to "Book 1", "book-2" to "Book 2"),
        )

      assertEquals(2, allowedEnqueue.size)
      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }
      assertEquals(CacheStatus.Completed, coordinator.statusOf("book-1").status)
      assertEquals(CacheStatus.Completed, coordinator.statusOf("book-2").status)
      coVerify { mediaProvider.fetchBookFromServer("book-1", LibraryType.LIBRARY, preserveLocalFileIds = true) }
      coVerify { mediaProvider.fetchBookFromServer("book-2", LibraryType.LIBRARY, preserveLocalFileIds = true) }
    }

  @Test
  fun `dispatchQueuedItems does not leave zombie queuedIds when worker errors while a second dispatch holds a stale ACTIVE snapshot`() =
    runBlocking {
      val workerStarted = CompletableDeferred<Unit>()
      val emitError = CompletableDeferred<Unit>()
      val finishWorker = CompletableDeferred<Unit>()
      val secondDispatchFetched = CompletableDeferred<Unit>()
      val releaseSecondDispatch = CompletableDeferred<Unit>()
      val executions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          executions.incrementAndGet()
          emit(CacheState(CacheStatus.Caching, progress = 0.2))
          workerStarted.complete(Unit)
          emitError.await()
          emit(CacheState(CacheStatus.Error, message = "Disk I/O failure"))
          // Deterministically widen the brief post-Error-write, pre-invokeOnCompletion window.
          finishWorker.await()
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "book-1",
          title = "Book 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      withTimeout(2_000) { workerStarted.await() }

      fakeDao.onFetchAll = {
        fakeDao.onFetchAll = null
        secondDispatchFetched.complete(Unit)
        releaseSecondDispatch.await()
      }

      val secondDispatch = coordinator.startQueued()
      withTimeout(2_000) { secondDispatchFetched.await() }

      emitError.complete(Unit)
      // Worker's terminal ERROR transition must wait on runnerMutex until secondDispatch releases it.
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("book-1")?.state)
      releaseSecondDispatch.complete(Unit)
      withTimeout(2_000) { secondDispatch.join() }
      finishWorker.complete(Unit)

      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("book-1")?.state == DownloadQueueState.ERROR
      }
      assertEquals(1, executions.get())
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("book-1"))
      assertEquals(CacheStatus.Error, coordinator.statusOf("book-1").status)
    }

  @Test
  fun `dispatchQueuedItems does not relaunch errored item from a stale ACTIVE snapshot`() =
    runBlocking {
      val errStarted = CompletableDeferred<Unit>()
      val emitErr = CompletableDeferred<Unit>()
      val errSecondFetched = CompletableDeferred<Unit>()
      val releaseErrSecond = CompletableDeferred<Unit>()
      val errExecutions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          errExecutions.incrementAndGet()
          emit(CacheState(CacheStatus.Caching, progress = 0.2))
          errStarted.complete(Unit)
          emitErr.await()
          emit(CacheState(CacheStatus.Error, message = "Disk I/O failure"))
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "err-race",
          title = "Error Race",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      withTimeout(2_000) { errStarted.await() }

      fakeDao.onFetchAll = {
        fakeDao.onFetchAll = null
        errSecondFetched.complete(Unit)
        releaseErrSecond.await()
      }

      val errSecondDispatch = coordinator.startQueued()
      withTimeout(2_000) { errSecondFetched.await() }

      emitErr.complete(Unit)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("err-race")?.state)
      releaseErrSecond.complete(Unit)
      withTimeout(2_000) { errSecondDispatch.join() }

      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("err-race")?.state == DownloadQueueState.ERROR
      }
      assertEquals(1, errExecutions.get())
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("err-race"))
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-race")?.state)
      assertEquals(CacheStatus.Error, coordinator.statusOf("err-race").status)
    }

  @Test
  fun `dispatchQueuedItems does not relaunch completed item from a stale ACTIVE snapshot`() =
    runBlocking {
      val doneStarted = CompletableDeferred<Unit>()
      val emitDone = CompletableDeferred<Unit>()
      val doneSecondFetched = CompletableDeferred<Unit>()
      val releaseDoneSecond = CompletableDeferred<Unit>()
      val doneExecutions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          doneExecutions.incrementAndGet()
          emit(CacheState(CacheStatus.Caching, progress = 0.5))
          doneStarted.complete(Unit)
          emitDone.await()
          emit(CacheState(CacheStatus.Completed, progress = 1.0))
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "done-race",
          title = "Done Race",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      withTimeout(2_000) { doneStarted.await() }

      fakeDao.onFetchAll = {
        fakeDao.onFetchAll = null
        doneSecondFetched.complete(Unit)
        releaseDoneSecond.await()
      }

      val doneSecondDispatch = coordinator.startQueued()
      withTimeout(2_000) { doneSecondFetched.await() }

      emitDone.complete(Unit)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("done-race")?.state)
      releaseDoneSecond.complete(Unit)
      withTimeout(2_000) { doneSecondDispatch.join() }

      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("done-race") == null
      }
      assertEquals(1, doneExecutions.get())
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("done-race"))
      assertNull(queue.fetchById("done-race"))
      assertEquals(CacheStatus.Completed, coordinator.statusOf("done-race").status)
    }

  @Test
  fun `two-item retry preserves clean queuedIds when sibling errors while second dispatch holds stale ACTIVE snapshot`() =
    runBlocking {
      val err1Started = CompletableDeferred<Unit>()
      val err2Started = CompletableDeferred<Unit>()
      val releaseErrors = CompletableDeferred<Unit>()
      val secondDispatchFetched = CompletableDeferred<Unit>()
      val releaseSecondDispatch = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.2))
          if (item.id == "err-1") err1Started.complete(Unit) else err2Started.complete(Unit)
          releaseErrors.await()
          emit(CacheState(CacheStatus.Error, message = if (item.id == "err-1") "Disk I/O failure" else "Network timeout"))
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "err-1", title = "Error 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      coordinator.enqueueBook(
        BookActionTarget(bookId = "err-2", title = "Error 2", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) {
        err1Started.await()
        err2Started.await()
      }

      fakeDao.onFetchAll = {
        fakeDao.onFetchAll = null
        secondDispatchFetched.complete(Unit)
        releaseSecondDispatch.await()
      }

      val secondDispatch = coordinator.startQueued()
      withTimeout(2_000) { secondDispatchFetched.await() }

      releaseErrors.complete(Unit)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("err-1")?.state)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("err-2")?.state)
      releaseSecondDispatch.complete(Unit)
      withTimeout(2_000) { secondDispatch.join() }

      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("err-1")?.state == DownloadQueueState.ERROR &&
          queue.fetchById("err-2")?.state == DownloadQueueState.ERROR
      }

      coordinator.serviceStarter = { false }
      coordinator.retry("err-1")
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("err-1"))
      assertFalse(coordinator.isScheduled("err-2"))
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-1")?.state)
      assertEquals(DownloadQueueState.ERROR, queue.fetchById("err-2")?.state)
    }

  @Test
  fun `stop mid-cleanup protects stoppingTokens against dispatch sync pause resume and retry without poisoning subsequent enqueue`() =
    runBlocking {
      val workerStarted = CompletableDeferred<Unit>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val executions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val run = executions.incrementAndGet()
        flow {
          if (run == 1) {
            emit(CacheState(CacheStatus.Caching, progress = 0.3))
            workerStarted.complete(Unit)
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupEntered.complete(Unit)
                releaseCleanup.await()
              }
            }
          } else {
            emit(CacheState(CacheStatus.Completed, progress = 1.0))
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "b1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { workerStarted.await() }

      val stopJob = launch { coordinator.stop("b1") }
      withTimeout(2_000) { cleanupEntered.await() }

      // All concurrent operations must respect stoppingTokens without deadlocking or poisoning cleanup.
      withTimeout(2_000) {
        coordinator.startQueued().join()
        coordinator.syncStatusesFromQueue()
        coordinator.pause("b1")
        coordinator.resume("b1")
        coordinator.retry("b1")
      }
      assertFalse(coordinator.isScheduled("b1"))
      assertFalse(coordinator.hasQueuedWork())

      releaseCleanup.complete(Unit)
      withTimeout(2_000) { stopJob.join() }

      assertEquals(1, executions.get())
      assertNull(queue.fetchById("b1"))
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("b1"))
      assertEquals(CacheStatus.Idle, coordinator.statusOf("b1").status)

      // Confirm stoppingTokens was cleared so a subsequent enqueue succeeds and completes.
      coordinator.enqueueBook(
        BookActionTarget(bookId = "b1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      awaitCondition { !coordinator.isTransferring() && queue.fetchById("b1") == null }
      assertEquals(2, executions.get())
      assertEquals(CacheStatus.Completed, coordinator.statusOf("b1").status)
    }

  @Test
  fun `pause mid-cleanup with concurrent resume keeps drainingJobs single-writer and ignores stale pauseGen`() =
    runBlocking {
      val run1Started = CompletableDeferred<Unit>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val activeWriters = AtomicInteger(0)
      val maxConcurrentWriters = AtomicInteger(0)
      val executions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val run = executions.incrementAndGet()
        flow {
          val writers = activeWriters.incrementAndGet()
          maxConcurrentWriters.updateAndGet { maxOf(it, writers) }
          try {
            if (run == 1) {
              emit(CacheState(CacheStatus.Caching, progress = 0.25, bytesDone = 25, bytesTotal = 100))
              run1Started.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  cleanupEntered.complete(Unit)
                  releaseCleanup.await()
                }
              }
            } else {
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          } finally {
            activeWriters.decrementAndGet()
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "b1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { run1Started.await() }

      val pauseJob = launch { coordinator.pause("b1") }
      withTimeout(2_000) { cleanupEntered.await() }

      coordinator.resume("b1")
      coordinator.startQueued().join()
      assertEquals(1, executions.get(), "Second writer started while draining job was still cleaning up")

      releaseCleanup.complete(Unit)
      withTimeout(2_000) { pauseJob.join() }

      awaitCondition { !coordinator.isTransferring() && queue.fetchById("b1") == null }
      assertEquals(1, maxConcurrentWriters.get())
      assertEquals(2, executions.get())
      assertEquals(CacheStatus.Completed, coordinator.statusOf("b1").status)
    }

  @Test
  fun `stop mid-cleanup with concurrent enqueueSeries keeps re-enqueued book alive without removing its partial files`() =
    runBlocking {
      val run1Started = CompletableDeferred<Unit>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val activeWriters = AtomicInteger(0)
      val maxConcurrentWriters = AtomicInteger(0)
      val executions = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val run = executions.incrementAndGet()
        flow {
          val writers = activeWriters.incrementAndGet()
          maxConcurrentWriters.updateAndGet { maxOf(it, writers) }
          try {
            if (run == 1) {
              emit(CacheState(CacheStatus.Caching, progress = 0.2))
              run1Started.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  cleanupEntered.complete(Unit)
                  releaseCleanup.await()
                }
              }
            } else {
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          } finally {
            activeWriters.decrementAndGet()
          }
        }
      }

      coordinator.enqueueSeries(
        seriesId = "s1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("b1" to "Book 1"),
      )
      withTimeout(2_000) { run1Started.await() }

      val stopJob = launch { coordinator.stop("b1") }
      withTimeout(2_000) { cleanupEntered.await() }

      val added =
        coordinator.enqueueSeries(
          seriesId = "s1",
          seriesTitle = "Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          books = listOf("b1" to "Book 1"),
        )
      assertEquals(1, added.size)
      coordinator.startQueued().join()
      assertEquals(1, executions.get(), "Re-enqueued writer started while draining job was still cleaning up")

      releaseCleanup.complete(Unit)
      withTimeout(2_000) { stopJob.join() }

      awaitCondition { !coordinator.isTransferring() && queue.fetchById("b1") == null }
      verify(exactly = 0) { manager.removePartialFiles("b1") }
      assertEquals(1, maxConcurrentWriters.get())
      assertEquals(2, executions.get())
      assertEquals(CacheStatus.Completed, coordinator.statusOf("b1").status)
    }

  @Test
  fun `stopSeries and stopAll preserve books enqueued concurrently mid-cleanup`() =
    runBlocking {
      val s1Started = CompletableDeferred<Unit>()
      val s1CleanupEntered = CompletableDeferred<Unit>()
      val s1ReleaseCleanup = CompletableDeferred<Unit>()
      val s1b2Started = CompletableDeferred<Unit>()
      val releaseAllNew = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          when (item.id) {
            "s1-b1" -> {
              emit(CacheState(CacheStatus.Caching, progress = 0.2))
              s1Started.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  s1CleanupEntered.complete(Unit)
                  s1ReleaseCleanup.await()
                }
              }
            }

            "s1-b2" -> {
              emit(CacheState(CacheStatus.Caching, progress = 0.4))
              s1b2Started.complete(Unit)
              releaseAllNew.await()
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "s1-b1",
          title = "Saga 1",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          seriesId = "s1",
          seriesName = "Saga",
        ),
      )
      withTimeout(2_000) { s1Started.await() }

      val stopSeriesJob = launch { coordinator.stopSeries("s1") }
      withTimeout(2_000) { s1CleanupEntered.await() }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "s1-b2",
          title = "Saga 2",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          seriesId = "s1",
          seriesName = "Saga",
        ),
      )
      withTimeout(2_000) { s1b2Started.await() }

      s1ReleaseCleanup.complete(Unit)
      withTimeout(2_000) { stopSeriesJob.join() }

      assertNull(queue.fetchById("s1-b1"))
      assertEquals(CacheStatus.Idle, coordinator.statusOf("s1-b1").status)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("s1-b2")?.state)
      assertEquals(CacheStatus.Caching, coordinator.statusOf("s1-b2").status)

      val allStarted = CompletableDeferred<Unit>()
      val allCleanupEntered = CompletableDeferred<Unit>()
      val allReleaseCleanup = CompletableDeferred<Unit>()
      val allNewStarted = CompletableDeferred<Unit>()
      val allNewRelease = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          when (item.id) {
            "all-b1" -> {
              emit(CacheState(CacheStatus.Caching, progress = 0.2))
              allStarted.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  allCleanupEntered.complete(Unit)
                  allReleaseCleanup.await()
                }
              }
            }

            "all-b2" -> {
              emit(CacheState(CacheStatus.Caching, progress = 0.5))
              allNewStarted.complete(Unit)
              allNewRelease.await()
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          }
        }
      }

      releaseAllNew.complete(Unit)
      awaitCondition { queue.fetchById("s1-b2") == null }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "all-b1", title = "All 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { allStarted.await() }

      val stopAllJob = launch { coordinator.stopAll() }
      withTimeout(2_000) { allCleanupEntered.await() }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "all-b2", title = "All 2", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { allNewStarted.await() }

      allReleaseCleanup.complete(Unit)
      withTimeout(2_000) { stopAllJob.join() }

      assertNull(queue.fetchById("all-b1"))
      assertEquals(CacheStatus.Idle, coordinator.statusOf("all-b1").status)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("all-b2")?.state)
      assertEquals(CacheStatus.Caching, coordinator.statusOf("all-b2").status)

      allNewRelease.complete(Unit)
      awaitCondition { !coordinator.isTransferring() && queue.fetchById("all-b2") == null }
    }

  @Test
  fun `pauseSeries and pauseAll do not overwrite concurrently resumed book back to PAUSED`() =
    runBlocking {
      suspend fun verifyBatchPausePreservesResume(
        itemId: String,
        invokeBatchPause: suspend () -> Unit,
      ) {
        val run1Started = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val run2Started = CompletableDeferred<Unit>()
        val releaseRun2 = CompletableDeferred<Unit>()
        val executions = AtomicInteger(0)

        every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
          val run = executions.incrementAndGet()
          flow {
            if (run == 1) {
              emit(CacheState(CacheStatus.Caching, progress = 0.2))
              run1Started.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  cleanupEntered.complete(Unit)
                  releaseCleanup.await()
                }
              }
            } else {
              emit(CacheState(CacheStatus.Caching, progress = 0.6))
              run2Started.complete(Unit)
              releaseRun2.await()
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          }
        }

        coordinator.enqueueBook(
          BookActionTarget(
            bookId = itemId,
            title = "Book $itemId",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            seriesId = "ps1",
            seriesName = "PauseSaga",
          ),
        )
        withTimeout(2_000) { run1Started.await() }

        val pauseJob = launch { invokeBatchPause() }
        withTimeout(2_000) { cleanupEntered.await() }

        coordinator.resume(itemId)
        releaseCleanup.complete(Unit)
        withTimeout(2_000) {
          pauseJob.join()
          run2Started.await()
        }

        assertEquals(CacheStatus.Caching, coordinator.statusOf(itemId).status)
        assertTrue(queue.fetchById(itemId)?.state != DownloadQueueState.PAUSED)

        releaseRun2.complete(Unit)
        awaitCondition { !coordinator.isTransferring() && queue.fetchById(itemId) == null }
      }

      verifyBatchPausePreservesResume("ps-b1") { coordinator.pauseSeries("ps1") }
      verifyBatchPausePreservesResume("pa-b1") { coordinator.pauseAll() }
    }

  @Test
  fun `cancelled stop still completes NonCancellable teardown and removes queue row`() =
    runBlocking {
      val workerStarted = CompletableDeferred<Unit>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.3))
          workerStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              cleanupEntered.complete(Unit)
              releaseCleanup.await()
            }
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "cancel-stop", title = "Cancel Stop", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { workerStarted.await() }

      val stopJob = launch { coordinator.stop("cancel-stop") }
      withTimeout(2_000) { cleanupEntered.await() }

      stopJob.cancel()
      releaseCleanup.complete(Unit)
      withTimeout(2_000) { stopJob.join() }

      verify(exactly = 1) { manager.removePartialFiles("cancel-stop") }
      assertNull(queue.fetchById("cancel-stop"))
      assertFalse(coordinator.hasQueuedWork())
      assertEquals(CacheStatus.Idle, coordinator.statusOf("cancel-stop").status)
    }

  @Test
  fun `dispatchQueuedItems respects TIMEOUT stoppingReason and fetchBookWithRetry terminal error serializes under runnerMutex`() =
    runBlocking {
      val executions = AtomicInteger(0)
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          executions.incrementAndGet()
          emit(CacheState(CacheStatus.Completed, progress = 1.0))
        }
      }

      coordinator.handleServiceTimeout().join()
      assertEquals(DownloadStoppingReason.TIMEOUT, coordinator.stoppingReason)
      queue.enqueueBook(
        itemId = "timeout-book",
        title = "Timeout Book",
        option = AllItemsDownloadOption,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )
      coordinator.startQueued().join()
      assertEquals(DownloadStoppingReason.TIMEOUT, coordinator.stoppingReason)
      assertEquals(0, executions.get())

      coordinator.clear()

      val fetchStarted = CompletableDeferred<Unit>()
      val releaseFetch = CompletableDeferred<Unit>()
      val secondDispatchFetched = CompletableDeferred<Unit>()
      val releaseSecondDispatch = CompletableDeferred<Unit>()

      coEvery { mediaProvider.fetchBookFromServer("fetch-err", any(), any()) } coAnswers {
        fetchStarted.complete(Unit)
        releaseFetch.await()
        OperationResult.Error(OperationError.NotFoundError)
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "fetch-err", title = "Fetch Error", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { fetchStarted.await() }

      fakeDao.onFetchAll = {
        fakeDao.onFetchAll = null
        secondDispatchFetched.complete(Unit)
        releaseSecondDispatch.await()
      }

      val secondDispatch = coordinator.startQueued()
      withTimeout(2_000) { secondDispatchFetched.await() }

      releaseFetch.complete(Unit)
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("fetch-err")?.state)
      releaseSecondDispatch.complete(Unit)
      withTimeout(2_000) { secondDispatch.join() }

      awaitCondition {
        !coordinator.isTransferring() &&
          queue.fetchById("fetch-err")?.state == DownloadQueueState.ERROR
      }
      assertFalse(coordinator.hasQueuedWork())
      assertFalse(coordinator.isScheduled("fetch-err"))
      assertEquals(CacheStatus.Error, coordinator.statusOf("fetch-err").status)
    }

  @Test
  fun `dispatchQueuedItems holds back sequential sibling while resumed first book is still draining`() =
    runBlocking {
      val b1Run1Started = CompletableDeferred<Unit>()
      val b1CleanupEntered = CompletableDeferred<Unit>()
      val b1ReleaseCleanup = CompletableDeferred<Unit>()
      val executionOrder = CopyOnWriteArrayList<String>()
      val b1Runs = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        flow {
          if (item.id == "seq-1") {
            val run = b1Runs.incrementAndGet()
            if (run == 1) {
              emit(CacheState(CacheStatus.Caching, progress = 0.2))
              b1Run1Started.complete(Unit)
              try {
                awaitCancellation()
              } finally {
                withContext(NonCancellable) {
                  b1CleanupEntered.complete(Unit)
                  b1ReleaseCleanup.await()
                }
              }
            } else {
              executionOrder += "seq-1"
              emit(CacheState(CacheStatus.Completed, progress = 1.0))
            }
          } else {
            executionOrder += item.id
            emit(CacheState(CacheStatus.Completed, progress = 1.0))
          }
        }
      }

      coordinator.enqueueSeries(
        seriesId = "seq-drain",
        seriesTitle = "Seq Drain",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("seq-1" to "Book 1", "seq-2" to "Book 2"),
      )
      withTimeout(2_000) { b1Run1Started.await() }

      val pauseJob = launch { coordinator.pause("seq-1") }
      withTimeout(2_000) { b1CleanupEntered.await() }

      coordinator.resume("seq-1")
      coordinator.startQueued().join()
      assertEquals(emptyList<String>(), executionOrder, "seq-2 started while sequential seq-1 was still draining")

      b1ReleaseCleanup.complete(Unit)
      withTimeout(2_000) { pauseJob.join() }

      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }
      assertEquals(listOf("seq-1", "seq-2"), executionOrder)
    }

  private suspend fun awaitCondition(predicate: suspend () -> Boolean) {
    withTimeout(2_000) {
      while (!predicate()) {
        delay(15)
      }
    }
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
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )
}

private class StatefulFakeDownloadQueueDao : DownloadQueueDao {
  private val rows = MutableStateFlow<LinkedHashMap<String, DownloadQueueEntity>>(linkedMapOf())

  @Volatile
  var onFetchAll: (suspend () -> Unit)? = null

  private fun ordered(map: Map<String, DownloadQueueEntity>): List<DownloadQueueEntity> =
    map.values.sortedWith(compareBy<DownloadQueueEntity> { it.enqueuedAt }.thenBy { it.itemId })

  override fun observeAll(): Flow<List<DownloadQueueEntity>> = rows.map(::ordered)

  override fun observeById(itemId: String): Flow<DownloadQueueEntity?> = rows.map { it[itemId] }

  override suspend fun fetchAll(): List<DownloadQueueEntity> {
    val snapshot = ordered(rows.value)
    onFetchAll?.invoke()
    return snapshot
  }

  override suspend fun fetchById(itemId: String): DownloadQueueEntity? = rows.value[itemId]

  override suspend fun fetchBySeries(seriesId: String): List<DownloadQueueEntity> = ordered(rows.value).filter { it.seriesId == seriesId }

  override suspend fun upsert(entity: DownloadQueueEntity) {
    rows.update { current ->
      LinkedHashMap(current).apply { put(entity.itemId, entity) }
    }
  }

  override suspend fun updateState(
    itemId: String,
    state: String,
    bytesDone: Long,
    bytesTotal: Long,
    attempts: Int,
    lastError: String?,
    updatedAt: Long,
  ): Int {
    var count = 0
    rows.update { current ->
      val existing = current[itemId] ?: return@update current
      count = 1
      LinkedHashMap(current).apply {
        put(
          itemId,
          existing.copy(
            state = state,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            attempts = attempts,
            lastError = lastError,
            updatedAt = updatedAt,
          ),
        )
      }
    }
    return count
  }

  override suspend fun delete(itemId: String): Int {
    var removed = 0
    rows.update { current ->
      if (!current.containsKey(itemId)) return@update current
      removed = 1
      LinkedHashMap(current).apply { remove(itemId) }
    }
    return removed
  }

  override suspend fun deleteBySeries(seriesId: String): Int {
    var removed = 0
    rows.update { current ->
      val next = LinkedHashMap<String, DownloadQueueEntity>()
      for ((k, v) in current) {
        if (v.seriesId == seriesId) removed++ else next[k] = v
      }
      next
    }
    return removed
  }

  override suspend fun deleteAll(): Int {
    val size = rows.value.size
    rows.value = linkedMapOf()
    return size
  }
}
