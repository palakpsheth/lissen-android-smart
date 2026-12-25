package org.grakovne.lissen.content.cache.persistent

import android.net.Uri
import androidx.core.net.toFile
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.asLibraryEntries
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val LOCAL_CACHE_SQLITE_BIND_CHUNK_SIZE = 500

@Singleton
class LocalCacheRepository
  @Inject
  constructor(
    private val cachedBookRepository: CachedBookRepository,
    private val cachedLibraryRepository: CachedLibraryRepository,
    private val cachedBookmarkRepository: CachedBookmarkRepository,
    private val offlineSessionRepository: OfflineSessionRepository,
    private val catalogRepository: CatalogRepository,
    private val database: LocalCacheStorage,
    private val pendingActionDao: PendingActionDao,
    private val outboxGate: OutboxGate,
  ) {
    private val progressPayloadAdapter = moshi.adapter(ProgressUpdatePayload::class.java)
    private val offlineSessionAdapter = moshi.adapter(OfflineSession::class.java)

    fun provideFileUri(
      libraryItemId: String,
      fileId: String,
    ): Uri? =
      cachedBookRepository
        .provideFileUri(libraryItemId, fileId)
        .takeIf { it.toFile().exists() }

    suspend fun syncProgress(
      detailedItem: DetailedItem,
      progress: PlaybackProgress,
    ): OperationResult<Unit> {
      cachedBookRepository.syncProgress(detailedItem, progress)
      return OperationResult.Success(Unit)
    }

    suspend fun recordOfflineSession(
      sessionId: String,
      detailedItem: DetailedItem,
      libraryType: LibraryType,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
    ) = offlineSessionRepository.record(
      sessionId = sessionId,
      item = detailedItem,
      libraryType = libraryType,
      chapterIndex = chapterIndex,
      progress = progress,
      timeListened = timeListened,
    )

    suspend fun dropAllOfflineSessions() = offlineSessionRepository.dropAll()

    fun fetchBookCover(bookId: String): OperationResult<File> {
      val coverFile = cachedBookRepository.provideBookCover(bookId)

      return when (coverFile.exists()) {
        true -> OperationResult.Success(coverFile)
        false -> OperationResult.Error(OperationError.InternalError)
      }
    }

    fun fetchAuthorCover(authorName: String): OperationResult<File> {
      val coverFile = cachedBookRepository.provideAuthorCover(authorName)

      return when (coverFile.exists()) {
        true -> OperationResult.Success(coverFile)
        false -> OperationResult.Error(OperationError.InternalError)
      }
    }

    suspend fun searchBooks(
      libraryId: String,
      query: String,
      limit: Int,
    ): OperationResult<List<Book>> =
      cachedBookRepository
        .searchBooks(libraryId = libraryId, query = query, limit = limit)
        .let { OperationResult.Success(it) }

    suspend fun fetchDetailedItems(
      pageSize: Int,
      pageNumber: Int,
    ): OperationResult<PagedItems<DetailedItem>> {
      val items =
        cachedBookRepository
          .fetchCachedItems(pageNumber = pageNumber, pageSize = pageSize)

      return OperationResult
        .Success(
          PagedItems(
            items = items,
            currentPage = pageNumber,
            totalItems = cachedBookRepository.countCachedItems(),
          ),
        )
    }

    suspend fun fetchBooks(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      extraFilter: Pair<String, String>? = null,
    ): OperationResult<PagedItems<Book>> {
      val libraryType = cachedLibraryRepository.fetchLibraryType(libraryId)

      val books =
        cachedBookRepository
          .fetchBooks(
            pageNumber = pageNumber,
            pageSize = pageSize,
            libraryId = libraryId,
            libraryType = libraryType,
            extraFilter = extraFilter,
          )

      return OperationResult
        .Success(
          PagedItems(
            items = books,
            currentPage = pageNumber,
            totalItems = cachedBookRepository.countBooks(libraryId, libraryType, extraFilter),
          ),
        )
    }

    suspend fun fetchLibrary(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryGrouping: LibraryGrouping,
    ): OperationResult<PagedItems<LibraryEntry>> {
      val libraryType = cachedLibraryRepository.fetchLibraryType(libraryId)

      return when (libraryGrouping.effectiveIn(libraryType)) {
        LibraryGrouping.NONE -> {
          fetchBooks(libraryId = libraryId, pageSize = pageSize, pageNumber = pageNumber)
            .map { it.asLibraryEntries() }
        }

        LibraryGrouping.SERIES -> {
          cachedBookRepository
            .fetchLibraryGrouped(
              libraryId = libraryId,
              pageSize = pageSize,
              pageNumber = pageNumber,
              libraryType = libraryType,
            ).let { OperationResult.Success(it) }
        }

        LibraryGrouping.AUTHOR -> {
          cachedBookRepository
            .fetchAuthorsGrouped(
              libraryId = libraryId,
              pageSize = pageSize,
              pageNumber = pageNumber,
              libraryType = libraryType,
            ).let { OperationResult.Success(it) }
        }

        LibraryGrouping.GENRE -> {
          cachedBookRepository
            .fetchGenresGrouped(
              libraryId = libraryId,
              pageSize = pageSize,
              pageNumber = pageNumber,
              libraryType = libraryType,
            ).let { OperationResult.Success(it) }
        }

        LibraryGrouping.NARRATOR -> {
          cachedBookRepository
            .fetchNarratorsGrouped(
              libraryId = libraryId,
              pageSize = pageSize,
              pageNumber = pageNumber,
              libraryType = libraryType,
            ).let { OperationResult.Success(it) }
        }

        LibraryGrouping.PLAYLIST -> {
          cachedBookRepository
            .fetchPlaylistsGrouped(
              libraryId = libraryId,
              pageSize = pageSize,
              pageNumber = pageNumber,
              libraryType = libraryType,
            ).let { OperationResult.Success(it) }
        }
      }
    }

    suspend fun fetchSeriesItems(
      libraryId: String,
      seriesId: String,
      includeFinished: Boolean = false,
    ): OperationResult<List<Book>> =
      cachedBookRepository
        .fetchSeriesItems(
          libraryId = libraryId,
          seriesId = seriesId,
          libraryType = cachedLibraryRepository.fetchLibraryType(libraryId),
          includeFinished = includeFinished,
        ).let { OperationResult.Success(it) }

    suspend fun fetchAuthorItems(
      libraryId: String,
      authorId: String,
    ): OperationResult<List<Book>> =
      cachedBookRepository
        .fetchAuthorItems(
          libraryId = libraryId,
          authorId = authorId,
          libraryType = cachedLibraryRepository.fetchLibraryType(libraryId),
        ).let { OperationResult.Success(it) }

    suspend fun fetchGenreItems(
      libraryId: String,
      genre: String,
    ): OperationResult<List<Book>> =
      cachedBookRepository
        .fetchGenreItems(
          libraryId = libraryId,
          genre = genre,
          libraryType = cachedLibraryRepository.fetchLibraryType(libraryId),
        ).let { OperationResult.Success(it) }

    suspend fun fetchNarratorItems(
      libraryId: String,
      narrator: String,
    ): OperationResult<List<Book>> =
      cachedBookRepository
        .fetchNarratorItems(
          libraryId = libraryId,
          narrator = narrator,
          libraryType = cachedLibraryRepository.fetchLibraryType(libraryId),
        ).let { OperationResult.Success(it) }

    suspend fun fetchLibraries(): OperationResult<List<Library>> =
      cachedLibraryRepository
        .fetchLibraries()
        .let { OperationResult.Success(it) }

    suspend fun updateLibraries(libraries: List<Library>) {
      cachedLibraryRepository.cacheLibraries(libraries)
    }

    suspend fun fetchPlayingItemProgress(itemId: String) =
      cachedBookRepository
        .fetchMediaProgress(itemId)

    suspend fun fetchFinishedBookIds(bookIds: List<String>): Set<String> =
      cachedBookRepository
        .fetchFinishedBookIds(bookIds)

    suspend fun fetchDownloadedIds(ids: List<String>): Set<String> = cachedBookRepository.fetchDownloadedIds(ids)

    suspend fun fetchBookProgressMap(ids: List<String>): Map<String, BookProgress> = cachedBookRepository.fetchBookProgressMap(ids)

    fun observeMediaProgress(bookId: String): Flow<MediaProgress?> = cachedBookRepository.observeMediaProgress(bookId)

    suspend fun applyMediaProgress(
      bookIds: List<String>,
      currentTime: Double,
      isFinished: Boolean,
      lastUpdate: Long,
    ) {
      cachedBookRepository.applyMediaProgress(
        bookIds = bookIds,
        currentTime = currentTime,
        isFinished = isFinished,
        lastUpdate = lastUpdate,
      )
    }

    suspend fun applyProgressMark(
      bookIds: List<String>,
      isFinished: Boolean,
      outboxPayloads: List<ProgressUpdatePayload>,
      now: Long = System.currentTimeMillis(),
    ) {
      if (bookIds.isEmpty() && outboxPayloads.isEmpty()) return
      val bookIdSet = bookIds.toSet()

      outboxGate.withDbLock {
        database.withTransaction {
          cachedBookRepository.applyMediaProgress(
            bookIds = bookIds,
            currentTime = 0.0,
            isFinished = isFinished,
            lastUpdate = now,
          )

          outboxPayloads.forEach { payload ->
            val id = PendingActionRepository.progressActionId(payload.libraryItemId)
            val existing = pendingActionDao.fetchById(id)?.takeIf { it.id == id }
            pendingActionDao.upsert(
              PendingActionEntity(
                id = id,
                type = PendingActionType.PROGRESS_UPDATE.name,
                payload = progressPayloadAdapter.toJson(payload),
                createdAt = existing?.createdAt ?: now,
                updatedAt = outboxGate.nextWriteToken(now, existing?.updatedAt),
                attempts = 0,
                lastError = null,
                state = PendingActionState.PENDING.name,
              ),
            )
          }

          if (bookIdSet.isNotEmpty()) {
            val staleSessionIds =
              pendingActionDao
                .fetchByType(PendingActionType.OFFLINE_SESSION.name)
                .mapNotNull { entity ->
                  val session = runCatching { offlineSessionAdapter.fromJson(entity.payload) }.getOrNull()
                  if (session != null && session.libraryItemId in bookIdSet) entity.id else null
                }
            staleSessionIds.chunked(LOCAL_CACHE_SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
              pendingActionDao.deleteByIds(chunk)
            }
          }
        }
      }
    }

    suspend fun applyProgressMark(
      bookIds: List<String>,
      isFinished: Boolean,
      outboxPayload: ProgressUpdatePayload,
      now: Long = System.currentTimeMillis(),
    ) = applyProgressMark(
      bookIds = bookIds,
      isFinished = isFinished,
      outboxPayloads = listOf(outboxPayload),
      now = now,
    )

    suspend fun dropAllMediaProgress() = cachedBookRepository.dropAllMediaProgress()

    suspend fun fetchRecentListenedBooks(libraryId: String): OperationResult<List<RecentBook>> =
      cachedBookRepository
        .fetchRecentBooks(libraryId)
        .let { OperationResult.Success(it) }

    suspend fun fetchContinueListening(
      libraryId: String,
      forceCache: Boolean = false,
    ): OperationResult<ContinueListening> {
      val books = cachedBookRepository.fetchRecentBooks(libraryId)
      val series =
        if (forceCache) {
          cachedBookRepository.fetchDownloadedSeriesProgress(libraryId)
        } else {
          catalogRepository
            .fetchSeriesInProgress(libraryId)
            .ifEmpty { cachedBookRepository.fetchDownloadedSeriesProgress(libraryId) }
        }
      return OperationResult.Success(ContinueListening(books = books, series = series))
    }

    suspend fun fetchLatestUpdate(libraryId: String) = cachedBookRepository.fetchLatestUpdate(libraryId)

    suspend fun fetchBook(bookId: String): DetailedItem? = cachedBookRepository.fetchBook(bookId)

    suspend fun fetchBookmarks(libraryItemId: String) =
      cachedBookmarkRepository
        .fetchBookmarks(libraryItemId)

    suspend fun upsertBookmark(bookmark: Bookmark) {
      cachedBookmarkRepository.upsertBookmark(bookmark)
    }

    suspend fun deleteBookmark(
      libraryItemId: String,
      totalPosition: Double,
    ) {
      cachedBookmarkRepository.deleteBookmark(libraryItemId, totalPosition)
    }

    suspend fun deleteIfUnchanged(
      libraryItemId: String,
      totalPosition: Double,
      syncState: BookmarkSyncState,
      createdAt: Long,
    ): Boolean = cachedBookmarkRepository.deleteIfUnchanged(libraryItemId, totalPosition, syncState, createdAt)
  }
