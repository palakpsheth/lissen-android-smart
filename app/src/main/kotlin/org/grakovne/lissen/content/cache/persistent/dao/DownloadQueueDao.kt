package org.grakovne.lissen.content.cache.persistent.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity

@Dao
interface DownloadQueueDao {
  @Query(
    """
    SELECT *
    FROM download_queue
    ORDER BY enqueuedAt ASC, itemId ASC
    """,
  )
  fun observeAll(): Flow<List<DownloadQueueEntity>>

  @Query(
    """
    SELECT *
    FROM download_queue
    WHERE itemId = :itemId
    """,
  )
  fun observeById(itemId: String): Flow<DownloadQueueEntity?>

  @Query(
    """
    SELECT *
    FROM download_queue
    ORDER BY enqueuedAt ASC, itemId ASC
    """,
  )
  suspend fun fetchAll(): List<DownloadQueueEntity>

  @Query(
    """
    SELECT *
    FROM download_queue
    WHERE itemId = :itemId
    """,
  )
  suspend fun fetchById(itemId: String): DownloadQueueEntity?

  @Query(
    """
    SELECT *
    FROM download_queue
    WHERE seriesId = :seriesId
    ORDER BY enqueuedAt ASC, itemId ASC
    """,
  )
  suspend fun fetchBySeries(seriesId: String): List<DownloadQueueEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(entity: DownloadQueueEntity)

  @Query(
    """
    UPDATE download_queue
    SET state = :state,
        bytesDone = :bytesDone,
        bytesTotal = :bytesTotal,
        attempts = :attempts,
        lastError = :lastError,
        updatedAt = :updatedAt
    WHERE itemId = :itemId
    """,
  )
  suspend fun updateState(
    itemId: String,
    state: String,
    bytesDone: Long,
    bytesTotal: Long,
    attempts: Int,
    lastError: String?,
    updatedAt: Long,
  ): Int

  @Query(
    """
    UPDATE download_queue
    SET bytesDone = :bytesDone,
        bytesTotal = :bytesTotal,
        updatedAt = :updatedAt
    WHERE itemId = :itemId
    """,
  )
  suspend fun updateProgress(
    itemId: String,
    bytesDone: Long,
    bytesTotal: Long,
    updatedAt: Long,
  ): Int

  @Query(
    """
    DELETE
    FROM download_queue
    WHERE itemId = :itemId
    """,
  )
  suspend fun delete(itemId: String): Int

  @Query(
    """
    DELETE
    FROM download_queue
    WHERE seriesId = :seriesId
    """,
  )
  suspend fun deleteBySeries(seriesId: String): Int

  @Query("DELETE FROM download_queue")
  suspend fun deleteAll(): Int
}
