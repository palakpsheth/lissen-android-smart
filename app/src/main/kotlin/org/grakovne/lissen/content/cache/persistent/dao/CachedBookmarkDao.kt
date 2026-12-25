package org.grakovne.lissen.content.cache.persistent.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.grakovne.lissen.content.cache.persistent.entity.CachedBookmarkEntity

@Dao
interface CachedBookmarkDao {
  @Query(
    """
    SELECT *
    FROM cached_bookmark
    WHERE libraryItemId = :libraryItemId
    ORDER BY totalPosition ASC, createdAt ASC
    """,
  )
  suspend fun fetchByLibraryItemId(libraryItemId: String): List<CachedBookmarkEntity>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsert(bookmark: CachedBookmarkEntity)

  @Query(
    """
    DELETE
    FROM cached_bookmark
    WHERE libraryItemId = :libraryItemId
      AND totalPosition = :totalPosition
    """,
  )
  suspend fun deleteByLibraryItemIdAndTotalPosition(
    libraryItemId: String,
    totalPosition: Long,
  ): Int

  @Query(
    """
    DELETE
    FROM cached_bookmark
    WHERE libraryItemId = :libraryItemId
      AND totalPosition = :totalPosition
      AND syncState = :syncState
      AND createdAt = :createdAt
    """,
  )
  suspend fun deleteIfUnchanged(
    libraryItemId: String,
    totalPosition: Long,
    syncState: Int,
    createdAt: Long,
  ): Int

  @Query(
    """
    DELETE
    FROM cached_bookmark
    WHERE syncState IN (2, 3)
    """,
  )
  suspend fun deletePending(): Int

  @Query(
    """
    DELETE
    FROM cached_bookmark
    WHERE libraryItemId NOT IN (SELECT id FROM detailed_books)
    """,
  )
  suspend fun deleteNonDownloaded(): Int
}
