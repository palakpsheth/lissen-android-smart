package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.common.sortedBySeriesPosition
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.ContentCachingProgress
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.temporary.CachedCoverProvider
import org.grakovne.lissen.content.cache.temporary.GroupCoverProvider
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.downloadableSeries
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.ui.screens.settings.advanced.cache.CachedItemsPageSource
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

@HiltViewModel
class CachingModelView
  @Inject
  constructor(
    private val localCacheRepository: LocalCacheRepository,
    private val contentCachingProgress: ContentCachingProgress,
    private val contentCachingManager: ContentCachingManager,
    private val downloadCoordinator: DownloadCoordinator,
    private val downloadQueueRepository: DownloadQueueRepository,
    private val libraryPreferences: LibraryPreferences,
    private val downloadPreferences: DownloadPreferences,
    private val cachedCoverProvider: CachedCoverProvider,
    private val groupCoverProvider: GroupCoverProvider,
    private val mediaProvider: LissenMediaProvider,
  ) : ViewModel() {
    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount.asStateFlow()

    val forceCache = libraryPreferences.forceCacheFlow

    val downloadStatuses: StateFlow<Map<String, CacheState>>
      get() = downloadCoordinator.statuses

    val downloadQueue: StateFlow<List<DownloadQueueItem>> =
      downloadQueueRepository
        .observeAll()
        .stateIn(
          scope = viewModelScope,
          started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
          initialValue = emptyList(),
        )

    private val bookStatusFlows = ConcurrentHashMap<String, StateFlow<CacheState>>()

    private val pageConfig =
      PagingConfig(
        pageSize = PAGE_SIZE,
        initialLoadSize = PAGE_SIZE,
        prefetchDistance = PAGE_SIZE,
      )

    val libraryPager: Flow<PagingData<DetailedItem>> by lazy {
      Pager(
        config = pageConfig,
        pagingSourceFactory = {
          CachedItemsPageSource(localCacheRepository) { _totalCount.value = it }
        },
      ).flow.cachedIn(viewModelScope)
    }

    suspend fun clearShortTermCache() {
      withContext(Dispatchers.IO) {
        cachedCoverProvider.clearCache()
        groupCoverProvider.clearCache()
      }
    }

    fun cache(
      mediaItem: DetailedItem,
      currentPosition: Double,
      option: DownloadOption,
    ) {
      Timber.d("User action: cache ${mediaItem.id}, option=$option, position=${currentPosition.toInt()}s")
      viewModelScope.launch {
        downloadCoordinator.enqueueBook(
          mediaItem = mediaItem,
          option = option,
          currentPosition = currentPosition,
          libraryType = mediaItem.libraryType,
        )
      }
    }

    /**
     * Downloads every unfinished book of the item's series in full, in series order and one book at a time.
     * Chapters already on the device are skipped by the caching manager, so re-running it only fetches what is missing.
     */
    fun cacheSeries(mediaItem: DetailedItem) {
      val series = mediaItem.downloadableSeries() ?: return
      val seriesId = series.id ?: return
      val libraryId = mediaItem.libraryId ?: return

      Timber.d("User action: cache series $seriesId of ${mediaItem.id}")

      cacheSeriesInternal(
        seriesId = seriesId,
        seriesTitle = series.name,
        libraryId = libraryId,
        libraryType = mediaItem.libraryType,
        errorTargetItemId = mediaItem.id,
      )
    }

    fun cacheSeries(
      seriesId: String,
      seriesTitle: String,
      libraryId: String,
      libraryType: LibraryType?,
    ) {
      Timber.d("User action: cache series $seriesId")

      cacheSeriesInternal(
        seriesId = seriesId,
        seriesTitle = seriesTitle,
        libraryId = libraryId,
        libraryType = libraryType,
        errorTargetItemId = null,
      )
    }

    private fun cacheSeriesInternal(
      seriesId: String,
      seriesTitle: String,
      libraryId: String,
      libraryType: LibraryType?,
      errorTargetItemId: String?,
    ) {
      viewModelScope.launch {
        mediaProvider
          .fetchSeriesItems(
            libraryId = libraryId,
            seriesId = seriesId,
            libraryType = libraryType,
            includeFinished = true,
          ).foldAsync(
            onSuccess = { books ->
              if (books.isEmpty()) {
                Timber.w("Series $seriesId returned no books, nothing to cache")
                errorTargetItemId?.let { contentCachingProgress.emit(it, CacheState(CacheStatus.Error)) }
                return@foldAsync
              }

              val ordered =
                books
                  .sortedBySeriesPosition(seriesTitle)
                  .distinctBy { it.id }
              val orderedIds = ordered.map { it.id }
              val finished = localCacheRepository.fetchFinishedBookIds(orderedIds)
              val downloaded = localCacheRepository.fetchDownloadedIds(orderedIds)

              val toQueue =
                ordered
                  .filterNot { it.id in finished || it.id in downloaded }
                  .filterNot { downloadCoordinator.isScheduled(it.id) }

              Timber.d(
                "Series $seriesId: caching ${toQueue.size} of ${ordered.size} books, ${finished.size} finished, ${downloaded.size} downloaded",
              )

              if (toQueue.isEmpty()) return@foldAsync

              downloadCoordinator.enqueueSeries(
                seriesId = seriesId,
                seriesTitle = seriesTitle,
                libraryId = libraryId,
                libraryType = libraryType,
                books = toQueue.map { it.id to it.title },
              )
            },
            onFailure = {
              Timber.e("Unable to fetch series $seriesId for caching: ${it.code}")
              errorTargetItemId?.let { targetId ->
                contentCachingProgress.emit(targetId, CacheState(CacheStatus.Error))
              }
            },
          )
      }
    }

    fun observeStatus(bookId: String): StateFlow<CacheState> =
      bookStatusFlows.computeIfAbsent(bookId) {
        downloadCoordinator.statuses
          .map { statuses -> statuses[bookId] ?: CacheState(CacheStatus.Idle) }
          .distinctUntilChanged()
          .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = downloadCoordinator.statuses.value[bookId] ?: CacheState(CacheStatus.Idle),
          )
      }

    fun getProgress(bookId: String): StateFlow<CacheState> = observeStatus(bookId)

    fun pause(itemId: String) {
      Timber.d("User action: pause $itemId")
      viewModelScope.launch {
        downloadCoordinator.pause(itemId)
      }
    }

    fun resume(itemId: String) {
      Timber.d("User action: resume $itemId")
      viewModelScope.launch {
        downloadCoordinator.resume(itemId)
      }
    }

    fun retry(itemId: String) {
      Timber.d("User action: retry $itemId")
      viewModelScope.launch {
        downloadCoordinator.retry(itemId)
      }
    }

    fun stop(itemId: String) {
      Timber.d("User action: stop $itemId")
      viewModelScope.launch {
        downloadCoordinator.stop(itemId)
      }
    }

    suspend fun remove(itemId: String) {
      Timber.d("User action: remove $itemId")
      downloadCoordinator.remove(itemId)
    }

    fun pauseSeries(seriesId: String) {
      Timber.d("User action: pauseSeries $seriesId")
      viewModelScope.launch {
        downloadCoordinator.pauseSeries(seriesId)
      }
    }

    fun resumeSeries(seriesId: String) {
      Timber.d("User action: resumeSeries $seriesId")
      viewModelScope.launch {
        downloadCoordinator.resumeSeries(seriesId)
      }
    }

    fun stopSeries(seriesId: String) {
      Timber.d("User action: stopSeries $seriesId")
      viewModelScope.launch {
        downloadCoordinator.stopSeries(seriesId)
      }
    }

    suspend fun removeSeries(seriesId: String) {
      Timber.d("User action: removeSeries $seriesId")
      downloadCoordinator.removeSeries(seriesId)
    }

    suspend fun dropCache(bookId: String) {
      Timber.d("User action: dropCache $bookId")
      remove(bookId)
    }

    suspend fun dropAllCache() {
      Timber.d("User action: dropAllCache")
      downloadCoordinator.clearAllAndDropCache()
    }

    fun stopCaching(item: DetailedItem) {
      Timber.d("User action: stopCaching ${item.id}")
      stop(item.id)
    }

    suspend fun dropCache(
      item: DetailedItem,
      chapter: PlayingChapter,
    ) {
      Timber.d("User action: dropCache ${item.id}, chapter=${chapter.id}")
      contentCachingManager.dropCache(item, chapter)
    }

    fun toggleCacheForce() {
      Timber.d("User action: toggleCacheForce (current=${localCacheUsing()})")
      when (localCacheUsing()) {
        true -> libraryPreferences.disableForceCache()
        false -> libraryPreferences.enableForceCache()
      }
    }

    fun localCacheUsing() = libraryPreferences.isForceCache()

    fun getDownloadChaptersCount() = downloadPreferences.getDownloadChaptersCount()

    fun saveDownloadChaptersCount(count: Int) = downloadPreferences.saveDownloadChaptersCount(count)

    fun provideCacheState(bookId: String): Flow<Boolean> = contentCachingManager.hasMetadataCached(bookId)

    fun provideCacheState(
      bookId: String,
      chapterId: String,
    ): Flow<Boolean> = contentCachingManager.hasMetadataCached(bookId, chapterId)

    fun provideCachedChapterIds(bookId: String): Flow<List<String>> = contentCachingManager.provideCachedChapterIds(bookId)

    suspend fun fetchLatestUpdate(libraryId: String) = localCacheRepository.fetchLatestUpdate(libraryId)

    companion object {
      private const val PAGE_SIZE = 20
      private const val STOP_TIMEOUT_MILLIS = 5_000L
    }
  }
