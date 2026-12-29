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
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.content.cache.common.findRelatedFiles
import org.grakovne.lissen.content.cache.common.withFileAvailability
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
import org.grakovne.lissen.domain.MediaProgress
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
import org.grakovne.lissen.domain.normalize
import org.grakovne.lissen.domain.timelineEnd
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.service.calculateChapterIndex
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class LissenMediaProvider
  @Inject
  constructor(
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
  ) {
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
    ): OperationResult<Unit> {
      Timber.d(
        "Syncing progress: bookId=${detailedItem.id}, session=${session.sessionSource}, totalTime=${progress.currentTotalTime.toInt()}s, listened=${timeListened.toInt()}s",
      )

      localCacheRepository.syncProgress(detailedItem, progress)

      return when (session.sessionSource) {
        PlaybackSessionSource.REMOTE -> {
          cachedFinishedMarkProvider.keepingMark(detailedItem.id) {
            provideChannelFor(detailedItem.libraryType).syncProgress(session.sessionId, progress, timeListened)
          }
        }

        PlaybackSessionSource.LOCAL -> {
          localCacheRepository.recordOfflineSession(
            sessionId = session.sessionId,
            detailedItem = detailedItem,
            libraryType = channelProvider.resolveLibraryType(detailedItem.libraryType),
            chapterIndex = chapterIndex,
            progress = progress,
            timeListened = timeListened,
          )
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
      return cacheOrChannel(
        local = { localCacheRepository.fetchBookCover(bookId) },
        remote = { cachedCoverProvider.provideCover(channel = providePreferredChannel(), itemId = bookId) },
      )
    }

    suspend fun fetchAuthorCover(
      authorId: String,
      updatedAt: Long? = null,
    ): OperationResult<File> {
      Timber.d("Fetching author cover: authorId=$authorId, updatedAt=$updatedAt")
      return cacheOrChannel(
        local = { localCacheRepository.fetchAuthorCover(authorId) },
        remote = {
          cachedCoverProvider.provideAuthorCover(
            channel = providePreferredChannel(),
            authorId = authorId,
            updatedAt = updatedAt,
          )
        },
      )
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
          val gen = outboxGate.generation()
          when (val result = providePreferredChannel().searchBooks(libraryId = libraryId, query = query, limit = limit)) {
            is OperationResult.Success -> {
              if (isAudiobookLibrary(libraryId, null) && result.data.isNotEmpty()) {
                runCatalogWrite("searchBooks", gen) {
                  catalogRepository.upsertBooks(result.data, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, null)) {
                val fallback =
                  runCatalogFallback("searchBooks") {
                    catalogRepository.searchBooks(libraryId = libraryId, query = query, limit = limit)
                  }
                if (!fallback.isNullOrEmpty()) {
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
      when (preferences.isForceCache()) {
        // The local search already covers authors; there is no second page to fetch.
        true -> {
          OperationResult.Success(emptyList())
        }

        false -> {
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
              if (isAudiobookLibrary(libraryId, libraryType) && result.data.items.isNotEmpty()) {
                runCatalogWrite("fetchLibrary", gen) {
                  catalogRepository.upsertLibraryEntries(result.data.items, libraryId, System.currentTimeMillis())
                }
              }
              result
            }

            is OperationResult.Error -> {
              if (isAudiobookLibrary(libraryId, libraryType)) {
                val fallback =
                  runCatalogFallback("fetchLibrary") {
                    catalogRepository.fetchLibraryPage(
                      libraryId = libraryId,
                      grouping = grouping,
                      ordering = preferences.getLibraryOrdering(grouping).effectiveIn(grouping, LibraryType.LIBRARY),
                      hideCompleted = preferences.getHideCompleted(),
                      page = pageNumber,
                      pageSize = pageSize,
                    )
                  }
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
                val fallback =
                  runCatalogFallback("fetchSeriesItems") {
                    catalogRepository.fetchSeriesBooks(seriesId)
                  }
                if (!fallback.isNullOrEmpty()) {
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
                val lookupName = authorName?.trim()?.takeIf { it.isNotEmpty() } ?: authorId
                val fallback =
                  runCatalogFallback("fetchAuthorBooks") {
                    catalogRepository.fetchAuthorBooks(
                      libraryId = libraryId,
                      authorName = lookupName,
                      hideCompleted = preferences.getHideCompleted(),
                    )
                  }
                if (!fallback.isNullOrEmpty()) {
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
        remote = { providePreferredChannel().fetchGenreBooks(libraryId = libraryId, genre = genre) },
      )
    }

    suspend fun fetchNarratorBooks(
      libraryId: String,
      narrator: String,
    ): OperationResult<List<Book>> {
      Timber.d("Fetching narrator books: libraryId=$libraryId, narrator=$narrator")

      return cacheOrChannel(
        local = { localCacheRepository.fetchNarratorItems(libraryId = libraryId, narrator = narrator) },
        remote = { providePreferredChannel().fetchNarratorBooks(libraryId = libraryId, narrator = narrator) },
      )
    }

    suspend fun fetchLibraries(): OperationResult<List<Library>> {
      Timber.d("Fetching libraries: source=${if (preferences.isForceCache()) "cache" else "network"}")

      return cacheOrChannel(
        local = { localCacheRepository.fetchLibraries() },
        remote = {
          val gen = outboxGate.generation()
          providePreferredChannel()
            .fetchLibraries()
            .also {
              it.foldAsync(
                onSuccess = { libraries ->
                  outboxGate.withDbLockIfGeneration(gen) {
                    localCacheRepository.updateLibraries(libraries)
                  }
                },
                onFailure = {},
              )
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
    ): OperationResult<PlaybackSession> {
      Timber.d("Starting playback: itemId=$itemId, chapterId=$chapterId, mimeTypes=$supportedMimeTypes, libraryType=$libraryType")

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
      apiHttpCache.evictProgressPaths()
    }

    suspend fun fetchBook(
      bookId: String,
      libraryType: LibraryType? = null,
    ): OperationResult<DetailedItem> {
      Timber.d("Fetching book: bookId=$bookId, libraryType=$libraryType")

      val fetched: OperationResult<DetailedItem> =
        cacheOrChannel(
          local = { fetchCachedBook(bookId) ?: OperationResult.Error(OperationError.InternalError) },
          remote = {
            val gen = outboxGate.generation()
            provideChannelFor(libraryType)
              .fetchBook(bookId)
              .map { ChapterOrdering.canonical(it) }
              .also { result ->
                if (result is OperationResult.Success) {
                  upsertDetailedItemOpportunistically(result.data, libraryType, "fetchBook", gen)
                }
              }.map { mergeLocalItemProgress(it) }
              .foldAsync(
                onSuccess = { OperationResult.Success(it) },
                onFailure = { error -> fetchCachedBook(bookId) ?: error },
              )
          },
        )

      return fetched.flatMap { prepareForPlayback(it) }
    }

    /** Server-only fetch for the foreground refresh: no force-cache short-circuit, no cached fallback. */
    suspend fun fetchBookFromServer(
      bookId: String,
      libraryType: LibraryType? = null,
    ): OperationResult<DetailedItem> {
      val gen = outboxGate.generation()
      return refreshScope
        .revalidating {
          provideChannelFor(libraryType)
            .fetchBook(bookId)
        }.map { ChapterOrdering.canonical(it) }
        .also { result ->
          if (result is OperationResult.Success) {
            upsertDetailedItemOpportunistically(result.data, libraryType, "fetchBookFromServer", gen)
          }
        }.map { mergeLocalItemProgress(it) }
        .flatMap { prepareForPlayback(it, preserveFinishedProgress = true) }
    }

    private suspend fun fetchCachedBook(bookId: String): OperationResult<DetailedItem>? =
      localCacheRepository.fetchBook(bookId)?.let { OperationResult.Success(it) }

    suspend fun withLatestProgress(item: DetailedItem): DetailedItem =
      ChapterOrdering
        .canonical(item)
        .let { mergeLocalItemProgress(it) }
        .let { prepareForPlayback(it) }
        .fold(onSuccess = { it }, onFailure = { item })

    private suspend fun prepareForPlayback(
      canonical: DetailedItem,
      preserveFinishedProgress: Boolean = false,
    ): OperationResult<DetailedItem> =
      moveToAvailableChapter(applyOrdering(reconcileAvailability(canonical.normalizedChapters()))).map {
        trimProgress(it, preserveFinishedProgress = preserveFinishedProgress)
      }

    private fun DetailedItem.normalizedChapters(): DetailedItem =
      chapters
        .normalize(files.sumOf { it.duration }.takeIf { it > 0.0 })
        .also { normalized ->
          if (normalized.report.changed) {
            Timber.w("Chapter timeline of $id normalized: ${normalized.report}")
          }
        }.chapters
        .let { copy(chapters = it) }

    /**
     * Cache rows are recorded per chapter while audio is stored per file: a chapter whose files are
     * all on the device is playable even when its own row is not marked cached. Server items already
     * carry the server's availability and are left untouched.
     */
    private suspend fun reconcileAvailability(item: DetailedItem): DetailedItem {
      if (!item.localProvided || item.files.isEmpty()) return item

      val relevantFileIds =
        item.chapters.flatMap { findRelatedFiles(it, item.files) }.mapTo(mutableSetOf()) { it.id }

      val fileAvailability =
        withContext(Dispatchers.IO) {
          relevantFileIds.associateWith { fileId -> localCacheRepository.provideFileUri(item.id, fileId) != null }
        }

      return item.copy(
        chapters =
          item.chapters.withFileAvailability(item.files, CHAPTER_FILE_OVERLAP_EPSILON) {
            fileAvailability[it] == true
          },
      )
    }

    private fun applyOrdering(detailedItem: DetailedItem): DetailedItem {
      val canonical = ChapterOrdering.canonical(detailedItem)
      if (detailedItem.libraryType == LibraryType.LIBRARY) return canonical

      val configuration = preferences.getEpisodeOrdering(detailedItem.id) ?: return canonical

      return ChapterOrdering.apply(canonical, configuration)
    }

    private fun moveToAvailableChapter(detailedItem: DetailedItem): OperationResult<DetailedItem> {
      if (detailedItem.chapters.isEmpty()) return OperationResult.Success(detailedItem)

      val position = detailedItem.progress?.currentTime ?: 0.0
      val currentChapter = calculateChapterIndex(detailedItem, position)

      if (detailedItem.chapters.getOrNull(currentChapter)?.available == true) {
        return OperationResult.Success(detailedItem)
      }

      // nothing on the device to move to: streaming and caching must stay possible
      val fallback =
        detailedItem.chapters
          .withIndex()
          .filter { it.value.available }
          .minByOrNull { kotlin.math.abs(it.index - currentChapter) }
          ?.value
          ?: return OperationResult.Success(detailedItem)

      return OperationResult.Success(
        detailedItem.copy(
          progress =
            MediaProgress(
              currentTime = fallback.start,
              isFinished = false,
              lastUpdate = FALLBACK_PROGRESS_TIMESTAMP,
            ),
        ),
      )
    }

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

      fetchLibraries()
        .fold(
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
          remote.copy(listenedPercentage = local.listenedPercentage)
        }
      }
    }

    private fun trimProgress(
      detailedItem: DetailedItem,
      preserveFinishedProgress: Boolean = false,
    ): DetailedItem {
      val progress = detailedItem.progress ?: return detailedItem
      val timelineEnd =
        detailedItem.chapters
          .timelineEnd()
          .takeIf { it > 0.0 }
          ?: detailedItem.files.sumOf { it.duration }

      if (progress.isFinished && preserveFinishedProgress) {
        val clampedTime =
          when {
            !progress.currentTime.isFinite() || progress.currentTime < 0.0 -> timelineEnd
            timelineEnd > 0.0 -> progress.currentTime.coerceIn(0.0, timelineEnd)
            else -> progress.currentTime
          }
        return detailedItem.copy(progress = progress.copy(currentTime = clampedTime))
      }

      return when {
        !progress.currentTime.isFinite() || progress.currentTime <= 0.0 -> {
          detailedItem.copy(progress = null)
        }

        progress.isFinished && (timelineEnd <= 0.0 || progress.currentTime >= timelineEnd) -> {
          detailedItem.copy(progress = null)
        }

        timelineEnd > 0.0 && progress.currentTime >= timelineEnd -> {
          // An unfinished position past the declared end stays, pinned inside the timeline:
          // the chapter sum can under-report the audio and must not silently reset the book.
          detailedItem.copy(progress = progress.copy(currentTime = timelineEnd))
        }

        else -> {
          detailedItem
        }
      }
    }

    private suspend fun mergeLocalItemProgress(detailedItem: DetailedItem): DetailedItem {
      val cachedProgress = localCacheRepository.fetchPlayingItemProgress(detailedItem.id)
      val channelProgress =
        detailedItem.progress
          // an interrupted drop of the mark leaves position 0 on the server until it is retried
          ?.takeUnless { it.currentTime <= 0 && localCacheRepository.isFinishedMarkDropPending(detailedItem.id) }

      val updatedProgress =
        listOfNotNull(cachedProgress, channelProgress)
          .maxByOrNull { it.lastUpdate }
          ?: return detailedItem

      Timber.d(
        """
        Merging local playback progress into channel-fetched:
            Channel Progress: $channelProgress
            Cached Progress: $cachedProgress
            Final Progress: $updatedProgress
        """.trimIndent(),
      )

      return detailedItem.copy(progress = updatedProgress)
    }

    private inline fun <T> cacheOrChannel(
      local: () -> T,
      remote: () -> T,
    ): T =
      when (preferences.isForceCache()) {
        true -> local()
        false -> remote()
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

    private companion object {
      private const val FALLBACK_PROGRESS_TIMESTAMP = 946728000000L
    }
  }
