package org.grakovne.lissen.content.outbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.channel.common.isTransientFailure
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.service.OfflineSessionSyncService
import org.grakovne.lissen.playback.service.OfflineSessionUploadResult
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.service.retryDelayMillis
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PendingActionProcessor
  @Inject
  constructor(
    private val pendingActions: PendingActionRepository,
    private val mediaProvider: LissenMediaProvider,
    private val offlineSessionSyncService: OfflineSessionSyncService,
    private val localCacheRepository: LocalCacheRepository,
    private val networkService: NetworkService,
    private val sessionPreferences: SessionPreferences,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val syncState: SyncStateStore,
    private val outboxGate: OutboxGate,
  ) : RunningComponent {
    constructor(
      pendingActions: PendingActionRepository,
      mediaProvider: LissenMediaProvider,
      offlineSessionSyncService: OfflineSessionSyncService,
      localCacheRepository: LocalCacheRepository,
      networkService: NetworkService,
      sessionPreferences: SessionPreferences,
      progressChangeNotifier: ProgressChangeNotifier,
      syncState: SyncStateStore,
    ) : this(
      pendingActions = pendingActions,
      mediaProvider = mediaProvider,
      offlineSessionSyncService = offlineSessionSyncService,
      localCacheRepository = localCacheRepository,
      networkService = networkService,
      sessionPreferences = sessionPreferences,
      progressChangeNotifier = progressChangeNotifier,
      syncState = syncState,
      outboxGate = OutboxGate(),
    )

    private val progressAdapter = moshi.adapter(ProgressUpdatePayload::class.java)
    private val bookmarkAdapter = moshi.adapter(BookmarkPayload::class.java)

    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Outbox drain failed unexpectedly")
          },
      )

    private val jobLock = Any()
    private var drainJob: Job? = null
    private var drainRequested = false
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    internal var retryDelayProvider: (Int) -> Long = ::retryDelayMillis

    override fun onCreate() {
      pendingActions.setOnEnqueued { requestDrain() }
      scope.launch {
        pendingActions.resetBlocked()
        combine(
          networkService.networkAvailable,
          sessionPreferences.authenticatedFlow,
          syncState.state.map { it.localSession?.sessionId }.distinctUntilChanged(),
        ) { online, authed, localSessionId ->
          if (online && authed) localSessionId ?: "" else null
        }.distinctUntilChanged()
          .collect { readyKey ->
            if (readyKey != null) {
              requestDrain()
            }
          }
      }
    }

    fun requestDrain() {
      synchronized(jobLock) {
        drainRequested = true
        if (drainJob?.isActive == true) {
          wakeSignal.trySend(Unit)
          return
        }
        drainJob =
          scope.launch {
            runDrainLoop()
          }
      }
    }

    suspend fun retryBlocked() {
      pendingActions.resetBlocked()
      requestDrain()
    }

    suspend fun cancelDrain() {
      val jobToCancel =
        synchronized(jobLock) {
          drainRequested = false
          drainJob.also { drainJob = null }
        }
      jobToCancel?.cancelAndJoin()
    }

    suspend fun dropAll() {
      cancelDrain()
      pendingActions.dropAll()
    }

    private suspend fun runDrainLoop() {
      val selfJob = currentCoroutineContext()[Job]
      try {
        while (currentCoroutineContext().isActive) {
          synchronized(jobLock) {
            drainRequested = false
          }
          wakeSignal.tryReceive()

          val delayMs = drainOnce()
          if (delayMs != null) {
            if (!isNetworkOnline()) break
            if (!waitForBackoffOrWake(delayMs)) break
            continue
          }

          val shouldRerun =
            synchronized(jobLock) {
              if (drainRequested) {
                true
              } else {
                if (drainJob === selfJob) {
                  drainJob = null
                }
                false
              }
            }
          if (!shouldRerun) break
        }
      } finally {
        synchronized(jobLock) {
          if (drainJob === selfJob) {
            drainJob = null
          }
        }
      }
    }

    private suspend fun waitForBackoffOrWake(delayMs: Long): Boolean {
      if (!isNetworkOnline()) return false
      val outcome =
        withTimeoutOrNull(delayMs) {
          val signal = Channel<Boolean>(Channel.CONFLATED)
          coroutineScope {
            val lostJob =
              launch {
                runCatching { networkService.networkAvailable.first { !it } }
                  .onSuccess { signal.trySend(false) }
              }
            val wakeJob =
              launch {
                wakeSignal.receive()
                signal.trySend(true)
              }
            val result = signal.receive()
            lostJob.cancel()
            wakeJob.cancel()
            result
          }
        }
      return outcome ?: isNetworkOnline()
    }

    private fun isNetworkOnline(): Boolean =
      runCatching { networkService.networkAvailable.value }.getOrDefault(false) ||
        networkService.isNetworkAvailable()

    internal suspend fun drainOnce(): Long? {
      val (generation, actions) =
        outboxGate.withDbLock {
          outboxGate.generation() to pendingActions.fetchPending()
        }
      if (actions.isEmpty()) return null

      var offlineSessionsAttempted = false
      var index = 0

      while (index < actions.size) {
        if (outboxGate.generation() != generation) return null
        val action = actions[index]

        when (action.type) {
          PendingActionType.PROGRESS_UPDATE -> {
            val batchEnd = findConsecutiveProgressEnd(actions, index)
            val slice = actions.subList(index, batchEnd)
            val retryDelay = processProgressSlice(slice, generation)
            if (retryDelay != null) return retryDelay
            index = batchEnd
          }

          PendingActionType.BOOKMARK_CREATE -> {
            val retryDelay = processBookmarkCreate(action, generation)
            if (retryDelay != null) return retryDelay
            index++
          }

          PendingActionType.BOOKMARK_DELETE -> {
            val retryDelay = processBookmarkDelete(action, generation)
            if (retryDelay != null) return retryDelay
            index++
          }

          PendingActionType.OFFLINE_SESSION -> {
            if (!offlineSessionsAttempted) {
              offlineSessionsAttempted = true
              val offlineRows = actions.filter { it.type == PendingActionType.OFFLINE_SESSION }
              val retryDelay = processOfflineSessions(offlineRows, generation)
              if (retryDelay != null) return retryDelay
            }
            index++
          }
        }
      }

      return null
    }

    private fun findConsecutiveProgressEnd(
      actions: List<PendingAction>,
      startIndex: Int,
    ): Int {
      var end = startIndex
      while (
        end < actions.size &&
        (end - startIndex) < MAX_PROGRESS_BATCH_SIZE &&
        actions[end].type == PendingActionType.PROGRESS_UPDATE
      ) {
        end++
      }
      return end
    }

    private suspend fun processProgressSlice(
      slice: List<PendingAction>,
      generation: Long,
    ): Long? {
      val deleteRows = mutableListOf<Pair<PendingAction, ProgressUpdatePayload>>()
      val patchRows = mutableListOf<Pair<PendingAction, ProgressUpdatePayload>>()

      for (row in slice) {
        val decoded = decodeOrNull { progressAdapter.fromJson(row.payload) }
        if (decoded == null) {
          markInvalidPayloadBlocked(row, generation) ?: return null
          continue
        }
        if (!decoded.deleteProgressId.isNullOrBlank()) {
          deleteRows += row to decoded
        } else {
          patchRows += row to decoded
        }
      }

      val succeededIds = linkedSetOf<String>()

      for ((row, payload) in deleteRows) {
        if (outboxGate.generation() != generation) return null
        val progressId = payload.deleteProgressId ?: continue
        val result = mediaProvider.deleteMediaProgress(progressId)
        if (result.isDeleteSuccess()) {
          val committed =
            outboxGate.withDbLockIfGeneration(generation) {
              pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
              true
            }
          if (committed == null) return null
          succeededIds += payload.libraryItemId
        } else if (result is OperationResult.Error) {
          val delay = handleFailure(row, result.code, generation)
          if (delay != null) {
            flushProgressInvalidation(succeededIds, generation)
            return delay
          }
        }
      }

      if (patchRows.isNotEmpty()) {
        if (outboxGate.generation() != generation) {
          flushProgressInvalidation(succeededIds, generation)
          return null
        }

        val requests = patchRows.map { (_, payload) -> payload.toBatchUpdateRequest() }
        when (val batchResult = mediaProvider.batchUpdateMediaProgress(requests)) {
          is OperationResult.Success -> {
            val committed =
              outboxGate.withDbLockIfGeneration(generation) {
                patchRows.forEach { (row, _) ->
                  pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
                }
                true
              }
            if (committed == null) return null
            patchRows.forEach { (_, payload) -> succeededIds += payload.libraryItemId }
          }

          is OperationResult.Error -> {
            if (shouldFallbackToSingleProgress(batchResult.code, patchRows.size)) {
              for ((row, payload) in patchRows) {
                if (outboxGate.generation() != generation) {
                  flushProgressInvalidation(succeededIds, generation)
                  return null
                }
                val singleResult =
                  mediaProvider.updateMediaProgress(
                    payload.libraryItemId,
                    payload.toSingleUpdateRequest(),
                  )
                when (singleResult) {
                  is OperationResult.Success -> {
                    val committed =
                      outboxGate.withDbLockIfGeneration(generation) {
                        pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
                        true
                      }
                    if (committed == null) return null
                    succeededIds += payload.libraryItemId
                  }

                  is OperationResult.Error -> {
                    val delay = handleFailure(row, singleResult.code, generation)
                    if (delay != null) {
                      flushProgressInvalidation(succeededIds, generation)
                      return delay
                    }
                  }
                }
              }
            } else if (batchResult.code.isTransientFailure()) {
              val delay = handleFailure(patchRows.first().first, batchResult.code, generation)
              flushProgressInvalidation(succeededIds, generation)
              return delay
            } else {
              for ((row, _) in patchRows) {
                handleFailure(row, batchResult.code, generation)
              }
            }
          }
        }
      }

      flushProgressInvalidation(succeededIds, generation)
      return null
    }

    private suspend fun flushProgressInvalidation(
      succeededIds: Set<String>,
      generation: Long,
    ) {
      if (succeededIds.isEmpty() || outboxGate.generation() != generation) return
      mediaProvider.invalidateProgressCache()
      progressChangeNotifier.notify(succeededIds.toSet())
    }

    private suspend fun processBookmarkCreate(
      action: PendingAction,
      generation: Long,
    ): Long? {
      val payload =
        decodeOrNull { bookmarkAdapter.fromJson(action.payload) }
          ?: run {
            markInvalidPayloadBlocked(action, generation)
            return null
          }

      if (outboxGate.generation() != generation) return null

      val channel = mediaProvider.providePreferredChannel()
      val existingDuplicate = findExistingSyncedBookmark(channel, payload)
      if (existingDuplicate != null) {
        outboxGate.withDbLockIfGeneration(generation) {
          if (pendingActions.deleteIfUnchanged(action.id, action.updatedAt)) {
            localCacheRepository.deleteBookmark(payload.libraryItemId, payload.totalPosition)
            localCacheRepository.upsertBookmark(existingDuplicate.copy(syncState = BookmarkSyncState.SYNCED))
          }
        }
        return null
      }

      if (outboxGate.generation() != generation) return null

      val result =
        channel.createBookmark(
          CreateBookmarkRequest(
            libraryItemId = payload.libraryItemId,
            title = payload.title,
            time = payload.totalPosition.toInt(),
          ),
        )

      return when (result) {
        is OperationResult.Success -> {
          outboxGate.withDbLockIfGeneration(generation) {
            if (pendingActions.deleteIfUnchanged(action.id, action.updatedAt)) {
              localCacheRepository.deleteBookmark(payload.libraryItemId, payload.totalPosition)
              localCacheRepository.upsertBookmark(result.data.copy(syncState = BookmarkSyncState.SYNCED))
            }
          }
          null
        }

        is OperationResult.Error -> {
          if ((result.code as? OperationError.HttpError)?.code == HTTP_CONFLICT) {
            val synthesized =
              Bookmark(
                libraryItemId = payload.libraryItemId,
                title = payload.title,
                totalPosition = payload.totalPosition.toInt().toDouble(),
                createdAt = payload.createdAt,
                syncState = BookmarkSyncState.SYNCED,
              )
            outboxGate.withDbLockIfGeneration(generation) {
              if (pendingActions.deleteIfUnchanged(action.id, action.updatedAt)) {
                localCacheRepository.deleteBookmark(payload.libraryItemId, payload.totalPosition)
                localCacheRepository.upsertBookmark(synthesized)
              }
            }
            null
          } else {
            handleFailure(action, result.code, generation)
          }
        }
      }
    }

    private suspend fun findExistingSyncedBookmark(
      channel: org.grakovne.lissen.channel.common.MediaChannel,
      payload: BookmarkPayload,
    ): Bookmark? {
      val targetSeconds = payload.totalPosition.toLong()
      val localMatch =
        localCacheRepository
          .fetchBookmarks(payload.libraryItemId)
          .firstOrNull { local ->
            local.syncState == BookmarkSyncState.SYNCED &&
              local.libraryItemId == payload.libraryItemId &&
              local.totalPosition.toLong() == targetSeconds &&
              local.title == payload.title
          }
      if (localMatch != null) return localMatch

      val remoteList =
        try {
          (channel.fetchBookmarks(payload.libraryItemId) as? OperationResult.Success)?.data
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          null
        }
      return remoteList?.firstOrNull { remote ->
        remote.libraryItemId == payload.libraryItemId &&
          remote.totalPosition.toLong() == targetSeconds &&
          remote.title == payload.title
      }
    }

    private suspend fun processBookmarkDelete(
      action: PendingAction,
      generation: Long,
    ): Long? {
      val payload =
        decodeOrNull { bookmarkAdapter.fromJson(action.payload) }
          ?: run {
            markInvalidPayloadBlocked(action, generation)
            return null
          }

      if (outboxGate.generation() != generation) return null

      val target =
        Bookmark(
          libraryItemId = payload.libraryItemId,
          title = payload.title,
          totalPosition = payload.totalPosition,
          createdAt = payload.createdAt,
          syncState = BookmarkSyncState.PENDING_DELETE,
        )

      val result = mediaProvider.providePreferredChannel().dropBookmark(target)
      return if (result.isDeleteSuccess()) {
        outboxGate.withDbLockIfGeneration(generation) {
          if (pendingActions.deleteIfUnchanged(action.id, action.updatedAt)) {
            localCacheRepository.deleteBookmark(payload.libraryItemId, payload.totalPosition)
          }
        }
        null
      } else if (result is OperationResult.Error) {
        handleFailure(action, result.code, generation)
      } else {
        null
      }
    }

    private suspend fun processOfflineSessions(
      offlineRows: List<PendingAction>,
      generation: Long,
    ): Long? {
      val activeSessionId = syncState.value.localSession?.sessionId
      val activeActionId = activeSessionId?.let(PendingActionRepository::offlineSessionActionId)
      val eligibleRows = offlineRows.filterNot { it.id == activeActionId }

      val outcome = offlineSessionSyncService.uploadOnce(excluding = activeSessionId)
      if (outboxGate.generation() != generation) return null

      return when (outcome) {
        OfflineSessionUploadResult.Acknowledged -> {
          null
        }

        is OfflineSessionUploadResult.TransientError -> {
          val firstEligible = eligibleRows.firstOrNull() ?: return null
          handleFailure(firstEligible, outcome.error, generation)
        }

        is OfflineSessionUploadResult.PermanentError -> {
          val now = System.currentTimeMillis()
          outboxGate.withDbLockIfGeneration(generation) {
            eligibleRows.forEach { row ->
              pendingActions.markFailure(
                id = row.id,
                expectedUpdatedAt = row.updatedAt,
                lastError = outcome.error.toString(),
                state = PendingActionState.BLOCKED,
                now = now,
              )
            }
          }
          null
        }
      }
    }

    private suspend fun handleFailure(
      action: PendingAction,
      error: OperationError,
      generation: Long,
    ): Long? {
      val permanent = !error.isTransientFailure()
      val targetState = if (permanent) PendingActionState.BLOCKED else PendingActionState.PENDING
      val now = System.currentTimeMillis()

      val committed =
        outboxGate.withDbLockIfGeneration(generation) {
          pendingActions.markFailure(
            id = action.id,
            expectedUpdatedAt = action.updatedAt,
            lastError = error.toString(),
            state = targetState,
            now = now,
          )
          true
        }
      if (committed == null) return null

      return if (permanent) null else retryDelayProvider(action.attempts)
    }

    private suspend fun markInvalidPayloadBlocked(
      action: PendingAction,
      generation: Long,
    ): Boolean? =
      outboxGate.withDbLockIfGeneration(generation) {
        pendingActions.markFailure(
          id = action.id,
          expectedUpdatedAt = action.updatedAt,
          lastError = "Invalid outbox payload",
          state = PendingActionState.BLOCKED,
          now = System.currentTimeMillis(),
        )
      }

    private fun shouldFallbackToSingleProgress(
      error: OperationError,
      batchSize: Int,
    ): Boolean =
      when (error) {
        OperationError.NotFoundError,
        OperationError.UnsupportedError,
        -> {
          true
        }

        is OperationError.HttpError -> {
          error.code == HTTP_NOT_FOUND ||
            error.code == HTTP_METHOD_NOT_ALLOWED ||
            (batchSize > 1 && (error.code == HTTP_BAD_REQUEST || error.code == HTTP_UNPROCESSABLE_ENTITY))
        }

        else -> {
          false
        }
      }

    private fun OperationResult<Unit>.isDeleteSuccess(): Boolean =
      when (this) {
        is OperationResult.Success -> {
          true
        }

        is OperationResult.Error -> {
          code == OperationError.NotFoundError ||
            (code as? OperationError.HttpError)?.code == HTTP_NOT_FOUND
        }
      }

    private fun ProgressUpdatePayload.toBatchUpdateRequest(): UpdateMediaProgressRequest =
      if (isFinished == true) {
        UpdateMediaProgressRequest(
          libraryItemId = libraryItemId,
          isFinished = true,
        )
      } else {
        UpdateMediaProgressRequest(
          libraryItemId = libraryItemId,
          isFinished = isFinished,
          currentTime = currentTime,
          progress = progress,
        )
      }

    private fun ProgressUpdatePayload.toSingleUpdateRequest(): UpdateMediaProgressRequest =
      if (isFinished == true) {
        UpdateMediaProgressRequest(isFinished = true)
      } else {
        UpdateMediaProgressRequest(
          isFinished = isFinished,
          currentTime = currentTime,
          progress = progress,
        )
      }

    private inline fun <T> decodeOrNull(block: () -> T?): T? =
      try {
        block()
      } catch (ex: Exception) {
        Timber.w(ex, "Unable to decode outbox action payload")
        null
      }

    private companion object {
      private const val MAX_PROGRESS_BATCH_SIZE = 50
      private const val HTTP_BAD_REQUEST = 400
      private const val HTTP_NOT_FOUND = 404
      private const val HTTP_METHOD_NOT_ALLOWED = 405
      private const val HTTP_CONFLICT = 409
      private const val HTTP_UNPROCESSABLE_ENTITY = 422
    }
  }
