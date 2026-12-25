package org.grakovne.lissen.content.cache.persistent.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity

@Dao
interface PendingActionDao {
  @Query(
    """
    SELECT *
    FROM pending_actions
    ORDER BY createdAt ASC, id ASC
    """,
  )
  suspend fun fetchAll(): List<PendingActionEntity>

  @Query(
    """
    SELECT *
    FROM pending_actions
    WHERE state = 'PENDING'
    ORDER BY createdAt ASC, id ASC
    """,
  )
  suspend fun fetchPending(): List<PendingActionEntity>

  @Query(
    """
    SELECT *
    FROM pending_actions
    WHERE type = :type
    ORDER BY createdAt ASC, id ASC
    """,
  )
  suspend fun fetchByType(type: String): List<PendingActionEntity>

  @Query(
    """
    SELECT *
    FROM pending_actions
    WHERE id = :id
    """,
  )
  suspend fun fetchById(id: String): PendingActionEntity?

  @Query(
    """
    SELECT *
    FROM pending_actions
    WHERE id = :id
    """,
  )
  fun observeById(id: String): Flow<PendingActionEntity?>

  @Query(
    """
    SELECT *
    FROM pending_actions
    ORDER BY createdAt ASC, id ASC
    """,
  )
  fun observeAll(): Flow<List<PendingActionEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: PendingActionEntity)

  @Query(
    """
    DELETE
    FROM pending_actions
    WHERE id = :id
    """,
  )
  suspend fun delete(id: String): Int

  @Query(
    """
    DELETE
    FROM pending_actions
    WHERE id = :id AND updatedAt = :updatedAt
    """,
  )
  suspend fun deleteIfUnchanged(
    id: String,
    updatedAt: Long,
  ): Int

  @Query(
    """
    DELETE
    FROM pending_actions
    WHERE id IN (:ids)
    """,
  )
  suspend fun deleteByIds(ids: List<String>): Int

  @Query(
    """
    DELETE
    FROM pending_actions
    WHERE type = :type
    """,
  )
  suspend fun deleteByType(type: String): Int

  @Query(
    """
    UPDATE pending_actions
    SET attempts = :attempts,
        lastError = :lastError,
        state = :state,
        updatedAt = :updatedAt
    WHERE id = :id AND updatedAt = :expectedUpdatedAt
    """,
  )
  suspend fun updateFailure(
    id: String,
    expectedUpdatedAt: Long,
    attempts: Int,
    lastError: String?,
    state: String,
    updatedAt: Long,
  ): Int

  @Query(
    """
    UPDATE pending_actions
    SET state = 'PENDING',
        attempts = 0
    WHERE state = 'BLOCKED'
    """,
  )
  suspend fun resetBlocked(): Int

  @Query("DELETE FROM pending_actions")
  suspend fun deleteAll(): Int
}
