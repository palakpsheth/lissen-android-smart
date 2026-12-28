package org.grakovne.lissen.content.outbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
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
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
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
      val action =
        PendingAction(
          id = "offline_session:s1",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{}",
          createdAt = 1L,
          updatedAt = 1L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )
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
        PendingAction(
          id = "offline_session:active-session",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{}",
          createdAt = 1L,
          updatedAt = 1L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )
      val staleAction =
        PendingAction(
          id = "offline_session:s1",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{}",
          createdAt = 2L,
          updatedAt = 2L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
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
      val offlineAction =
        PendingAction(
          id = "offline_session:s1",
          type = PendingActionType.OFFLINE_SESSION,
          payload = "{}",
          createdAt = 1L,
          updatedAt = 1L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING,
        )
      coEvery { pendingActions.fetchPending() } returnsMany
        listOf(
          listOf(offlineAction),
          emptyList(),
          emptyList(),
          emptyList(),
          emptyList(),
          emptyList(),
        )
      coEvery { offlineSessionSyncService.uploadOnce(excluding = null) } returns OfflineSessionUploadResult.Acknowledged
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
}
