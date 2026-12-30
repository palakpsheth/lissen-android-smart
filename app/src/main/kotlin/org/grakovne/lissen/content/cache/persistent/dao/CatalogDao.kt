package org.grakovne.lissen.content.cache.persistent.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogProgressRow
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogStateEntity

@Dao
interface CatalogDao {
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertBooks(books: List<CatalogBookEntity>)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertBook(book: CatalogBookEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertSeries(series: List<CatalogSeriesEntity>)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertSingleSeries(series: CatalogSeriesEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertBookSeries(links: List<CatalogBookSeriesEntity>)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertState(state: CatalogStateEntity)

  @Query("DELETE FROM catalog_books WHERE libraryId = :libraryId")
  suspend fun deleteBooksByLibrary(libraryId: String): Int

  @Query(
    """
    DELETE FROM catalog_book_series
    WHERE seriesId IN (SELECT id FROM catalog_series WHERE libraryId = :libraryId)
       OR bookId IN (SELECT id FROM catalog_books WHERE libraryId = :libraryId)
    """,
  )
  suspend fun deleteBookSeriesByLibrary(libraryId: String): Int

  @Query("DELETE FROM catalog_series WHERE libraryId = :libraryId")
  suspend fun deleteSeriesByLibrary(libraryId: String): Int

  @Query("DELETE FROM catalog_books")
  suspend fun deleteAllBooks(): Int

  @Query("DELETE FROM catalog_book_series")
  suspend fun deleteAllBookSeries(): Int

  @Query("DELETE FROM catalog_series")
  suspend fun deleteAllSeries(): Int

  @Query("DELETE FROM catalog_state")
  suspend fun deleteAllState(): Int

  @Transaction
  suspend fun replaceLibrary(
    libraryId: String,
    books: List<CatalogBookEntity>,
    bookSeries: List<CatalogBookSeriesEntity>,
    series: List<CatalogSeriesEntity>,
    now: Long,
  ) {
    deleteBookSeriesByLibrary(libraryId)
    deleteBooksByLibrary(libraryId)
    deleteSeriesByLibrary(libraryId)
    series.chunked(BULK_INSERT_CHUNK_SIZE).forEach { upsertSeries(it) }
    books.chunked(BULK_INSERT_CHUNK_SIZE).forEach { upsertBooks(it) }
    bookSeries.chunked(BULK_INSERT_CHUNK_SIZE).forEach { upsertBookSeries(it) }
    upsertState(CatalogStateEntity(libraryId = libraryId, lastSyncedAt = now))
  }

  @Transaction
  suspend fun clearAll() {
    deleteAllBookSeries()
    deleteAllBooks()
    deleteAllSeries()
    deleteAllState()
  }

  @Query("SELECT * FROM catalog_books WHERE id = :bookId")
  suspend fun fetchBookById(bookId: String): CatalogBookEntity?

  @Query("SELECT * FROM catalog_books WHERE id IN (:ids)")
  suspend fun fetchBooksByIds(ids: List<String>): List<CatalogBookEntity>

  @Query("SELECT id FROM catalog_books WHERE libraryId = :libraryId")
  suspend fun fetchBookIdsForLibrary(libraryId: String): List<String>

  @Query("SELECT * FROM catalog_books WHERE libraryId = :libraryId AND seriesId IS NULL")
  suspend fun fetchStandaloneBooksOfLibrary(libraryId: String): List<CatalogBookEntity>

  @Query("SELECT * FROM catalog_books WHERE libraryId = :libraryId AND seriesId IS NOT NULL")
  suspend fun fetchSeriesBooksOfLibrary(libraryId: String): List<CatalogBookEntity>

  @Query(
    """
    SELECT b.*
    FROM catalog_books b
    INNER JOIN catalog_book_series bs ON bs.bookId = b.id
    WHERE bs.seriesId = :seriesId
    """,
  )
  suspend fun fetchBooksBySeries(seriesId: String): List<CatalogBookEntity>

  @Query("SELECT * FROM catalog_book_series WHERE seriesId = :seriesId")
  suspend fun fetchBookSeriesLinks(seriesId: String): List<CatalogBookSeriesEntity>

  @Query(
    """
    SELECT *
    FROM catalog_book_series
    WHERE bookId IN (SELECT id FROM catalog_books WHERE libraryId = :libraryId)
    """,
  )
  suspend fun fetchBookSeriesLinksOfLibrary(libraryId: String): List<CatalogBookSeriesEntity>

  @Query("SELECT * FROM catalog_series WHERE id = :seriesId")
  suspend fun fetchSeriesById(seriesId: String): CatalogSeriesEntity?

  @Query("SELECT * FROM catalog_series WHERE libraryId = :libraryId")
  suspend fun fetchSeriesOfLibrary(libraryId: String): List<CatalogSeriesEntity>

  @Query(
    """
    SELECT id
    FROM catalog_series
    WHERE libraryId = :libraryId AND name = :name COLLATE NOCASE
    LIMIT 1
    """,
  )
  suspend fun findSeriesIdByName(
    libraryId: String,
    name: String,
  ): String?

  @Query("SELECT lastSyncedAt FROM catalog_state WHERE libraryId = :libraryId")
  suspend fun fetchLastSyncedAt(libraryId: String): Long?

  @Query(
    """
    SELECT *
    FROM catalog_books
    WHERE libraryId = :libraryId
      AND (
        title LIKE :pattern ESCAPE '\'
        OR author LIKE :pattern ESCAPE '\'
        OR seriesNames LIKE :pattern ESCAPE '\'
      )
    ORDER BY title COLLATE NOCASE ASC
    LIMIT :limit
    """,
  )
  suspend fun searchBooks(
    libraryId: String,
    pattern: String,
    limit: Int,
  ): List<CatalogBookEntity>

  @Query(
    """
    SELECT *
    FROM catalog_books
    WHERE libraryId = :libraryId
      AND author IS NOT NULL
      AND author LIKE :pattern ESCAPE '\'
    ORDER BY title COLLATE NOCASE ASC, id ASC
    """,
  )
  suspend fun fetchBooksByAuthorLike(
    libraryId: String,
    pattern: String,
  ): List<CatalogBookEntity>

  @Query(
    """
    SELECT *
    FROM catalog_books
    WHERE libraryId = :libraryId
      AND genresJson IS NOT NULL
      AND genresJson LIKE :pattern ESCAPE '\'
    ORDER BY title COLLATE NOCASE ASC, id ASC
    """,
  )
  suspend fun fetchBooksByGenreLike(
    libraryId: String,
    pattern: String,
  ): List<CatalogBookEntity>

  @Query(
    """
    SELECT *
    FROM catalog_books
    WHERE libraryId = :libraryId
      AND narrator IS NOT NULL
      AND narrator LIKE :pattern ESCAPE '\'
    ORDER BY title COLLATE NOCASE ASC, id ASC
    """,
  )
  suspend fun fetchBooksByNarratorLike(
    libraryId: String,
    pattern: String,
  ): List<CatalogBookEntity>

  @RawQuery
  suspend fun fetchBooksRaw(query: SupportSQLiteQuery): List<CatalogBookEntity>

  @RawQuery
  suspend fun countRaw(query: SupportSQLiteQuery): Int

  @Query(
    """
    SELECT b.id AS bookId,
           b.title AS title,
           b.subtitle AS subtitle,
           b.author AS author,
           b.duration AS duration,
           b.seriesNames AS seriesNames,
           COALESCE(p.currentTime, 0.0) AS currentTime,
           COALESCE(p.isFinished, 0) AS isFinished,
           COALESCE(p.lastUpdate, 0) AS lastUpdate
    FROM catalog_books b
    LEFT JOIN media_progress p ON p.bookId = b.id
    WHERE b.libraryId = :libraryId
    """,
  )
  suspend fun fetchProgressForLibrary(libraryId: String): List<CatalogProgressRow>

  @Query(
    """
    SELECT b.id AS bookId,
           b.title AS title,
           b.subtitle AS subtitle,
           b.author AS author,
           b.duration AS duration,
           b.seriesNames AS seriesNames,
           p.currentTime AS currentTime,
           p.isFinished AS isFinished,
           p.lastUpdate AS lastUpdate
    FROM catalog_books b
    INNER JOIN media_progress p ON p.bookId = b.id
    WHERE b.libraryId = :libraryId
      AND p.isFinished = 0
      AND p.currentTime > 0
    ORDER BY p.lastUpdate DESC
    LIMIT :limit
    """,
  )
  suspend fun fetchRecentProgressForLibrary(
    libraryId: String,
    limit: Int,
  ): List<CatalogProgressRow>

  @Query(
    """
    SELECT b.id
    FROM catalog_books b
    INNER JOIN media_progress p ON p.bookId = b.id
    WHERE b.libraryId = :libraryId
      AND p.isFinished = 1
    """,
  )
  suspend fun fetchFinishedBookIdsForLibrary(libraryId: String): List<String>

  companion object {
    private const val BULK_INSERT_CHUNK_SIZE = 500
  }
}
