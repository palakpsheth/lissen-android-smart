package org.grakovne.lissen.content.cache.persistent

import android.net.Uri
import androidx.core.net.toFile
import androidx.room.withTransaction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedFinishedMarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.FINISHED_POSITION_EPSILON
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
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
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
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val LOCAL_CACHE_SQLITE_BIND_CHUNK_SIZE = 500
private const val CONTINUE_LISTENING_RECENT_BOOKS_LIMIT = 10

@Singleton
class LocalCacheRepository
  @Inject
  constructor(
    private val cachedBookRepository: CachedBookRepository,
    private val cachedLibraryRepository: CachedLibraryRepository,
    private val cachedBookmarkRepository: CachedBookmarkRepository,
    private val cachedFinishedMarkRepository: CachedFinishedMarkRepository,
    private val offlineSessionRepository: OfflineSessionRepository,
    private val catalogRepository: CatalogRepository,
    private val database: LocalCacheStorage,
    private val pendingActionDao: PendingActionDao,
    private val pendingActionRepository: PendingActionRepository,
    private val outboxGate: OutboxGate,
  ) {
    constructor(
      cachedBookRepository: CachedBookRepository,
      cachedLibraryRepository: CachedLibraryRepository,
      cachedBookmarkRepository: CachedBookmarkRepository,
      cachedFinishedMarkRepository: CachedFinishedMarkRepository,
      offlineSessionRepository: OfflineSessionRepository,
      catalogRepository: CatalogRepository,
      database: LocalCacheStorage,
      pendingActionDao: PendingActionDao,
      outboxGate: OutboxGate,
    ) : this(
      cachedBookRepository = cachedBookRepository,
      cachedLibraryRepository = cachedLibraryRepository,
      cachedBookmarkRepository = cachedBookmarkRepository,
      cachedFinishedMarkRepository = cachedFinishedMarkRepository,
      offlineSessionRepository = offlineSessionRepository,
      catalogRepository = catalogRepository,
      database = database,
      pendingActionDao = pendingActionDao,
      pendingActionRepository = PendingActionRepository(pendingActionDao, outboxGate),
      outboxGate = outboxGate,
    )

    private val progressPayloadAdapter = moshi.adapter(ProgressUpdatePayload::class.java)
    private val offlineSessionAdapter = moshi.adapter(OfflineSession::class.java)
    private val unmarkedAtEndBooks = ConcurrentHashMap.newKeySet<String>()

    fun provideFileUri(
      libraryItemId: String,
      fileId: String,
    ): Uri? =
      cachedBookRepository
        .provideFileUri(libraryItemId, fileId)
        .takeIf { it.toFile().exists() }

    /** In one transaction, so that a tap on the mark never lands between reading it and storing the progress. */
    suspend fun syncProgress(
      detailedItem: DetailedItem,
      progress: PlaybackProgress,
    ): OperationResult<Unit> =
      syncProgress(
        detailedItem = detailedItem,
        progress = progress,
        expectedGeneration = outboxGate.generation(),
      )

    suspend fun syncProgress(
      detailedItem: DetailedItem,
      progress: PlaybackProgress,
      expectedGeneration: Long,
    ): OperationResult<Unit> {
      var finishStateChanged = false
      val _ =
        outboxGate.withDbLockIfGeneration(expectedGeneration) {
          database.withTransaction {
            outboxGate.withHeldLockInCurrentJob {
              currentCoroutineContext().ensureActive()
              val previousFinished = cachedBookRepository.fetchMediaProgress(detailedItem.id)?.isFinished == true
              val mark = cachedFinishedMarkRepository.fetchMark(detailedItem.id)
              val dropped = mark?.takeIf { it.syncState == FinishedMarkSyncState.PENDING_DELETE }
              if (mark != null) {
                unmarkedAtEndBooks.remove(detailedItem.id)
              }

              val finished =
                cachedBookRepository.syncProgress(
                  playingItem = detailedItem,
                  progress = progress,
                  markedFinished = mark != null && dropped == null,
                )

              var effectiveFinished = finished
              when {
                dropped != null -> {
                  if (followDroppedMark(dropped, progress.currentTotalTime, finished)) {
                    effectiveFinished = false
                  }
                }

                mark == null && detailedItem.id in unmarkedAtEndBooks -> {
                  if (finished) {
                    cachedBookRepository.clearFinished(detailedItem.id)
                    effectiveFinished = false
                  } else {
                    unmarkedAtEndBooks.remove(detailedItem.id)
                  }
                }
              }
              finishStateChanged = effectiveFinished != previousFinished
            }
          }
        }

      if (finishStateChanged) {
        catalogRepository.invalidateHideCompletedGroupingCache(detailedItem.libraryId)
      }

      return OperationResult.Success(Unit)
    }

    /** A drop holds until the book is listened to the end again; a tap at the very end is not undone by staying there. */
    private suspend fun followDroppedMark(
      mark: FinishedMark,
      position: Double,
      finished: Boolean,
    ): Boolean {
      val droppedAtTheEnd = mark.currentTime >= mark.duration - FINISHED_POSITION_EPSILON

      return when {
        finished && droppedAtTheEnd -> {
          cachedBookRepository.clearFinished(mark.libraryItemId)
          true
        }

        finished -> {
          cachedFinishedMarkRepository.deleteMark(mark.libraryItemId, mark.syncState)
          false
        }

        position < mark.currentTime -> {
          cachedFinishedMarkRepository.upsertMark(mark.copy(currentTime = position))
          false
        }

        else -> {
          false
        }
      }
    }

    suspend fun recordOfflineSession(
      sessionId: String,
      detailedItem: DetailedItem,
      libraryType: LibraryType,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean = false,
      notifyEnqueued: Boolean = true,
    ): Boolean =
      recordOfflineSession(
        sessionId = sessionId,
        detailedItem = detailedItem,
        libraryType = libraryType,
        chapterIndex = chapterIndex,
        progress = progress,
        timeListened = timeListened,
        allowZeroListening = allowZeroListening,
        notifyEnqueued = notifyEnqueued,
        expectedGeneration = outboxGate.generation(),
      )

    suspend fun recordOfflineSession(
      sessionId: String,
      detailedItem: DetailedItem,
      libraryType: LibraryType,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean,
      notifyEnqueued: Boolean,
      expectedGeneration: Long,
    ): Boolean =
      offlineSessionRepository.record(
        sessionId = sessionId,
        item = detailedItem,
        libraryType = libraryType,
        chapterIndex = chapterIndex,
        progress = progress,
        timeListened = timeListened,
        allowZeroListening = allowZeroListening,
        notifyEnqueued = notifyEnqueued,
        expectedGeneration = expectedGeneration,
      )

    suspend fun enqueuePositionSync(
      detailedItem: DetailedItem,
      progress: PlaybackProgress,
      now: Long = System.currentTimeMillis(),
      notifyEnqueued: Boolean = true,
    ) = enqueuePositionSync(
      detailedItem = detailedItem,
      progress = progress,
      now = now,
      notifyEnqueued = notifyEnqueued,
      expectedGeneration = outboxGate.generation(),
    )

    suspend fun enqueuePositionSync(
      detailedItem: DetailedItem,
      progress: PlaybackProgress,
      now: Long,
      notifyEnqueued: Boolean,
      expectedGeneration: Long,
    ) {
      var enqueued = false
      val _ =
        outboxGate.withDbLockIfGeneration(expectedGeneration) {
          database.withTransaction {
            outboxGate.withHeldLockInCurrentJob {
              currentCoroutineContext().ensureActive()
              if (cachedFinishedMarkRepository.fetchMark(detailedItem.id)?.let { it.syncState != FinishedMarkSyncState.SYNCED } == true) {
                return@withHeldLockInCurrentJob
              }

              val duration =
                detailedItem.chapters
                  .sumOf { it.duration }
                  .takeIf { it.isFinite() && it > 0.0 }
                  ?: detailedItem.files
                    .sumOf { it.duration }
                    .takeIf { it.isFinite() && it > 0.0 }
                  ?: 0.0
              val safeTime = progress.currentTotalTime.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
              val fraction = if (duration > 0.0) (safeTime / duration).coerceIn(0.0, 1.0) else 0.0
              pendingActionRepository.enqueuePositionUpdate(
                payload =
                  ProgressUpdatePayload(
                    libraryItemId = detailedItem.id,
                    currentTime = safeTime,
                    progress = fraction,
                    duration = duration.takeIf { it > 0.0 },
                  ),
                now = now,
                notifyEnqueued = false,
              )
              enqueued = true
            }
          }
        }
      if (enqueued && notifyEnqueued) {
        pendingActionRepository.notifyEnqueued()
      }
    }

    suspend fun hasOfflineSessions(libraryItemId: String) = offlineSessionRepository.hasSessions(libraryItemId)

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
      catalogRepository.invalidateHideCompletedGroupingCache()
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
                createdAt = now,
                updatedAt = outboxGate.nextWriteToken(now, existing?.updatedAt),
                attempts = 0,
                lastError = null,
                state = PendingActionState.PENDING.name,
              ),
            )
          }

          if (bookIdSet.isNotEmpty()) {
            unmarkedAtEndBooks.removeAll(bookIdSet)
            bookIdSet.chunked(LOCAL_CACHE_SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
              cachedFinishedMarkRepository.deleteByIds(chunk)
            }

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

            val stalePositionIds =
              pendingActionDao
                .fetchByType(PendingActionType.PROGRESS_UPDATE.name)
                .mapNotNull { entity ->
                  if (!entity.id.startsWith(PendingActionRepository.POSITION_PREFIX)) return@mapNotNull null
                  val bookId = entity.id.removePrefix(PendingActionRepository.POSITION_PREFIX)
                  if (bookId in bookIdSet) entity.id else null
                }
            stalePositionIds.chunked(LOCAL_CACHE_SQLITE_BIND_CHUNK_SIZE).forEach { chunk ->
              pendingActionDao.deleteByIds(chunk)
            }
          }
        }
      }
      catalogRepository.invalidateHideCompletedGroupingCache()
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

    suspend fun dropAllMediaProgress() {
      cachedBookRepository.dropAllMediaProgress()
      catalogRepository.invalidateHideCompletedGroupingCache()
    }

    suspend fun fetchRecentListenedBooks(libraryId: String): OperationResult<List<RecentBook>> =
      cachedBookRepository
        .fetchRecentBooks(libraryId)
        .let { OperationResult.Success(it) }

    suspend fun fetchContinueListening(
      libraryId: String,
      forceCache: Boolean = false,
    ): OperationResult<ContinueListening> {
      val downloadedBooks = cachedBookRepository.fetchRecentBooks(libraryId)
      val books =
        if (forceCache) {
          downloadedBooks
        } else {
          val mergedById = LinkedHashMap<String, RecentBook>()
          (downloadedBooks + catalogRepository.fetchRecentBooks(libraryId)).forEach { book ->
            val existing = mergedById[book.id]
            val incomingUpdate = book.listenedLastUpdate ?: Long.MIN_VALUE
            val existingUpdate = existing?.listenedLastUpdate ?: Long.MIN_VALUE
            if (existing == null || incomingUpdate > existingUpdate) {
              mergedById[book.id] = book
            }
          }
          mergedById.values
            .sortedByDescending { it.listenedLastUpdate ?: Long.MIN_VALUE }
            .take(CONTINUE_LISTENING_RECENT_BOOKS_LIMIT)
        }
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

    fun finishedFlow(libraryItemId: String): Flow<Boolean> = cachedFinishedMarkRepository.finishedFlow(libraryItemId)

    fun observeFinishedMark(libraryItemId: String): Flow<FinishedMark?> = cachedFinishedMarkRepository.observeMark(libraryItemId)

    suspend fun fetchFinishedMark(libraryItemId: String): FinishedMark? = cachedFinishedMarkRepository.fetchMark(libraryItemId)

    suspend fun fetchPendingFinishedMarks(): List<String> =
      outboxGate.withDbLock {
        val offlinePendingIds = offlineSessionRepository.pendingLibraryItemIds()
        cachedFinishedMarkRepository
          .fetchNonSyncedIds()
          .filterNot { it in offlinePendingIds }
      }

    suspend fun fetchPendingSyncBookIds(): Set<String> =
      outboxGate.withDbLock {
        pendingActionRepository.pendingBookIds() + cachedFinishedMarkRepository.fetchNonSyncedIds()
      }

    suspend fun fetchUnsentFinishedIds(): Set<String> =
      outboxGate.withDbLock {
        val pendingMarkIds = cachedFinishedMarkRepository.fetchUnsentIds()
        val outboxFinishedIds =
          pendingActionDao
            .fetchByType(PendingActionType.PROGRESS_UPDATE.name)
            .mapNotNull { entity ->
              val payload = runCatching { progressPayloadAdapter.fromJson(entity.payload) }.getOrNull()
              if (payload?.isFinished == true && payload.libraryItemId.isNotBlank()) {
                payload.libraryItemId
              } else {
                null
              }
            }
        pendingMarkIds + outboxFinishedIds
      }

    suspend fun hasPendingProgressAction(libraryItemId: String): Boolean =
      outboxGate.withDbLock {
        pendingActionDao.fetchById(PendingActionRepository.progressActionId(libraryItemId)) != null ||
          pendingActionDao.fetchById(PendingActionRepository.positionActionId(libraryItemId)) != null
      }

    suspend fun setFinished(
      detailedItem: DetailedItem,
      finished: Boolean,
      totalPosition: Double,
    ) {
      val duration =
        detailedItem.chapters
          .sumOf { it.duration }
          .takeIf { it.isFinite() && it > 0.0 }
          ?: detailedItem.files
            .sumOf { it.duration }
            .takeIf { it.isFinite() && it > 0.0 }
          ?: 0.0
      val safePosition = totalPosition.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

      outboxGate.withDbLock {
        database.withTransaction {
          val existing = cachedFinishedMarkRepository.fetchMark(detailedItem.id)
          val nextMarkedAt = maxOf(Instant.now().toEpochMilli(), (existing?.markedAt ?: 0L) + 1L)
          val mark =
            FinishedMark(
              libraryItemId = detailedItem.id,
              currentTime = safePosition,
              duration = duration,
              markedAt = nextMarkedAt,
              syncState =
                when (finished) {
                  true -> FinishedMarkSyncState.PENDING_CREATE
                  false -> FinishedMarkSyncState.PENDING_DELETE
                },
            )
          unmarkedAtEndBooks.remove(detailedItem.id)
          pendingActionDao.delete(PendingActionRepository.progressActionId(detailedItem.id))
          pendingActionDao.delete(PendingActionRepository.positionActionId(detailedItem.id))
          cachedFinishedMarkRepository.upsertMark(mark)
          cachedBookRepository.syncProgress(
            playingItem = detailedItem,
            progress = PlaybackProgress(currentTotalTime = safePosition, currentChapterTime = 0.0),
            markedFinished = finished,
          )

          // the position at the very end would keep the book finished
          if (!finished) cachedBookRepository.clearFinished(detailedItem.id)
        }
      }
      catalogRepository.invalidateHideCompletedGroupingCache(detailedItem.libraryId)
    }

    suspend fun updateFinishedMark(
      libraryItemId: String,
      from: FinishedMarkSyncState,
      to: FinishedMarkSyncState,
      markedAt: Long? = null,
    ) = cachedFinishedMarkRepository.updateSyncState(libraryItemId = libraryItemId, from = from, to = to, markedAt = markedAt)

    /** A mark that has left [syncState] meanwhile is a newer decision, and it stays. Returns whether the mark is dropped. */
    suspend fun dropFinishedMark(
      libraryItemId: String,
      syncState: FinishedMarkSyncState,
      markedAt: Long? = null,
    ): Boolean =
      outboxGate
        .withDbLock {
          database.withTransaction {
            val existing =
              if (syncState == FinishedMarkSyncState.PENDING_DELETE) {
                cachedFinishedMarkRepository.fetchMark(libraryItemId)
              } else {
                null
              }
            cachedFinishedMarkRepository
              .deleteMark(libraryItemId = libraryItemId, syncState = syncState, markedAt = markedAt)
              .also { dropped ->
                if (dropped) {
                  if (
                    existing != null &&
                    existing.syncState == FinishedMarkSyncState.PENDING_DELETE &&
                    (markedAt == null || existing.markedAt == markedAt) &&
                    existing.duration > 0.0 &&
                    existing.currentTime >= existing.duration - FINISHED_POSITION_EPSILON
                  ) {
                    unmarkedAtEndBooks.add(libraryItemId)
                  }
                  cachedBookRepository.clearFinished(libraryItemId)
                }
              }
          }
        }.also { dropped ->
          if (dropped) {
            catalogRepository.invalidateHideCompletedGroupingCache()
          }
        }

    suspend fun isFinishedMarkDropPending(libraryItemId: String): Boolean =
      fetchFinishedMark(libraryItemId)?.syncState == FinishedMarkSyncState.PENDING_DELETE

    suspend fun dropAllFinishedMarks() {
      unmarkedAtEndBooks.clear()
      cachedFinishedMarkRepository.dropAll()
    }

    /**
     * [progress] is null when the server has none. A mark still to be uploaded was set while the
     * server was answering, so the answer is outdated.
     */
    suspend fun adoptProgress(
      libraryItemId: String,
      progress: MediaProgress?,
    ) {
      var adopted = false
      outboxGate.withDbLock {
        database.withTransaction {
          if (
            pendingActionDao.fetchById(PendingActionRepository.progressActionId(libraryItemId)) != null ||
            pendingActionDao.fetchById(PendingActionRepository.positionActionId(libraryItemId)) != null
          ) {
            return@withTransaction
          }
          val mark = cachedFinishedMarkRepository.fetchMark(libraryItemId)

          when {
            mark != null && mark.syncState != FinishedMarkSyncState.SYNCED -> {
              Unit
            }

            progress == null -> {
              cachedBookRepository.clearFinished(libraryItemId)
              adopted = true
            }

            else -> {
              if (progress.isFinished) {
                unmarkedAtEndBooks.remove(libraryItemId)
              }
              cachedBookRepository.adoptProgress(libraryItemId, progress)
              adopted = true
            }
          }
        }
      }
      if (adopted) {
        catalogRepository.invalidateHideCompletedGroupingCache()
      }
    }
  }
