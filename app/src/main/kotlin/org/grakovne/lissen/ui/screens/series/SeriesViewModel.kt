package org.grakovne.lissen.ui.screens.series

import androidx.annotation.Keep
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.seriesSequence
import org.grakovne.lissen.common.sortedBySeriesPosition
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CatalogSeries
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.bookProgressState
import org.grakovne.lissen.domain.mergeBookProgress
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import javax.inject.Inject

@Keep
data class SeriesBookUi(
  val book: Book,
  val sequence: String?,
  val progressState: BookProgressState,
  val progress: Double,
  val isDownloaded: Boolean,
  val downloadState: CacheState,
)

@Keep
data class SeriesUiState(
  val seriesId: String = "",
  val loading: Boolean = true,
  val title: String = "",
  val author: String? = null,
  val coverItemIds: List<String> = emptyList(),
  val books: List<SeriesBookUi> = emptyList(),
  val error: Boolean = false,
)

@HiltViewModel
class SeriesViewModel
  @Inject
  constructor(
    private val mediaChannel: LissenMediaProvider,
    private val localCacheRepository: LocalCacheRepository,
    private val catalogRepository: CatalogRepository,
    private val downloadQueueRepository: DownloadQueueRepository,
    private val downloadCoordinator: DownloadCoordinator,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val pendingActionRepository: PendingActionRepository,
    private val libraryPreferences: LibraryPreferences,
  ) : ViewModel() {
    private data class OpenRequest(
      val seriesId: String,
      val seriesName: String,
      val libraryId: String?,
      val libraryType: LibraryType?,
    )

    private val _state = MutableStateFlow(SeriesUiState())
    val state: StateFlow<SeriesUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var loadGeneration: Long = 0L
    private var currentRequest: OpenRequest? = null

    private var currentTitle: String = ""
    private var currentAuthor: String? = null
    private var currentCoverItemIds: List<String> = emptyList()
    private var currentBooks: List<Book> = emptyList()
    private var currentDurations: Map<String, Double> = emptyMap()
    private var currentRemoteProgress: List<BookProgress> = emptyList()
    private var currentLocalProgress: Map<String, BookProgress> = emptyMap()
    private var currentPendingBookIds: Set<String> = emptySet()
    private var currentDownloadedIds: Set<String> = emptySet()
    private var currentQueueById: Map<String, DownloadQueueItem> = emptyMap()
    private var currentCoordinatorStatuses: Map<String, CacheState> = emptyMap()
    private var isLoading: Boolean = true
    private var hasError: Boolean = false

    init {
      viewModelScope.launch {
        downloadQueueRepository.observeAll().collect { items ->
          val previousQueueById = currentQueueById
          val nextQueueById = items.associateBy { it.itemId }
          currentQueueById = nextQueueById
          if (currentBooks.isNotEmpty()) {
            val ids = currentBooks.map { it.id }
            val seriesQueueChanged = ids.any { id -> previousQueueById[id] != nextQueueById[id] }
            val seriesBookLeftQueue = ids.any { id -> id in previousQueueById && id !in nextQueueById }
            if (seriesBookLeftQueue) {
              currentDownloadedIds = localCacheRepository.fetchDownloadedIds(ids)
            }
            if (seriesQueueChanged) {
              publishState()
            }
          }
        }
      }

      viewModelScope.launch {
        downloadCoordinator.statuses.collect { statuses ->
          val previousStatuses = currentCoordinatorStatuses
          currentCoordinatorStatuses = statuses
          if (currentBooks.isNotEmpty()) {
            val ids = currentBooks.map { it.id }
            val seriesStatusesChanged = ids.any { id -> previousStatuses[id] != statuses[id] }
            val shouldRefreshDownloaded =
              ids.any { id ->
                val prev = previousStatuses[id]?.status
                val next = statuses[id]?.status
                prev != next &&
                  (next is CacheStatus.Completed || next == null || next is CacheStatus.Idle)
              }
            if (shouldRefreshDownloaded) {
              currentDownloadedIds = localCacheRepository.fetchDownloadedIds(ids)
            }
            if (seriesStatusesChanged || shouldRefreshDownloaded) {
              publishState()
            }
          }
        }
      }

      viewModelScope.launch {
        progressChangeNotifier.changes.collect { changedIds ->
          val ids = currentBooks.map { it.id }
          if (ids.none { it in changedIds }) return@collect
          currentRemoteProgress = currentRemoteProgress.filterNot { it.libraryItemId in changedIds }
          currentPendingBookIds = pendingActionRepository.pendingBookIds()
          currentLocalProgress = localCacheRepository.fetchBookProgressMap(ids)
          publishState()
        }
      }
    }

    fun open(
      seriesId: String,
      seriesName: String,
      libraryId: String?,
      libraryType: LibraryType?,
    ) {
      val request = OpenRequest(seriesId, seriesName, libraryId, libraryType)
      val sameSeries = currentRequest?.seriesId == seriesId
      openInternal(request = request, keepExistingBooks = sameSeries, revalidate = false)
    }

    fun refresh() {
      val request = currentRequest ?: return
      openInternal(request = request, keepExistingBooks = true, revalidate = true)
    }

    private fun openInternal(
      request: OpenRequest,
      keepExistingBooks: Boolean,
      revalidate: Boolean,
    ) {
      loadJob?.cancel()
      val generation = ++loadGeneration
      currentRequest = request

      if (!keepExistingBooks) {
        currentBooks = emptyList()
        currentAuthor = null
        currentCoverItemIds = emptyList()
        currentDurations = emptyMap()
        currentRemoteProgress = emptyList()
        currentLocalProgress = emptyMap()
        currentPendingBookIds = emptySet()
        currentDownloadedIds = emptySet()
      }

      currentTitle = request.seriesName
      isLoading = true
      hasError = false
      publishState()

      val resolvedLibraryId =
        request.libraryId?.takeIf { it.isNotBlank() }
          ?: libraryPreferences.getPreferredLibrary()?.id
      if (resolvedLibraryId.isNullOrBlank()) {
        isLoading = false
        hasError = true
        publishState()
        return
      }

      val resolvedLibraryType = request.libraryType ?: libraryPreferences.getPreferredLibraryType()

      loadJob =
        viewModelScope.launch {
          val catalogSeries = catalogRepository.fetchSeries(request.seriesId)
          if (generation != loadGeneration) return@launch

          val resolvedTitle =
            request.seriesName.takeIf { it.isNotBlank() }
              ?: catalogSeries?.name.orEmpty()

          if (libraryPreferences.isForceCache()) {
            loadForceCache(
              generation = generation,
              libraryId = resolvedLibraryId,
              seriesId = request.seriesId,
              resolvedTitle = resolvedTitle,
              catalogSeries = catalogSeries,
            )
            return@launch
          }

          loadNetworkWithCatalogueFirst(
            generation = generation,
            libraryId = resolvedLibraryId,
            libraryType = resolvedLibraryType,
            seriesId = request.seriesId,
            resolvedTitle = resolvedTitle,
            catalogSeries = catalogSeries,
            revalidate = revalidate,
          )
        }
    }

    private suspend fun loadForceCache(
      generation: Long,
      libraryId: String,
      seriesId: String,
      resolvedTitle: String,
      catalogSeries: CatalogSeries?,
    ) {
      when (
        val localResult =
          localCacheRepository.fetchSeriesItems(
            libraryId = libraryId,
            seriesId = seriesId,
            includeFinished = true,
          )
      ) {
        is OperationResult.Error -> {
          if (generation != loadGeneration) return
          currentTitle = resolvedTitle
          isLoading = false
          hasError = true
          publishState()
        }

        is OperationResult.Success -> {
          val sortedBooks = localResult.data.sortedBySeriesPosition(resolvedTitle)
          val ids = sortedBooks.map { it.id }
          val localProgress =
            if (ids.isEmpty()) emptyMap() else localCacheRepository.fetchBookProgressMap(ids)
          val durations = loadDurations(ids, localProgress)
          val downloadedIds =
            if (ids.isEmpty()) emptySet() else localCacheRepository.fetchDownloadedIds(ids)

          if (generation != loadGeneration) return
          currentTitle = resolvedTitle
          currentBooks = sortedBooks
          currentAuthor = resolveAuthor(catalogSeries, sortedBooks)
          currentCoverItemIds = resolveCoverItemIds(catalogSeries, sortedBooks)
          currentRemoteProgress = emptyList()
          currentLocalProgress = localProgress
          currentDurations = durations
          currentDownloadedIds = downloadedIds
          isLoading = false
          hasError = false
          publishState()
        }
      }
    }

    private suspend fun loadNetworkWithCatalogueFirst(
      generation: Long,
      libraryId: String,
      libraryType: LibraryType,
      seriesId: String,
      resolvedTitle: String,
      catalogSeries: CatalogSeries?,
      revalidate: Boolean,
    ) {
      val catalogBooks = catalogRepository.fetchSeriesBooks(seriesId)
      if (generation != loadGeneration) return

      if (catalogBooks.isNotEmpty()) {
        val sortedCatalog = catalogBooks.sortedBySeriesPosition(resolvedTitle)
        val ids = sortedCatalog.map { it.id }
        val localProgress = localCacheRepository.fetchBookProgressMap(ids)
        val pendingBookIds = pendingActionRepository.pendingBookIds()
        val durations = loadDurations(ids, localProgress)
        val downloadedIds = localCacheRepository.fetchDownloadedIds(ids)
        if (generation != loadGeneration) return

        currentTitle = resolvedTitle
        currentBooks = sortedCatalog
        currentAuthor = resolveAuthor(catalogSeries, sortedCatalog)
        currentCoverItemIds = resolveCoverItemIds(catalogSeries, sortedCatalog)
        currentLocalProgress = localProgress
        currentPendingBookIds = pendingBookIds
        currentDurations = durations
        currentDownloadedIds = downloadedIds
        isLoading = true
        hasError = false
        publishState()
      }

      val (networkResult, remoteProgressResult) =
        maybeRevalidating(revalidate) {
          val itemsResult =
            mediaChannel.fetchSeriesItems(
              libraryId = libraryId,
              seriesId = seriesId,
              libraryType = libraryType,
              includeFinished = true,
            )
          val progressResult =
            if (itemsResult is OperationResult.Success && itemsResult.data.ifEmpty { catalogBooks }.isNotEmpty()) {
              mediaChannel.fetchMediaProgress()
            } else {
              null
            }
          itemsResult to progressResult
        }

      when (networkResult) {
        is OperationResult.Success -> {
          val resolvedBooks = networkResult.data.ifEmpty { catalogBooks }
          if (resolvedBooks.isEmpty()) {
            if (generation != loadGeneration) return
            currentTitle = resolvedTitle
            currentBooks = emptyList()
            currentAuthor = catalogSeries?.author?.takeIf { it.isNotBlank() }
            currentCoverItemIds = catalogSeries?.coverItemIds.orEmpty()
            currentRemoteProgress = emptyList()
            currentLocalProgress = emptyMap()
            currentPendingBookIds = emptySet()
            currentDurations = emptyMap()
            currentDownloadedIds = emptySet()
            isLoading = false
            hasError = false
            publishState()
            return
          }

          val sortedBooks = resolvedBooks.sortedBySeriesPosition(resolvedTitle)
          val ids = sortedBooks.map { it.id }
          val idSet = ids.toSet()
          val pendingBookIds = pendingActionRepository.pendingBookIds()
          val remoteProgress =
            when (remoteProgressResult) {
              is OperationResult.Success -> {
                catalogRepository.applyRemoteProgress(
                  libraryId = libraryId,
                  progress = remoteProgressResult.data,
                  pendingBookIds = pendingBookIds,
                )
                remoteProgressResult.data.filter { it.libraryItemId in idSet }
              }

              else -> {
                emptyList()
              }
            }
          val localProgress = localCacheRepository.fetchBookProgressMap(ids)
          val mergedForDuration =
            mergeBookProgress(
              remote = remoteProgress.filterNot { it.libraryItemId in pendingBookIds },
              local = localProgress.values.toList(),
            )
          val durations = loadDurations(ids, mergedForDuration)
          val downloadedIds = localCacheRepository.fetchDownloadedIds(ids)
          if (generation != loadGeneration) return

          currentTitle = resolvedTitle
          currentBooks = sortedBooks
          currentAuthor = resolveAuthor(catalogSeries, sortedBooks)
          currentCoverItemIds = resolveCoverItemIds(catalogSeries, sortedBooks)
          currentRemoteProgress = remoteProgress
          currentLocalProgress = localProgress
          currentPendingBookIds = pendingBookIds
          currentDurations = durations
          currentDownloadedIds = downloadedIds
          isLoading = false
          hasError = false
          publishState()
        }

        is OperationResult.Error -> {
          if (catalogBooks.isEmpty() && currentBooks.isNotEmpty()) {
            val ids = currentBooks.map { it.id }
            val localProgress = localCacheRepository.fetchBookProgressMap(ids)
            val pendingBookIds = pendingActionRepository.pendingBookIds()
            val durations = loadDurations(ids, localProgress)
            val downloadedIds = localCacheRepository.fetchDownloadedIds(ids)
            if (generation != loadGeneration) return
            currentLocalProgress = localProgress
            currentPendingBookIds = pendingBookIds
            currentDurations = durations
            currentDownloadedIds = downloadedIds
          } else if (generation != loadGeneration) {
            return
          }
          currentTitle = resolvedTitle
          isLoading = false
          hasError = currentBooks.isEmpty()
          publishState()
        }
      }
    }

    private suspend fun <T> maybeRevalidating(
      revalidate: Boolean,
      block: suspend () -> T,
    ): T = if (revalidate) mediaChannel.revalidating(block) else block()

    private suspend fun loadDurations(
      ids: List<String>,
      progressMap: Map<String, BookProgress>,
    ): Map<String, Double> {
      if (ids.isEmpty()) return emptyMap()

      val durations = catalogRepository.fetchDurations(ids).toMutableMap()
      for (id in ids) {
        val existing = durations[id]
        if (existing != null && existing > 0.0) continue

        val progress = progressMap[id] ?: continue
        if (progress.isFinished || progress.currentTime <= 0.0 || progress.progress > 0.0) continue

        val item = localCacheRepository.fetchBook(id) ?: continue
        val localDuration =
          item.chapters
            .sumOf { it.duration }
            .takeIf { it > 0.0 }
            ?: item.files.sumOf { it.duration }
        if (localDuration > 0.0) {
          durations[id] = localDuration
        }
      }
      return durations
    }

    private fun publishState() {
      val seriesId = currentRequest?.seriesId.orEmpty()
      val filteredRemoteProgress =
        currentRemoteProgress.filterNot { it.libraryItemId in currentPendingBookIds }
      val mergedProgress = mergeBookProgress(filteredRemoteProgress, currentLocalProgress.values.toList())

      val mappedBooks =
        currentBooks.mapIndexed { index, book ->
          val sequence = book.seriesSequence(currentTitle) ?: (index + 1).toString()
          val progress = mergedProgress[book.id]
          val duration = currentDurations[book.id] ?: 0.0
          val progressState = bookProgressState(progress, duration)
          val progressFraction = resolveProgressFraction(progressState, progress, duration)
          val (isDownloaded, downloadState) = resolveDownloadState(book.id)

          SeriesBookUi(
            book = book,
            sequence = sequence,
            progressState = progressState,
            progress = progressFraction,
            isDownloaded = isDownloaded,
            downloadState = downloadState,
          )
        }

      _state.value =
        SeriesUiState(
          seriesId = seriesId,
          loading = isLoading,
          title = currentTitle,
          author = currentAuthor,
          coverItemIds = currentCoverItemIds,
          books = mappedBooks,
          error = hasError,
        )
    }

    private fun resolveDownloadState(bookId: String): Pair<Boolean, CacheState> {
      val coordinatorState = currentCoordinatorStatuses[bookId]
      val queueItem = currentQueueById[bookId]
      val isDownloaded =
        bookId in currentDownloadedIds || coordinatorState?.status is CacheStatus.Completed

      val downloadState =
        when {
          coordinatorState != null && coordinatorState.status !is CacheStatus.Idle -> coordinatorState
          queueItem != null -> queueItem.toCacheState()
          isDownloaded -> CacheState(CacheStatus.Completed, progress = 1.0)
          else -> CacheState(CacheStatus.Idle)
        }

      return isDownloaded to downloadState
    }

    private fun DownloadQueueItem.toCacheState(): CacheState =
      when (state) {
        DownloadQueueState.QUEUED,
        DownloadQueueState.ACTIVE,
        -> {
          CacheState(
            status = CacheStatus.Caching,
            progress = progress,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
          )
        }

        DownloadQueueState.PAUSED -> {
          CacheState(
            status = CacheStatus.Paused,
            progress = progress,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
          )
        }

        DownloadQueueState.ERROR -> {
          CacheState(
            status = CacheStatus.Error,
            progress = progress,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            message = lastError,
          )
        }
      }

    private fun resolveProgressFraction(
      progressState: BookProgressState,
      progress: BookProgress?,
      duration: Double,
    ): Double =
      when (progressState) {
        is BookProgressState.Finished -> {
          1.0
        }

        is BookProgressState.NotStarted -> {
          0.0
        }

        is BookProgressState.InProgress -> {
          progress
            ?.progress
            ?.takeIf { it.isFinite() && it in 0.0..1.0 && it > 0.0 }
            ?: if (progress != null && duration.isFinite() && duration > 0.0 && progress.currentTime.isFinite()) {
              (progress.currentTime / duration).coerceIn(0.0, 1.0)
            } else {
              (progressState.percentage / 100.0).coerceIn(0.0, 1.0)
            }
        }
      }

    private fun resolveAuthor(
      catalogSeries: CatalogSeries?,
      books: List<Book>,
    ): String? =
      catalogSeries?.author?.takeIf { it.isNotBlank() }
        ?: books.firstNotNullOfOrNull { it.author?.takeIf { author -> author.isNotBlank() } }

    private fun resolveCoverItemIds(
      catalogSeries: CatalogSeries?,
      books: List<Book>,
    ): List<String> =
      books
        .map { it.id }
        .ifEmpty { catalogSeries?.coverItemIds.orEmpty() }
  }
