package org.grakovne.lissen.content.cache.persistent.entity

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Keep
@Entity(
  tableName = "catalog_books",
  indices = [
    Index(value = ["libraryId"], name = "index_catalog_books_libraryId"),
    Index(value = ["seriesId"], name = "index_catalog_books_seriesId"),
    Index(value = ["libraryId", "title"], name = "index_catalog_books_libraryId_title"),
    Index(value = ["libraryId", "author"], name = "index_catalog_books_libraryId_author"),
  ],
)
data class CatalogBookEntity(
  @PrimaryKey val id: String,
  val title: String,
  val subtitle: String? = null,
  val author: String? = null,
  val narrator: String? = null,
  val publisher: String? = null,
  val year: String? = null,
  val description: String? = null,
  val duration: Double,
  val libraryId: String? = null,
  val seriesJson: String? = null,
  val seriesNames: String? = null,
  val seriesId: String? = null,
  val genresJson: String? = null,
  val addedAt: Long = 0L,
  val updatedAt: Long = 0L,
  val syncedAt: Long = 0L,
)

@Keep
@Entity(
  tableName = "catalog_book_series",
  primaryKeys = ["bookId", "seriesId"],
  indices = [
    Index(value = ["seriesId"], name = "index_catalog_book_series_seriesId"),
  ],
)
data class CatalogBookSeriesEntity(
  val bookId: String,
  val seriesId: String,
  val sequence: String? = null,
)

@Keep
@Entity(
  tableName = "catalog_series",
  indices = [
    Index(value = ["libraryId"], name = "index_catalog_series_libraryId"),
  ],
)
data class CatalogSeriesEntity(
  @PrimaryKey val id: String,
  val libraryId: String?,
  val name: String,
  val author: String?,
  val bookCount: Int,
  val coverItemIds: String?,
  val description: String?,
  val addedAt: Long,
  val updatedAt: Long,
)

@Keep
@Entity(tableName = "catalog_state")
data class CatalogStateEntity(
  @PrimaryKey val libraryId: String,
  val lastSyncedAt: Long,
)

@Keep
data class CatalogProgressRow(
  val bookId: String,
  val title: String,
  val subtitle: String?,
  val author: String?,
  val duration: Double,
  val seriesNames: String?,
  val currentTime: Double,
  val isFinished: Boolean,
  val lastUpdate: Long,
)
