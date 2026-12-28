package org.grakovne.lissen.channel.audiobookshelf.common

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import org.grakovne.lissen.BuildConfig
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepository
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfSyncService
import org.grakovne.lissen.channel.audiobookshelf.common.converter.BookmarkItemResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.BookmarksResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryListResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryPlaylistsResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LocalSessionSyncResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.MediaProgressResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.OfflineSessionRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.PlaybackSessionResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.RecentListeningResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.DeviceInfo
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.PlaybackStartRequest
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.domain.BookPlaylist
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.CreateBookmarkRequest
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.OfflineSessionSyncResult
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import java.io.File

abstract class AudiobookshelfChannel(
  protected val dataRepository: AudioBookshelfRepository,
  protected val sessionResponseConverter: PlaybackSessionResponseConverter,
  protected val preferences: LibraryPreferences,
  private val hostProvider: AudiobookshelfHostProvider,
  private val syncService: AudioBookshelfSyncService,
  private val libraryListResponseConverter: LibraryListResponseConverter,
  private val libraryResponseConverter: LibraryResponseConverter,
  private val recentBookResponseConverter: RecentListeningResponseConverter,
  private val bookmarksResponseConverter: BookmarksResponseConverter,
  private val bookmarkItemResponseConverter: BookmarkItemResponseConverter,
  private val offlineSessionRequestConverter: OfflineSessionRequestConverter,
  private val localSessionSyncResponseConverter: LocalSessionSyncResponseConverter,
  private val libraryPlaylistsResponseConverter: LibraryPlaylistsResponseConverter,
  private val progressResponseConverter: MediaProgressResponseConverter = MediaProgressResponseConverter(),
) : MediaChannel {
  override suspend fun provideDownloadClient(): OkHttpClient? = dataRepository.provideHttpClient()

  override suspend fun refreshAccessToken(): OperationResult<Boolean> = dataRepository.refreshAccessToken()

  override fun provideFileUri(
    libraryItemId: String,
    fileId: String,
  ): Uri {
    val host = hostProvider.provideHost() ?: error("Host is null")

    return host
      .url
      .toUri()
      .buildUpon()
      .appendPath("api")
      .appendPath("items")
      .appendPath(libraryItemId)
      .appendPath("file")
      .appendPath(fileId)
      .build()
  }

  override suspend fun syncProgress(
    sessionId: String,
    progress: PlaybackProgress,
    timeListened: Double,
  ): OperationResult<Unit> = syncService.syncProgress(sessionId, progress, timeListened)

  override suspend fun syncOfflineSessions(
    sessions: List<OfflineSession>,
    deviceId: String,
  ): OperationResult<List<OfflineSessionSyncResult>> {
    val deviceInfo = buildDeviceInfo(deviceId)

    return dataRepository
      .syncLocalSessions(
        LocalSessionSyncRequest(
          deviceInfo = deviceInfo,
          sessions = sessions.map { offlineSessionRequestConverter.apply(it, deviceInfo, getClientName()) },
        ),
      ).map { localSessionSyncResponseConverter.apply(it) }
  }

  override suspend fun fetchBookCover(
    bookId: String,
    width: Int?,
  ): OperationResult<File> = dataRepository.fetchBookCover(bookId, width)

  override suspend fun fetchAuthorCover(
    authorId: String,
    width: Int?,
  ): OperationResult<File> = dataRepository.fetchAuthorImage(authorId, width)

  override suspend fun fetchLibraries(): OperationResult<List<Library>> =
    dataRepository
      .fetchLibraries()
      .map { it.libraries.sortedBy { library -> library.displayOrder } }
      .map { libraryListResponseConverter.apply(it) }

  override suspend fun fetchLibrary(libraryId: String): OperationResult<Library> =
    dataRepository
      .fetchLibrary(libraryId)
      .map { libraryResponseConverter.apply(it) }

  protected suspend fun fetchPlaylists(
    libraryId: String,
    pageSize: Int,
    pageNumber: Int,
  ): OperationResult<PagedItems<LibraryEntry>> =
    dataRepository
      .fetchLibraryPlaylists(libraryId)
      .map { libraryPlaylistsResponseConverter.apply(it, pageSize, pageNumber) }

  override suspend fun fetchItemPlaylists(
    libraryId: String,
    itemId: String,
  ): List<BookPlaylist>? =
    dataRepository
      .fetchLibraryPlaylists(libraryId)
      .fold(
        onSuccess = { libraryPlaylistsResponseConverter.playlistsOf(it, itemId) },
        onFailure = { null },
      )

  override fun fetchConnectionHost(): OperationResult<Host> =
    hostProvider
      .provideHost()
      ?.let { OperationResult.Success(it) }
      ?: OperationResult.Error(OperationError.InternalError)

  override suspend fun fetchRecentListenedBooks(libraryId: String): OperationResult<List<RecentBook>> =
    coroutineScope {
      val progress = async { fetchLatestProgressByItem() }

      dataRepository
        .fetchPersonalizedFeed(libraryId)
        .map { recentBookResponseConverter.apply(it, progress.await()) }
    }

  override suspend fun fetchContinueListening(libraryId: String): OperationResult<ContinueListening> =
    coroutineScope {
      val progress = async { fetchLatestProgressByItem() }

      dataRepository
        .fetchPersonalizedFeed(libraryId)
        .map { recentBookResponseConverter.applyContinueListening(it, progress.await()) }
    }

  override suspend fun fetchMediaProgress(): OperationResult<List<BookProgress>> =
    dataRepository
      .fetchUserInfoResponse()
      .map { response ->
        response.mediaProgress
          .orEmpty()
          .filter { it.episodeId == null && !it.libraryItemId.isNullOrBlank() }
          .map(progressResponseConverter::apply)
      }

  override suspend fun updateMediaProgress(
    libraryItemId: String,
    request: UpdateMediaProgressRequest,
  ): OperationResult<Unit> = dataRepository.updateMediaProgress(libraryItemId, request)

  override suspend fun batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit> =
    dataRepository.batchUpdateMediaProgress(requests)

  override suspend fun deleteMediaProgress(progressId: String): OperationResult<Unit> = dataRepository.deleteMediaProgress(progressId)

  private suspend fun fetchLatestProgressByItem(): Map<String, Pair<Long, Double>> =
    dataRepository
      .fetchUserInfoResponse()
      .fold(
        onSuccess = { response ->
          val entriesByBook = linkedMapOf<String, MutableList<MediaProgressResponse>>()
          response.mediaProgress.orEmpty().forEach { item ->
            val bookId = item.libraryItemId?.takeIf { it.isNotBlank() } ?: return@forEach
            entriesByBook.getOrPut(bookId) { mutableListOf() } += item
          }
          entriesByBook.mapValues { (_, values) ->
            val latest = values.maxBy { it.lastUpdate }
            latest.lastUpdate to latest.progress
          }
        },
        onFailure = { emptyMap() },
      )

  override suspend fun fetchBookmarks(libraryItemId: String): OperationResult<List<Bookmark>> =
    dataRepository
      .fetchBookmarks(libraryItemId)
      .map { bookmarksResponseConverter.apply(response = it, syncState = BookmarkSyncState.SYNCED) }

  override suspend fun dropBookmark(bookmark: Bookmark): OperationResult<Unit> = dataRepository.dropBookmark(bookmark)

  override suspend fun createBookmark(request: CreateBookmarkRequest): OperationResult<Bookmark> =
    dataRepository
      .createBookmarks(request = request)
      .map { bookmarkItemResponseConverter.apply(item = it, syncState = BookmarkSyncState.SYNCED) }

  override suspend fun fetchProgress(libraryItemId: String): OperationResult<MediaProgress?> =
    dataRepository
      .fetchLibraryItemProgressUncached(libraryItemId)
      .fold(
        onSuccess = {
          OperationResult.Success(
            MediaProgress(currentTime = it.currentTime, isFinished = it.isFinished, lastUpdate = it.lastUpdate),
          )
        },
        onFailure = {
          // the server answers 404 for a book without progress
          when (it.code) {
            OperationError.NotFoundError -> OperationResult.Success(null)
            else -> OperationResult.Error(it.code, it.message)
          }
        },
      )

  override suspend fun createFinishedMark(
    libraryItemId: String,
    markedAt: Long,
  ): OperationResult<Unit> =
    dataRepository.updateMediaProgress(
      libraryItemId = libraryItemId,
      request = UpdateMediaProgressRequest(isFinished = true, finishedAt = markedAt),
    )

  /**
   * The server resets the position together with the mark and ignores a position sent in the same
   * request. A position restored near the end would finish the book again.
   */
  override suspend fun dropFinishedMark(
    libraryItemId: String,
    currentTime: Double,
    duration: Double,
  ): OperationResult<Unit> {
    val dropped =
      dataRepository.updateMediaProgress(
        libraryItemId = libraryItemId,
        request = UpdateMediaProgressRequest(isFinished = false),
      )
    if (
      !currentTime.isFinite() ||
      !duration.isFinite() ||
      duration <= 0.0 ||
      currentTime <= 0.0 ||
      duration - currentTime < FINISHED_TIME_REMAINING_SECONDS
    ) {
      return dropped
    }

    return dropped.flatMap {
      dataRepository.updateMediaProgress(
        libraryItemId = libraryItemId,
        request =
          UpdateMediaProgressRequest(
            currentTime = currentTime,
            progress = (currentTime / duration).coerceIn(0.0, 1.0),
          ),
      )
    }
  }

  override suspend fun fetchServerVersion(): OperationResult<String?> =
    dataRepository
      .fetchServerStatus()
      .map { it.serverVersion }

  protected fun getClientName() = "Lissen App ${BuildConfig.VERSION_NAME}"

  protected fun buildPlaybackStartRequest(
    supportedMimeTypes: List<String>,
    deviceId: String,
  ): PlaybackStartRequest =
    PlaybackStartRequest(
      supportedMimeTypes = supportedMimeTypes,
      deviceInfo = buildDeviceInfo(deviceId),
      forceTranscode = false,
      forceDirectPlay = false,
      mediaPlayer = getClientName(),
    )

  private fun buildDeviceInfo(deviceId: String): DeviceInfo =
    DeviceInfo(
      clientName = getClientName(),
      deviceId = deviceId,
      deviceName = getClientName(),
    )

  private companion object {
    private const val FINISHED_TIME_REMAINING_SECONDS = 10.0
  }
}
