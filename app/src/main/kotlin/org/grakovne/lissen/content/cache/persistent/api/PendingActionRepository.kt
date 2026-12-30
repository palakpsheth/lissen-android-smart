package org.grakovne.lissen.content.cache.persistent.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.ProgressUpdatePayload
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PendingActionRepository
  @Inject
  constructor(
    private val dao: PendingActionDao,
    private val outboxGate: OutboxGate,
  ) {
    constructor(dao: PendingActionDao) : this(dao, OutboxGate())

    private val progressAdapter = moshi.adapter(ProgressUpdatePayload::class.java)
    private val bookmarkAdapter = moshi.adapter(BookmarkPayload::class.java)
    private val offlineSessionAdapter = moshi.adapter(OfflineSession::class.java)
    private val lastWriteToken = AtomicLong(0L)

    @Volatile
    private var onEnqueued: (() -> Unit)? = null

    private fun nextWriteToken(
      now: Long,
      existingUpdatedAt: Long?,
    ): Long =
      lastWriteToken.updateAndGet { prev ->
        val gateToken = outboxGate.nextWriteToken(now, existingUpdatedAt)
        maxOf(now, (existingUpdatedAt ?: 0L) + 1L, prev + 1L, gateToken)
      }

    fun setOnEnqueued(listener: (() -> Unit)?) {
      onEnqueued = listener
    }

    fun notifyEnqueued() {
      onEnqueued?.invoke()
    }

    private suspend fun resolveRetainedDeleteProgressCreatedAt(libraryItemId: String): Long? {
      if (libraryItemId.isBlank()) return null
      val progressId = progressActionId(libraryItemId)
      val existing = dao.fetchById(progressId)?.takeIf { it.id == progressId } ?: return null
      val decoded = runCatching { progressAdapter.fromJson(existing.payload) }.getOrNull()
      return if (decoded != null && !decoded.deleteProgressId.isNullOrBlank()) {
        existing.createdAt
      } else {
        dao.delete(progressId)
        null
      }
    }

    suspend fun enqueueProgressUpdates(
      payloads: List<ProgressUpdatePayload>,
      now: Long = System.currentTimeMillis(),
    ): List<PendingAction> {
      if (payloads.isEmpty()) return emptyList()

      val actions =
        outboxGate.withDbLock {
          payloads.map { payload ->
            if (payload.libraryItemId.isNotBlank()) {
              dao.delete(positionActionId(payload.libraryItemId))
            }
            val id = progressActionId(payload.libraryItemId)
            val existing = dao.fetchById(id)?.takeIf { it.id == id }
            val entity =
              PendingActionEntity(
                id = id,
                type = PendingActionType.PROGRESS_UPDATE.name,
                payload = progressAdapter.toJson(payload),
                createdAt = now,
                updatedAt = nextWriteToken(now, existing?.updatedAt),
                attempts = 0,
                lastError = null,
                state = PendingActionState.PENDING.name,
              )
            dao.upsert(entity)
            entity.toDomain()
          }
        }

      notifyEnqueued()
      return actions
    }

    suspend fun enqueuePositionUpdate(
      payload: ProgressUpdatePayload,
      now: Long = System.currentTimeMillis(),
      notifyEnqueued: Boolean = true,
    ): PendingAction {
      val id = positionActionId(payload.libraryItemId)
      val payloadJson = progressAdapter.toJson(payload)

      val action =
        outboxGate.withDbLock {
          val retainedDeleteCreatedAt = resolveRetainedDeleteProgressCreatedAt(payload.libraryItemId)
          val createdAt = if (retainedDeleteCreatedAt != null) maxOf(now, retainedDeleteCreatedAt + 1L) else now
          val existing = dao.fetchById(id)?.takeIf { it.id == id }
          val entity =
            PendingActionEntity(
              id = id,
              type = PendingActionType.PROGRESS_UPDATE.name,
              payload = payloadJson,
              createdAt = createdAt,
              updatedAt = nextWriteToken(now, existing?.updatedAt),
              attempts = 0,
              lastError = null,
              state = PendingActionState.PENDING.name,
            )
          dao.upsert(entity)
          entity.toDomain()
        }

      if (notifyEnqueued) {
        notifyEnqueued()
      }
      return action
    }

    suspend fun enqueueBookmarkCreate(
      bookmark: Bookmark,
      now: Long = System.currentTimeMillis(),
      notifyEnqueued: Boolean = true,
    ): PendingAction {
      val positionSeconds = bookmark.totalPosition.toLong()
      val createId = bookmarkCreateActionId(bookmark.libraryItemId, positionSeconds)
      val deleteId = bookmarkDeleteActionId(bookmark.libraryItemId, positionSeconds)
      val payloadJson =
        bookmarkAdapter.toJson(
          BookmarkPayload(
            libraryItemId = bookmark.libraryItemId,
            title = bookmark.title,
            totalPosition = bookmark.totalPosition,
            createdAt = bookmark.createdAt,
          ),
        )

      val action =
        outboxGate.withDbLock {
          dao.delete(deleteId)
          val existing = dao.fetchById(createId)?.takeIf { it.id == createId }
          val entity =
            PendingActionEntity(
              id = createId,
              type = PendingActionType.BOOKMARK_CREATE.name,
              payload = payloadJson,
              createdAt = existing?.createdAt ?: now,
              updatedAt = nextWriteToken(now, existing?.updatedAt),
              attempts = 0,
              lastError = null,
              state = PendingActionState.PENDING.name,
            )
          dao.upsert(entity)
          entity.toDomain()
        }

      if (notifyEnqueued) {
        notifyEnqueued()
      }
      return action
    }

    suspend fun enqueueBookmarkDelete(
      bookmark: Bookmark,
      now: Long = System.currentTimeMillis(),
      notifyEnqueued: Boolean = true,
    ): PendingAction {
      val positionSeconds = bookmark.totalPosition.toLong()
      val createId = bookmarkCreateActionId(bookmark.libraryItemId, positionSeconds)
      val deleteId = bookmarkDeleteActionId(bookmark.libraryItemId, positionSeconds)
      val payloadJson =
        bookmarkAdapter.toJson(
          BookmarkPayload(
            libraryItemId = bookmark.libraryItemId,
            title = bookmark.title,
            totalPosition = bookmark.totalPosition,
            createdAt = bookmark.createdAt,
          ),
        )

      val action =
        outboxGate.withDbLock {
          dao.delete(createId)
          val existing = dao.fetchById(deleteId)?.takeIf { it.id == deleteId }
          val entity =
            PendingActionEntity(
              id = deleteId,
              type = PendingActionType.BOOKMARK_DELETE.name,
              payload = payloadJson,
              createdAt = existing?.createdAt ?: now,
              updatedAt = nextWriteToken(now, existing?.updatedAt),
              attempts = 0,
              lastError = null,
              state = PendingActionState.PENDING.name,
            )
          dao.upsert(entity)
          entity.toDomain()
        }

      if (notifyEnqueued) {
        notifyEnqueued()
      }
      return action
    }

    suspend fun enqueueOfflineSession(
      session: OfflineSession,
      now: Long = System.currentTimeMillis(),
      notifyEnqueued: Boolean = true,
    ): PendingAction {
      val id = offlineSessionActionId(session.id)
      val payloadJson = offlineSessionAdapter.toJson(session)

      val action =
        outboxGate.withDbLock {
          val retainedDeleteCreatedAt =
            if (session.libraryItemId.isNotBlank()) {
              dao.delete(positionActionId(session.libraryItemId))
              resolveRetainedDeleteProgressCreatedAt(session.libraryItemId)
            } else {
              null
            }
          val existing = dao.fetchById(id)?.takeIf { it.id == id }
          val baseCreatedAt = existing?.createdAt ?: session.startedAt
          val createdAt = if (retainedDeleteCreatedAt != null) maxOf(baseCreatedAt, retainedDeleteCreatedAt + 1L) else baseCreatedAt
          val entity =
            PendingActionEntity(
              id = id,
              type = PendingActionType.OFFLINE_SESSION.name,
              payload = payloadJson,
              createdAt = createdAt,
              updatedAt = nextWriteToken(now, existing?.updatedAt),
              attempts = 0,
              lastError = null,
              state = PendingActionState.PENDING.name,
            )
          dao.upsert(entity)
          entity.toDomain()
        }

      if (notifyEnqueued) {
        notifyEnqueued()
      }
      return action
    }

    suspend fun fetchAll(): List<PendingAction> =
      outboxGate.withDbLock {
        dao.fetchAll().mapNotNull { it.toDomainOrNull() }
      }

    suspend fun fetchPending(): List<PendingAction> =
      outboxGate.withDbLock {
        dao.fetchPending().mapNotNull { it.toDomainOrNull() }
      }

    suspend fun fetchById(id: String): PendingAction? =
      outboxGate.withDbLock {
        dao.fetchById(id)?.takeIf { it.id == id }?.toDomainOrNull()
      }

    suspend fun deleteIfUnchanged(
      id: String,
      updatedAt: Long,
    ): Boolean =
      outboxGate.withDbLock {
        dao.deleteIfUnchanged(id, updatedAt) > 0
      }

    suspend fun markFailure(
      id: String,
      expectedUpdatedAt: Long,
      lastError: String?,
      state: PendingActionState,
      now: Long = System.currentTimeMillis(),
    ): Boolean =
      outboxGate.withDbLock {
        val existing = dao.fetchById(id)?.takeIf { it.id == id } ?: return@withDbLock false
        if (existing.updatedAt != expectedUpdatedAt) return@withDbLock false
        dao.updateFailure(
          id = id,
          expectedUpdatedAt = expectedUpdatedAt,
          attempts = existing.attempts + 1,
          lastError = lastError,
          state = state.name,
          updatedAt = nextWriteToken(now, existing.updatedAt),
        ) > 0
      }

    suspend fun resetBlocked() {
      outboxGate.withDbLock {
        dao.resetBlocked()
      }
    }

    suspend fun deleteByIds(ids: Collection<String>) {
      if (ids.isEmpty()) return
      outboxGate.withDbLock {
        ids.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
          dao.deleteByIds(chunk)
        }
      }
    }

    suspend fun pendingBookIds(): Set<String> =
      outboxGate.withDbLock {
        val progressBookIds =
          dao
            .fetchByType(PendingActionType.PROGRESS_UPDATE.name)
            .mapNotNull { entity ->
              runCatching { progressAdapter.fromJson(entity.payload)?.libraryItemId }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: extractProgressBookId(entity.id)
            }
        val offlineSessionBookIds =
          dao
            .fetchByType(PendingActionType.OFFLINE_SESSION.name)
            .mapNotNull { entity ->
              runCatching { offlineSessionAdapter.fromJson(entity.payload)?.libraryItemId }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            }
        (progressBookIds + offlineSessionBookIds).toSet()
      }

    suspend fun dropAll() {
      outboxGate.withDbLock {
        dao.deleteAll()
      }
    }

    suspend fun dropOfflineSessions() {
      outboxGate.withDbLock {
        dao.deleteByType(PendingActionType.OFFLINE_SESSION.name)
      }
    }

    fun observeCount(id: String): Flow<Int> =
      dao.observeById(id).map { entity ->
        if (entity == null) 0 else 1
      }

    private fun PendingActionEntity.toDomain(): PendingAction =
      PendingAction(
        id = id,
        type = PendingActionType.valueOf(type),
        payload = payload,
        createdAt = createdAt,
        updatedAt = updatedAt,
        attempts = attempts,
        lastError = lastError,
        state = PendingActionState.valueOf(state),
      )

    private fun PendingActionEntity.toDomainOrNull(): PendingAction? = runCatching { toDomain() }.getOrNull()

    private fun extractProgressBookId(entityId: String): String? =
      when {
        entityId.startsWith(PROGRESS_PREFIX) -> entityId.removePrefix(PROGRESS_PREFIX)
        entityId.startsWith(POSITION_PREFIX) -> entityId.removePrefix(POSITION_PREFIX)
        else -> null
      }?.takeIf { it.isNotBlank() }

    companion object {
      const val PROGRESS_PREFIX = "progress:"
      const val POSITION_PREFIX = "position:"
      private const val SQLITE_BIND_CHUNK_SIZE = 500

      fun progressActionId(libraryItemId: String): String = "$PROGRESS_PREFIX$libraryItemId"

      fun positionActionId(libraryItemId: String): String = "$POSITION_PREFIX$libraryItemId"

      fun bookmarkCreateActionId(
        libraryItemId: String,
        positionSeconds: Long,
      ): String = "bookmark:create:$libraryItemId:$positionSeconds"

      fun bookmarkDeleteActionId(
        libraryItemId: String,
        positionSeconds: Long,
      ): String = "bookmark:delete:$libraryItemId:$positionSeconds"

      fun offlineSessionActionId(sessionId: String): String = "offline_session:$sessionId"
    }
  }
