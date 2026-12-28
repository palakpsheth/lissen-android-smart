package org.grakovne.lissen.content.cache.temporary

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfChannelProvider
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ProgressVersionTracker
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.channel.common.isTransientFailure
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

@Singleton
class CachedFinishedMarkProvider
  private constructor(
    private val channelProvider: AudiobookshelfChannelProvider,
    private val localCacheRepository: LocalCacheRepository,
    private val refreshScope: RefreshScope,
    private val conditionalCache: ConditionalCache,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val outboxGate: OutboxGate,
    private val apiHttpCache: ApiHttpCache?,
    private val networkService: NetworkService?,
    private val progressVersionTracker: ProgressVersionTracker,
  ) {
    @Inject
    constructor(
      channelProvider: AudiobookshelfChannelProvider,
      localCacheRepository: LocalCacheRepository,
      refreshScope: RefreshScope,
      conditionalCache: ConditionalCache,
      apiHttpCache: ApiHttpCache,
      progressChangeNotifier: ProgressChangeNotifier,
      outboxGate: OutboxGate,
      networkService: NetworkService,
      progressVersionTracker: ProgressVersionTracker,
    ) : this(
      channelProvider,
      localCacheRepository,
      refreshScope,
      conditionalCache,
      progressChangeNotifier,
      outboxGate,
      apiHttpCache,
      networkService,
      progressVersionTracker,
    )

    constructor(
      channelProvider: AudiobookshelfChannelProvider,
      localCacheRepository: LocalCacheRepository,
    ) : this(
      channelProvider,
      localCacheRepository,
      RefreshScope(),
      ConditionalCache(),
      ProgressChangeNotifier(),
      OutboxGate(),
      null,
      null,
      ProgressVersionTracker(),
    )

    private val supervisorJob = SupervisorJob()

    private val scope =
      CoroutineScope(
        supervisorJob + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Finished mark background upload failed")
          },
      )

    // a mark and a progress sync of one book undo each other on the server, so they never run at the same time;
    // never cleaned up: a lock is tiny, and there are at most as many as books synced since the start
    private val serverAccess = ConcurrentHashMap<String, Mutex>()

    // marks a sync has dropped on the server: bringing them back changes nothing for the user
    private val restored = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var onRetryNeeded: (() -> Unit)? = null

    private val _changes = MutableStateFlow(0L)

    /** Grows when the user changes a mark, here or elsewhere, and once more when a change made here reaches the server. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    fun setOnRetryNeeded(listener: (() -> Unit)?) {
      onRetryNeeded = listener
    }

    suspend fun cancelPendingAndReset() {
      while (true) {
        val children = supervisorJob.children.toList()
        if (children.isEmpty()) break
        supervisorJob.cancelChildren()
        children.forEach { it.join() }
      }
      restored.clear()
      progressVersionTracker.reset()
    }

    suspend fun <T> withBookProgressAccess(
      bookIds: Collection<String>,
      block: suspend () -> T,
    ): T {
      val sortedIds =
        bookIds
          .asSequence()
          .filter { it.isNotBlank() }
          .distinct()
          .sorted()
          .toList()
      if (sortedIds.isEmpty()) return block()

      val acquired = ArrayList<Mutex>(sortedIds.size)
      return try {
        for (id in sortedIds) {
          val mutex = serverAccess.computeIfAbsent(id) { Mutex() }
          mutex.lock()
          acquired += mutex
        }
        block()
      } finally {
        for (index in acquired.lastIndex downTo 0) {
          acquired[index].unlock()
        }
      }
    }

    fun finishedFlow(libraryItemId: String): Flow<Boolean> = localCacheRepository.finishedFlow(libraryItemId)

    suspend fun setFinished(
      item: DetailedItem,
      finished: Boolean,
      totalPosition: Double,
    ) {
      Timber.d("Setting finished=$finished (local-first) for ${item.id} at position=${totalPosition.toInt()}s")
      val generation = outboxGate.generation()
      val committed =
        outboxGate.withDbLockIfGeneration(generation) {
          localCacheRepository.setFinished(item, finished, totalPosition)
          true
        }
      if (committed == null) return

      restored.remove(item.id)
      notifyMarkChanged(item.id)

      uploadAsync(item.id, generation)
    }

    /** Uploads a pending mark, or else takes over what the server knows. */
    suspend fun refresh(libraryItemId: String) {
      if (networkService != null && !networkService.isNetworkAvailable()) return
      val generation = outboxGate.generation()

      withBookProgressAccess(listOf(libraryItemId)) {
        if (outboxGate.generation() != generation) return@withBookProgressAccess
        if (networkService != null && !networkService.isNetworkAvailable()) return@withBookProgressAccess

        when (uploadInternal(libraryItemId, generation)) {
          UploadOutcome.Done -> {
            val shouldAdopt =
              outboxGate.withDbLockIfGeneration(generation) {
                !localCacheRepository.hasPendingProgressAction(libraryItemId)
              } == true
            if (shouldAdopt) {
              adoptServerState(libraryItemId, generation)
            }
          }

          UploadOutcome.DeferredForOfflineSession,
          UploadOutcome.Aborted,
          is UploadOutcome.Failed,
          -> {
            // keep the mark pending so it is retried
          }
        }
      }
    }

    suspend fun uploadPending(): List<OperationError> {
      val generation = outboxGate.generation()
      val pendingIds =
        outboxGate.withDbLockIfGeneration(generation) {
          localCacheRepository.fetchPendingFinishedMarks()
        } ?: return emptyList()

      val errors = mutableListOf<OperationError>()
      for (id in pendingIds) {
        if (outboxGate.generation() != generation) break
        val outcome =
          withBookProgressAccess(listOf(id)) {
            uploadInternal(id, generation)
          }
        if (outcome is UploadOutcome.Failed) {
          errors += outcome.error
        }
      }
      return errors
    }

    /** The server drops the mark when [sync] moves the position, so the mark is uploaded again after it. */
    suspend fun <T> keepingMark(
      libraryItemId: String,
      sync: suspend () -> OperationResult<T>,
    ): OperationResult<T> {
      val generation = outboxGate.generation()
      return withBookProgressAccess(listOf(libraryItemId)) {
        if (outboxGate.generation() != generation) {
          return@withBookProgressAccess OperationResult.Error(OperationError.InternalError, "session reset")
        }
        expectReset(libraryItemId, generation)
        if (outboxGate.generation() != generation) {
          return@withBookProgressAccess OperationResult.Error(OperationError.InternalError, "session reset")
        }

        // a sync cancelled by a switch to another book may have reached the server too; only NetworkError or
        // NotFoundError becomes an offline session in PlaybackSynchronizationService, which uploads before the mark
        var deferredToOfflineSession = false
        try {
          sync().also { result ->
            deferredToOfflineSession =
              result is OperationResult.Error &&
              (result.code == OperationError.NetworkError || result.code == OperationError.NotFoundError)
          }
        } finally {
          if (!deferredToOfflineSession && outboxGate.generation() == generation) {
            uploadAsync(libraryItemId, generation)
          }
        }
      }
    }

    /** Without the mark on the server, [uploadPending] is to bring it back. */
    suspend fun expectReset(
      libraryItemId: String,
      generation: Long = outboxGate.generation(),
    ) {
      val reset =
        outboxGate.withDbLockIfGeneration(generation) {
          localCacheRepository.updateFinishedMark(
            libraryItemId = libraryItemId,
            from = FinishedMarkSyncState.SYNCED,
            to = FinishedMarkSyncState.PENDING_CREATE,
          )
        } == true

      if (reset && outboxGate.generation() == generation) {
        restored.add(libraryItemId)
      }
    }

    private fun uploadAsync(
      libraryItemId: String,
      generation: Long,
    ) {
      scope.launch {
        if (outboxGate.generation() != generation) return@launch
        val outcome =
          withBookProgressAccess(listOf(libraryItemId)) {
            uploadInternal(libraryItemId, generation)
          }
        if (
          outcome is UploadOutcome.Failed &&
          outboxGate.generation() == generation &&
          outcome.error.isTransientFailure()
        ) {
          onRetryNeeded?.invoke()
        }
      }
    }

    private suspend fun uploadInternal(
      libraryItemId: String,
      generation: Long,
    ): UploadOutcome {
      if (outboxGate.generation() != generation) return UploadOutcome.Aborted

      val (hasOffline, mark) =
        outboxGate.withDbLockIfGeneration(generation) {
          val offline = localCacheRepository.hasOfflineSessions(libraryItemId)
          val stored = if (offline) null else localCacheRepository.fetchFinishedMark(libraryItemId)
          offline to stored
        } ?: return UploadOutcome.Aborted

      // the server ignores the position of a session older than its last change of the progress
      if (hasOffline) {
        return UploadOutcome.DeferredForOfflineSession
      }

      if (mark == null || mark.syncState == FinishedMarkSyncState.SYNCED) {
        return UploadOutcome.Done
      }

      if (outboxGate.generation() != generation) return UploadOutcome.Aborted
      if (networkService != null && !networkService.isNetworkAvailable()) {
        return UploadOutcome.Failed(OperationError.NetworkError)
      }

      val channel = channelProvider.provideMediaChannel(LibraryType.LIBRARY)

      return when (mark.syncState) {
        FinishedMarkSyncState.SYNCED -> {
          UploadOutcome.Done
        }

        FinishedMarkSyncState.PENDING_CREATE -> {
          when (val result = channel.createFinishedMark(libraryItemId, mark.markedAt)) {
            is OperationResult.Success -> {
              val synced =
                outboxGate.withDbLockIfGeneration(generation) {
                  localCacheRepository.updateFinishedMark(
                    libraryItemId = libraryItemId,
                    from = mark.syncState,
                    to = FinishedMarkSyncState.SYNCED,
                    markedAt = mark.markedAt,
                  )
                } ?: return UploadOutcome.Aborted

              invalidateProgressCaches()
              if (synced && !restored.remove(libraryItemId)) {
                notifyMarkChanged(libraryItemId)
              }
              UploadOutcome.Done
            }

            is OperationResult.Error -> {
              UploadOutcome.Failed(result.code)
            }
          }
        }

        FinishedMarkSyncState.PENDING_DELETE -> {
          val progressResult = refreshScope.revalidating { channel.fetchProgress(libraryItemId) }
          when (progressResult) {
            is OperationResult.Success -> dropOnServer(mark, progressResult.data, generation)
            is OperationResult.Error -> UploadOutcome.Failed(progressResult.code)
          }
        }
      }
    }

    private suspend fun dropOnServer(
      mark: FinishedMark,
      serverProgress: MediaProgress?,
      generation: Long,
    ): UploadOutcome {
      if (outboxGate.generation() != generation) return UploadOutcome.Aborted

      val fetchedLocal =
        outboxGate.withDbLockIfGeneration(generation) {
          val stillCurrent =
            localCacheRepository.fetchFinishedMark(mark.libraryItemId)?.let { current ->
              current.syncState == FinishedMarkSyncState.PENDING_DELETE && current.markedAt == mark.markedAt
            } == true
          if (!stillCurrent) {
            null to false
          } else {
            localCacheRepository.fetchPlayingItemProgress(mark.libraryItemId) to true
          }
        } ?: return UploadOutcome.Aborted
      if (!fetchedLocal.second) return UploadOutcome.Done
      val localProgress = fetchedLocal.first

      // listened to elsewhere since: the server has dropped the mark itself and knows a newer position
      if (serverProgress != null && serverProgress.isResumedAfter(localProgress)) {
        val dropped =
          outboxGate.withDbLockIfGeneration(generation) {
            val wasDropped = localCacheRepository.dropFinishedMark(mark.libraryItemId, mark.syncState, mark.markedAt)
            if (wasDropped) {
              localCacheRepository.adoptProgress(mark.libraryItemId, serverProgress)
            }
            wasDropped
          } ?: return UploadOutcome.Aborted

        invalidateProgressCaches()
        if (dropped) {
          notifyMarkChanged(mark.libraryItemId)
        }
        return UploadOutcome.Done
      }

      if (outboxGate.generation() != generation) return UploadOutcome.Aborted
      if (networkService != null && !networkService.isNetworkAvailable()) {
        return UploadOutcome.Failed(OperationError.NetworkError)
      }

      val result =
        channelProvider
          .provideMediaChannel(LibraryType.LIBRARY)
          .dropFinishedMark(
            libraryItemId = mark.libraryItemId,
            currentTime = localProgress?.currentTime ?: mark.currentTime,
            duration = mark.duration,
          )

      return when (result) {
        is OperationResult.Success -> {
          val dropped =
            outboxGate.withDbLockIfGeneration(generation) {
              localCacheRepository.dropFinishedMark(mark.libraryItemId, mark.syncState, mark.markedAt)
            } ?: return UploadOutcome.Aborted

          invalidateProgressCaches()
          if (dropped) {
            notifyMarkChanged(mark.libraryItemId)
          }
          UploadOutcome.Done
        }

        is OperationResult.Error -> {
          UploadOutcome.Failed(result.code)
        }
      }
    }

    // position 0 is what a drop interrupted halfway leaves on the server
    private fun MediaProgress.isResumedAfter(local: MediaProgress?) =
      !isFinished && currentTime > 0 && lastUpdate > (local?.lastUpdate ?: 0)

    private suspend fun adoptServerState(
      libraryItemId: String,
      generation: Long,
    ) {
      if (outboxGate.generation() != generation) return
      if (networkService != null && !networkService.isNetworkAvailable()) return

      val result =
        refreshScope.revalidating {
          channelProvider
            .provideMediaChannel(LibraryType.LIBRARY)
            .fetchProgress(libraryItemId)
        }

      result.foldAsync(
        onSuccess = { progress ->
          val droppedElsewhere =
            outboxGate.withDbLockIfGeneration(generation) {
              if (localCacheRepository.hasPendingProgressAction(libraryItemId)) {
                false
              } else {
                val dropped =
                  progress?.isFinished != true &&
                    localCacheRepository.dropFinishedMark(libraryItemId, FinishedMarkSyncState.SYNCED)
                localCacheRepository.adoptProgress(libraryItemId, progress)
                dropped
              }
            } ?: return@foldAsync

          if (droppedElsewhere) {
            invalidateProgressCaches()
            notifyMarkChanged(libraryItemId)
          }
        },
        onFailure = { },
      )
    }

    private suspend fun invalidateProgressCaches() {
      progressVersionTracker.invalidate()
      conditionalCache.invalidateAll()
      apiHttpCache?.evictProgressPaths()
    }

    private fun notifyMarkChanged(libraryItemId: String) {
      _changes.update { it + 1 }
      progressChangeNotifier.notify(setOf(libraryItemId), fromFinishedMark = true)
    }

    private sealed interface UploadOutcome {
      data object Done : UploadOutcome

      data object DeferredForOfflineSession : UploadOutcome

      data object Aborted : UploadOutcome

      data class Failed(
        val error: OperationError,
      ) : UploadOutcome
    }
  }
