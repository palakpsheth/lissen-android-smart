package org.grakovne.lissen.channel.audiobookshelf.common.api

import android.content.Context
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.buffer
import okio.sink
import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.bookmark.BookmarkRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.bookmark.BookmarksItemResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.bookmark.BookmarksResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.connection.ServerStatusResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.AuthorItemsResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.LibrariesResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.LibraryResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.PlaybackSessionResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.PlaybackStartRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.ProgressSyncRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.playlist.LibraryPlaylistsResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.UserResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.BookResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryAuthorsResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsBatchRequest
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsBatchResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryNarratorsResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryStatsResponse
import org.grakovne.lissen.channel.audiobookshelf.podcast.model.PodcastItemsResponse
import org.grakovne.lissen.channel.audiobookshelf.podcast.model.PodcastResponse
import org.grakovne.lissen.channel.audiobookshelf.podcast.model.PodcastSearchResponse
import org.grakovne.lissen.channel.common.LibraryFilters
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioBookshelfRepository
  internal constructor(
    private val context: Context,
    private val audioBookShelfApiService: AudioBookShelfApiService,
    private val networkAvailable: () -> Boolean,
    private val refreshScope: RefreshScope = RefreshScope(),
    private val progressVersionTracker: ProgressVersionTracker = ProgressVersionTracker(),
  ) {
    @Inject
    constructor(
      @ApplicationContext context: Context,
      audioBookShelfApiService: AudioBookShelfApiService,
      networkService: NetworkService,
      refreshScope: RefreshScope,
      progressVersionTracker: ProgressVersionTracker,
    ) : this(context, audioBookShelfApiService, networkService::isNetworkAvailable, refreshScope, progressVersionTracker)

    internal constructor(
      context: Context,
      audioBookShelfApiService: AudioBookShelfApiService,
      networkService: NetworkService,
      refreshScope: RefreshScope,
    ) : this(context, audioBookShelfApiService, networkService::isNetworkAvailable, refreshScope)

    internal constructor(
      context: Context,
      audioBookShelfApiService: AudioBookShelfApiService,
    ) : this(context, audioBookShelfApiService, { true }, RefreshScope())

    /**
     * The server caches a list by its URL and does not renew it when the progress changes, so
     * revalidating or invalidated loads of a list filtered by the progress get a new URL online.
     */
    fun invalidateProgressVersion() {
      progressVersionTracker.invalidate()
    }

    suspend fun provideHttpClient(): OkHttpClient? = audioBookShelfApiService.provideHttpClient()

    suspend fun refreshAccessToken(): OperationResult<Boolean> = OperationResult.Success(audioBookShelfApiService.refreshAccessToken())

    suspend fun fetchLibraries(): OperationResult<LibrariesResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) { it.fetchLibraries() }

    suspend fun fetchLibrary(libraryId: String): OperationResult<LibraryResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) { it.fetchLibrary(libraryId) }

    suspend fun fetchAuthorItems(authorId: String): OperationResult<AuthorItemsResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) {
          it.fetchAuthorLibraryItems(
            authorId = authorId,
          )
        }

    suspend fun fetchLibraryItemsBatch(itemIds: List<String>): OperationResult<LibraryItemsBatchResponse> =
      audioBookShelfApiService
        .makeRequest {
          it.fetchLibraryItemsBatch(
            LibraryItemsBatchRequest(libraryItemIds = itemIds),
          )
        }

    suspend fun searchPodcasts(
      libraryId: String,
      query: String,
      limit: Int,
    ): OperationResult<PodcastSearchResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) {
          it.searchPodcasts(
            libraryId = libraryId,
            request = query,
            limit = limit,
          )
        }

    suspend fun searchBooks(
      libraryId: String,
      query: String,
      limit: Int,
    ): OperationResult<LibrarySearchResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) {
          it.searchLibraryItems(
            libraryId = libraryId,
            request = query,
            limit = limit,
          )
        }

    suspend fun fetchLibraryItems(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      sort: String,
      direction: String,
      filter: String?,
      collapseSeries: Boolean = false,
    ): OperationResult<LibraryItemsResponse> {
      val byProgress = filter?.startsWith("${LibraryFilters.PROGRESS}.") == true
      if (!byProgress) {
        return requestLibraryItems(
          libraryId = libraryId,
          pageSize = pageSize,
          pageNumber = pageNumber,
          sort = sort,
          direction = direction,
          filter = filter,
          collapseSeries = collapseSeries,
          progressVersion = null,
        )
      }

      val snapshot = progressVersionTracker.snapshot()
      val shouldAdvance =
        pageNumber == 0 &&
          networkAvailable() &&
          (snapshot.committed == 0L || refreshScope.isActive || snapshot.isInvalidated)
      val candidate =
        if (shouldAdvance) {
          maxOf(snapshot.committed + 1L, System.currentTimeMillis())
        } else {
          snapshot.committed
        }

      val result =
        requestLibraryItems(
          libraryId = libraryId,
          pageSize = pageSize,
          pageNumber = pageNumber,
          sort = sort,
          direction = direction,
          filter = filter,
          collapseSeries = collapseSeries,
          progressVersion = candidate.takeIf { it > 0L },
        )

      return when {
        result is OperationResult.Success && shouldAdvance -> {
          progressVersionTracker.commit(candidate, snapshot.epoch)
          result
        }

        result is OperationResult.Error &&
          result.code == OperationError.NetworkError &&
          snapshot.committed > 0L &&
          candidate != snapshot.committed -> {
          requestLibraryItems(
            libraryId = libraryId,
            pageSize = pageSize,
            pageNumber = pageNumber,
            sort = sort,
            direction = direction,
            filter = filter,
            collapseSeries = collapseSeries,
            progressVersion = snapshot.committed,
          )
        }

        else -> {
          result
        }
      }
    }

    private suspend fun requestLibraryItems(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      sort: String,
      direction: String,
      filter: String?,
      collapseSeries: Boolean,
      progressVersion: Long?,
    ): OperationResult<LibraryItemsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryItems(
          libraryId = libraryId,
          pageSize = pageSize,
          pageNumber = pageNumber,
          sort = sort,
          desc = direction,
          filter = filter,
          collapseSeries = if (collapseSeries) "1" else "0",
          progressVersion = progressVersion,
        )
      }

    suspend fun fetchLibraryAuthors(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
    ): OperationResult<LibraryAuthorsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryAuthors(
          libraryId = libraryId,
          limit = pageSize,
          page = pageNumber,
          sort = "name",
          desc = "0",
        )
      }

    suspend fun fetchLibraryStats(libraryId: String): OperationResult<LibraryStatsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) { it.fetchLibraryStats(libraryId = libraryId) }

    suspend fun fetchLibraryNarrators(libraryId: String): OperationResult<LibraryNarratorsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) { it.fetchLibraryNarrators(libraryId = libraryId) }

    suspend fun fetchLibraryPlaylists(libraryId: String): OperationResult<LibraryPlaylistsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) { it.fetchLibraryPlaylists(libraryId = libraryId) }

    suspend fun fetchAuthorImage(
      authorId: String,
      width: Int?,
    ): OperationResult<File> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) { it.getAuthorImage(authorId = authorId, width = width) }
        .flatMap { response ->
          withContext(Dispatchers.IO) {
            response.use { writeBounded(it, "image of author $authorId") }
          }
        }

    suspend fun fetchSeriesItems(
      libraryId: String,
      seriesId: String,
      pageSize: Int,
      pageNumber: Int,
    ): OperationResult<LibraryItemsResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryItems(
          libraryId = libraryId,
          pageSize = pageSize,
          pageNumber = pageNumber,
          sort = "sequence",
          desc = "0",
          filter = encodeLibraryFilter(LibraryFilters.SERIES, seriesId),
        )
      }

    suspend fun fetchPodcastItems(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      sort: String,
      direction: String,
    ): OperationResult<PodcastItemsResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) {
          it.fetchPodcastItems(
            libraryId = libraryId,
            pageSize = pageSize,
            pageNumber = pageNumber,
            sort = sort,
            desc = direction,
          )
        }

    suspend fun fetchBook(itemId: String): OperationResult<BookResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryItem(
          itemId = itemId,
        )
      }

    suspend fun fetchPodcastItem(itemId: String): OperationResult<PodcastResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchPodcastEpisode(
          itemId = itemId,
        )
      }

    suspend fun fetchBookmarks(libraryItemId: String): OperationResult<BookmarksResponse> =
      audioBookShelfApiService
        .makeRequest<BookmarksResponse>(idempotent = true) { it.fetchBookmarksForItem(libraryItemId) }
        .fold(
          onSuccess = { OperationResult.Success(it) },
          onFailure = {
            // the server answers 404 for an unknown item; that means "no bookmarks", not an error
            when (it.code) {
              OperationError.NotFoundError -> OperationResult.Success<BookmarksResponse>(BookmarksResponse(emptyList()))
              else -> OperationResult.Error<BookmarksResponse>(it.code, it.message)
            }
          },
        )

    suspend fun createBookmarks(request: CreateBookmarkRequest): OperationResult<BookmarksItemResponse> =
      audioBookShelfApiService
        .makeRequest {
          it.createBookmarks(
            libraryItemId = request.libraryItemId,
            request =
              BookmarkRequest(
                title = request.title,
                time = request.time,
              ),
          )
        }

    suspend fun dropBookmark(bookmark: Bookmark): OperationResult<Unit> =
      audioBookShelfApiService
        .makeRequest {
          it.dropBookmarks(
            libraryItemId = bookmark.libraryItemId,
            totalTime = bookmark.totalPosition.toInt(),
          )
        }

    suspend fun fetchServerStatus(): OperationResult<ServerStatusResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchServerStatus()
      }

    suspend fun fetchPersonalizedFeed(libraryId: String): OperationResult<List<PersonalizedFeedResponse>> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchPersonalizedFeed(
          libraryId = libraryId,
        )
      }

    suspend fun fetchLibraryItemProgress(itemId: String): OperationResult<MediaProgressResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryItemProgress(
          itemId = itemId,
        )
      }

    suspend fun fetchLibraryItemProgressUncached(itemId: String): OperationResult<MediaProgressResponse> =
      audioBookShelfApiService.makeRequest(idempotent = true) {
        it.fetchLibraryItemProgressUncached(
          itemId = itemId,
        )
      }

    suspend fun fetchUserInfoResponse(): OperationResult<UserResponse> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) { it.fetchUserState() }
        .map { UserResponse(it.mediaProgress) }

    suspend fun updateMediaProgress(
      libraryItemId: String,
      request: UpdateMediaProgressRequest,
    ): OperationResult<Unit> =
      audioBookShelfApiService
        .makeRequest {
          it.updateMediaProgress(
            libraryItemId = libraryItemId,
            request = request,
          )
        }.also { if (it is OperationResult.Success) invalidateProgressVersion() }

    suspend fun batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit> {
      if (requests.isEmpty()) {
        return OperationResult.Success(Unit)
      }
      return audioBookShelfApiService
        .makeRequest {
          it.batchUpdateMediaProgress(requests = requests)
        }.also { if (it is OperationResult.Success) invalidateProgressVersion() }
    }

    suspend fun deleteMediaProgress(progressId: String): OperationResult<Unit> =
      audioBookShelfApiService
        .makeRequest { it.deleteMediaProgress(progressId = progressId) }
        .fold(
          onSuccess = { OperationResult.Success(Unit) },
          onFailure = {
            when (it.code) {
              OperationError.NotFoundError -> OperationResult.Success(Unit)
              else -> OperationResult.Error(it.code, it.message)
            }
          },
        ).also { if (it is OperationResult.Success) invalidateProgressVersion() }

    suspend fun startPlayback(
      itemId: String,
      request: PlaybackStartRequest,
    ): OperationResult<PlaybackSessionResponse> =
      audioBookShelfApiService.makeRequest {
        it.startLibraryPlayback(
          itemId = itemId,
          syncProgressRequest = request,
        )
      }

    suspend fun startPodcastPlayback(
      itemId: String,
      episodeId: String,
      request: PlaybackStartRequest,
    ): OperationResult<PlaybackSessionResponse> =
      audioBookShelfApiService.makeRequest {
        it.startPodcastPlayback(
          itemId = itemId,
          episodeId = episodeId,
          syncProgressRequest = request,
        )
      }

    suspend fun syncLocalSessions(request: LocalSessionSyncRequest): OperationResult<LocalSessionSyncResponse> =
      audioBookShelfApiService
        .makeRequest { it.syncLocalSessions(request) }
        .also { if (it is OperationResult.Success && request.sessions.isNotEmpty()) invalidateProgressVersion() }

    suspend fun publishLibraryItemProgress(
      itemId: String,
      progress: ProgressSyncRequest,
    ): OperationResult<Unit> =
      audioBookShelfApiService
        .makeRequest {
          it.publishLibraryItemProgress(
            itemId = itemId,
            syncProgressRequest = progress,
          )
        }.also { if (it is OperationResult.Success) invalidateProgressVersion() }

    suspend fun fetchBookCover(
      itemId: String,
      width: Int?,
    ): OperationResult<File> =
      audioBookShelfApiService
        .makeRequest(idempotent = true) {
          when (width == null) {
            true -> it.getItemCover(itemId = itemId)
            false -> it.getItemCover(itemId = itemId, width)
          }
        }.flatMap { response ->
          withContext(Dispatchers.IO) {
            response.use { writeBounded(it, "cover of item $itemId") }
          }
        }

    private fun writeBounded(
      body: ResponseBody,
      description: String,
    ): OperationResult<File> {
      val declared = body.contentLength()
      if (declared > freeSpace()) {
        Timber.w("Refusing $description: declares $declared bytes, only ${freeSpace()} free on disk")
        return OperationResult.Error(OperationError.InternalError, "not enough disk space")
      }

      var dest: File? = null

      return try {
        dest = File.createTempFile("cover_", ".img", context.cacheDir)

        val source = body.source()
        val chunk = Buffer()
        var sinceDiskCheck = 0L
        var outOfSpace = false

        source.use {
          dest.sink().buffer().use { fileSink ->
            while (true) {
              val read = source.read(chunk, CHUNK_BYTES)
              if (read == -1L) break
              sinceDiskCheck += read
              if (sinceDiskCheck >= DISK_CHECK_INTERVAL && freeSpace() < MIN_FREE_BYTES) {
                outOfSpace = true
                break
              }
              fileSink.writeAll(chunk)
            }
          }
        }

        if (outOfSpace) {
          Timber.w("Refusing $description: running out of disk space")
          dest.delete()
          OperationResult.Error(OperationError.InternalError, "not enough disk space")
        } else {
          OperationResult.Success(dest)
        }
      } catch (e: IOException) {
        Timber.w("Unable to stream $description to disk due to: ${e.message}")
        dest?.delete()
        OperationResult.Error(OperationError.NetworkError, e.message)
      }
    }

    private fun freeSpace(): Long = StatFs(context.cacheDir.absolutePath).availableBytes

    private companion object {
      private const val CHUNK_BYTES = 64L * 1024L
      private const val DISK_CHECK_INTERVAL = 16L * 1024L * 1024L
      private const val MIN_FREE_BYTES = 100L * 1024L * 1024L
    }
  }
