package org.grakovne.lissen.content.cache.temporary

import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfChannelProvider
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ProgressVersionTracker
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.FinishedMarkSyncState.PENDING_CREATE
import org.grakovne.lissen.domain.FinishedMarkSyncState.PENDING_DELETE
import org.grakovne.lissen.domain.FinishedMarkSyncState.SYNCED
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** Against a server that drops the mark on every position change, as Audiobookshelf does. */
class CachedFinishedMarkProviderTest {
  private val channel = mockk<MediaChannel>()
  private val channelProvider = mockk<AudiobookshelfChannelProvider>()
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxUnitFun = true)
  private val refreshScope = RefreshScope()
  private val conditionalCache = mockk<ConditionalCache>(relaxed = true)
  private val apiHttpCache = mockk<ApiHttpCache>(relaxed = true)
  private val progressChangeNotifier = spyk(ProgressChangeNotifier())
  private val outboxGate = OutboxGate()
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val progressVersionTracker = spyk(ProgressVersionTracker())

  private val marks = mutableMapOf<String, FinishedMark>()

  private var networkAvailable = true
  private var online = true
  private var serverFinished = false
  private var serverPosition = 0.0
  private var serverUpdate = 1L
  private val finishDates = mutableListOf<Long>()

  /** Moves on with every tap. */
  private var now = 1_000L

  private val item = podcast(id = BOOK).copy(libraryType = LibraryType.LIBRARY)

  private lateinit var provider: CachedFinishedMarkProvider

  @BeforeEach
  fun setUp() {
    every { channelProvider.provideMediaChannel(LibraryType.LIBRARY) } returns channel
    every { networkService.isNetworkAvailable() } answers { networkAvailable }

    coEvery { channel.createFinishedMark(any(), any()) } answers {
      respond {
        serverFinished = true
        finishDates += secondArg<Long>()
      }
    }
    coEvery { channel.dropFinishedMark(any(), any(), any()) } answers {
      respond {
        serverFinished = false
        serverPosition = secondArg()
      }
    }
    coEvery { channel.fetchProgress(any()) } answers { respond { MediaProgress(serverPosition, serverFinished, serverUpdate) } }

    coEvery { localCacheRepository.hasOfflineSessions(any()) } returns false
    coEvery { localCacheRepository.hasPendingProgressAction(any()) } returns false
    coEvery { localCacheRepository.fetchFinishedMark(any()) } answers { marks[firstArg()] }
    coEvery { localCacheRepository.fetchPendingFinishedMarks() } answers
      { marks.values.filter { it.syncState != SYNCED }.map { it.libraryItemId } }
    coEvery { localCacheRepository.fetchPlayingItemProgress(any()) } returns MediaProgress(42.0, false, 1L)
    coEvery { localCacheRepository.setFinished(any(), any(), any()) } answers {
      mark(if (secondArg()) PENDING_CREATE else PENDING_DELETE, markedAt = now++)
    }
    coEvery { localCacheRepository.updateFinishedMark(any(), any(), any(), any()) } answers {
      val stored = marks[firstArg()]
      val expected = stored?.syncState == secondArg<FinishedMarkSyncState>() && arg<Long?>(3) in listOf(null, stored.markedAt)
      if (stored != null && expected) mark(thirdArg(), stored.markedAt)
      expected
    }
    coEvery { localCacheRepository.dropFinishedMark(any(), any(), any()) } answers {
      val stored = marks[firstArg()]
      val expectedMark = arg<Long?>(2)
      (stored?.syncState == secondArg<FinishedMarkSyncState>() && expectedMark in listOf(null, stored.markedAt))
        .also { if (it) marks.remove(firstArg()) }
    }

    provider =
      CachedFinishedMarkProvider(
        channelProvider = channelProvider,
        localCacheRepository = localCacheRepository,
        refreshScope = refreshScope,
        conditionalCache = conditionalCache,
        apiHttpCache = apiHttpCache,
        progressChangeNotifier = progressChangeNotifier,
        outboxGate = outboxGate,
        networkService = networkService,
        progressVersionTracker = progressVersionTracker,
      )
  }

  @AfterEach
  fun tearDown() {
    runBlocking { provider.cancelPendingAndReset() }
  }

  @Nested
  inner class SetFinished {
    @Test
    fun `a mark reaches the server`() =
      runBlocking {
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()

        assertTrue(serverFinished)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }

    @Test
    fun `a dropped mark leaves the server with the local position`() =
      runBlocking {
        serverFinished = true

        provider.setFinished(item, finished = false, totalPosition = 42.0)
        provider.uploadPending()

        assertFalse(serverFinished)
        assertEquals(42.0, serverPosition)
        assertNull(marks[BOOK])
      }

    @Test
    fun `a dropped mark brings its own position when the local progress is gone`() =
      runBlocking {
        coEvery { localCacheRepository.fetchPlayingItemProgress(BOOK) } returns null
        mark(PENDING_DELETE)

        provider.uploadPending()

        assertEquals(17.0, serverPosition)
      }

    @Test
    fun `a mark dropped here offline does not rewind a book listened to elsewhere since`() =
      runBlocking {
        mark(PENDING_DELETE)
        serverPosition = 500.0
        serverUpdate = 2L

        provider.uploadPending()

        assertEquals(500.0, serverPosition)
        assertNull(marks[BOOK])
        coVerify(exactly = 1) { localCacheRepository.adoptProgress(BOOK, MediaProgress(500.0, false, 2L)) }
      }

    @Test
    fun `a drop interrupted halfway is finished on the next try`() =
      runBlocking {
        mark(PENDING_DELETE)
        serverPosition = 0.0
        serverUpdate = 2L

        provider.uploadPending()

        assertEquals(42.0, serverPosition)
        assertNull(marks[BOOK])
      }

    @Test
    fun `an offline mark stays pending until the server is back`() =
      runBlocking {
        online = false
        provider.setFinished(item, finished = true, totalPosition = 42.0)

        assertEquals(listOf(OperationError.NetworkError), provider.uploadPending())
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)

        online = true

        assertEquals(emptyList<OperationError>(), provider.uploadPending())
        assertTrue(serverFinished)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }

    @Test
    fun `a decision reversed while its upload runs is uploaded next`() =
      runBlocking {
        mark(PENDING_CREATE)
        coEvery { channel.createFinishedMark(BOOK, any()) } answers {
          serverFinished = true
          mark(PENDING_DELETE)
          OperationResult.Success(Unit)
        }

        provider.uploadPending()
        assertEquals(PENDING_DELETE, marks[BOOK]?.syncState)

        provider.uploadPending()
        assertFalse(serverFinished)
        assertNull(marks[BOOK])
      }

    @Test
    fun `a stale PENDING_DELETE upload superseded during fetchProgress or dropFinishedMark leaves the newer PENDING_DELETE intact`() =
      runBlocking {
        // 1. Superseded during fetchProgress: skips dropFinishedMark PATCH altogether
        marks[BOOK] = FinishedMark(BOOK, currentTime = 17.0, duration = 1_000.0, markedAt = 10L, syncState = PENDING_DELETE)
        coEvery { channel.fetchProgress(BOOK) } answers {
          marks[BOOK] = FinishedMark(BOOK, currentTime = 88.0, duration = 1_000.0, markedAt = 20L, syncState = PENDING_DELETE)
          OperationResult.Success(MediaProgress(100.0, true, 1L))
        }

        assertEquals(emptyList<OperationError>(), provider.uploadPending())
        coVerify(exactly = 0) { channel.dropFinishedMark(any(), any(), any()) }
        assertEquals(20L, marks[BOOK]?.markedAt)
        assertEquals(PENDING_DELETE, marks[BOOK]?.syncState)

        // 2. Superseded during dropFinishedMark HTTP call: stale T=20 ACK does NOT delete replacement T=30 row
        coEvery { localCacheRepository.fetchPlayingItemProgress(BOOK) } returns null
        coEvery { channel.fetchProgress(BOOK) } answers {
          OperationResult.Success(MediaProgress(100.0, true, 1L))
        }
        val droppedPositions = mutableListOf<Double>()
        coEvery { channel.dropFinishedMark(BOOK, any(), any()) } answers {
          val pos = secondArg<Double>()
          droppedPositions += pos
          if (droppedPositions.size == 1) {
            marks[BOOK] = FinishedMark(BOOK, currentTime = 95.0, duration = 1_000.0, markedAt = 30L, syncState = PENDING_DELETE)
          }
          serverFinished = false
          serverPosition = pos
          OperationResult.Success(Unit)
        }

        assertEquals(emptyList<OperationError>(), provider.uploadPending())
        assertEquals(30L, marks[BOOK]?.markedAt)
        assertEquals(95.0, marks[BOOK]?.currentTime)
        assertEquals(PENDING_DELETE, marks[BOOK]?.syncState)

        // Subsequent drain uploads the replacement T=30 position and removes T=30
        assertEquals(emptyList<OperationError>(), provider.uploadPending())
        assertEquals(listOf(88.0, 95.0), droppedPositions)
        assertNull(marks[BOOK])
      }
  }

  @Nested
  inner class FinishDate {
    @Test
    fun `every sync restores the mark with the same finish date`() =
      runBlocking {
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()

        repeat(3) {
          provider.keepingMark(BOOK) { movePosition() }
          provider.uploadPending()
        }

        assertTrue(serverFinished)
        assertEquals(4, finishDates.size)
        assertEquals(setOf(1_000L), finishDates.toSet())
      }

    @Test
    fun `an offline mark uploaded later carries the time of the tap`() =
      runBlocking {
        online = false
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()
        now = 9_000L

        online = true
        provider.uploadPending()

        assertEquals(listOf(1_000L), finishDates.distinct())
      }

    @Test
    fun `a mark dropped and set again has a new finish date`() =
      runBlocking {
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()
        provider.setFinished(item, finished = false, totalPosition = 42.0)
        provider.uploadPending()
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()

        assertEquals(listOf(1_000L, 1_002L), finishDates)
      }

    @Test
    fun `a mark set again while the previous one is uploaded still reaches the server`() =
      runBlocking {
        mark(PENDING_CREATE)
        coEvery { channel.createFinishedMark(BOOK, 7L) } answers {
          mark(PENDING_CREATE, markedAt = 8L)
          OperationResult.Success(Unit)
        }

        provider.uploadPending()
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)

        provider.uploadPending()
        assertEquals(listOf(8L), finishDates)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }
  }

  @Nested
  inner class Changes {
    @Test
    fun `a tap counts at once and again when it reaches the server`() =
      runBlocking {
        online = false
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        provider.uploadPending()
        assertEquals(1L, provider.changes.value)

        online = true
        provider.uploadPending()
        assertChanges(2L)

        provider.setFinished(item, finished = false, totalPosition = 42.0)
        provider.uploadPending()
        assertChanges(4L)
      }

    @Test
    fun `syncs of a marked book do not count`() =
      runBlocking {
        mark(SYNCED)

        repeat(3) {
          provider.keepingMark(BOOK) { movePosition() }
          provider.uploadPending()
        }

        assertTrue(serverFinished)
        assertEquals(0L, provider.changes.value)
      }

    @Test
    fun `a tap still counts after a sync that has not restored the mark yet`() =
      runBlocking {
        mark(SYNCED)
        provider.keepingMark(BOOK) { movePosition().also { online = false } }

        provider.setFinished(item, finished = true, totalPosition = 42.0)
        online = true
        provider.uploadPending()

        assertChanges(2L)
      }
  }

  // the upload launched by the tap may be the one that succeeds
  private suspend fun assertChanges(expected: Long) {
    withTimeoutOrNull(1_000) { provider.changes.first { it >= expected } }
    assertEquals(expected, provider.changes.value)
  }

  @Nested
  inner class RegularSync {
    @Test
    fun `the mark survives a sync that moves the position`() =
      runBlocking {
        mark(SYNCED)
        serverFinished = true

        provider.keepingMark(BOOK) { movePosition() }
        provider.uploadPending()

        assertTrue(serverFinished)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }

    @Test
    fun `the mark is already pending while the sync runs, so a killed process still restores it`() =
      runBlocking {
        mark(SYNCED)

        provider.keepingMark(BOOK) {
          assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
          movePosition()
        }
        Unit
      }

    @Test
    fun `the mark comes back on its own after a sync cancelled on its way`() =
      runBlocking {
        mark(SYNCED)
        serverFinished = true
        val reached = CompletableDeferred<Unit>()

        val sync =
          launch {
            provider.keepingMark<Unit>(BOOK) {
              movePosition()
              reached.complete(Unit)
              awaitCancellation()
            }
          }
        reached.await()
        sync.cancelAndJoin()

        coVerify(timeout = 1_000, exactly = 1) { channel.createFinishedMark(BOOK, any()) }
      }

    @Test
    fun `a failed sync keeps the mark pending and its error`() =
      runBlocking {
        mark(SYNCED)

        val notFound = provider.keepingMark(BOOK) { OperationResult.Error<Unit>(OperationError.NotFoundError) }
        assertEquals(OperationError.NotFoundError, (notFound as OperationResult.Error).code)
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
        coVerify(exactly = 0) { channel.createFinishedMark(any(), any()) }

        mark(SYNCED)
        val networkErr = provider.keepingMark(BOOK) { OperationResult.Error<Unit>(OperationError.NetworkError) }
        assertEquals(OperationError.NetworkError, (networkErr as OperationResult.Error).code)
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
        coVerify(exactly = 0) { channel.createFinishedMark(any(), any()) }
      }

    @Test
    fun `a non-offline failed sync schedules background mark restoration instead of stranding PENDING_CREATE`() =
      runBlocking {
        mark(SYNCED)

        val serverErr = provider.keepingMark(BOOK) { OperationResult.Error<Unit>(OperationError.HttpError(503)) }

        assertEquals(OperationError.HttpError(503), (serverErr as OperationResult.Error).code)
        coVerify(timeout = 1_000, exactly = 1) { channel.createFinishedMark(BOOK, any()) }
        withTimeout(1_000) {
          while (marks[BOOK]?.syncState != SYNCED) {
            delay(10)
          }
        }
        assertTrue(serverFinished)
      }

    @Test
    fun `a failed mark upload does not fail the sync`() =
      runBlocking {
        mark(SYNCED)

        val result =
          provider.keepingMark(BOOK) {
            movePosition().also { online = false }
          }

        assertEquals(OperationResult.Success(Unit), result)
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
      }

    @Test
    fun `a book without the user's mark is left as the sync made it`() =
      runBlocking {
        serverFinished = true

        provider.keepingMark(BOOK) { movePosition() }

        assertFalse(serverFinished)
        coVerify(exactly = 0) { channel.createFinishedMark(any(), any()) }
        coVerify(exactly = 0) { channel.dropFinishedMark(any(), any(), any()) }
      }

    @Test
    fun `a mark set while a sync runs waits for it and stays`() =
      runBlocking {
        val syncStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val sync =
          launch {
            provider.keepingMark(BOOK) {
              syncStarted.complete(Unit)
              release.await()
              movePosition()
            }
          }
        syncStarted.await()
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        yield()
        assertFalse(serverFinished)

        release.complete(Unit)
        sync.join()
        provider.uploadPending()

        assertTrue(serverFinished)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }
  }

  @Nested
  inner class Refresh {
    @Test
    fun `the server progress is adopted`() =
      runBlocking {
        serverFinished = true

        provider.refresh(BOOK)

        coVerify(exactly = 1) { localCacheRepository.adoptProgress(BOOK, MediaProgress(0.0, true, 1L)) }
        assertNull(marks[BOOK])
      }

    @Test
    fun `a synced mark dropped elsewhere is dropped here`() =
      runBlocking {
        mark(SYNCED)

        provider.refresh(BOOK)
        assertNull(marks[BOOK])
        assertEquals(1L, provider.changes.value)

        provider.refresh(BOOK)
        assertEquals(1L, provider.changes.value)
      }

    @Test
    fun `a synced mark confirmed by the server is not a change`() =
      runBlocking {
        mark(SYNCED)
        serverFinished = true

        provider.refresh(BOOK)

        assertEquals(SYNCED, marks[BOOK]?.syncState)
        assertEquals(0L, provider.changes.value)
      }

    @Test
    fun `a synced mark of a book whose progress was removed is dropped`() =
      runBlocking {
        mark(SYNCED)
        coEvery { channel.fetchProgress(BOOK) } returns OperationResult.Success(null)

        provider.refresh(BOOK)

        assertNull(marks[BOOK])
        coVerify(exactly = 1) { localCacheRepository.adoptProgress(BOOK, null) }
      }

    @Test
    fun `nothing is uploaded or adopted while the book has unsent offline sessions`() =
      runBlocking {
        mark(PENDING_CREATE)
        coEvery { localCacheRepository.hasOfflineSessions(BOOK) } returns true

        provider.refresh(BOOK)
        provider.keepingMark(BOOK) { movePosition() }

        assertFalse(serverFinished)
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
        coVerify(exactly = 0) { localCacheRepository.adoptProgress(any(), any()) }
      }

    @Test
    fun `a pending mark is uploaded before the server is asked`() =
      runBlocking {
        mark(PENDING_CREATE)

        provider.refresh(BOOK)

        assertTrue(serverFinished)
        assertEquals(SYNCED, marks[BOOK]?.syncState)
      }

    @Test
    fun `an unreachable server changes nothing`() =
      runBlocking {
        mark(PENDING_DELETE)
        online = false

        provider.refresh(BOOK)

        assertEquals(PENDING_DELETE, marks[BOOK]?.syncState)
        coVerify(exactly = 0) { localCacheRepository.adoptProgress(any(), any()) }
      }
  }

  @Nested
  inner class PendingOutboxInteraction {
    @Test
    fun `refresh skips adoptServerState when hasPendingProgressAction is true`() =
      runBlocking {
        coEvery { localCacheRepository.hasPendingProgressAction(BOOK) } returns true

        provider.refresh(BOOK)

        coVerify(exactly = 0) { channel.fetchProgress(any()) }
        coVerify(exactly = 0) { localCacheRepository.adoptProgress(any(), any()) }
        coVerify(exactly = 0) { localCacheRepository.dropFinishedMark(any(), any(), any()) }
      }

    @Test
    fun `adoptServerState skips drop and adopt when hasPendingProgressAction flips true during fetchProgress`() =
      runBlocking {
        mark(SYNCED)
        var pendingProgress = false
        coEvery { localCacheRepository.hasPendingProgressAction(BOOK) } answers { pendingProgress }
        coEvery { channel.fetchProgress(BOOK) } answers {
          pendingProgress = true
          OperationResult.Success(MediaProgress(0.0, false, 99L))
        }

        provider.refresh(BOOK)

        assertEquals(SYNCED, marks[BOOK]?.syncState)
        assertEquals(0L, provider.changes.value)
        coVerify(exactly = 0) { localCacheRepository.dropFinishedMark(any(), any(), any()) }
        coVerify(exactly = 0) { localCacheRepository.adoptProgress(any(), any()) }
      }
  }

  @Nested
  inner class ResetAndConcurrency {
    @Test
    fun `cancelPendingAndReset cancels and joins in-flight uploads and clears restored tracking`() =
      runBlocking {
        val uploadStarted = CompletableDeferred<Unit>()
        var uploadCancelled = false
        coEvery { channel.createFinishedMark(BOOK, any()) } coAnswers {
          uploadStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            uploadCancelled = true
          }
        }

        provider.setFinished(item, finished = true, totalPosition = 42.0)
        withTimeout(2_000) { uploadStarted.await() }

        provider.cancelPendingAndReset()

        assertTrue(uploadCancelled)

        // Verify restored tracking is cleared by cancelPendingAndReset
        coEvery { channel.createFinishedMark(BOOK, any()) } returns OperationResult.Success(Unit)
        mark(SYNCED)
        provider.expectReset(BOOK)
        provider.cancelPendingAndReset()

        val changesBefore = provider.changes.value
        provider.uploadPending()
        assertEquals(changesBefore + 1, provider.changes.value)
      }

    @Test
    fun `outboxGate generation bump mid-request aborts post-reset db writes, cache invalidation and notifications`() =
      runBlocking {
        mark(PENDING_CREATE)
        clearMocks(
          progressVersionTracker,
          conditionalCache,
          apiHttpCache,
          progressChangeNotifier,
          answers = false,
          recordedCalls = true,
        )
        coEvery { channel.createFinishedMark(BOOK, any()) } coAnswers {
          outboxGate.nextGeneration()
          OperationResult.Success(Unit)
        }

        assertEquals(emptyList<OperationError>(), provider.uploadPending())

        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
        assertEquals(0L, provider.changes.value)
        verify(exactly = 0) { progressVersionTracker.invalidate() }
        verify(exactly = 0) { conditionalCache.invalidateAll() }
        coVerify(exactly = 0) { apiHttpCache.evictProgressPaths() }
        verify(exactly = 0) { progressChangeNotifier.notify(any(), any()) }

        // Generation bump during adoptServerState also aborts drop/adopt/notify
        mark(SYNCED)
        coEvery { channel.fetchProgress(BOOK) } coAnswers {
          outboxGate.nextGeneration()
          OperationResult.Success(MediaProgress(0.0, false, 5L))
        }

        provider.refresh(BOOK)

        assertEquals(SYNCED, marks[BOOK]?.syncState)
        assertEquals(0L, provider.changes.value)
        coVerify(exactly = 0) { localCacheRepository.adoptProgress(any(), any()) }

        // Generation bump inside keepingMark sync lambda aborts background createFinishedMark restoration
        mark(SYNCED)
        clearMocks(channel, answers = false, recordedCalls = true)
        provider.keepingMark(BOOK) {
          outboxGate.nextGeneration()
          OperationResult.Success(Unit)
        }
        delay(50)
        provider.cancelPendingAndReset()
        coVerify(exactly = 0) { channel.createFinishedMark(any(), any()) }
      }

    @Test
    fun `withBookProgressAccess acquires sorted per-book locks without deadlock and serializes overlapping books`() =
      runBlocking {
        val activeForB1 = AtomicInteger(0)
        val maxConcurrentForB1 = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val job1 =
          launch(Dispatchers.Default) {
            provider.withBookProgressAccess(listOf("b2", "b1", "b2", "")) {
              val current = activeForB1.incrementAndGet()
              maxConcurrentForB1.updateAndGet { maxOf(it, current) }
              firstEntered.complete(Unit)
              releaseFirst.await()
              activeForB1.decrementAndGet()
            }
          }
        withTimeout(2_000) { firstEntered.await() }

        val secondEntered = CompletableDeferred<Unit>()
        val job2 =
          launch(Dispatchers.Default) {
            provider.withBookProgressAccess(listOf("b1", "b2")) {
              val current = activeForB1.incrementAndGet()
              maxConcurrentForB1.updateAndGet { maxOf(it, current) }
              secondEntered.complete(Unit)
              activeForB1.decrementAndGet()
            }
          }

        // Disjoint book can proceed immediately while b1/b2 are locked
        val disjointDone =
          withTimeout(2_000) {
            provider.withBookProgressAccess(listOf("b3")) { true }
          }
        assertTrue(disjointDone)
        assertFalse(secondEntered.isCompleted)

        releaseFirst.complete(Unit)
        withTimeout(2_000) {
          job1.join()
          job2.join()
        }

        assertEquals(1, maxConcurrentForB1.get())
        assertTrue(secondEntered.isCompleted)
      }
  }

  @Nested
  inner class RetryCallback {
    @Test
    fun `onRetryNeeded fires on real transient failures from background upload`() =
      runBlocking {
        val retried = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        provider.setOnRetryNeeded {
          calls.incrementAndGet()
          retried.complete(Unit)
        }
        coEvery { channel.createFinishedMark(BOOK, any()) } returns OperationResult.Error(OperationError.HttpError(503))

        provider.setFinished(item, finished = true, totalPosition = 42.0)

        withTimeout(2_000) { retried.await() }
        assertEquals(1, calls.get())
      }

    @Test
    fun `onRetryNeeded never fires on offline-session deferral, permanent errors, or stale generation`() =
      runBlocking {
        val calls = AtomicInteger(0)
        provider.setOnRetryNeeded { calls.incrementAndGet() }

        // 1. Offline-session deferral must not trigger retry callback
        val deferredCheckDone = CompletableDeferred<Unit>()
        coEvery { localCacheRepository.hasOfflineSessions(BOOK) } answers {
          deferredCheckDone.complete(Unit)
          true
        }
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        withTimeout(2_000) { deferredCheckDone.await() }
        provider.withBookProgressAccess(listOf(BOOK)) {}
        delay(50)
        provider.cancelPendingAndReset()
        assertEquals(0, calls.get())

        // 2. Permanent 400 error must not trigger retry callback
        coEvery { localCacheRepository.hasOfflineSessions(BOOK) } returns false
        val permanentDone = CompletableDeferred<Unit>()
        coEvery { channel.createFinishedMark(BOOK, any()) } answers {
          permanentDone.complete(Unit)
          OperationResult.Error(OperationError.HttpError(400))
        }
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        withTimeout(2_000) { permanentDone.await() }
        provider.withBookProgressAccess(listOf(BOOK)) {}
        delay(50)
        provider.cancelPendingAndReset()
        assertEquals(0, calls.get())

        // 3. Transient failure after generation bump must not trigger retry callback
        val staleFailureDone = CompletableDeferred<Unit>()
        coEvery { channel.createFinishedMark(BOOK, any()) } answers {
          outboxGate.nextGeneration()
          staleFailureDone.complete(Unit)
          OperationResult.Error(OperationError.NetworkError)
        }
        provider.setFinished(item, finished = true, totalPosition = 42.0)
        withTimeout(2_000) { staleFailureDone.await() }
        provider.withBookProgressAccess(listOf(BOOK)) {}
        delay(50)
        provider.cancelPendingAndReset()
        assertEquals(0, calls.get())
      }
  }

  @Nested
  inner class OfflineAndInvalidation {
    @Test
    fun `offline short-circuits refresh and uploadPending without hitting the channel`() =
      runBlocking {
        networkAvailable = false
        mark(PENDING_CREATE)

        provider.refresh(BOOK)
        val errors = provider.uploadPending()

        assertEquals(listOf(OperationError.NetworkError), errors)
        assertEquals(PENDING_CREATE, marks[BOOK]?.syncState)
        coVerify(exactly = 0) { channel.createFinishedMark(any(), any()) }
        coVerify(exactly = 0) { channel.fetchProgress(any()) }
      }

    @Test
    fun `refresh and dropOnServer run fetchProgress inside refreshScope revalidating`() =
      runBlocking {
        val observedActive = mutableListOf<Boolean>()
        coEvery { channel.fetchProgress(BOOK) } answers {
          observedActive += refreshScope.isActive
          OperationResult.Success(MediaProgress(0.0, true, 1L))
        }

        provider.refresh(BOOK)

        mark(PENDING_DELETE)
        provider.uploadPending()

        assertEquals(listOf(true, true), observedActive)
        assertFalse(refreshScope.isActive)
      }

    @Test
    fun `progress caches invalidate before changes bump and progressChangeNotifier emits on every changes bump`() =
      runBlocking {
        val notified = mutableListOf<Set<String>>()
        val collector =
          launch(start = CoroutineStart.UNDISPATCHED) {
            progressChangeNotifier.changes.collect { notified += it }
          }

        try {
          online = false
          provider.setFinished(item, finished = true, totalPosition = 42.0)
          provider.cancelPendingAndReset()
          yield()
          assertEquals(1L, provider.changes.value)
          assertEquals(listOf(setOf(BOOK)), notified)

          clearMocks(
            progressVersionTracker,
            conditionalCache,
            apiHttpCache,
            progressChangeNotifier,
            answers = false,
            recordedCalls = true,
          )
          online = true
          provider.uploadPending()
          yield()

          assertEquals(2L, provider.changes.value)
          assertEquals(listOf(setOf(BOOK), setOf(BOOK)), notified)
          coVerifyOrder {
            progressVersionTracker.invalidate()
            conditionalCache.invalidateAll()
            apiHttpCache.evictProgressPaths()
            progressChangeNotifier.notify(setOf(BOOK), fromFinishedMark = true)
          }

          // Restoring a mark after keepingMark must NOT bump changes or emit progressChangeNotifier
          provider.keepingMark(BOOK) { movePosition() }
          provider.uploadPending()
          provider.cancelPendingAndReset()
          yield()
          assertEquals(2L, provider.changes.value)
          assertEquals(2, notified.size)

          // Synced mark dropped elsewhere invalidates caches and emits progressChangeNotifier
          clearMocks(
            progressVersionTracker,
            conditionalCache,
            apiHttpCache,
            progressChangeNotifier,
            answers = false,
            recordedCalls = true,
          )
          serverFinished = false
          provider.refresh(BOOK)
          yield()

          assertEquals(3L, provider.changes.value)
          assertEquals(3, notified.size)
          coVerifyOrder {
            progressVersionTracker.invalidate()
            conditionalCache.invalidateAll()
            apiHttpCache.evictProgressPaths()
            progressChangeNotifier.notify(setOf(BOOK), fromFinishedMark = true)
          }
        } finally {
          collector.cancel()
        }
      }
  }

  private fun mark(
    syncState: FinishedMarkSyncState,
    markedAt: Long = 7L,
  ) {
    marks[BOOK] = FinishedMark(BOOK, currentTime = 17.0, duration = 1_000.0, markedAt = markedAt, syncState = syncState)
  }

  private fun movePosition(): OperationResult<Unit> =
    respond {
      serverPosition += 5
      serverFinished = false
    }

  private fun <T> respond(action: () -> T): OperationResult<T> =
    when (online) {
      true -> OperationResult.Success(action())
      false -> OperationResult.Error(OperationError.NetworkError)
    }

  private companion object {
    private const val BOOK = "book"
  }
}
