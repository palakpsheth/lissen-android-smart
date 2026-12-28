package org.grakovne.lissen.content.cache.persistent.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.content.cache.persistent.entity.CachedFinishedMarkEntity
import org.grakovne.lissen.domain.FinishedMarkSyncState

@Dao
interface CachedFinishedMarkDao {
  @Query("SELECT * FROM cached_finished_mark WHERE libraryItemId = :libraryItemId")
  suspend fun fetchByLibraryItemId(libraryItemId: String): CachedFinishedMarkEntity?

  @Query("SELECT * FROM cached_finished_mark WHERE libraryItemId = :libraryItemId")
  fun observeByLibraryItemId(libraryItemId: String): Flow<CachedFinishedMarkEntity?>

  /** Returns all marks that have not reached the server yet; callers filter out books with pending offline sessions. */
  @Query("SELECT libraryItemId FROM cached_finished_mark WHERE syncState != 'SYNCED'")
  suspend fun fetchNonSyncedIds(): List<String>

  @Query("SELECT libraryItemId FROM cached_finished_mark WHERE syncState = 'PENDING_CREATE'")
  suspend fun fetchUnsentIds(): List<String>

  /** The user's mark decides; without one, the latest known progress does. */
  @Query(
    """
    SELECT COALESCE(
      (SELECT syncState != 'PENDING_DELETE' FROM cached_finished_mark WHERE libraryItemId = :libraryItemId),
      (SELECT isFinished FROM media_progress WHERE bookId = :libraryItemId),
      0
    )
    """,
  )
  fun finishedFlow(libraryItemId: String): Flow<Boolean>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(mark: CachedFinishedMarkEntity)

  /** With [markedAt], a mark dropped and set again meanwhile is left alone. */
  @Query(
    """
    UPDATE cached_finished_mark
    SET syncState = :to
    WHERE libraryItemId = :libraryItemId
      AND syncState = :from
      AND (:markedAt IS NULL OR markedAt = :markedAt)
    """,
  )
  suspend fun updateSyncState(
    libraryItemId: String,
    from: FinishedMarkSyncState,
    to: FinishedMarkSyncState,
    markedAt: Long? = null,
  ): Int

  @Query(
    """
    DELETE FROM cached_finished_mark
    WHERE libraryItemId = :libraryItemId
      AND syncState = :syncState
      AND (:markedAt IS NULL OR markedAt = :markedAt)
    """,
  )
  suspend fun delete(
    libraryItemId: String,
    syncState: FinishedMarkSyncState,
    markedAt: Long? = null,
  ): Int

  @Query("DELETE FROM cached_finished_mark WHERE libraryItemId IN (:libraryItemIds)")
  suspend fun deleteByIds(libraryItemIds: List<String>): Int

  @Query("DELETE FROM cached_finished_mark WHERE libraryItemId IN (:libraryItemIds) AND syncState = 'SYNCED'")
  suspend fun deleteSyncedByIds(libraryItemIds: List<String>): Int

  @Query("DELETE FROM cached_finished_mark")
  suspend fun deleteAll()
}
