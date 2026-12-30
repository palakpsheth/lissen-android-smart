package org.grakovne.lissen.content.outbox

import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedFinishedMarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.service.OfflineSessionSyncService
import org.grakovne.lissen.playback.service.OfflineSessionUploadResult
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.service.retryDelayMillis
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class PendingActionProcessorTest {
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val mediaChannel = mockk<MediaChannel>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val offlineSessionSyncService = mockk<OfflineSessionSyncService>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val networkAvailable = MutableStateFlow(true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
  private val progressChangeNotifier = mockk<ProgressChangeNotifier>(relaxed = true)
  private val syncState = SyncStateStore()
  private val outboxGate = OutboxGate()
  private val cachedFinishedMarkProvider = mockk<CachedFinishedMarkProvider>(relaxed = true)

  private lateinit var processor: PendingActionProcessor

  @BeforeEach
  fun setUp() {
    every { mediaProvider.providePreferredChannel() } returns mediaChannel
    every { networkService.networkAvailable } returns networkAvailable
    every { networkService.isNetworkAvailable() } answers { networkAvailable.value }
    every { sessionPreferences.authenticatedFlow } returns flowOf(true)
    coEvery { localCacheRepository.fetchBookmarks(any()) } returns emptyList()
    coEvery { mediaChannel.fetchBookmarks(any()) } returns OperationResult.Success(emptyList())
    coEvery { mediaProvider.uploadFinishedMarks() } returns emptyList()
    coEvery { pendingActions.deleteIfUnchanged(any(), any()) } returns true
    coEvery { pendingActions.fetchById(any()) } coAnswers {
      pendingActions.fetchPending().firstOrNull { it.id == firstArg<String>() }
    }
    coEvery { cachedFinishedMarkProvider.withBookProgressAccess<Any?>(any(), any()) } coAnswers {
      secondArg<suspend () -> Any?>().invoke()
    }
    coEvery { offlineSessionSyncService.uploadOnceWithIds(any()) } coAnswers {
      offlineSessionSyncService.uploadOnce(firstArg()) to emptySet()
    }
    coEvery { offlineSessionSyncService.uploadOnceWithIds(any(), any(), any()) } coAnswers {
      offlineSessionSyncService.uploadOnceWithIds(firstArg())
    }

    processor =
      PendingActionProcessor(
        pendingActions = pendingActions,
        mediaProvider = mediaProvider,
        offlineSessionSyncService = offlineSessionSyncService,
        localCacheRepository = localCacheRepository,
        networkService = networkService,
        sessionPreferences = sessionPreferences,
        progressChangeNotifier = progressChangeNotifier,
        syncState = syncState,
        outboxGate = outboxGate,
        cachedFinishedMarkProvider = cachedFinishedMarkProvider,
      )
  }

  private fun progressAction(
    payload: ProgressUpdatePayload,
    updatedAt: Long = 1L,
    attempts: Int = 0,
  ) = PendingAction(
    id = "progress:${payload.libraryItemId}",
    type = PendingActionType.PROGRESS_UPDATE,
    payload = moshi.adapter(ProgressUpdatePayload::class.java).toJson(payload),
    createdAt = updatedAt,
    updatedAt = updatedAt,
    attempts = attempts,
    lastError = null,
    state = PendingActionState.PENDING,
  )

  private fun bookmarkAction(
    type: PendingActionType,
    libraryItemId: String = "b1",
    title: String = "Mark",
    totalPosition: Double = 42.0,
    createdAt: Long = 1L,
    updatedAt: Long = 1L,
    attempts: Int = 0,
  ): PendingAction {
    val kind = if (type == PendingActionType.BOOKMARK_CREATE) "create" else "delete"
    val json =
      moshi
        .adapter(BookmarkPayload::class.java)
        .toJson(BookmarkPayload(libraryItemId, title, totalPosition, createdAt))
    return PendingAction(
      id = "bookmark:$kind:$libraryItemId:${totalPosition.toLong()}",
      type = type,
      payload = json,
      createdAt = createdAt,
      updatedAt = updatedAt,
      attempts = attempts,
      lastError = null,
      state = PendingActionState.PENDING,
    )
  }

  @Test
  fun `batches consecutive progress updates and deletes them on success`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(
          progressAction(ProgressUpdatePayload("b1", isFinished = true)),
          progressAction(ProgressUpdatePayload("b2", currentTime = 0.0, progress = 0.0)),
          progressAction(ProgressUpdatePayload("b3", isFinished = false)),
        )
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerify {
        mediaProvider.batchUpdateMediaProgress(
          listOf(
            UpdateMediaProgressRequest(libraryItemId = "b1", isFinished = true),
            UpdateMediaProgressRequest(libraryItemId = "b2", currentTime = 0.0, progress = 0.0),
            UpdateMediaProgressRequest(libraryItemId = "b3", isFinished = false),
          ),
        )
      }
      coVerify { pendingActions.deleteIfUnchanged("progress:b1", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b2", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b3", 1L) }
      coVerifyOrder {
        mediaProvider.invalidateProgressCache()
        progressChangeNotifier.notify(setOf("b1", "b2", "b3"))
      }
    }

  @Test
  fun `dispatches deleteProgressId rows via deleteMediaProgress and treats 404 as success`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(
          progressAction(ProgressUpdatePayload("b1", deleteProgressId = "prog-1")),
          progressAction(ProgressUpdatePayload("b2", deleteProgressId = "prog-2")),
          progressAction(ProgressUpdatePayload("b3", isFinished = true)),
        )
      coEvery { mediaProvider.deleteMediaProgress("prog-1") } returns OperationResult.Success(Unit)
      coEvery { mediaProvider.deleteMediaProgress("prog-2") } returns OperationResult.Error(OperationError.NotFoundError)
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerify { mediaProvider.deleteMediaProgress("prog-1") }
      coVerify { mediaProvider.deleteMediaProgress("prog-2") }
      coVerify { mediaProvider.batchUpdateMediaProgress(listOf(UpdateMediaProgressRequest(libraryItemId = "b3", isFinished = true))) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b1", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b2", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b3", 1L) }
      coVerifyOrder {
        mediaProvider.invalidateProgressCache()
        progressChangeNotifier.notify(setOf("b1", "b2", "b3"))
      }
    }

  @Test
  fun `transient failure records an attempt and returns the retry delay`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(progressAction(ProgressUpdatePayload("b1", isFinished = true), updatedAt = 5L))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns
        OperationResult.Error(OperationError.HttpError(503))

      assertEquals(retryDelayMillis(0), processor.drainOnce())

      coVerify {
        pendingActions.markFailure(
          "progress:b1",
          5L,
          "HttpError(code=503, message=null)",
          PendingActionState.PENDING,
          any(),
        )
      }
      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged(any(), any()) }
    }

  @Test
  fun `permanent failure blocks the action and returns no retry`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(progressAction(ProgressUpdatePayload("b1", isFinished = true), updatedAt = 5L))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns
        OperationResult.Error(OperationError.HttpError(400))

      assertNull(processor.drainOnce())

      coVerify { pendingActions.markFailure("progress:b1", 5L, any(), PendingActionState.BLOCKED, any()) }
    }

  @Test
  fun `batch not supported falls back to single progress calls`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(
          progressAction(ProgressUpdatePayload("b1", isFinished = true)),
          progressAction(ProgressUpdatePayload("b2", isFinished = true)),
        )
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns
        OperationResult.Error(OperationError.NotFoundError)
      coEvery { mediaProvider.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)
      coEvery { mediaProvider.updateMediaProgress("b2", any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerify { mediaProvider.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = true)) }
      coVerify { mediaProvider.updateMediaProgress("b2", UpdateMediaProgressRequest(isFinished = true)) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b1", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b2", 1L) }
    }

  @Test
  fun `offline session handler excludes the active local session`() =
    runTest {
      val action = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 1L, updatedAt = 1L, actionUpdatedAt = 1L)
      syncState.update { state ->
        state.copy(session = PlaybackSession("active-session", "b1", PlaybackSessionSource.LOCAL))
      }
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { offlineSessionSyncService.uploadOnce(excluding = "active-session") } returns
        OfflineSessionUploadResult.Acknowledged

      assertNull(processor.drainOnce())

      coVerify { offlineSessionSyncService.uploadOnce(excluding = "active-session") }
    }

  @Test
  fun `offline session permanent failure marks non-active rows blocked`() =
    runTest {
      val activeAction =
        offlineSessionAction(
          id = "active-session",
          libraryItemId = "b1",
          startedAt = 1L,
          updatedAt = 1L,
          actionUpdatedAt = 1L,
        )
      val staleAction =
        offlineSessionAction(
          id = "s1",
          libraryItemId = "b1",
          startedAt = 2L,
          updatedAt = 2L,
          actionUpdatedAt = 2L,
        )
      syncState.update { state ->
        state.copy(session = PlaybackSession("active-session", "b1", PlaybackSessionSource.LOCAL))
      }
      coEvery { pendingActions.fetchPending() } returns listOf(activeAction, staleAction)
      coEvery { offlineSessionSyncService.uploadOnce(excluding = "active-session") } returns
        OfflineSessionUploadResult.PermanentError(OperationError.HttpError(400))

      assertNull(processor.drainOnce())

      coVerify(exactly = 0) {
        pendingActions.markFailure("offline_session:active-session", any(), any(), any(), any())
      }
      coVerify {
        pendingActions.markFailure("offline_session:s1", 2L, any(), PendingActionState.BLOCKED, any())
      }
    }

  @Test
  fun `bookmark create uploads and stores synced bookmark`() =
    runTest {
      val action = bookmarkAction(PendingActionType.BOOKMARK_CREATE, totalPosition = 42.7)
      val remoteCreated =
        Bookmark(
          libraryItemId = "b1",
          title = "Mark",
          totalPosition = 42.0,
          createdAt = 100L,
          syncState = BookmarkSyncState.SYNCED,
        )
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery {
        mediaChannel.createBookmark(
          CreateBookmarkRequest(libraryItemId = "b1", title = "Mark", time = 42),
        )
      } returns OperationResult.Success(remoteCreated)

      assertNull(processor.drainOnce())

      coVerify { localCacheRepository.deleteBookmark("b1", 42.7) }
      coVerify { localCacheRepository.upsertBookmark(remoteCreated.copy(syncState = BookmarkSyncState.SYNCED)) }
      coVerify { pendingActions.deleteIfUnchanged("bookmark:create:b1:42", 1L) }
    }

  @Test
  fun `bookmark create skips remote create when duplicate already exists on server`() =
    runTest {
      val action = bookmarkAction(PendingActionType.BOOKMARK_CREATE, totalPosition = 42.0, attempts = 1)
      val existingRemote =
        Bookmark(
          libraryItemId = "b1",
          title = "Mark",
          totalPosition = 42.0,
          createdAt = 99L,
          syncState = BookmarkSyncState.SYNCED,
        )
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { mediaChannel.fetchBookmarks("b1") } returns OperationResult.Success(listOf(existingRemote))

      assertNull(processor.drainOnce())

      coVerify(exactly = 0) { mediaChannel.createBookmark(any()) }
      coVerify { localCacheRepository.deleteBookmark("b1", 42.0) }
      coVerify { localCacheRepository.upsertBookmark(existingRemote.copy(syncState = BookmarkSyncState.SYNCED)) }
      coVerify { pendingActions.deleteIfUnchanged("bookmark:create:b1:42", 1L) }
    }

  @Test
  fun `bookmark delete 404 counts as success and removes local and outbox rows`() =
    runTest {
      val action = bookmarkAction(PendingActionType.BOOKMARK_DELETE, totalPosition = 42.0)
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { mediaChannel.dropBookmark(any()) } returns OperationResult.Error(OperationError.NotFoundError)

      assertNull(processor.drainOnce())

      coVerify { localCacheRepository.deleteBookmark("b1", 42.0) }
      coVerify { pendingActions.deleteIfUnchanged("bookmark:delete:b1:42", 1L) }
    }

  @Test
  fun `bookmark create does not write local bookmark when outbox row changed mid-flight`() =
    runTest {
      val action = bookmarkAction(PendingActionType.BOOKMARK_CREATE, totalPosition = 42.0, updatedAt = 1L)
      val remoteCreated =
        Bookmark(
          libraryItemId = "b1",
          title = "Mark",
          totalPosition = 42.0,
          createdAt = 100L,
          syncState = BookmarkSyncState.SYNCED,
        )
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { mediaChannel.createBookmark(any()) } returns OperationResult.Success(remoteCreated)
      coEvery { pendingActions.deleteIfUnchanged("bookmark:create:b1:42", 1L) } returns false

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) { pendingActions.deleteIfUnchanged("bookmark:create:b1:42", 1L) }
      coVerify(exactly = 0) { localCacheRepository.deleteBookmark(any(), any()) }
      coVerify(exactly = 0) { localCacheRepository.upsertBookmark(any()) }
    }

  @Test
  fun `bookmark delete does not delete local bookmark when outbox row changed mid-flight`() =
    runTest {
      val action = bookmarkAction(PendingActionType.BOOKMARK_DELETE, totalPosition = 42.0, updatedAt = 1L)
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { mediaChannel.dropBookmark(any()) } returns OperationResult.Success(Unit)
      coEvery { pendingActions.deleteIfUnchanged("bookmark:delete:b1:42", 1L) } returns false

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) { pendingActions.deleteIfUnchanged("bookmark:delete:b1:42", 1L) }
      coVerify(exactly = 0) { localCacheRepository.deleteBookmark(any(), any()) }
    }

  @Test
  fun `bookmark create 409 conflict and duplicate shortcut also skip local writes when outbox row changed`() =
    runTest {
      val conflictAction = bookmarkAction(PendingActionType.BOOKMARK_CREATE, totalPosition = 42.0, updatedAt = 1L)
      coEvery { pendingActions.fetchPending() } returns listOf(conflictAction)
      coEvery { mediaChannel.createBookmark(any()) } returns OperationResult.Error(OperationError.HttpError(409))
      coEvery { pendingActions.deleteIfUnchanged("bookmark:create:b1:42", 1L) } returns false

      assertNull(processor.drainOnce())

      coVerify(exactly = 0) { localCacheRepository.deleteBookmark(any(), any()) }
      coVerify(exactly = 0) { localCacheRepository.upsertBookmark(any()) }

      val duplicateAction = bookmarkAction(PendingActionType.BOOKMARK_CREATE, totalPosition = 50.0, updatedAt = 2L)
      val existingRemote = Bookmark("b1", "Mark", 50.0, 99L, BookmarkSyncState.SYNCED)
      coEvery { pendingActions.fetchPending() } returns listOf(duplicateAction)
      coEvery { mediaChannel.fetchBookmarks("b1") } returns OperationResult.Success(listOf(existingRemote))
      coEvery { pendingActions.deleteIfUnchanged("bookmark:create:b1:50", 2L) } returns false

      assertNull(processor.drainOnce())

      coVerify(exactly = 0) { localCacheRepository.deleteBookmark(any(), any()) }
      coVerify(exactly = 0) { localCacheRepository.upsertBookmark(any()) }
    }

  @Test
  fun `session generation change mid-request aborts post-reset writebacks`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(progressAction(ProgressUpdatePayload("b1", isFinished = true)))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } coAnswers {
        outboxGate.nextGeneration()
        assertFalse(outboxGate.dbMutex.isLocked)
        OperationResult.Success(Unit)
      }

      assertNull(processor.drainOnce())

      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged(any(), any()) }
      coVerify(exactly = 0) { progressChangeNotifier.notify(any()) }
      coVerify(exactly = 0) { mediaProvider.invalidateProgressCache() }
    }

  @Test
  fun `cancelDrain cancels an active drain job`() =
    runTest {
      val gate = CompletableDeferred<OperationResult<Unit>>()
      val started = CompletableDeferred<Unit>()
      coEvery { pendingActions.fetchPending() } returns
        listOf(progressAction(ProgressUpdatePayload("b1", isFinished = true)))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } coAnswers {
        started.complete(Unit)
        gate.await()
      }

      processor.requestDrain()
      started.await()
      processor.cancelDrain()

      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged(any(), any()) }
    }

  @Test
  fun `splits consecutive progress updates larger than 50 into capped batches`() =
    runTest {
      val actions = (1..55).map { progressAction(ProgressUpdatePayload("b$it", isFinished = true)) }
      val batches = mutableListOf<List<UpdateMediaProgressRequest>>()
      coEvery { pendingActions.fetchPending() } returns actions
      coEvery { mediaProvider.batchUpdateMediaProgress(capture(batches)) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      assertEquals(listOf(50, 5), batches.map { it.size })
    }

  @Test
  fun `onCreate resets blocked actions and drains when online and authenticated`() =
    runTest {
      val drained = CompletableDeferred<Unit>()
      coEvery { pendingActions.fetchPending() } answers {
        drained.complete(Unit)
        emptyList()
      }

      processor.onCreate()
      drained.await()
      processor.cancelDrain()

      coVerify { pendingActions.setOnEnqueued(any()) }
      coVerify { pendingActions.resetBlocked() }
    }

  @Test
  fun `backoff wait aborts immediately when network becomes unavailable`() =
    runTest {
      var attempts = 0
      val firstAttemptFailed = CompletableDeferred<Unit>()
      processor.retryDelayProvider = { 60_000L }
      coEvery { pendingActions.fetchPending() } returns
        listOf(progressAction(ProgressUpdatePayload("b1", isFinished = true)))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } coAnswers {
        attempts++
        firstAttemptFailed.complete(Unit)
        OperationResult.Error(OperationError.NetworkError)
      }

      processor.requestDrain()
      firstAttemptFailed.await()
      networkAvailable.value = false
      processor.cancelDrain()

      assertEquals(1, attempts)
    }

  @Test
  fun `pending marks upload after offline sessions and retry with exponential backoff reset on clean pass or cancelDrain`() =
    runTest {
      val offlineAction = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 1L, updatedAt = 1L, actionUpdatedAt = 1L)
      var pendingRows = listOf(offlineAction)
      coEvery { pendingActions.fetchPending() } answers { pendingRows }
      coEvery { offlineSessionSyncService.uploadOnce(excluding = null) } answers {
        pendingRows = emptyList()
        OfflineSessionUploadResult.Acknowledged
      }
      coEvery { mediaProvider.uploadFinishedMarks() } returnsMany
        listOf(
          listOf(OperationError.NetworkError),
          listOf(OperationError.HttpError(503)),
          listOf(OperationError.NotFoundError),
          listOf(OperationError.NetworkError),
          emptyList(),
          listOf(OperationError.NetworkError),
        )

      assertEquals(retryDelayMillis(0), processor.drainOnce())
      coVerifyOrder {
        offlineSessionSyncService.uploadOnce(excluding = null)
        mediaProvider.uploadFinishedMarks()
      }

      // Second consecutive transient failure backs off to attempt 1 even when pending_actions is empty
      assertEquals(retryDelayMillis(1), processor.drainOnce())

      // Permanent error does not retry and resets finishedMarkAttempts back to 0
      assertNull(processor.drainOnce())
      assertEquals(retryDelayMillis(0), processor.drainOnce())

      // Clean pass resets finishedMarkAttempts back to 0
      assertNull(processor.drainOnce())
      assertEquals(retryDelayMillis(0), processor.drainOnce())

      // cancelDrain resets finishedMarkAttempts back to 0
      processor.cancelDrain()
      coEvery { pendingActions.fetchPending() } returns emptyList()
      coEvery { mediaProvider.uploadFinishedMarks() } returns listOf(OperationError.NetworkError)
      assertEquals(retryDelayMillis(0), processor.drainOnce())
    }

  @Test
  fun `onCreate wires finished mark retry callback and drains finished marks on reconnect when pending_actions is empty`() =
    runTest {
      val retrySlot = slot<() -> Unit>()
      every { cachedFinishedMarkProvider.setOnRetryNeeded(capture(retrySlot)) } returns Unit
      networkAvailable.value = false
      coEvery { pendingActions.fetchPending() } returns emptyList()

      val reconnectDrained = CompletableDeferred<Unit>()
      val callbackDrained = CompletableDeferred<Unit>()
      val uploadCalls = AtomicInteger(0)
      coEvery { mediaProvider.uploadFinishedMarks() } answers {
        if (uploadCalls.incrementAndGet() == 1) reconnectDrained.complete(Unit) else callbackDrained.complete(Unit)
        emptyList()
      }

      processor.onCreate()
      assertTrue(retrySlot.isCaptured)

      networkAvailable.value = true
      withContext(Dispatchers.Default) {
        withTimeout(2_000) { reconnectDrained.await() }
      }

      retrySlot.captured.invoke()
      withContext(Dispatchers.Default) {
        withTimeout(2_000) { callbackDrained.await() }
      }
      processor.cancelDrain()

      assertEquals(2, uploadCalls.get())
    }

  @Test
  fun `processProgressSlice serializes patch and delete slices through cachedFinishedMarkProvider withBookProgressAccess`() =
    runTest {
      val realMarkProvider = CachedFinishedMarkProvider(mockk(relaxed = true), mockk(relaxed = true))
      val realProcessor =
        PendingActionProcessor(
          pendingActions = pendingActions,
          mediaProvider = mediaProvider,
          offlineSessionSyncService = offlineSessionSyncService,
          localCacheRepository = localCacheRepository,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          progressChangeNotifier = progressChangeNotifier,
          syncState = syncState,
          outboxGate = outboxGate,
          cachedFinishedMarkProvider = realMarkProvider,
        )

      val b1LockHeld = CompletableDeferred<Unit>()
      val releaseB1Lock = CompletableDeferred<Unit>()
      val b2LockHeld = CompletableDeferred<Unit>()
      val releaseB2Lock = CompletableDeferred<Unit>()
      val drainStarted = CompletableDeferred<Unit>()
      val deleteCompleted = CompletableDeferred<Unit>()
      val patchStarted = CompletableDeferred<Unit>()
      val rows =
        listOf(
          progressAction(ProgressUpdatePayload("b1", deleteProgressId = "mp-1")),
          progressAction(ProgressUpdatePayload("b2", isFinished = true)),
        )
      coEvery { pendingActions.fetchPending() } answers {
        drainStarted.complete(Unit)
        rows
      }
      coEvery { mediaProvider.deleteMediaProgress("mp-1") } answers {
        OperationResult.Success(Unit).also { deleteCompleted.complete(Unit) }
      }
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } answers {
        patchStarted.complete(Unit)
        OperationResult.Success(Unit)
      }

      withContext(Dispatchers.Default) {
        val b1Holder =
          launch {
            realMarkProvider.withBookProgressAccess(listOf("b1")) {
              b1LockHeld.complete(Unit)
              releaseB1Lock.await()
            }
          }
        val b2Holder =
          launch {
            realMarkProvider.withBookProgressAccess(listOf("b2")) {
              b2LockHeld.complete(Unit)
              releaseB2Lock.await()
            }
          }
        withTimeout(2_000) {
          b1LockHeld.await()
          b2LockHeld.await()
        }

        val drain = launch { assertNull(realProcessor.drainOnce()) }
        withTimeout(2_000) { drainStarted.await() }
        delay(50)
        assertFalse(deleteCompleted.isCompleted)
        coVerify(exactly = 0) { mediaProvider.deleteMediaProgress(any()) }
        coVerify(exactly = 0) { mediaProvider.batchUpdateMediaProgress(any()) }

        releaseB1Lock.complete(Unit)
        withTimeout(2_000) { deleteCompleted.await() }
        delay(50)
        assertFalse(patchStarted.isCompleted)
        coVerify(exactly = 1) { mediaProvider.deleteMediaProgress("mp-1") }
        coVerify(exactly = 0) { mediaProvider.batchUpdateMediaProgress(any()) }

        releaseB2Lock.complete(Unit)
        withTimeout(2_000) {
          b1Holder.join()
          b2Holder.join()
          drain.join()
        }
      }

      coVerify(exactly = 1) { mediaProvider.deleteMediaProgress("mp-1") }
      coVerify(exactly = 1) { mediaProvider.batchUpdateMediaProgress(listOf(UpdateMediaProgressRequest("b2", isFinished = true))) }
    }

  @Test
  fun `processProgressSlice skips stale patch and delete rows whose updatedAt or state changed before HTTP dispatch`() =
    runTest {
      val initialDelete = progressAction(ProgressUpdatePayload("b1", deleteProgressId = "mp-1"), updatedAt = 1L)
      val blockedDelete = initialDelete.copy(state = PendingActionState.BLOCKED)
      val initialPatch = progressAction(ProgressUpdatePayload("b2", isFinished = true), updatedAt = 1L)
      val supersededPatch = progressAction(ProgressUpdatePayload("b2", isFinished = false), updatedAt = 2L)

      coEvery { pendingActions.fetchPending() } returnsMany
        listOf(
          listOf(initialDelete, initialPatch),
          listOf(supersededPatch),
        )
      coEvery { pendingActions.fetchById("progress:b1") } returns blockedDelete

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) { pendingActions.fetchById("progress:b1") }
      coVerify(exactly = 2) { pendingActions.fetchPending() }
      coVerify(exactly = 0) { mediaProvider.deleteMediaProgress(any()) }
      coVerify(exactly = 0) { mediaProvider.batchUpdateMediaProgress(any()) }
      coVerify(exactly = 0) { mediaProvider.updateMediaProgress(any(), any()) }
      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged(any(), any()) }
    }

  @Test
  fun `single-row fallback skips rows whose updatedAt changed mid-fallback`() =
    runTest {
      val row1 = progressAction(ProgressUpdatePayload("b1", isFinished = true), updatedAt = 1L)
      val row2 = progressAction(ProgressUpdatePayload("b2", isFinished = true), updatedAt = 1L)
      val row2Updated = progressAction(ProgressUpdatePayload("b2", isFinished = false), updatedAt = 2L)
      var currentPending = listOf(row1, row2)

      coEvery { pendingActions.fetchPending() } answers { currentPending }
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Error(OperationError.NotFoundError)
      coEvery { mediaProvider.updateMediaProgress("b1", any()) } answers {
        currentPending = listOf(row2Updated)
        OperationResult.Success(Unit)
      }

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) { mediaProvider.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = true)) }
      coVerify(exactly = 0) { mediaProvider.updateMediaProgress("b2", any()) }
      coVerify(exactly = 1) { pendingActions.deleteIfUnchanged("progress:b1", 1L) }
      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged("progress:b2", any()) }
    }

  private fun positionAction(
    payload: ProgressUpdatePayload,
    createdAt: Long = 1L,
    updatedAt: Long = createdAt,
  ) = PendingAction(
    id = PendingActionRepository.positionActionId(payload.libraryItemId),
    type = PendingActionType.PROGRESS_UPDATE,
    payload = moshi.adapter(ProgressUpdatePayload::class.java).toJson(payload),
    createdAt = createdAt,
    updatedAt = updatedAt,
    attempts = 0,
    lastError = null,
    state = PendingActionState.PENDING,
  )

  private fun offlineSessionAction(
    id: String,
    libraryItemId: String,
    startedAt: Long = 10L,
    updatedAt: Long = 20L,
    actionUpdatedAt: Long = updatedAt,
  ): PendingAction {
    val session =
      OfflineSession(
        id = id,
        libraryItemId = libraryItemId,
        episodeId = null,
        libraryType = LibraryType.LIBRARY,
        displayTitle = "Book",
        displayAuthor = "Author",
        duration = 600.0,
        startTime = 0.0,
        currentTime = 120.0,
        timeListening = 120.0,
        startedAt = startedAt,
        updatedAt = updatedAt,
      )
    return PendingAction(
      id = PendingActionRepository.offlineSessionActionId(id),
      type = PendingActionType.OFFLINE_SESSION,
      payload = moshi.adapter(OfflineSession::class.java).toJson(session),
      createdAt = startedAt,
      updatedAt = actionUpdatedAt,
      attempts = 0,
      lastError = null,
      state = PendingActionState.PENDING,
    )
  }

  @Test
  fun `drainOnce processes offline sessions before position updates and calls expectReset with duration`() =
    runTest {
      val manualRow = progressAction(ProgressUpdatePayload("b-manual", isFinished = true), updatedAt = 10L)
      val posRow =
        positionAction(
          ProgressUpdatePayload("b1", currentTime = 240.0, progress = 0.4, duration = 600.0),
          createdAt = 50L,
          updatedAt = 50L,
        )
      val offlineRow = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 20L, updatedAt = 40L, actionUpdatedAt = 40L)

      var remaining = listOf(manualRow, posRow, offlineRow)
      coEvery { pendingActions.fetchPending() } answers { remaining }
      coEvery { offlineSessionSyncService.uploadOnceWithIds(excluding = null) } answers {
        remaining = remaining.filterNot { it.id == offlineRow.id }
        OfflineSessionUploadResult.Acknowledged to setOf("b1")
      }
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerifyOrder {
        mediaProvider.batchUpdateMediaProgress(
          listOf(UpdateMediaProgressRequest(libraryItemId = "b-manual", isFinished = true)),
        )
        offlineSessionSyncService.uploadOnceWithIds(excluding = null)
        cachedFinishedMarkProvider.expectReset("b1", any())
        mediaProvider.batchUpdateMediaProgress(
          listOf(
            UpdateMediaProgressRequest(
              libraryItemId = "b1",
              currentTime = 240.0,
              progress = 0.4,
              duration = 600.0,
            ),
          ),
        )
        mediaProvider.uploadFinishedMarks()
      }
      coVerify { progressChangeNotifier.notify(setOf("b1")) }
    }

  @Test
  fun `processProgressSlice skips and deletes position update when a newer offline session exists for that book`() =
    runTest {
      val posRow =
        positionAction(
          ProgressUpdatePayload("b1", currentTime = 100.0, progress = 0.2, duration = 500.0),
          createdAt = 100L,
          updatedAt = 100L,
        )
      val activeNewerOffline =
        offlineSessionAction(
          id = "active-s",
          libraryItemId = "b1",
          startedAt = 80L,
          updatedAt = 200L,
          actionUpdatedAt = 200L,
        )

      syncState.update { state ->
        state.copy(session = PlaybackSession("active-s", "b1", PlaybackSessionSource.LOCAL))
      }
      coEvery { pendingActions.fetchPending() } returns listOf(posRow, activeNewerOffline)
      coEvery { offlineSessionSyncService.uploadOnceWithIds(excluding = "active-s") } returns
        (OfflineSessionUploadResult.Acknowledged to emptySet())

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) { pendingActions.deleteIfUnchanged("position:b1", 100L) }
      coVerify(exactly = 0) { cachedFinishedMarkProvider.expectReset("b1", any()) }
      coVerify(exactly = 0) { mediaProvider.batchUpdateMediaProgress(any()) }
      coVerify(exactly = 0) { mediaProvider.updateMediaProgress(any(), any()) }
    }

  @Test
  fun `processOfflineSessions acquires withBookProgressAccess for eligible books and flushes invalidation on success`() =
    runTest {
      val activeOffline = offlineSessionAction(id = "active-s", libraryItemId = "b-active")
      val eligibleOffline = offlineSessionAction(id = "s-done", libraryItemId = "b-done")
      val lockedBookIds = slot<Collection<String>>()

      syncState.update { state ->
        state.copy(session = PlaybackSession("active-s", "b-active", PlaybackSessionSource.LOCAL))
      }
      coEvery { pendingActions.fetchPending() } returns listOf(activeOffline, eligibleOffline)
      coEvery { cachedFinishedMarkProvider.withBookProgressAccess<Any?>(capture(lockedBookIds), any()) } coAnswers {
        secondArg<suspend () -> Any?>().invoke()
      }
      coEvery { offlineSessionSyncService.uploadOnceWithIds(excluding = "active-s") } returns
        (OfflineSessionUploadResult.Acknowledged to setOf("b-done"))

      assertNull(processor.drainOnce())

      assertEquals(setOf("b-done"), lockedBookIds.captured.toSet())
      coVerifyOrder {
        mediaProvider.invalidateProgressCache()
        progressChangeNotifier.notify(setOf("b-done"))
      }
    }

  @Test
  fun `LocalCacheRepository enqueuePositionSync honors manual progress and pending finished marks`() =
    runTest {
      mockkStatic("androidx.room.RoomDatabaseKt")
      try {
        val daoRows = linkedMapOf<String, PendingActionEntity>()
        val dao = mockk<PendingActionDao>(relaxed = true)
        val finishedMarks = mockk<CachedFinishedMarkRepository>(relaxed = true)
        val db = mockk<LocalCacheStorage>(relaxed = true)
        val gate = OutboxGate()
        val pendingRepo = PendingActionRepository(dao, gate)
        val offlineRepo = OfflineSessionRepository(pendingRepo)

        coEvery { db.withTransaction(captureCoroutine<suspend () -> Any?>()) } coAnswers {
          coroutine<suspend () -> Any?>().captured.invoke()
        }
        coEvery { dao.fetchById(any()) } answers { daoRows[firstArg()] }
        coEvery { dao.upsert(any()) } answers {
          val entity = firstArg<PendingActionEntity>()
          daoRows[entity.id] = entity
        }
        coEvery { dao.delete(any()) } answers {
          if (daoRows.remove(firstArg()) != null) 1 else 0
        }

        val repo =
          LocalCacheRepository(
            cachedBookRepository = mockk<CachedBookRepository>(relaxed = true),
            cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true),
            cachedBookmarkRepository = mockk<CachedBookmarkRepository>(relaxed = true),
            cachedFinishedMarkRepository = finishedMarks,
            offlineSessionRepository = offlineRepo,
            catalogRepository = mockk<CatalogRepository>(relaxed = true),
            database = db,
            pendingActionDao = dao,
            pendingActionRepository = pendingRepo,
            outboxGate = gate,
          )

        val item =
          DetailedItem(
            id = "b1",
            title = "Book",
            subtitle = null,
            author = "Author",
            narrator = null,
            publisher = null,
            series = emptyList(),
            year = null,
            abstract = null,
            files = emptyList(),
            chapters =
              listOf(
                PlayingChapter(
                  id = "c0",
                  title = "Ch 0",
                  start = 0.0,
                  end = 200.0,
                  duration = 200.0,
                  available = true,
                  podcastEpisodeState = null,
                ),
                PlayingChapter(
                  id = "c1",
                  title = "Ch 1",
                  start = 200.0,
                  end = 500.0,
                  duration = 300.0,
                  available = true,
                  podcastEpisodeState = null,
                ),
              ),
            progress = null,
            libraryId = "lib",
            libraryType = LibraryType.LIBRARY,
            localProvided = true,
            createdAt = 0L,
            updatedAt = 0L,
          )

        // 1. Skips when non-SYNCED finished mark exists
        coEvery { finishedMarks.fetchMark("b1") } returns
          FinishedMark("b1", 0.0, 500.0, 10L, FinishedMarkSyncState.PENDING_CREATE)
        repo.enqueuePositionSync(item, PlaybackProgress(currentTotalTime = 125.0, currentChapterTime = 125.0))
        assertFalse(repo.hasPendingProgressAction("b1"))

        // 2. Enqueues when finished mark is SYNCED (or null)
        coEvery { finishedMarks.fetchMark("b1") } returns
          FinishedMark("b1", 500.0, 500.0, 10L, FinishedMarkSyncState.SYNCED)
        repo.enqueuePositionSync(item, PlaybackProgress(currentTotalTime = 125.0, currentChapterTime = 125.0))
        assertTrue(repo.hasPendingProgressAction("b1"))
        val savedPayload = moshi.adapter(ProgressUpdatePayload::class.java).fromJson(daoRows["position:b1"]!!.payload)!!
        assertEquals(125.0, savedPayload.currentTime)
        assertEquals(0.25, savedPayload.progress)
        assertEquals(500.0, savedPayload.duration)

        // 3. Supersedes non-delete manual progress:b1, but coexists with deleteProgressId progress:b1
        daoRows.remove("position:b1")
        pendingRepo.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = 20L)
        assertTrue("progress:b1" in daoRows)
        repo.enqueuePositionSync(item, PlaybackProgress(currentTotalTime = 250.0, currentChapterTime = 50.0), now = 30L)
        assertNull(daoRows["progress:b1"])
        assertEquals(250.0, moshi.adapter(ProgressUpdatePayload::class.java).fromJson(daoRows["position:b1"]!!.payload)!!.currentTime)
        assertTrue(repo.hasPendingProgressAction("b1"))

        daoRows.clear()
        pendingRepo.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", deleteProgressId = "mp-1")), now = 40L)
        repo.enqueuePositionSync(item, PlaybackProgress(currentTotalTime = 300.0, currentChapterTime = 100.0), now = 50L)
        assertTrue("progress:b1" in daoRows)
        assertTrue("position:b1" in daoRows)

        // 4. recordOfflineSession forwards allowZeroListening & notifyEnqueued and returns Boolean
        assertTrue(
          repo.recordOfflineSession(
            sessionId = "zero-sess",
            detailedItem = item,
            libraryType = LibraryType.PODCAST,
            chapterIndex = 0,
            progress = PlaybackProgress(200.0, 200.0),
            timeListened = 0.0,
            allowZeroListening = true,
            notifyEnqueued = false,
          ),
        )
      } finally {
        unmockkAll()
      }
    }

  @Test
  fun `processOfflineSessions re-fetches updated rows locks exact books and passes fresh updatedAt to markFailure CAS`() =
    runTest {
      val firstPatch = progressAction(ProgressUpdatePayload("b-early", isFinished = true), updatedAt = 10L)
      val initialOfflineB1 = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 20L, updatedAt = 25L, actionUpdatedAt = 25L)
      val updatedOfflineB1 = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 20L, updatedAt = 80L, actionUpdatedAt = 80L)
      val newlyReleasedOfflineB2 =
        offlineSessionAction(id = "s2", libraryItemId = "b2", startedAt = 30L, updatedAt = 90L, actionUpdatedAt = 90L)

      var currentPending = listOf(firstPatch, initialOfflineB1)
      coEvery { pendingActions.fetchPending() } answers { currentPending }
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } answers {
        // While earlier primary action drains, s1 accumulates newer updatedAt=80L and s2 (for b2) is released!
        currentPending = listOf(updatedOfflineB1, newlyReleasedOfflineB2)
        OperationResult.Success(Unit)
      }

      val lockedBookIdsList = mutableListOf<Set<String>>()
      coEvery { cachedFinishedMarkProvider.withBookProgressAccess<Any?>(any(), any()) } coAnswers {
        lockedBookIdsList += firstArg<Collection<String>>().toSet()
        secondArg<suspend () -> Any?>().invoke()
      }
      coEvery { offlineSessionSyncService.uploadOnce(excluding = null) } returns
        OfflineSessionUploadResult.PermanentError(OperationError.HttpError(400))

      assertNull(processor.drainOnce())

      // Second withBookProgressAccess call (for offline sessions) MUST lock both b1 and b2
      assertEquals(setOf("b1", "b2"), lockedBookIdsList.last())
      // And markFailure MUST use the refreshed updatedAt (80L and 90L), NOT stale 25L!
      coVerify(exactly = 1) {
        pendingActions.markFailure("offline_session:s1", 80L, any(), PendingActionState.BLOCKED, any())
      }
      coVerify(exactly = 1) {
        pendingActions.markFailure("offline_session:s2", 90L, any(), PendingActionState.BLOCKED, any())
      }
    }

  @Test
  fun `processOfflineSessions marks malformed OFFLINE_SESSION rows BLOCKED passes sorted valid snapshot and threads expectedGeneration`() =
    runTest {
      val malformedRow =
        PendingAction(
          id = "offline_session:bad",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{not-valid-json",
          createdAt = 5L,
          updatedAt = 15L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )
      val laterRow = offlineSessionAction(id = "s2", libraryItemId = "b1", startedAt = 30L, updatedAt = 40L, actionUpdatedAt = 40L)
      val earlierRow = offlineSessionAction(id = "s1", libraryItemId = "b1", startedAt = 10L, updatedAt = 20L, actionUpdatedAt = 20L)

      outboxGate.nextGeneration()
      val expectedGen = outboxGate.generation()
      var capturedSnapshot: List<OfflineSession>? = null
      var capturedGeneration: Long? = null

      coEvery { pendingActions.fetchPending() } returns listOf(malformedRow, laterRow, earlierRow)
      coEvery { offlineSessionSyncService.uploadOnceWithIds(any(), any(), any()) } answers {
        capturedSnapshot = secondArg()
        capturedGeneration = thirdArg()
        OfflineSessionUploadResult.Acknowledged to setOf("b1")
      }

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) {
        pendingActions.markFailure(
          "offline_session:bad",
          15L,
          "Invalid outbox payload",
          PendingActionState.BLOCKED,
          any(),
        )
      }
      assertEquals(listOf("s1", "s2"), capturedSnapshot?.map { it.id })
      assertEquals(expectedGen, capturedGeneration)
    }

  @Test
  fun `processOfflineSessions marks sole malformed OFFLINE_SESSION row BLOCKED and skips upload when no valid sessions remain`() =
    runTest {
      val malformedOnly =
        PendingAction(
          id = "offline_session:bad-only",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{}",
          createdAt = 5L,
          updatedAt = 25L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )
      coEvery { pendingActions.fetchPending() } returns listOf(malformedOnly)

      assertNull(processor.drainOnce())

      coVerify(exactly = 1) {
        pendingActions.markFailure(
          "offline_session:bad-only",
          25L,
          "Invalid outbox payload",
          PendingActionState.BLOCKED,
          any(),
        )
      }
      coVerify(exactly = 0) { offlineSessionSyncService.uploadOnceWithIds(any(), any(), any()) }
    }
}
