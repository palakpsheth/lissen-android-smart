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
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.OfflineSession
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
import java.util.concurrent.atomic.AtomicInteger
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
    private val cachedFinishedMarkProvider: CachedFinishedMarkProvider,
  ) : RunningComponent {
    private val progressAdapter = moshi.adapter(ProgressUpdatePayload::class.java)
    private val bookmarkAdapter = moshi.adapter(BookmarkPayload::class.java)
    private val offlineSessionAdapter = moshi.adapter(OfflineSession::class.java)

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
    private val finishedMarkAttempts = AtomicInteger(0)

    internal var retryDelayProvider: (Int) -> Long = ::retryDelayMillis

    override fun onCreate() {
      pendingActions.setOnEnqueued { requestDrain() }
      cachedFinishedMarkProvider.setOnRetryNeeded { requestDrain() }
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
            } else {
              finishedMarkAttempts.set(0)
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
      finishedMarkAttempts.set(0)
      val jobToCancel =
        synchronized(jobLock) {
          drainRequested = false
          drainJob.also { drainJob = null }
        }
      jobToCancel?.cancelAndJoin()
      finishedMarkAttempts.set(0)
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
            if (!isNetworkOnline()) {
              finishedMarkAttempts.set(0)
              break
            }
            if (!waitForBackoffOrWake(delayMs)) {
              finishedMarkAttempts.set(0)
              break
            }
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

      val primaryActions = actions.filterNot { it.isPositionUpdate() }
      val positionActions = actions.filter { it.isPositionUpdate() }

      var offlineSessionsAttempted = false
      var index = 0

      while (index < primaryActions.size) {
        if (outboxGate.generation() != generation) return null
        val action = primaryActions[index]

        when (action.type) {
          PendingActionType.PROGRESS_UPDATE -> {
            val batchEnd = findConsecutiveProgressEnd(primaryActions, index)
            val slice = primaryActions.subList(index, batchEnd)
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
              val retryDelay = processOfflineSessions(generation)
              if (retryDelay != null) return retryDelay
            }
            index++
          }
        }
      }

      var posIndex = 0
      while (posIndex < positionActions.size) {
        if (outboxGate.generation() != generation) return null
        val batchEnd = minOf(posIndex + MAX_PROGRESS_BATCH_SIZE, positionActions.size)
        val slice = positionActions.subList(posIndex, batchEnd)
        val retryDelay = processProgressSlice(slice, generation)
        if (retryDelay != null) return retryDelay
        posIndex = batchEnd
      }

      if (outboxGate.generation() != generation) return null
      val markErrors = mediaProvider.uploadFinishedMarks()
      if (outboxGate.generation() != generation) return null

      return if (markErrors.any { it.isTransientFailure() }) {
        retryDelayProvider(finishedMarkAttempts.getAndIncrement())
      } else {
        finishedMarkAttempts.set(0)
        null
      }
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
        if (outboxGate.generation() != generation) {
          flushProgressInvalidation(succeededIds, generation)
          return null
        }
        val progressId = payload.deleteProgressId ?: continue
        var aborted = false
        val delay =
          withProgressAccess(listOf(payload.libraryItemId)) {
            val stillCurrent = isRowStillCurrent(row, generation)
            if (stillCurrent == null) {
              aborted = true
              return@withProgressAccess null
            }
            if (!stillCurrent) {
              return@withProgressAccess null
            }

            val result = mediaProvider.deleteMediaProgress(progressId)
            if (result.isDeleteSuccess()) {
              val deleted =
                outboxGate.withDbLockIfGeneration(generation) {
                  pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
                }
              if (deleted == null) {
                aborted = true
                return@withProgressAccess null
              }
              if (deleted) {
                succeededIds += payload.libraryItemId
              }
              null
            } else if (result is OperationResult.Error) {
              handleFailure(row, result.code, generation)
            } else {
              null
            }
          }
        if (aborted) {
          flushProgressInvalidation(succeededIds, generation)
          return null
        }
        if (delay != null) {
          flushProgressInvalidation(succeededIds, generation)
          return delay
        }
      }

      if (patchRows.isNotEmpty()) {
        if (outboxGate.generation() != generation) {
          flushProgressInvalidation(succeededIds, generation)
          return null
        }

        var aborted = false
        val delay =
          withProgressAccess(patchRows.map { (_, payload) -> payload.libraryItemId }) {
            val activePatchRows =
              outboxGate.withDbLockIfGeneration(generation) {
                val currentPending = pendingActions.fetchPending()
                val currentById = currentPending.associateBy { it.id }
                patchRows.filter { (row, payload) ->
                  val stillCurrent = currentById[row.id]?.updatedAt == row.updatedAt
                  if (!stillCurrent) {
                    false
                  } else if (row.isPositionUpdate() && isPositionSuperseded(row, payload.libraryItemId, currentPending)) {
                    pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
                    false
                  } else {
                    true
                  }
                }
              }
            if (activePatchRows == null) {
              aborted = true
              return@withProgressAccess null
            }
            if (activePatchRows.isEmpty()) {
              return@withProgressAccess null
            }

            for ((row, payload) in activePatchRows) {
              if (row.isPositionUpdate()) {
                cachedFinishedMarkProvider.expectReset(payload.libraryItemId, generation)
                if (outboxGate.generation() != generation) {
                  aborted = true
                  return@withProgressAccess null
                }
              }
            }

            val requests = activePatchRows.map { (_, payload) -> payload.toBatchUpdateRequest() }
            when (val batchResult = mediaProvider.batchUpdateMediaProgress(requests)) {
              is OperationResult.Success -> {
                val deletedIds =
                  outboxGate.withDbLockIfGeneration(generation) {
                    activePatchRows.mapNotNull { (row, payload) ->
                      if (pendingActions.deleteIfUnchanged(row.id, row.updatedAt)) {
                        payload.libraryItemId
                      } else {
                        null
                      }
                    }
                  }
                if (deletedIds == null) {
                  aborted = true
                  return@withProgressAccess null
                }
                succeededIds += deletedIds
                null
              }

              is OperationResult.Error -> {
                if (shouldFallbackToSingleProgress(batchResult.code, activePatchRows.size)) {
                  for ((row, payload) in activePatchRows) {
                    val stillCurrent = isRowStillCurrent(row, generation)
                    if (stillCurrent == null) {
                      aborted = true
                      return@withProgressAccess null
                    }
                    if (!stillCurrent) continue

                    val singleResult =
                      mediaProvider.updateMediaProgress(
                        payload.libraryItemId,
                        payload.toSingleUpdateRequest(),
                      )
                    when (singleResult) {
                      is OperationResult.Success -> {
                        val deleted =
                          outboxGate.withDbLockIfGeneration(generation) {
                            pendingActions.deleteIfUnchanged(row.id, row.updatedAt)
                          }
                        if (deleted == null) {
                          aborted = true
                          return@withProgressAccess null
                        }
                        if (deleted) {
                          succeededIds += payload.libraryItemId
                        }
                      }

                      is OperationResult.Error -> {
                        val singleDelay = handleFailure(row, singleResult.code, generation)
                        if (singleDelay != null) {
                          return@withProgressAccess singleDelay
                        }
                      }
                    }
                  }
                  null
                } else if (batchResult.code.isTransientFailure()) {
                  handleFailure(activePatchRows.first().first, batchResult.code, generation)
                } else {
                  for ((row, _) in activePatchRows) {
                    handleFailure(row, batchResult.code, generation)
                  }
                  null
                }
              }
            }
          }

        if (aborted) {
          flushProgressInvalidation(succeededIds, generation)
          return null
        }
        if (delay != null) {
          flushProgressInvalidation(succeededIds, generation)
          return delay
        }
      }

      flushProgressInvalidation(succeededIds, generation)
      return null
    }

    private suspend fun <T> withProgressAccess(
      bookIds: Collection<String>,
      block: suspend () -> T,
    ): T = cachedFinishedMarkProvider.withBookProgressAccess(bookIds, block)

    private suspend fun isRowStillCurrent(
      row: PendingAction,
      generation: Long,
    ): Boolean? =
      outboxGate.withDbLockIfGeneration(generation) {
        pendingActions.fetchById(row.id)?.let { current ->
          current.state == PendingActionState.PENDING && current.updatedAt == row.updatedAt
        } == true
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

    private suspend fun processOfflineSessions(generation: Long): Long? {
      val initialSnapshot =
        outboxGate.withDbLockIfGeneration(generation) {
          val activeSessionId = syncState.value.localSession?.sessionId
          val activeActionId = activeSessionId?.let(PendingActionRepository::offlineSessionActionId)
          val rows =
            pendingActions
              .fetchPending()
              .filter { it.type == PendingActionType.OFFLINE_SESSION && it.id != activeActionId }
          activeSessionId to rows
        } ?: return null

      val (_, initialRows) = initialSnapshot
      if (initialRows.isEmpty()) return null

      val initialBookIds =
        initialRows
          .mapNotNull { row ->
            decodeOrNull { offlineSessionAdapter.fromJson(row.payload) }
              ?.libraryItemId
              ?.takeIf { it.isNotBlank() }
          }.toSet()

      var lockedRows = initialRows
      var aborted = false
      val (outcome, uploadedBookIds) =
        withProgressAccess(initialBookIds) {
          val refreshedSnapshot =
            outboxGate.withDbLockIfGeneration(generation) {
              val activeSessionId = syncState.value.localSession?.sessionId
              val activeActionId = activeSessionId?.let(PendingActionRepository::offlineSessionActionId)
              val rows =
                pendingActions
                  .fetchPending()
                  .filter { row ->
                    if (row.type != PendingActionType.OFFLINE_SESSION || row.id == activeActionId) {
                      false
                    } else {
                      val bookId =
                        decodeOrNull { offlineSessionAdapter.fromJson(row.payload) }
                          ?.libraryItemId
                          ?.takeIf { it.isNotBlank() }
                      bookId == null || bookId in initialBookIds
                    }
                  }
              activeSessionId to rows
            }
          if (refreshedSnapshot == null) {
            aborted = true
            return@withProgressAccess OfflineSessionUploadResult.Acknowledged to emptySet()
          }
          val (activeSessionId, currentRows) = refreshedSnapshot
          if (currentRows.isEmpty()) {
            lockedRows = emptyList()
            return@withProgressAccess OfflineSessionUploadResult.Acknowledged to emptySet()
          }
          val validRows = mutableListOf<PendingAction>()
          val decodedSessions = mutableListOf<OfflineSession>()
          val invalidRows = mutableListOf<PendingAction>()
          for (row in currentRows) {
            val session = decodeOrNull { offlineSessionAdapter.fromJson(row.payload) }
            if (session != null) {
              validRows += row
              decodedSessions += session
            } else {
              invalidRows += row
            }
          }
          for (invalidRow in invalidRows) {
            if (markInvalidPayloadBlocked(invalidRow, generation) == null) {
              aborted = true
              return@withProgressAccess OfflineSessionUploadResult.Acknowledged to emptySet()
            }
          }
          lockedRows = validRows
          if (decodedSessions.isEmpty()) {
            return@withProgressAccess OfflineSessionUploadResult.Acknowledged to emptySet()
          }
          offlineSessionSyncService.uploadOnceWithIds(
            excluding = activeSessionId,
            snapshot = decodedSessions.sortedBy { it.startedAt },
            expectedGeneration = generation,
          )
        }
      if (aborted || outboxGate.generation() != generation) return null

      return when (outcome) {
        OfflineSessionUploadResult.Acknowledged -> {
          flushProgressInvalidation(uploadedBookIds, generation)
          null
        }

        is OfflineSessionUploadResult.TransientError -> {
          flushProgressInvalidation(uploadedBookIds, generation)
          val remainingTarget =
            outboxGate.withDbLockIfGeneration(generation) {
              val currentById = pendingActions.fetchPending().associateBy { it.id }
              lockedRows.firstOrNull { currentById[it.id]?.updatedAt == it.updatedAt }
                ?: lockedRows.firstOrNull()
            } ?: return null
          handleFailure(remainingTarget, outcome.error, generation)
        }

        is OfflineSessionUploadResult.PermanentError -> {
          flushProgressInvalidation(uploadedBookIds, generation)
          val now = System.currentTimeMillis()
          outboxGate.withDbLockIfGeneration(generation) {
            lockedRows.forEach { row ->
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

    private fun PendingAction.isPositionUpdate(): Boolean =
      type == PendingActionType.PROGRESS_UPDATE &&
        id.startsWith(PendingActionRepository.POSITION_PREFIX)

    private fun isPositionSuperseded(
      positionRow: PendingAction,
      bookId: String,
      currentPending: List<PendingAction>,
    ): Boolean {
      val manualId = PendingActionRepository.progressActionId(bookId)
      return currentPending.any { candidate ->
        when {
          candidate.id == manualId -> {
            candidate.updatedAt >= positionRow.updatedAt || candidate.createdAt > positionRow.createdAt
          }

          candidate.type == PendingActionType.OFFLINE_SESSION -> {
            val session = decodeOrNull { offlineSessionAdapter.fromJson(candidate.payload) }
            session != null &&
              session.libraryItemId == bookId &&
              (
                candidate.updatedAt > positionRow.updatedAt ||
                  session.updatedAt > positionRow.createdAt ||
                  candidate.createdAt > positionRow.createdAt
              )
          }

          else -> {
            false
          }
        }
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
          duration = duration,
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
          duration = duration,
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
