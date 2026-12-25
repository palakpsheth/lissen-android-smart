package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.sortedBySeriesPosition
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.SeriesActionTarget
import org.grakovne.lissen.domain.bookProgressState
import org.grakovne.lissen.domain.mergeBookProgress
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import javax.inject.Inject

@HiltViewModel
class ContentActionsViewModel
  @Inject
  constructor(
    private val mediaChannel: LissenMediaProvider,
    private val localCacheRepository: LocalCacheRepository,
    private val downloadCoordinator: DownloadCoordinator,
    private val downloadQueueRepository: DownloadQueueRepository,
    private val pendingActionRepository: PendingActionRepository,
    private val pendingActionProcessor: PendingActionProcessor,
    private val catalogRepository: CatalogRepository,
    private val libraryPreferences: LibraryPreferences,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val mediaRepository: MediaRepository,
    private val playbackSynchronizationService: PlaybackSynchronizationService,
  ) : ViewModel() {
    val isForceCache: StateFlow<Boolean> =
      libraryPreferences.forceCacheFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = libraryPreferences.isForceCache(),
      )

    suspend fun bookActionState(bookId: String): BookActionState {
      val progress = localCacheRepository.fetchBookProgressMap(listOf(bookId))[bookId]
      val duration =
        catalogRepository
          .fetchDurations(listOf(bookId))[bookId]
          ?.takeIf { it > 0.0 }
          ?: localCacheRepository
            .fetchBook(bookId)
            ?.let { item ->
              item.chapters
                .sumOf { it.duration }
                .takeIf { it > 0.0 }
                ?: item.files.sumOf { it.duration }
            }
          ?: 0.0

      val isDownloaded = bookId in localCacheRepository.fetchDownloadedIds(listOf(bookId))
      val queueItem = downloadQueueRepository.fetchById(bookId)
      val coordinatorState = downloadCoordinator.statusOf(bookId)
      val downloadState =
        when {
          coordinatorState.status != CacheStatus.Idle -> coordinatorState
          queueItem != null -> queueItem.toCacheState()
          else -> coordinatorState
        }
      val pendingAction =
        pendingActionRepository.fetchById(PendingActionRepository.progressActionId(bookId))
      val pendingSync = pendingAction != null
      val syncFailed = pendingAction?.state == PendingActionState.BLOCKED

      return BookActionState(
        progressState = bookProgressState(progress, duration),
        downloadState = downloadState,
        isDownloaded = isDownloaded,
        queueState = queueItem?.state,
        pendingSync = pendingSync,
        syncFailed = syncFailed,
      )
    }

    fun observeBookState(bookId: String): Flow<BookActionState> =
      merge(
        flowOf(Unit),
        progressChangeNotifier.changes.filter { bookId in it }.map { Unit },
        downloadQueueRepository.observeById(bookId).distinctUntilChanged().map { Unit },
        downloadCoordinator.statuses
          .map { it[bookId] }
          .distinctUntilChanged()
          .map { Unit },
        pendingActionRepository.observeCount(PendingActionRepository.progressActionId(bookId)).map { Unit },
        localCacheRepository.observeMediaProgress(bookId).map { Unit },
      ).map { bookActionState(bookId) }
        .distinctUntilChanged()

    suspend fun applyProgressMark(
      bookIds: List<String>,
      isFinished: Boolean,
    ) {
      val normalizedIds =
        bookIds
          .map { it.trim() }
          .filter { it.isNotEmpty() }
          .distinct()
      if (normalizedIds.isEmpty()) return

      val existingProgress =
        if (isFinished) {
          emptyMap()
        } else {
          val normalizedIdSet = normalizedIds.toSet()
          val localProgress = localCacheRepository.fetchBookProgressMap(normalizedIds)
          val remoteProgress =
            if (!libraryPreferences.isForceCache()) {
              (mediaChannel.fetchMediaProgress() as? OperationResult.Success)
                ?.data
                .orEmpty()
                .filter { it.libraryItemId in normalizedIdSet }
            } else {
              emptyList()
            }
          mergeBookProgress(remoteProgress, localProgress.values.toList())
        }

      val targetIds =
        if (isFinished) {
          normalizedIds
        } else {
          normalizedIds.filter { bookId -> existingProgress[bookId].hasRemovableProgress() }
        }
      if (targetIds.isEmpty()) return

      val playingId = mediaRepository.playingBook.value?.id
      val marksPlayingBook = playingId != null && playingId in targetIds
      if (marksPlayingBook) {
        withContext(Dispatchers.Main.immediate) {
          playbackSynchronizationService.resetForManualMark(playingId)
          mediaRepository.restartFromBeginning(isFinished = isFinished)
        }
      }

      val payloads =
        targetIds.map { bookId ->
          if (isFinished) {
            ProgressUpdatePayload(
              libraryItemId = bookId,
              isFinished = true,
            )
          } else {
            val existing = existingProgress[bookId]
            val progressId = existing?.progressId?.takeIf { it.isNotBlank() }
            when {
              progressId != null -> {
                ProgressUpdatePayload(
                  libraryItemId = bookId,
                  deleteProgressId = progressId,
                )
              }

              existing?.isFinished == true -> {
                ProgressUpdatePayload(
                  libraryItemId = bookId,
                  isFinished = false,
                )
              }

              else -> {
                ProgressUpdatePayload(
                  libraryItemId = bookId,
                  currentTime = 0.0,
                  progress = 0.0,
                )
              }
            }
          }
        }

      localCacheRepository.applyProgressMark(
        bookIds = targetIds,
        isFinished = isFinished,
        outboxPayloads = payloads,
      )
      pendingActionProcessor.requestDrain()
      progressChangeNotifier.notify(targetIds.toSet())
    }

    fun markBookCompleted(target: BookActionTarget) = markBookCompleted(target.bookId)

    fun markBookCompleted(bookId: String) {
      viewModelScope.launch {
        applyProgressMark(listOf(bookId), isFinished = true)
      }
    }

    fun markBookNew(target: BookActionTarget) = markBookNew(target.bookId)

    fun markBookNew(bookId: String) {
      viewModelScope.launch {
        applyProgressMark(listOf(bookId), isFinished = false)
      }
    }

    fun markSeriesCompleted(target: SeriesActionTarget) {
      viewModelScope.launch {
        val ids = resolveTargetBookIds(target)
        applyProgressMark(ids, isFinished = true)
      }
    }

    fun markSeriesNew(target: SeriesActionTarget) {
      viewModelScope.launch {
        val ids = resolveTargetBookIds(target)
        applyProgressMark(ids, isFinished = false)
      }
    }

    fun downloadBook(
      target: BookActionTarget,
      option: DownloadOption = AllItemsDownloadOption,
      currentPosition: Double = 0.0,
    ) {
      viewModelScope.launch {
        val preferred = libraryPreferences.getPreferredLibrary()
        val resolvedTarget =
          target.copy(
            libraryId = target.libraryId?.takeIf { it.isNotBlank() } ?: preferred?.id,
            libraryType = target.libraryType ?: preferred?.type,
          )
        downloadCoordinator.enqueueBook(
          target = resolvedTarget,
          option = option,
          currentPosition = currentPosition,
        )
      }
    }

    fun pauseDownload(bookId: String) {
      viewModelScope.launch {
        downloadCoordinator.pause(bookId)
      }
    }

    fun pauseDownload(target: BookActionTarget) = pauseDownload(target.bookId)

    fun resumeDownload(bookId: String) {
      viewModelScope.launch {
        downloadCoordinator.resume(bookId)
      }
    }

    fun resumeDownload(target: BookActionTarget) = resumeDownload(target.bookId)

    fun stopDownload(bookId: String) {
      viewModelScope.launch {
        downloadCoordinator.stop(bookId)
      }
    }

    fun stopDownload(target: BookActionTarget) = stopDownload(target.bookId)

    fun removeDownload(bookId: String) {
      viewModelScope.launch {
        downloadCoordinator.remove(bookId)
      }
    }

    fun removeDownload(target: BookActionTarget) = removeDownload(target.bookId)

    fun retryDownload(bookId: String) {
      viewModelScope.launch {
        downloadCoordinator.retry(bookId)
      }
    }

    fun retryDownload(target: BookActionTarget) = retryDownload(target.bookId)

    fun downloadSeries(target: SeriesActionTarget) {
      viewModelScope.launch {
        val preferred = libraryPreferences.getPreferredLibrary()
        val resolvedTarget =
          target.copy(
            libraryId = target.libraryId?.takeIf { it.isNotBlank() } ?: preferred?.id,
            libraryType = target.libraryType ?: preferred?.type,
          )

        val fetchedBooks =
          seriesBooks(resolvedTarget)
            .sortedBySeriesPosition(resolvedTarget.seriesName)
            .distinctBy { it.id }

        val candidateBooks =
          fetchedBooks.ifEmpty {
            resolvedTarget.bookIds
              .map { it.trim() }
              .filter { it.isNotEmpty() }
              .distinct()
              .map { bookId ->
                Book(
                  id = bookId,
                  subtitle = null,
                  series = resolvedTarget.seriesName,
                  title = bookId,
                  author = null,
                )
              }
          }

        if (candidateBooks.isEmpty()) return@launch

        val candidateIds = candidateBooks.map { it.id }
        val finishedIds = localCacheRepository.fetchFinishedBookIds(candidateIds)
        val downloadedIds = localCacheRepository.fetchDownloadedIds(candidateIds)
        val queuedIds =
          downloadQueueRepository
            .fetchAll()
            .asSequence()
            .filter { it.state == DownloadQueueState.QUEUED || it.state == DownloadQueueState.ACTIVE }
            .map { it.itemId }
            .toSet()

        val eligibleBooks =
          candidateBooks.filterNot { book ->
            book.id in finishedIds ||
              book.id in downloadedIds ||
              book.id in queuedIds ||
              downloadCoordinator.isScheduled(book.id)
          }

        if (eligibleBooks.isEmpty()) return@launch
        downloadCoordinator.enqueueSeries(resolvedTarget, eligibleBooks)
      }
    }

    fun pauseSeriesDownloads(seriesId: String) {
      viewModelScope.launch {
        downloadCoordinator.pauseSeries(seriesId)
      }
    }

    fun pauseSeriesDownloads(target: SeriesActionTarget) = pauseSeriesDownloads(target.seriesId)

    fun resumeSeriesDownloads(seriesId: String) {
      viewModelScope.launch {
        downloadCoordinator.resumeSeries(seriesId)
      }
    }

    fun resumeSeriesDownloads(target: SeriesActionTarget) = resumeSeriesDownloads(target.seriesId)

    fun stopSeriesDownloads(seriesId: String) {
      viewModelScope.launch {
        downloadCoordinator.stopSeries(seriesId)
      }
    }

    fun stopSeriesDownloads(target: SeriesActionTarget) = stopSeriesDownloads(target.seriesId)

    fun removeSeriesDownloads(seriesId: String) {
      viewModelScope.launch {
        downloadCoordinator.removeSeries(seriesId)
      }
    }

    fun removeSeriesDownloads(target: SeriesActionTarget) {
      viewModelScope.launch {
        downloadCoordinator.removeSeries(target.seriesId)
        val ids = resolveTargetBookIds(target)
        if (ids.isNotEmpty()) {
          val downloadedIds = localCacheRepository.fetchDownloadedIds(ids)
          for (bookId in downloadedIds) {
            downloadCoordinator.remove(bookId)
          }
        }
      }
    }

    fun retrySync() {
      viewModelScope.launch {
        pendingActionProcessor.retryBlocked()
      }
    }

    suspend fun resolveSeriesId(
      seriesName: String,
      libraryId: String? = null,
    ): String? {
      val trimmedName = seriesName.trim()
      if (trimmedName.isEmpty()) return null
      val resolvedLibraryId =
        libraryId?.takeIf { it.isNotBlank() }
          ?: libraryPreferences.getPreferredLibrary()?.id
          ?: return null
      catalogRepository
        .findSeriesIdByName(resolvedLibraryId, trimmedName)
        ?.takeIf { it.isNotBlank() }
        ?.let { return it }

      return findDownloadedSeriesIdByName(resolvedLibraryId, trimmedName)
    }

    private suspend fun findDownloadedSeriesIdByName(
      libraryId: String,
      seriesName: String,
    ): String? {
      var page = 0
      while (true) {
        val result =
          localCacheRepository.fetchDetailedItems(
            pageSize = DOWNLOADED_SERIES_LOOKUP_PAGE_SIZE,
            pageNumber = page,
          )
        val paged = (result as? OperationResult.Success)?.data ?: return null
        val match =
          paged.items
            .asSequence()
            .filter { it.libraryId == null || it.libraryId == libraryId }
            .flatMap { it.series.asSequence() }
            .firstOrNull { series ->
              !series.id.isNullOrBlank() &&
                series.name.trim().equals(seriesName, ignoreCase = true)
            }?.id
        if (match != null) return match
        if (paged.items.isEmpty() || (page + 1) * DOWNLOADED_SERIES_LOOKUP_PAGE_SIZE >= paged.totalItems) {
          return null
        }
        page++
      }
    }

    private fun BookProgress?.hasRemovableProgress(): Boolean {
      if (this == null) return false
      if (isFinished) return true
      if (!progressId.isNullOrBlank()) return true
      if (currentTime.isFinite() && currentTime > 0.0) return true
      if (progress.isFinite() && progress > 0.0) return true
      return false
    }

    suspend fun seriesBooks(target: SeriesActionTarget): List<Book> {
      val preferred = libraryPreferences.getPreferredLibrary()
      val resolvedLibraryId = target.libraryId?.takeIf { it.isNotBlank() } ?: preferred?.id
      val resolvedLibraryType = target.libraryType ?: preferred?.type

      if (!resolvedLibraryId.isNullOrBlank()) {
        val channelResult =
          mediaChannel.fetchSeriesItems(
            libraryId = resolvedLibraryId,
            seriesId = target.seriesId,
            libraryType = resolvedLibraryType,
            includeFinished = true,
          )
        if (channelResult is OperationResult.Success && channelResult.data.isNotEmpty()) {
          return channelResult.data
        }
      }

      return catalogRepository.fetchSeriesBooks(target.seriesId)
    }

    private suspend fun resolveTargetBookIds(target: SeriesActionTarget): List<String> =
      target.bookIds
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .ifEmpty {
          seriesBooks(target)
            .map { it.id }
            .distinct()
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

    private companion object {
      private const val STOP_TIMEOUT_MILLIS = 5_000L
      private const val DOWNLOADED_SERIES_LOOKUP_PAGE_SIZE = 200
    }
  }
