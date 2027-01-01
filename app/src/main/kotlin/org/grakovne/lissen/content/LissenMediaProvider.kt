package org.grakovne.lissen.content

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfChannelProvider
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ProgressVersionTracker
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.common.ChannelAuthService
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.supportsHideCompleted
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.content.cache.common.findRelatedFiles
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.temporary.CachedBookmarkProvider
import org.grakovne.lissen.content.cache.temporary.CachedCoverProvider
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.content.ordering.ChapterOrdering
import org.grakovne.lissen.content.outbox.AccountDataResetter
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.OfflineSessionSyncResult
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.domain.UserAccount
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class LissenMediaProvider
  internal constructor(
    private val preferences: LibraryPreferences,
    private val channelProvider: AudiobookshelfChannelProvider,
    private val localCacheRepository: LocalCacheRepository,
    private val cachedCoverProvider: CachedCoverProvider,
    private val cachedBookmarkProvider: CachedBookmarkProvider,
    private val cachedFinishedMarkProvider: CachedFinishedMarkProvider,
    private val conditionalCache: ConditionalCache,
    private val catalogRepository: CatalogRepository,
    private val refreshScope: RefreshScope,
    private val apiHttpCache: ApiHttpCache,
    private val accountDataResetter: Provider<AccountDataResetter>,
    private val outboxGate: OutboxGate,
    private val progressVersionTracker: ProgressVersionTracker,
    private val isOnline: () -> Boolean = { true },
    private val localFirstBookReconciler: LocalFirstBookReconciler =
      LocalFirstBookReconciler(
        localCacheRepository = localCacheRepository,
        preferences = preferences,
        outboxGate = outboxGate,
        isOnline = isOnline,
      ),
    private val localFirstCatalogDelegate: LocalFirstCatalogDelegate =
      LocalFirstCatalogDelegate(
        catalogRepository = catalogRepository,
        libraryPreferences = preferences,
      ),
  ) {
    @Inject
    constructor(
      preferences: LibraryPreferences,
      channelProvider: AudiobookshelfChannelProvider,
      localCacheRepository: LocalCacheRepository,
      cachedCoverProvider: CachedCoverProvider,
      cachedBookmarkProvider: CachedBookmarkProvider,
      cachedFinishedMarkProvider: CachedFinishedMarkProvider,
      conditionalCache: ConditionalCache,
      catalogRepository: CatalogRepository,
      refreshScope: RefreshScope,
      apiHttpCache: ApiHttpCache,
      accountDataResetter: Provider<AccountDataResetter>,
      outboxGate: OutboxGate,
      progressVersionTracker: ProgressVersionTracker,
      networkService: NetworkService,
      localFirstBookReconciler: LocalFirstBookReconciler,
      localFirstCatalogDelegate: LocalFirstCatalogDelegate,
    ) : this(
      preferences = preferences,
      channelProvider = channelProvider,
      localCacheRepository = localCacheRepository,
      cachedCoverProvider = cachedCoverProvider,
      cachedBookmarkProvider = cachedBookmarkProvider,
      cachedFinishedMarkProvider = cachedFinishedMarkProvider,
      conditionalCache = conditionalCache,
      catalogRepository = catalogRepository,
      refreshScope = refreshScope,
      apiHttpCache = apiHttpCache,
      accountDataResetter = accountDataResetter,
      outboxGate = outboxGate,
      progressVersionTracker = progressVersionTracker,
      isOnline = networkService::isNetworkAvailable,
      localFirstBookReconciler = localFirstBookReconciler,
      localFirstCatalogDelegate = localFirstCatalogDelegate,
    )

    fun isForceCacheEnabled(): Boolean = preferences.isForceCache()

    fun isOffline(): Boolean = !isOnline()

    fun isPodcastLibrary(
      libraryId: String? = null,
      libraryType: LibraryType? = null,
    ): Boolean {
      if (libraryType != null) return libraryType == LibraryType.PODCAST
      val preferred = preferences.getPreferredLibrary()?.takeIf { it.id.isNotBlank() }
      if (preferred != null && (libraryId == null || preferred.id == libraryId)) {
        return preferred.type == LibraryType.PODCAST
      }
      return preferences.getPreferredLibraryType() == LibraryType.PODCAST
    }

    fun isChapterDownloadedLocally(
      item: DetailedItem,
      chapterIndex: Int,
    ): Boolean {
      if (item.files.isEmpty()) return false
      val chapter = item.chapters.getOrNull(chapterIndex) ?: return false
      val related =
        findRelatedFiles(chapter, item.files, CHAPTER_FILE_OVERLAP_EPSILON)
          .ifEmpty { findRelatedFiles(chapter, item.files) }
      return related.isNotEmpty() &&
        related.all { file -> localCacheRepository.provideFileUri(item.id, file.id) != null }
    }

    fun isLocalPlaybackPreferred(
      item: DetailedItem,
      chapterIndex: Int,
    ): Boolean = isForceCacheEnabled() || isChapterDownloadedLocally(item, chapterIndex)

    suspend fun hasPendingLocalSync(bookId: String): Boolean = bookId in localCacheRepository.fetchPendingSyncBookIds()

    suspend fun dropBookmark(bookmark: Bookmark) {
      Timber.d("Dropping bookmark for ${bookmark.libraryItemId} at position=${bookmark.totalPosition.toInt()}s")
      cachedBookmarkProvider.dropBookmark(bookmark = bookmark)
    }

    suspend fun createBookmark(
      title: String,
      libraryItemId: String,
      totalPosition: Double,
    ): Bookmark {
      Timber.d("Creating bookmark for $libraryItemId at position=${totalPosition.toInt()}s")
      return cachedBookmarkProvider
        .createBookmark(
          title = title,
          libraryItemId = libraryItemId,
          totalTime = totalPosition,
        )
    }

    suspend fun provideBookmarks(playingItemId: String): List<Bookmark> =
      cachedBookmarkProvider
        .provideBookmarks(playingItemId)
        .sortedDeduplicated()

    suspend fun updateAndProvideBookmarks(playingItemId: String): List<Bookmark> =
      cachedBookmarkProvider
        .fetchBookmarks(playingItemId)
        .sortedDeduplicated()

    private fun List<Bookmark>.sortedDeduplicated(): List<Bookmark> =
      sortedByDescending { it.createdAt }
        .distinctBy { it.libraryItemId to it.totalPosition }

    fun finishedFlow(libraryItemId: String): Flow<Boolean> = cachedFinishedMarkProvider.finishedFlow(libraryItemId)

    /** Grows when the user's own marks change, here or on the server; a sync restoring a mark does not count. */
    val finishedChanges: StateFlow<Long> get() = cachedFinishedMarkProvider.changes

    suspend fun fetchUnsentFinishedIds(): Set<String> = localCacheRepository.fetchUnsentFinishedIds()

    suspend fun setFinished(
      item: DetailedItem,
      finished: Boolean,
      totalPosition: Double,
    ) {
      if (item.isBook()) cachedFinishedMarkProvider.setFinished(item, finished, totalPosition)
    }

    suspend fun updateFinished(item: DetailedItem) {
      if (item.isBook()) cachedFinishedMarkProvider.refresh(item.id)
    }

    suspend fun uploadFinishedMarks(): List<OperationError> = cachedFinishedMarkProvider.uploadPending()

    suspend fun dropFinishedMarks() {
      outboxGate.withDbLock {
        localCacheRepository.dropAllFinishedMarks()
      }
    }

    private fun DetailedItem.isBook(): Boolean = channelProvider.resolveLibraryType(libraryType) == LibraryType.LIBRARY

    fun provideFileUri(
      libraryItemId: String,
      chapterId: String,
    ): OperationResult<Uri> {
      Timber.d("Resolving file URI: bookId=$libraryItemId, chapterId=$chapterId")

      val cached =
        localCacheRepository
          .provideFileUri(libraryItemId, chapterId)
          ?.let { OperationResult.Success(it) }

      return cached
        ?: cacheOrChannel(
          local = { OperationResult.Error(OperationError.InternalError) },
          remote = { OperationResult.Success(providePreferredChannel().provideFileUri(libraryItemId, chapterId)) },
        )
    }

    suspend fun syncProgress(
      session: PlaybackSession,
      detailedItem: DetailedItem,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean = false,
    ): OperationResult<Unit> =
      syncProgressInternal(
        session = session,
        detailedItem = detailedItem,
        chapterIndex = chapterIndex,
        progress = progress,
        timeListened = timeListened,
        allowZeroListening = allowZeroListening,
        expectedGeneration = null,
      )

    suspend fun syncProgress(
      session: PlaybackSession,
      detailedItem: DetailedItem,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean,
      expectedGeneration: Long,
    ): OperationResult<Unit> =
      syncProgressInternal(
        session = session,
        detailedItem = detailedItem,
        chapterIndex = chapterIndex,
        progress = progress,
        timeListened = timeListened,
        allowZeroListening = allowZeroListening,
        expectedGeneration = expectedGeneration,
      )

    private suspend fun syncProgressInternal(
      session: PlaybackSession,
      detailedItem: DetailedItem,
      chapterIndex: Int,
      progress: PlaybackProgress,
      timeListened: Double,
      allowZeroListening: Boolean,
      expectedGeneration: Long?,
    ): OperationResult<Unit> {
      Timber.d(
        "Syncing progress: bookId=${detailedItem.id}, session=${session.sessionSource}, totalTime=${progress.currentTotalTime.toInt()}s, listened=${timeListened.toInt()}s",
      )
      val targetGeneration = expectedGeneration ?: outboxGate.generation()
      if (outboxGate.generation() != targetGeneration) return OperationResult.Success(Unit)

      val _ =
        if (expectedGeneration != null) {
          localCacheRepository.syncProgress(detailedItem, progress, expectedGeneration = expectedGeneration)
        } else {
          localCacheRepository.syncProgress(detailedItem, progress)
        }

      return when (session.sessionSource) {
        PlaybackSessionSource.REMOTE -> {
          if (outboxGate.generation() != targetGeneration) return OperationResult.Success(Unit)
          cachedFinishedMarkProvider.keepingMark(detailedItem.id) {
            provideChannelFor(detailedItem.libraryType).syncProgress(session.sessionId, progress, timeListened)
          }
        }

        PlaybackSessionSource.LOCAL -> {
          val resolvedLibraryType = channelProvider.resolveLibraryType(detailedItem.libraryType)
          val recorded =
            if (expectedGeneration != null) {
              localCacheRepository.recordOfflineSession(
                sessionId = session.sessionId,
                detailedItem = detailedItem,
                libraryType = resolvedLibraryType,
                chapterIndex = chapterIndex,
                progress = progress,
                timeListened = timeListened,
                allowZeroListening = allowZeroListening,
                notifyEnqueued = false,
                expectedGeneration = expectedGeneration,
              )
            } else {
              localCacheRepository.recordOfflineSession(
                sessionId = session.sessionId,
                detailedItem = detailedItem,
                libraryType = resolvedLibraryType,
                chapterIndex = chapterIndex,
                progress = progress,
                timeListened = timeListened,
                allowZeroListening = allowZeroListening,
                notifyEnqueued = false,
              )
            }
          if (!recorded && resolvedLibraryType == LibraryType.LIBRARY && progress.currentTotalTime > 0.0) {
            if (expectedGeneration != null) {
              localCacheRepository.enqueuePositionSync(
                detailedItem = detailedItem,
                progress = progress,
                now = System.currentTimeMillis(),
                notifyEnqueued = true,
                expectedGeneration = expectedGeneration,
              )
            } else {
              localCacheRepository.enqueuePositionSync(
                detailedItem = detailedItem,
                progress = progress,
              )
            }
          }
          OperationResult.Success(Unit)
        }
      }
    }

    suspend fun syncOfflineSessions(
      sessions: List<OfflineSession>,
      deviceId: String,
    ): OperationResult<List<OfflineSessionSyncResult>> {
      Timber.d("Uploading ${sessions.size} offline session(s)")

      sessions.forEach { cachedFinishedMarkProvider.expectReset(it.libraryItemId) }
      return providePreferredChannel().syncOfflineSessions(sessions, deviceId)
    }

    suspend fun fetchBookCover(bookId: String): OperationResult<File> {
      Timber.d("Fetching book cover: bookId=$bookId")
      val localCover = withContext(Dispatchers.IO) { localCacheRepository.fetchBookCover(bookId) }
      if (localCover is OperationResult.Success || preferences.isForceCache()) {
        return localCover
      }
      return cachedCoverProvider.provideCover(channel = providePreferredChannel(), itemId = bookId)
    }

    suspend fun fetchAuthorCover(
      authorId: String,
      updatedAt: Long? = null,
      authorName: String? = null,
    ): OperationResult<File> {
      Timber.d("Fetching author cover: authorId=$authorId, updatedAt=$updatedAt")
      if (preferences.isForceCache()) {
        return fetchPersistentAuthorCover(authorId, authorName)
      }
      if ((updatedAt ?: 0L) > 0L) {
        val remote =
          cachedCoverProvider.provideAuthorCover(
            channel = providePreferredChannel(),
            authorId = authorId,
            updatedAt = updatedAt,
          )
        return when (remote) {
          is OperationResult.Success -> {
            remote
          }

          is OperationResult.Error -> {
            val fallback = fetchPersistentAuthorCover(authorId, authorName)
            if (fallback is OperationResult.Success) fallback else remote
          }
        }
      }

      val localCover = fetchPersistentAuthorCover(authorId, authorName)
      if (localCover is OperationResult.Success) {
        return localCover
      }
      return cachedCoverProvider.provideAuthorCover(
        channel = providePreferredChannel(),
        authorId = authorId,
        updatedAt = updatedAt,
      )
    }

    suspend fun fetchPersistentAuthorCover(
      authorId: String,
      authorName: String? = null,
    ): OperationResult<File> =
      withContext(Dispatchers.IO) {
        val byId = localCacheRepository.fetchAuthorCover(authorId)
        if (byId is OperationResult.Success) return@withContext byId
        val trimmedName = authorName?.trim()?.takeIf { it.isNotEmpty() && it != authorId } ?: return@withContext byId
        val byName = localCacheRepository.fetchAuthorCover(trimmedName)
        if (byName is OperationResult.Success) byName else byId
      }

    suspend fun searchBooks(
      libraryId: String,
      query: String,
      limit: Int,
    ): OperationResult<List<Book>> {
      Timber.d("Searching books: libraryId=$libraryId, query='$query'")

      return cacheOrChannel(
        local = { localCacheRepository.searchBooks(libraryId = libraryId, query = query, limit = limit) },
        remote = {
          val audiobookLibrary = isAudiobookLibrary(libraryId, null)
          if (!refreshScope.isActive && audiobookLibrary) {
            localFirstCatalogDelegate
              .searchBooksLocalFirst(libraryId = libraryId, query = query, limit = limit)
              ?.let { return@cacheOrChannel OperationResult.Success(it) }
          }
          localFirstCatalogDelegate.clearLastLocalSearch()

          val gen = outboxGate.generation()
          when (val result = providePreferredChannel().searchBooks(libraryId = libraryId, query = query, limit = limit)) {
            is OperationResult.Success -> {
              if (audiobookLibrary && result.data.isNotEmpty()) {
                runCatalogWrite("searchBooks", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (audiobookLibrary) {
                val catalogFallback =
                  runCatalogFallback("searchBooks") {
                    catalogRepository.searchBooks(libraryId = libraryId, query = query, limit = limit)
                  }?.takeIf { it.isNotEmpty() }
                val downloadedFallback =
                  if (catalogFallback == null) {
                    runCatalogFallback("searchBooksDownloaded") {
                      (localCacheRepository.searchBooks(libraryId = libraryId, query = query, limit = limit) as? OperationResult.Success)
                        ?.data
                    }?.takeIf { it.isNotEmpty() }
                  } else {
                    null
                  }
                val fallback = catalogFallback ?: downloadedFallback
                if (!fallback.isNullOrEmpty()) {
                  localFirstCatalogDelegate.recordLocalSearchServed(libraryId, query)
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    suspend fun searchBooksByAuthors(
      libraryId: String,
      query: String,
      limit: Int,
      excludeIds: Set<String> = emptySet(),
    ): OperationResult<List<Book>> =
      when {
        preferences.isForceCache() -> {
          // The local search already covers authors; there is no second page to fetch.
          OperationResult.Success(emptyList())
        }

        !refreshScope.isActive &&
          isAudiobookLibrary(libraryId, null) &&
          localFirstCatalogDelegate.shouldSkipAuthorSearch(libraryId, query) -> {
          OperationResult.Success(emptyList())
        }

        else -> {
          providePreferredChannel()
            .searchBooksByAuthors(libraryId = libraryId, query = query, limit = limit, excludeIds = excludeIds)
        }
      }

    suspend fun fetchBooks(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      extraFilter: Pair<String, String>? = null,
      libraryType: LibraryType? = null,
      ordering: LibraryOrderingConfiguration? = null,
    ): OperationResult<PagedItems<Book>> {
      Timber.d("Fetching books: libraryId=$libraryId, libraryType=$libraryType, page=$pageNumber, pageSize=$pageSize")

      return cacheOrChannel(
        local = {
          localCacheRepository.fetchBooks(
            libraryId = libraryId,
            pageSize = pageSize,
            pageNumber = pageNumber,
            extraFilter = extraFilter,
          )
        },
        remote = {
          val channel = provideChannelFor(libraryType)
          channel.fetchBooks(
            libraryId = libraryId,
            pageSize = pageSize,
            pageNumber = pageNumber,
            extraFilter = extraFilter,
            ordering = ordering,
          )
        },
      )
    }

    suspend fun fetchLibrary(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
    ): OperationResult<PagedItems<LibraryEntry>> = fetchLibrary(libraryId, pageSize, pageNumber, preferences.getLibraryGrouping(libraryId))

    suspend fun fetchLibrary(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      grouping: LibraryGrouping,
      libraryType: LibraryType? = null,
    ): OperationResult<PagedItems<LibraryEntry>> {
      Timber.d("Fetching library: libraryId=$libraryId, page=$pageNumber, pageSize=$pageSize, grouping=$grouping")

      return cacheOrChannel(
        local = {
          localCacheRepository.fetchLibrary(
            libraryId = libraryId,
            pageSize = pageSize,
            pageNumber = pageNumber,
            libraryGrouping = grouping,
          )
        },
        remote = {
          val audiobookLibrary = isAudiobookLibrary(libraryId, libraryType)
          if (!refreshScope.isActive) {
            localFirstCatalogDelegate
              .fetchLibraryPageLocalFirst(
                libraryId = libraryId,
                grouping = grouping,
                pageNumber = pageNumber,
                pageSize = pageSize,
                libraryType = libraryType,
                isAudiobookLibrary = audiobookLibrary,
              )?.let { return@cacheOrChannel OperationResult.Success(it) }
          }

          val gen = outboxGate.generation()
          when (
            val result =
              provideChannelFor(libraryType).fetchLibrary(
                libraryId = libraryId,
                pageSize = pageSize,
                pageNumber = pageNumber,
                libraryGrouping = grouping,
              )
          ) {
            is OperationResult.Success -> {
              if (audiobookLibrary && result.data.items.isNotEmpty()) {
                runCatalogWrite("fetchLibrary", gen) {
                  catalogRepository.upsertLibraryEntries(result.data.items, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (audiobookLibrary) {
                val catalogFallback =
                  runCatalogFallback("fetchLibrary") {
                    catalogRepository.fetchLibraryPage(
                      libraryId = libraryId,
                      grouping = grouping,
                      ordering = preferences.getLibraryOrdering(grouping).effectiveIn(grouping, LibraryType.LIBRARY),
                      hideCompleted = grouping.supportsHideCompleted() && preferences.getHideCompleted(),
                      page = pageNumber,
                      pageSize = pageSize,
                    )
                  }?.takeIf { it.items.isNotEmpty() }
                val downloadedFallback =
                  if (catalogFallback == null) {
                    runCatalogFallback("fetchLibraryDownloaded") {
                      (
                        localCacheRepository.fetchLibrary(
                          libraryId = libraryId,
                          pageSize = pageSize,
                          pageNumber = pageNumber,
                          libraryGrouping = grouping,
                        ) as? OperationResult.Success
                      )?.data
                    }?.takeIf { it.items.isNotEmpty() }
                  } else {
                    null
                  }
                val fallback = catalogFallback ?: downloadedFallback
                if (fallback != null && fallback.items.isNotEmpty()) {
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    private suspend fun fetchLocalGroup(
      operation: String,
      fromCatalog: suspend () -> List<Book>,
      fromDownloaded: suspend () -> OperationResult<List<Book>>,
    ): List<Book> =
      if (preferences.isForceCache()) {
        runCatalogFallback("${operation}ForceCache") {
          (fromDownloaded() as? OperationResult.Success)?.data
        }.orEmpty()
      } else {
        runCatalogFallback(operation) {
          fromCatalog()
        }.orEmpty().ifEmpty {
          runCatalogFallback("${operation}Downloaded") {
            (fromDownloaded() as? OperationResult.Success)?.data
          }.orEmpty()
        }
      }

    suspend fun fetchLocalSeriesItems(
      libraryId: String,
      seriesId: String,
      includeFinished: Boolean = false,
    ): List<Book> =
      fetchLocalGroup(
        operation = "fetchLocalSeriesItems",
        fromCatalog = {
          localFirstCatalogDelegate.fetchLocalSeriesItems(seriesId = seriesId)
        },
        fromDownloaded = {
          localCacheRepository.fetchSeriesItems(
            libraryId = libraryId,
            seriesId = seriesId,
            includeFinished = includeFinished,
          )
        },
      )

    suspend fun fetchLocalAuthorBooks(
      libraryId: String,
      authorId: String,
      authorName: String?,
    ): List<Book> {
      val lookupKey = authorName?.trim()?.takeIf { it.isNotEmpty() } ?: authorId
      return fetchLocalGroup(
        operation = "fetchLocalAuthorBooks",
        fromCatalog = { localFirstCatalogDelegate.fetchLocalAuthorBooks(libraryId = libraryId, authorName = lookupKey) },
        fromDownloaded = { localCacheRepository.fetchAuthorItems(libraryId = libraryId, authorId = lookupKey) },
      )
    }

    suspend fun fetchLocalGenreBooks(
      libraryId: String,
      genre: String,
    ): List<Book> =
      fetchLocalGroup(
        operation = "fetchLocalGenreBooks",
        fromCatalog = { localFirstCatalogDelegate.fetchLocalGenreBooks(libraryId = libraryId, genre = genre) },
        fromDownloaded = { localCacheRepository.fetchGenreItems(libraryId = libraryId, genre = genre) },
      )

    suspend fun fetchLocalNarratorBooks(
      libraryId: String,
      narrator: String,
    ): List<Book> =
      fetchLocalGroup(
        operation = "fetchLocalNarratorBooks",
        fromCatalog = { localFirstCatalogDelegate.fetchLocalNarratorBooks(libraryId = libraryId, narrator = narrator) },
        fromDownloaded = { localCacheRepository.fetchNarratorItems(libraryId = libraryId, narrator = narrator) },
      )

    suspend fun fetchLocalContinueListening(libraryId: String): ContinueListening =
      runCatalogFallback("fetchLocalContinueListening") {
        (localCacheRepository.fetchContinueListening(libraryId, forceCache = preferences.isForceCache()) as? OperationResult.Success)?.data
      } ?: ContinueListening()

    suspend fun fetchSeriesItems(
      libraryId: String,
      seriesId: String,
      libraryType: LibraryType? = null,
      includeFinished: Boolean = false,
    ): OperationResult<List<Book>> {
      Timber.d("Fetching series items: libraryId=$libraryId, seriesId=$seriesId, includeFinished=$includeFinished")

      return cacheOrChannel(
        local = {
          localCacheRepository.fetchSeriesItems(libraryId = libraryId, seriesId = seriesId, includeFinished = includeFinished)
        },
        remote = {
          val gen = outboxGate.generation()
          when (val result = provideChannelFor(libraryType).fetchSeriesItems(libraryId = libraryId, seriesId = seriesId)) {
            is OperationResult.Success -> {
              if (isAudiobookLibrary(libraryId, libraryType) && result.data.isNotEmpty()) {
                runCatalogWrite("fetchSeriesItems", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis(), seriesId)
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, libraryType)) {
                val fallback = fetchLocalSeriesItems(libraryId = libraryId, seriesId = seriesId, includeFinished = includeFinished)
                if (fallback.isNotEmpty()) {
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    suspend fun fetchAuthorBooks(
      libraryId: String,
      authorId: String,
      authorName: String? = null,
      libraryType: LibraryType? = null,
    ): OperationResult<List<Book>> {
      Timber.d("Fetching author books: libraryId=$libraryId, authorId=$authorId, authorName=$authorName")

      return cacheOrChannel(
        local = {
          val localKey = authorName?.trim()?.takeIf { it.isNotEmpty() } ?: authorId
          localCacheRepository.fetchAuthorItems(libraryId = libraryId, authorId = localKey)
        },
        remote = {
          val gen = outboxGate.generation()
          when (val result = provideChannelFor(libraryType).fetchAuthorBooks(libraryId = libraryId, authorId = authorId)) {
            is OperationResult.Success -> {
              if (isAudiobookLibrary(libraryId, libraryType) && result.data.isNotEmpty()) {
                runCatalogWrite("fetchAuthorBooks", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, libraryType)) {
                val fallback = fetchLocalAuthorBooks(libraryId = libraryId, authorId = authorId, authorName = authorName)
                if (fallback.isNotEmpty()) {
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    suspend fun fetchGenreBooks(
      libraryId: String,
      genre: String,
    ): OperationResult<List<Book>> {
      Timber.d("Fetching genre books: libraryId=$libraryId, genre=$genre")

      return cacheOrChannel(
        local = { localCacheRepository.fetchGenreItems(libraryId = libraryId, genre = genre) },
        remote = {
          val gen = outboxGate.generation()
          when (val result = providePreferredChannel().fetchGenreBooks(libraryId = libraryId, genre = genre)) {
            is OperationResult.Success -> {
              if (isAudiobookLibrary(libraryId, null) && result.data.isNotEmpty()) {
                runCatalogWrite("fetchGenreBooks", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, null)) {
                val fallback = fetchLocalGenreBooks(libraryId = libraryId, genre = genre)
                if (fallback.isNotEmpty()) {
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    suspend fun fetchNarratorBooks(
      libraryId: String,
      narrator: String,
    ): OperationResult<List<Book>> {
      Timber.d("Fetching narrator books: libraryId=$libraryId, narrator=$narrator")

      return cacheOrChannel(
        local = { localCacheRepository.fetchNarratorItems(libraryId = libraryId, narrator = narrator) },
        remote = {
          val gen = outboxGate.generation()
          when (val result = providePreferredChannel().fetchNarratorBooks(libraryId = libraryId, narrator = narrator)) {
            is OperationResult.Success -> {
              if (isAudiobookLibrary(libraryId, null) && result.data.isNotEmpty()) {
                runCatalogWrite("fetchNarratorBooks", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, null)) {
                val fallback = fetchLocalNarratorBooks(libraryId = libraryId, narrator = narrator)
                if (fallback.isNotEmpty()) {
                  OperationResult.Success(fallback)
                } else {
                  result
                }
              } else {
                result
              }
            }
          }
        },
      )
    }

    suspend fun fetchCachedLibraries(): List<Library> =
      runCatalogFallback("fetchCachedLibraries") {
        (localCacheRepository.fetchLibraries() as? OperationResult.Success)?.data
      }.orEmpty()

    suspend fun fetchLibraries(): OperationResult<List<Library>> = fetchLibraries(bypassLocalFirst = refreshScope.isActive)

    private suspend fun fetchLibraries(
      bypassLocalFirst: Boolean,
      allowFallbackOnError: Boolean = true,
    ): OperationResult<List<Library>> {
      Timber.d("Fetching libraries: source=${if (preferences.isForceCache()) "cache" else "network"}")

      return cacheOrChannel(
        local = { localCacheRepository.fetchLibraries() },
        remote = {
          if (!bypassLocalFirst) {
            val cached = fetchCachedLibraries()
            if (cached.isNotEmpty()) {
              return@cacheOrChannel OperationResult.Success(cached)
            }
          }

          val gen = outboxGate.generation()
          when (val remoteResult = providePreferredChannel().fetchLibraries()) {
            is OperationResult.Success -> {
              val _ =
                outboxGate.withDbLockIfGeneration(gen) {
                  localCacheRepository.updateLibraries(remoteResult.data)
                }
              remoteResult
            }

            is OperationResult.Error -> {
              if (allowFallbackOnError) {
                val cached = fetchCachedLibraries()
                if (cached.isNotEmpty()) {
                  OperationResult.Success(cached)
                } else {
                  remoteResult
                }
              } else {
                remoteResult
              }
            }
          }
        },
      )
    }

    suspend fun fetchLibrary(libraryId: String): OperationResult<Library> =
      cacheOrChannel(
        local = { OperationResult.Error(OperationError.UnsupportedError) },
        remote = { providePreferredChannel().fetchLibrary(libraryId) },
      )

    suspend fun startPlayback(
      itemId: String,
      chapterId: String,
      supportedMimeTypes: List<String>,
      deviceId: String,
      libraryType: LibraryType? = null,
      preferLocal: Boolean = false,
    ): OperationResult<PlaybackSession> {
      Timber.d(
        "Starting playback: itemId=$itemId, chapterId=$chapterId, mimeTypes=$supportedMimeTypes, libraryType=$libraryType, preferLocal=$preferLocal",
      )

      if (preferences.isForceCache() || preferLocal) {
        return OperationResult.Success(PlaybackSession.local(itemId))
      }

      return provideChannelFor(libraryType)
        .startPlayback(
          bookId = itemId,
          episodeId = chapterId,
          supportedMimeTypes = supportedMimeTypes,
          deviceId = deviceId,
        ).foldAsync(
          onSuccess = {
            OperationResult.Success(it)
          },
          onFailure = {
            OperationResult.Success(PlaybackSession.local(itemId))
          },
        )
    }

    suspend fun fetchRecentListenedBooks(libraryId: String): OperationResult<List<RecentBook>> {
      Timber.d("Fetching recent books: libraryId=$libraryId")

      return cacheOrChannel(
        local = { localCacheRepository.fetchRecentListenedBooks(libraryId) },
        remote = {
          providePreferredChannel()
            .fetchRecentListenedBooks(libraryId)
            .map { items -> mergeLocalRecentProgress(libraryId = libraryId, recentBooks = items) }
        },
      )
    }

    suspend fun fetchContinueListening(libraryId: String): OperationResult<ContinueListening> {
      Timber.d("Fetching continue listening: libraryId=$libraryId")

      return cacheOrChannel(
        local = { localCacheRepository.fetchContinueListening(libraryId, forceCache = true) },
        remote = {
          val gen = outboxGate.generation()
          when (val result = providePreferredChannel().fetchContinueListening(libraryId)) {
            is OperationResult.Success -> {
              val feed = result.data
              if (isAudiobookLibrary(libraryId, null)) {
                if (feed.books.isNotEmpty() || feed.series.isNotEmpty()) {
                  runCatalogWrite("fetchContinueListening", gen) {
                    catalogRepository.upsertContinueListening(feed, libraryId, System.currentTimeMillis())
                  }
                }
                val fetchStartedAt = System.currentTimeMillis()
                val remoteProgressResult =
                  try {
                    providePreferredChannel().fetchMediaProgress()
                  } catch (cancelled: CancellationException) {
                    throw cancelled
                  } catch (ex: Exception) {
                    Timber.w(ex, "Opportunistic remote progress fetch failed: fetchContinueListening")
                    null
                  }
                if (remoteProgressResult is OperationResult.Success) {
                  runCatalogWrite("fetchContinueListeningProgress", gen) {
                    val pendingIds = localCacheRepository.fetchPendingSyncBookIds()
                    catalogRepository.applyRemoteProgress(
                      libraryId = libraryId,
                      progress = remoteProgressResult.data,
                      pendingBookIds = pendingIds,
                      fetchStartedAt = fetchStartedAt,
                    )
                  }
                }
              }
              OperationResult.Success(mergeLocalContinueListeningProgress(libraryId = libraryId, feed = feed))
            }

            is OperationResult.Error -> {
              val local = localCacheRepository.fetchContinueListening(libraryId, forceCache = false)
              when {
                local is OperationResult.Success &&
                  (local.data.books.isNotEmpty() || local.data.series.isNotEmpty()) -> local

                else -> result
              }
            }
          }
        },
      )
    }

    suspend fun fetchMediaProgress(): OperationResult<List<BookProgress>> {
      Timber.d("Fetching media progress")
      return providePreferredChannel().fetchMediaProgress()
    }

    suspend fun updateMediaProgress(
      libraryItemId: String,
      request: UpdateMediaProgressRequest,
    ): OperationResult<Unit> {
      Timber.d("Updating media progress: itemId=$libraryItemId")
      return providePreferredChannel().updateMediaProgress(libraryItemId, request)
    }

    suspend fun batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit> {
      Timber.d("Batch updating media progress: count=${requests.size}")
      return providePreferredChannel().batchUpdateMediaProgress(requests)
    }

    suspend fun deleteMediaProgress(progressId: String): OperationResult<Unit> {
      Timber.d("Deleting media progress: progressId=$progressId")
      return providePreferredChannel().deleteMediaProgress(progressId)
    }

    suspend fun fetchAllLibraryItems(libraryId: String): OperationResult<PagedItems<LibraryItem>> {
      Timber.d("Fetching all library items: libraryId=$libraryId")
      return provideChannelFor(LibraryType.LIBRARY).fetchAllLibraryItems(libraryId)
    }

    suspend fun fetchAllLibrarySeriesCollapsed(libraryId: String): OperationResult<PagedItems<LibraryItem>> {
      Timber.d("Fetching all collapsed library series: libraryId=$libraryId")
      return provideChannelFor(LibraryType.LIBRARY).fetchAllLibrarySeriesCollapsed(libraryId)
    }

    suspend fun <T> revalidating(block: suspend () -> T): T = refreshScope.revalidating { block() }

    suspend fun invalidateProgressCache() {
      progressVersionTracker.invalidate()
      conditionalCache.invalidateAll()
      catalogRepository.invalidateHideCompletedGroupingCache()
      val _ = apiHttpCache.evictProgressPaths()
    }

    suspend fun fetchCachedBookPrepared(bookId: String): DetailedItem? =
      localFirstBookReconciler
        .fetchCachedBookPrepared(bookId = bookId, forceCache = preferences.isForceCache())
        ?.takeIf { it.id == bookId }

    suspend fun persistReconciledCachedBook(remote: DetailedItem) {
      localFirstBookReconciler.persistReconciledCachedBook(
        remote = remote,
        expectedGeneration = outboxGate.generation(),
      )
    }

    suspend fun persistReconciledCachedBook(
      remote: DetailedItem,
      expectedGeneration: Long,
    ) {
      localFirstBookReconciler.persistReconciledCachedBook(remote = remote, expectedGeneration = expectedGeneration)
    }

    suspend fun fetchBook(
      bookId: String,
      libraryType: LibraryType? = null,
    ): OperationResult<DetailedItem> {
      Timber.d("Fetching book: bookId=$bookId, libraryType=$libraryType")

      return cacheOrChannel(
        local = {
          localFirstBookReconciler
            .fetchCachedBookPrepared(bookId = bookId, forceCache = true)
            ?.let { OperationResult.Success(it) }
            ?: OperationResult.Error(OperationError.InternalError)
        },
        remote = {
          if (isOffline() || libraryType != LibraryType.PODCAST) {
            localFirstBookReconciler
              .fetchCachedBookPrepared(bookId = bookId, forceCache = false)
              ?.takeUnless { !isOffline() && isPodcastItem(it, libraryType) }
              ?.let { return@cacheOrChannel OperationResult.Success(it) }
          }

          val gen = outboxGate.generation()
          provideChannelFor(libraryType)
            .fetchBook(bookId)
            .map { ChapterOrdering.canonical(it) }
            .also { result ->
              if (result is OperationResult.Success) {
                upsertDetailedItemOpportunistically(result.data, libraryType, "fetchBook", gen)
              }
            }.flatMap { localFirstBookReconciler.prepareServerBook(it, preserveFinishedProgress = false) }
            .foldAsync(
              onSuccess = { OperationResult.Success(it) },
              onFailure = { error ->
                localFirstBookReconciler
                  .fetchCachedBookPrepared(bookId = bookId, forceCache = false)
                  ?.let { OperationResult.Success(it) }
                  ?: error
              },
            )
        },
      )
    }

    /** Server-only fetch for the foreground/background refresh and downloads: no force-cache short-circuit, no cached fallback. */
    suspend fun fetchBookFromServer(
      bookId: String,
      libraryType: LibraryType? = null,
      preserveLocalFileIds: Boolean = false,
    ): OperationResult<DetailedItem> {
      val gen = outboxGate.generation()
      return refreshScope
        .revalidating {
          provideChannelFor(libraryType)
            .fetchBook(bookId)
        }.map { ChapterOrdering.canonical(it) }
        .map { canonical ->
          if (preserveLocalFileIds) localFirstBookReconciler.reconcileServerBookFiles(canonical) else canonical
        }.also { result ->
          if (result is OperationResult.Success) {
            upsertDetailedItemOpportunistically(result.data, libraryType, "fetchBookFromServer", gen)
          }
        }.flatMap { localFirstBookReconciler.prepareServerBook(it, preserveFinishedProgress = true) }
    }

    suspend fun withLatestProgress(item: DetailedItem): DetailedItem = localFirstBookReconciler.withLatestProgress(item)

    suspend fun authorize(
      host: String,
      username: String,
      password: String,
    ): OperationResult<UserAccount> {
      Timber.d("Authorizing for $host")
      return provideAuthService().authorize(host, username, password) { onPostLogin(host, it) }
    }

    suspend fun startOAuth(
      host: String,
      onSuccess: () -> Unit,
      onFailure: (OperationError) -> Unit,
    ) {
      Timber.d("Starting OAuth for $host")

      return provideAuthService()
        .startOAuth(
          host = host,
          onSuccess = onSuccess,
          onFailure = { onFailure(it) },
        )
    }

    suspend fun onPostLogin(
      host: String,
      account: UserAccount,
    ) {
      Timber.d("Post-login setup for $host")

      accountDataResetter.get().reset()

      provideAuthService()
        .persistCredentials(
          host = host,
          username = account.username,
          token = account.token,
          accessToken = account.accessToken,
          refreshToken = account.refreshToken,
        )

      conditionalCache.invalidateAll()

      revalidating {
        fetchLibraries(bypassLocalFirst = true, allowFallbackOnError = false)
      }.fold(
        onSuccess = {
          val preferredLibrary =
            it
              .find { item -> item.id == account.preferredLibraryId }
              ?: it.firstOrNull()

          preferredLibrary
            ?.let { library ->
              preferences.savePreferredLibrary(
                Library(
                  id = library.id,
                  title = library.title,
                  type = library.type,
                ),
              )
            }
        },
        onFailure = {
          account
            .preferredLibraryId
            ?.let { library ->
              Library(
                id = library,
                title = "Default Library",
                type = LibraryType.LIBRARY,
              )
            }?.let { preferences.savePreferredLibrary(it) }
        },
      )
    }

    private suspend fun mergeLocalContinueListeningProgress(
      libraryId: String,
      feed: ContinueListening,
    ): ContinueListening {
      if (feed.books.isEmpty() && feed.series.isEmpty()) return feed

      val localRecentBooks =
        localCacheRepository
          .fetchRecentListenedBooks(libraryId)
          .fold(
            onSuccess = { it },
            onFailure = { emptyList() },
          )
      if (localRecentBooks.isEmpty()) return feed

      val mergedBooks = mergeRecentBooksWithLocal(feed.books, localRecentBooks)
      val mergedSeriesBooks = mergeRecentBooksWithLocal(feed.series.map { it.book }, localRecentBooks)
      val mergedSeries =
        feed.series.zip(mergedSeriesBooks) { entry, mergedBook ->
          val resolvedKind =
            if (entry.kind == SeriesInProgressKind.NEXT && (mergedBook.listenedPercentage ?: 0) > 0) {
              SeriesInProgressKind.CURRENT
            } else {
              entry.kind
            }
          entry.copy(book = mergedBook, kind = resolvedKind)
        }
      return feed.copy(books = mergedBooks, series = mergedSeries)
    }

    private suspend fun mergeLocalRecentProgress(
      libraryId: String,
      recentBooks: List<RecentBook>,
    ): List<RecentBook> {
      if (recentBooks.isEmpty()) return recentBooks

      val localRecentBooks =
        localCacheRepository
          .fetchRecentListenedBooks(libraryId)
          .fold(
            onSuccess = { it },
            onFailure = { return@fold emptyList() },
          )

      return mergeRecentBooksWithLocal(recentBooks, localRecentBooks)
    }

    private fun mergeRecentBooksWithLocal(
      recentBooks: List<RecentBook>,
      localRecentBooks: List<RecentBook>,
    ): List<RecentBook> {
      if (recentBooks.isEmpty() || localRecentBooks.isEmpty()) return recentBooks
      val localById = localRecentBooks.associateBy { it.id }

      return recentBooks.map { remote ->
        val local = localById[remote.id] ?: return@map remote
        val localTimestamp = local.listenedLastUpdate ?: return@map remote
        val remoteTimestamp = remote.listenedLastUpdate
        if (remoteTimestamp != null && remoteTimestamp > localTimestamp) {
          remote
        } else {
          remote.copy(listenedPercentage = local.listenedPercentage ?: remote.listenedPercentage)
        }
      }
    }

    private inline fun <T> cacheOrChannel(
      local: () -> T,
      remote: () -> T,
    ): T =
      when (preferences.isForceCache()) {
        true -> local()
        false -> remote()
      }

    private fun isPodcastItem(
      item: DetailedItem,
      requestedType: LibraryType?,
    ): Boolean {
      val effectiveType = requestedType ?: item.libraryType
      if (effectiveType == LibraryType.PODCAST) return true
      if (effectiveType == LibraryType.LIBRARY) return false
      return isPodcastLibrary(item.libraryId, null)
    }

    private fun isAudiobookLibrary(
      libraryId: String?,
      libraryType: LibraryType?,
    ): Boolean {
      if (libraryType != null) return libraryType == LibraryType.LIBRARY
      val preferred = preferences.getPreferredLibrary()?.takeIf { it.id.isNotBlank() }
      if (preferred != null && (libraryId == null || preferred.id == libraryId)) {
        return preferred.type == LibraryType.LIBRARY
      }
      return preferences.getPreferredLibraryType() == LibraryType.LIBRARY
    }

    private suspend fun upsertDetailedItemOpportunistically(
      item: DetailedItem,
      requestedLibraryType: LibraryType?,
      operation: String,
      expectedGeneration: Long,
    ) {
      if (isAudiobookLibrary(item.libraryId, item.libraryType ?: requestedLibraryType)) {
        runCatalogWrite(operation, expectedGeneration) {
          catalogRepository.upsertDetailedItem(item, System.currentTimeMillis())
        }
      }
    }

    private suspend inline fun runCatalogWrite(
      operation: String,
      expectedGeneration: Long,
      crossinline block: suspend () -> Unit,
    ) {
      try {
        val _ =
          outboxGate.withDbLockIfGeneration(expectedGeneration) {
            block()
          }
      } catch (ex: CancellationException) {
        throw ex
      } catch (ex: Exception) {
        Timber.w(ex, "Opportunistic catalog write failed: $operation")
      }
    }

    private suspend inline fun <T> runCatalogFallback(
      operation: String,
      crossinline block: suspend () -> T,
    ): T? =
      try {
        block()
      } catch (ex: CancellationException) {
        throw ex
      } catch (ex: Exception) {
        Timber.w(ex, "Offline catalog fallback failed: $operation")
        null
      }

    fun fetchConnectionHost() = providePreferredChannel().fetchConnectionHost()

    suspend fun fetchServerVersion() = providePreferredChannel().fetchServerVersion()

    fun provideAuthService(): ChannelAuthService = channelProvider.provideChannelAuth()

    fun providePreferredChannel(): MediaChannel = channelProvider.provideMediaChannel()

    fun provideChannelFor(libraryType: LibraryType?): MediaChannel = channelProvider.provideMediaChannel(libraryType)
  }
