package org.grakovne.lissen.content.cache.persistent.api

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.accumulateOfflineSession
import timber.log.Timber
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OfflineSessionRepository
  @Inject
  constructor(
    private val pendingActions: PendingActionRepository,
    private val outboxGate: OutboxGate,
  ) {
    constructor(pendingActions: PendingActionRepository) : this(pendingActions, OutboxGate())

    private val adapter = moshi.adapter(OfflineSession::class.java)

    suspend fun record(
      sessionId: String,
      item: DetailedItem,
      libraryType: LibraryType,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean = false,
      notifyEnqueued: Boolean = true,
    ): Boolean =
      record(
        sessionId = sessionId,
        item = item,
        libraryType = libraryType,
        chapterIndex = chapterIndex,
        progress = progress,
        timeListened = timeListened,
        allowZeroListening = allowZeroListening,
        notifyEnqueued = notifyEnqueued,
        expectedGeneration = outboxGate.generation(),
      )

    suspend fun record(
      sessionId: String,
      item: DetailedItem,
      libraryType: LibraryType,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean,
      notifyEnqueued: Boolean,
      expectedGeneration: Long,
    ): Boolean {
      val actionId = PendingActionRepository.offlineSessionActionId(sessionId)
      val recorded =
        outboxGate.withDbLockIfGeneration(expectedGeneration) {
          currentCoroutineContext().ensureActive()
          val existing =
            pendingActions
              .fetchById(actionId)
              ?.takeIf { it.type == PendingActionType.OFFLINE_SESSION }
              ?.let { decodeSession(it.payload) }
          val now = Instant.now().toEpochMilli()

          val session =
            accumulateOfflineSession(
              existing = existing,
              sessionId = sessionId,
              item = item,
              libraryType = libraryType,
              chapterIndex = chapterIndex,
              progress = progress,
              timeListened = timeListened,
              now = now,
              allowZeroListening = allowZeroListening,
            ) ?: return@withDbLockIfGeneration false

          Timber.d(
            "Recording offline session $sessionId for ${item.id}: position=${session.currentTime.toInt()}s, listened=${session.timeListening.toInt()}s",
          )
          pendingActions.enqueueOfflineSession(session, now = now, notifyEnqueued = false)
          true
        } == true

      if (recorded && notifyEnqueued) {
        pendingActions.notifyEnqueued()
      }
      return recorded
    }

    suspend fun fetch(): List<OfflineSession> =
      pendingActions
        .fetchPending()
        .asSequence()
        .filter { it.type == PendingActionType.OFFLINE_SESSION && it.state == PendingActionState.PENDING }
        .mapNotNull { decodeSession(it.payload) }
        .sortedBy { it.startedAt }
        .toList()

    suspend fun pendingLibraryItemIds(): Set<String> =
      pendingActions
        .fetchPending()
        .asSequence()
        .filter { it.type == PendingActionType.OFFLINE_SESSION && it.state == PendingActionState.PENDING }
        .mapNotNull { decodeSession(it.payload)?.libraryItemId?.takeIf(String::isNotBlank) }
        .toSet()

    suspend fun hasSessions(libraryItemId: String): Boolean = libraryItemId.isNotBlank() && libraryItemId in pendingLibraryItemIds()

    suspend fun drop(ids: Collection<String>) {
      if (ids.isEmpty()) return
      pendingActions.deleteByIds(ids.map(PendingActionRepository::offlineSessionActionId))
    }

    /** The rows belong to one login. Both a logout and a new login drop them. */
    suspend fun dropAll() {
      pendingActions.dropOfflineSessions()
      Timber.d("Dropped offline session(s)")
    }

    private fun decodeSession(payload: String): OfflineSession? =
      runCatching { adapter.fromJson(payload) }
        .onFailure { Timber.w(it, "Unable to decode offline session payload") }
        .getOrNull()
  }
