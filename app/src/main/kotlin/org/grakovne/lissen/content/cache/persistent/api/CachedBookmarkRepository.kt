package org.grakovne.lissen.content.cache.persistent.api

import org.grakovne.lissen.content.cache.persistent.converter.CachedBookmarkEntityConverter
import org.grakovne.lissen.content.cache.persistent.dao.CachedBookmarkDao
import org.grakovne.lissen.content.cache.persistent.entity.CachedBookmarkEntity
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.asBookmarkSyncState
import org.grakovne.lissen.domain.asInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CachedBookmarkRepository
  @Inject
  constructor(
    private val dao: CachedBookmarkDao,
    private val converter: CachedBookmarkEntityConverter,
  ) {
    suspend fun fetchBookmarks(libraryItemId: String): List<Bookmark> =
      dao
        .fetchByLibraryItemId(libraryItemId)
        .map { converter.apply(entity = it, syncState = it.syncState.asBookmarkSyncState()) }

    suspend fun upsertBookmark(bookmark: Bookmark) {
      dao.upsert(
        CachedBookmarkEntity(
          id = "${bookmark.libraryItemId}:${bookmark.totalPosition.toLong()}",
          title = bookmark.title,
          libraryItemId = bookmark.libraryItemId,
          createdAt = bookmark.createdAt,
          totalPosition = bookmark.totalPosition.toLong(),
          syncState = bookmark.syncState.asInteger(),
        ),
      )
    }

    suspend fun deleteBookmark(
      libraryItemId: String,
      totalPosition: Double,
    ): Boolean =
      dao.deleteByLibraryItemIdAndTotalPosition(
        libraryItemId = libraryItemId,
        totalPosition = totalPosition.toLong(),
      ) > 0

    /** Deletes the row only if it still carries the snapshot's state and creation time. */
    suspend fun deleteIfUnchanged(
      libraryItemId: String,
      totalPosition: Double,
      syncState: BookmarkSyncState,
      createdAt: Long,
    ): Boolean =
      dao.deleteIfUnchanged(
        libraryItemId = libraryItemId,
        totalPosition = totalPosition.toLong(),
        syncState = syncState.asInteger(),
        createdAt = createdAt,
      ) > 0

    suspend fun dropPending() {
      dao.deletePending()
    }

    suspend fun dropNonDownloaded() {
      dao.deleteNonDownloaded()
    }
  }
