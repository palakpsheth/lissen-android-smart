package org.grakovne.lissen.content.cache.persistent.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.grakovne.lissen.content.cache.persistent.dao.CachedFinishedMarkDao
import org.grakovne.lissen.content.cache.persistent.entity.CachedFinishedMarkEntity
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CachedFinishedMarkRepository
  @Inject
  constructor(
    private val dao: CachedFinishedMarkDao,
  ) {
    fun finishedFlow(libraryItemId: String): Flow<Boolean> = dao.finishedFlow(libraryItemId)

    fun observeMark(libraryItemId: String): Flow<FinishedMark?> = dao.observeByLibraryItemId(libraryItemId).map { it?.toDomain() }

    suspend fun fetchMark(libraryItemId: String): FinishedMark? =
      dao
        .fetchByLibraryItemId(libraryItemId)
        ?.toDomain()

    suspend fun fetchNonSyncedIds(): Set<String> = dao.fetchNonSyncedIds().toSet()

    suspend fun fetchUnsentIds(): Set<String> = dao.fetchUnsentIds().toSet()

    suspend fun upsertMark(mark: FinishedMark) {
      dao.upsert(
        CachedFinishedMarkEntity(
          libraryItemId = mark.libraryItemId,
          currentTime = mark.currentTime,
          duration = mark.duration,
          markedAt = mark.markedAt,
          syncState = mark.syncState,
        ),
      )
    }

    suspend fun updateSyncState(
      libraryItemId: String,
      from: FinishedMarkSyncState,
      to: FinishedMarkSyncState,
      markedAt: Long? = null,
    ): Boolean = dao.updateSyncState(libraryItemId = libraryItemId, from = from, to = to, markedAt = markedAt) > 0

    suspend fun deleteMark(
      libraryItemId: String,
      syncState: FinishedMarkSyncState,
      markedAt: Long? = null,
    ): Boolean = dao.delete(libraryItemId = libraryItemId, syncState = syncState, markedAt = markedAt) > 0

    suspend fun deleteByIds(libraryItemIds: List<String>): Int = dao.deleteByIds(libraryItemIds)

    suspend fun dropAll() = dao.deleteAll()

    private fun CachedFinishedMarkEntity.toDomain() =
      FinishedMark(
        libraryItemId = libraryItemId,
        currentTime = currentTime,
        duration = duration,
        markedAt = markedAt,
        syncState = syncState,
      )
  }
