package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import android.content.Intent
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SeriesActionTarget
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

enum class DownloadStoppingReason {
  NONE,
  TIMEOUT,
  IDLE,
  ACCOUNT_RESET,
}

@Singleton
class DownloadCoordinator
  @Inject
  constructor(
    private val queue: DownloadQueueRepository,
    private val manager: ContentCachingManager,
    private val mediaProvider: LissenMediaProvider,
    private val progressBus: ContentCachingProgress,
    private val registry: CachingSessionRegistry,
    @param:ApplicationContext private val context: Context,
  ) {
    internal val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "DownloadCoordinator coroutine failed")
          },
      )

    internal var serviceStarter: () -> Boolean = { ContentCachingService.requestStart(context) }
    internal var retryDelay: suspend (Long) -> Unit = { delay(it) }

    private val retryPolicy = DownloadRetryPolicy()
    private val runnerMutex = Mutex()
    private val sequentialMutex = Mutex()
    private val stateLock = Any()

    private val generationCounter = AtomicLong(0L)
    private val itemGenerations = ConcurrentHashMap<String, Long>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val itemDetails = ConcurrentHashMap<String, DetailedItem>()
    private val itemSeries = ConcurrentHashMap<String, String>()
    private val batchCompletedOrder = LinkedHashMap<String, DetailedItem>()
    private val itemOrder = LinkedHashMap<String, String>()

    @Volatile
    private var suppressPersist = false

    @Volatile
    var stoppingReason: DownloadStoppingReason = DownloadStoppingReason.NONE
      private set

    private val _statuses = MutableStateFlow<Map<String, CacheState>>(emptyMap())
    val statuses: StateFlow<Map<String, CacheState>> = _statuses.asStateFlow()

    private val _stateChanges =
      MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )
    val stateChanges: SharedFlow<Unit> = _stateChanges.asSharedFlow()

    fun statusOf(itemId: String): CacheState = _statuses.value[itemId] ?: CacheState(CacheStatus.Idle)

    fun isPaused(itemId: String): Boolean = itemId in pausedIds

    fun isScheduled(itemId: String): Boolean =
      activeJobs[itemId]?.isActive == true ||
        (_statuses.value[itemId]?.status == CacheStatus.Caching && itemId !in pausedIds)

    fun isTransferring(): Boolean {
      if (suppressPersist) return false
      if (activeJobs.any { (id, job) -> id !in pausedIds && job.isActive }) return true
      return _statuses.value.any { (id, state) -> id !in pausedIds && state.status == CacheStatus.Caching }
    }

    fun isIdle(): Boolean =
      !isTransferring() &&
        _statuses.value.values.none { it.status == CacheStatus.Paused || it.status == CacheStatus.Error }

    fun hasNotificationWork(): Boolean =
      _statuses.value.values.any { state ->
        state.status == CacheStatus.Caching ||
          state.status == CacheStatus.Paused ||
          state.status == CacheStatus.Error
      }

    fun registerCall(
      itemId: String,
      call: Call,
    ) {
      if (suppressPersist || itemId in pausedIds) {
        call.cancel()
        return
      }
      activeCalls[itemId] = call
      if (suppressPersist || itemId in pausedIds) {
        activeCalls.remove(itemId)?.cancel()
      }
    }

    fun notificationItems(): List<Pair<DetailedItem, CacheState>> {
      val currentStatuses = _statuses.value
      val result = mutableListOf<Pair<DetailedItem, CacheState>>()
      val seen = mutableSetOf<String>()

      synchronized(stateLock) {
        for ((completedId, completedDetail) in batchCompletedOrder) {
          seen += completedId
          result += completedDetail to (currentStatuses[completedId] ?: CacheState(CacheStatus.Completed, progress = 1.0))
        }
        for ((id, fallbackTitle) in itemOrder) {
          if (id in seen) continue
          val state = currentStatuses[id] ?: continue
          if (
            state.status == CacheStatus.Caching ||
            state.status == CacheStatus.Paused ||
            state.status == CacheStatus.Error
          ) {
            seen += id
            val detail = itemDetails[id] ?: placeholderItem(id, fallbackTitle)
            result += detail to state
          }
        }
      }

      for ((id, state) in currentStatuses) {
        if (id in seen) continue
        if (
          state.status == CacheStatus.Caching ||
          state.status == CacheStatus.Paused ||
          state.status == CacheStatus.Error
        ) {
          val detail = itemDetails[id] ?: placeholderItem(id, id)
          result += detail to state
        }
      }
      return result
    }

    fun seedFromQueueAsync(): Job = scope.launch { syncStatusesFromQueue() }

    suspend fun syncStatusesFromQueue() {
      val rows = queue.fetchAll()
      if (suppressPersist) return
      synchronized(stateLock) {
        for (row in rows) {
          itemOrder[row.itemId] = row.title
          if (row.seriesId != null) {
            itemSeries[row.itemId] = row.seriesId
          }
          if (row.state == DownloadQueueState.PAUSED) {
            pausedIds += row.itemId
          }
        }
      }
      _statuses.update { current ->
        val next = LinkedHashMap(current)
        for (row in rows) {
          if (activeJobs[row.itemId]?.isActive == true && row.state != DownloadQueueState.PAUSED) continue
          next[row.itemId] = row.toCacheState()
        }
        next
      }
      notifyStateChanged()
    }

    suspend fun enqueueBook(
      itemId: String,
      title: String,
      option: DownloadOption = AllItemsDownloadOption,
      currentPosition: Double = 0.0,
      libraryId: String? = null,
      libraryType: LibraryType? = null,
      seriesId: String? = null,
      seriesTitle: String? = null,
      sequential: Boolean = false,
    ): DownloadQueueItem {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      pausedIds.remove(itemId)
      synchronized(stateLock) {
        itemOrder[itemId] = title
        batchCompletedOrder.remove(itemId)
        if (seriesId != null) {
          itemSeries[itemId] = seriesId
        }
      }

      val queued =
        queue.enqueueBook(
          itemId = itemId,
          title = title,
          option = option,
          currentPosition = currentPosition,
          libraryId = libraryId,
          libraryType = libraryType,
          seriesId = seriesId,
          seriesTitle = seriesTitle,
          sequential = sequential,
        )

      if (activeJobs[itemId]?.isActive != true) {
        publishStatus(itemId, CacheState(CacheStatus.Caching))
      }

      if (serviceStarter()) {
        startQueued()
      }
      return queued
    }

    suspend fun enqueueBook(
      mediaItem: DetailedItem,
      option: DownloadOption = AllItemsDownloadOption,
      currentPosition: Double = 0.0,
      libraryType: LibraryType? = mediaItem.libraryType,
      sequential: Boolean = false,
      seriesId: String? = null,
      seriesTitle: String? = null,
    ): DownloadQueueItem {
      itemDetails[mediaItem.id] = mediaItem
      return enqueueBook(
        itemId = mediaItem.id,
        title = mediaItem.title,
        option = option,
        currentPosition = currentPosition,
        libraryId = mediaItem.libraryId,
        libraryType = libraryType,
        seriesId = seriesId,
        seriesTitle = seriesTitle,
        sequential = sequential,
      )
    }

    suspend fun enqueueBook(
      target: BookActionTarget,
      option: DownloadOption = AllItemsDownloadOption,
      currentPosition: Double = 0.0,
    ): DownloadQueueItem =
      enqueueBook(
        itemId = target.bookId,
        title = target.title,
        option = option,
        currentPosition = currentPosition,
        libraryId = target.libraryId,
        libraryType = target.libraryType,
        seriesId = target.seriesId,
        seriesTitle = target.seriesName,
        sequential = false,
      )

    suspend fun enqueueSeries(
      seriesId: String,
      seriesTitle: String,
      libraryId: String?,
      libraryType: LibraryType?,
      books: List<Pair<String, String>>,
    ): List<DownloadQueueItem> {
      if (books.isEmpty()) return emptyList()
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE

      val unscheduledBooks =
        books.filterNot { (bookId, _) -> isScheduled(bookId) }
      if (unscheduledBooks.isEmpty()) return emptyList()

      synchronized(stateLock) {
        for ((bookId, bookTitle) in unscheduledBooks) {
          pausedIds.remove(bookId)
          itemOrder[bookId] = bookTitle
          itemSeries[bookId] = seriesId
          batchCompletedOrder.remove(bookId)
        }
      }

      val queued =
        queue.enqueueSeries(
          seriesId = seriesId,
          seriesTitle = seriesTitle,
          libraryId = libraryId,
          libraryType = libraryType,
          books = unscheduledBooks,
        )

      for (item in queued) {
        if (activeJobs[item.itemId]?.isActive != true) {
          publishStatus(item.itemId, CacheState(CacheStatus.Caching))
        }
      }

      if (serviceStarter()) {
        startQueued()
      }
      return queued
    }

    suspend fun enqueueSeries(
      target: SeriesActionTarget,
      books: List<Book>,
    ): List<DownloadQueueItem> =
      enqueueSeries(
        seriesId = target.seriesId,
        seriesTitle = target.seriesName,
        libraryId = target.libraryId,
        libraryType = target.libraryType,
        books = books.map { it.id to it.title },
      )

    fun startQueued(): Job =
      scope.launch {
        dispatchQueuedItems()
      }

    private suspend fun dispatchQueuedItems() {
      runnerMutex.withLock {
        if (suppressPersist) return
        stoppingReason = DownloadStoppingReason.NONE
        val rows = queue.fetchAll()
        synchronized(stateLock) {
          for (row in rows) {
            itemOrder[row.itemId] = row.title
            if (row.seriesId != null) {
              itemSeries[row.itemId] = row.seriesId
            }
            if (row.state == DownloadQueueState.PAUSED) {
              pausedIds += row.itemId
            }
          }
        }

        _statuses.update { current ->
          val next = LinkedHashMap(current)
          for (row in rows) {
            if (activeJobs[row.itemId]?.isActive == true && row.state != DownloadQueueState.PAUSED) continue
            if (!next.containsKey(row.itemId) || row.state == DownloadQueueState.PAUSED || row.state == DownloadQueueState.ERROR) {
              next[row.itemId] = row.toCacheState()
            }
          }
          next
        }

        for (row in rows) {
          if (suppressPersist) break
          val runnable = row.state == DownloadQueueState.QUEUED || row.state == DownloadQueueState.ACTIVE
          if (!runnable) continue
          if (row.itemId in pausedIds) continue
          if (activeJobs[row.itemId]?.isActive == true) continue

          val generation = nextGeneration(row.itemId)
          val job =
            scope.launch(start = CoroutineStart.LAZY) {
              runQueueItem(row, generation)
            }
          activeJobs[row.itemId] = job
          registry.register(row.itemId, job, row.seriesId)
          publishStatus(
            row.itemId,
            CacheState(
              status = CacheStatus.Caching,
              progress = row.progress,
              bytesDone = row.bytesDone,
              bytesTotal = row.bytesTotal,
            ),
          )
          job.invokeOnCompletion {
            activeJobs.remove(row.itemId, job)
            activeCalls.remove(row.itemId)
            registry.settle(row.itemId, job)
            if (!suppressPersist) {
              if (!isTransferring()) {
                if (stoppingReason == DownloadStoppingReason.NONE) {
                  stoppingReason = DownloadStoppingReason.IDLE
                }
                if (isIdle()) {
                  synchronized(stateLock) {
                    batchCompletedOrder.clear()
                  }
                }
              }
              notifyStateChanged()
            }
          }
          job.start()
        }
        notifyStateChanged()
      }
    }

    private suspend fun runQueueItem(
      row: DownloadQueueItem,
      generation: Long,
    ) {
      if (row.sequential) {
        sequentialMutex.withLock {
          executeQueueItem(row, generation)
        }
      } else {
        executeQueueItem(row, generation)
      }
    }

    private suspend fun executeQueueItem(
      row: DownloadQueueItem,
      generation: Long,
    ) {
      if (!isCurrent(row.itemId, generation)) return

      try {
        queue.updateState(
          itemId = row.itemId,
          state = DownloadQueueState.ACTIVE,
          bytesDone = row.bytesDone,
          bytesTotal = row.bytesTotal,
          attempts = row.attempts,
        )

        val fetchedResult = fetchBookWithRetry(row, generation) ?: return
        val (item, attemptsUsed) = fetchedResult
        if (!isCurrent(row.itemId, generation)) return

        itemDetails[row.itemId] = item
        synchronized(stateLock) {
          itemOrder[row.itemId] = item.title
        }

        val channel = mediaProvider.provideChannelFor(item.libraryType ?: row.libraryType)
        var latestBytesDone = row.bytesDone
        var latestBytesTotal = row.bytesTotal
        var lastCheckpointMillis = 0L

        manager
          .cacheMediaItem(
            mediaItem = item,
            option = row.option,
            channel = channel,
            currentTotalPosition = row.currentPosition,
            isPaused = { isPaused(row.itemId) || !isCurrent(row.itemId, generation) },
            onCall = { call -> registerCall(row.itemId, call) },
          ).collect { state ->
            if (!isCurrent(row.itemId, generation)) return@collect

            when (state.status) {
              CacheStatus.Caching -> {
                if (state.bytesTotal > 0L) {
                  latestBytesDone = state.bytesDone
                  latestBytesTotal = state.bytesTotal
                  val now = System.currentTimeMillis()
                  if (now - lastCheckpointMillis >= CHECKPOINT_INTERVAL_MS) {
                    lastCheckpointMillis = now
                    queue.updateState(
                      itemId = row.itemId,
                      state = DownloadQueueState.ACTIVE,
                      bytesDone = latestBytesDone,
                      bytesTotal = latestBytesTotal,
                      attempts = attemptsUsed,
                      updatedAt = now,
                    )
                  }
                }
                registry.updateStatus(item, state)
                publishStatus(row.itemId, state)
              }

              CacheStatus.Paused -> {
                pausedIds += row.itemId
                val pausedDone = if (state.bytesTotal > 0L) state.bytesDone else latestBytesDone
                val pausedTotal = if (state.bytesTotal > 0L) state.bytesTotal else latestBytesTotal
                queue.updateState(
                  itemId = row.itemId,
                  state = DownloadQueueState.PAUSED,
                  bytesDone = pausedDone,
                  bytesTotal = pausedTotal,
                  attempts = attemptsUsed,
                )
                registry.updateStatus(item, state)
                publishStatus(row.itemId, state)
              }

              CacheStatus.Completed -> {
                queue.complete(row.itemId)
                val completedState =
                  CacheState(
                    status = CacheStatus.Completed,
                    progress = 1.0,
                    bytesDone = latestBytesTotal,
                    bytesTotal = latestBytesTotal,
                  )
                synchronized(stateLock) {
                  batchCompletedOrder[row.itemId] = item
                }
                registry.updateStatus(item, completedState)
                publishStatus(row.itemId, completedState)
              }

              CacheStatus.Error -> {
                queue.updateState(
                  itemId = row.itemId,
                  state = DownloadQueueState.ERROR,
                  bytesDone = latestBytesDone,
                  bytesTotal = latestBytesTotal,
                  attempts = attemptsUsed + 1,
                  lastError = state.message,
                )
                registry.updateStatus(item, state)
                publishStatus(row.itemId, state)
              }

              CacheStatus.Idle -> {
                publishStatus(row.itemId, state)
              }
            }
          }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (ex: Exception) {
        if (!isCurrent(row.itemId, generation)) return
        Timber.e(ex, "Unexpected download failure for ${row.itemId}")
        val errorState = CacheState(CacheStatus.Error, message = ex.message ?: "Download failed")
        queue.updateState(
          itemId = row.itemId,
          state = DownloadQueueState.ERROR,
          bytesDone = row.bytesDone,
          bytesTotal = row.bytesTotal,
          attempts = row.attempts + 1,
          lastError = errorState.message,
        )
        publishStatus(row.itemId, errorState)
      }
    }

    private suspend fun fetchBookWithRetry(
      row: DownloadQueueItem,
      generation: Long,
    ): Pair<DetailedItem, Int>? {
      var retryIndex = 0
      var refreshedAuthOnce = false

      while (true) {
        if (!isCurrent(row.itemId, generation)) return null
        when (val result = mediaProvider.fetchBook(row.itemId, row.libraryType)) {
          is OperationResult.Success -> {
            return result.data to (row.attempts + retryIndex)
          }

          is OperationResult.Error -> {
            if (!isCurrent(row.itemId, generation)) return null
            val error = result.code
            if (error == OperationError.Unauthorized && !refreshedAuthOnce) {
              refreshedAuthOnce = true
              val refreshed = mediaProvider.provideChannelFor(row.libraryType).refreshAccessToken()
              if (refreshed is OperationResult.Success && refreshed.data) {
                continue
              }
            }
            val delayMs = if (retryPolicy.isTransient(error)) retryPolicy.delayForRetry(retryIndex) else null
            if (delayMs != null) {
              retryIndex++
              retryDelay(delayMs)
              continue
            }
            val message = formatOperationError(error)
            val attempts = row.attempts + retryIndex + 1
            queue.updateState(
              itemId = row.itemId,
              state = DownloadQueueState.ERROR,
              bytesDone = row.bytesDone,
              bytesTotal = row.bytesTotal,
              attempts = attempts,
              lastError = message,
            )
            publishStatus(
              row.itemId,
              CacheState(
                status = CacheStatus.Error,
                progress = row.progress,
                bytesDone = row.bytesDone,
                bytesTotal = row.bytesTotal,
                message = message,
              ),
            )
            return null
          }
        }
      }
    }

    suspend fun pause(itemId: String) {
      nextGeneration(itemId)
      pausedIds += itemId
      activeCalls.remove(itemId)?.cancel()
      activeJobs.remove(itemId)?.cancel()
      registry.requestPause(itemId)

      val current = _statuses.value[itemId]
      val existingRow = queue.fetchById(itemId)
      val bytesDone = current?.bytesDone?.takeIf { it > 0L } ?: existingRow?.bytesDone ?: 0L
      val bytesTotal = current?.bytesTotal?.takeIf { it > 0L } ?: existingRow?.bytesTotal ?: 0L
      if (existingRow != null && bytesTotal > 0L) {
        queue.updateState(
          itemId = itemId,
          state = existingRow.state,
          bytesDone = bytesDone,
          bytesTotal = bytesTotal,
          attempts = existingRow.attempts,
          lastError = existingRow.lastError,
        )
      }
      queue.pause(itemId)

      val pausedState =
        (current ?: existingRow?.toCacheState() ?: CacheState(CacheStatus.Paused))
          .copy(
            status = CacheStatus.Paused,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            bytesPerSecond = 0L,
            etaSeconds = null,
          )
      publishStatus(itemId, pausedState)
    }

    suspend fun pauseSeries(seriesId: String) {
      val seriesRows = queue.fetchBySeries(seriesId)
      val targetIds =
        (
          seriesRows.map { it.itemId } +
            itemSeries.filterValues { it == seriesId }.keys
        ).distinct()

      for (id in targetIds) {
        val currentStatus = _statuses.value[id]?.status
        val rowState = seriesRows.find { it.itemId == id }?.state
        val pausable =
          currentStatus == CacheStatus.Caching ||
            rowState == DownloadQueueState.QUEUED ||
            rowState == DownloadQueueState.ACTIVE
        if (pausable) {
          pause(id)
        }
      }
      queue.pauseSeries(seriesId)
      notifyStateChanged()
    }

    suspend fun pauseAll() {
      val rows = queue.fetchAll()
      val targetIds =
        (
          rows
            .filter { it.state == DownloadQueueState.QUEUED || it.state == DownloadQueueState.ACTIVE }
            .map { it.itemId } +
            _statuses.value.filterValues { it.status == CacheStatus.Caching }.keys +
            activeJobs.keys
        ).distinct()

      for (id in targetIds) {
        pause(id)
      }
      queue.pauseAll()
      notifyStateChanged()
    }

    suspend fun resume(itemId: String) {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      pausedIds.remove(itemId)
      registry.requestResume(itemId)
      queue.resume(itemId)

      val current = _statuses.value[itemId]
      val resumedState =
        (current ?: CacheState(CacheStatus.Caching)).copy(
          status = CacheStatus.Caching,
          message = null,
        )
      publishStatus(itemId, resumedState)

      if (serviceStarter()) {
        startQueued()
      }
    }

    suspend fun resumeSeries(seriesId: String) {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      val pausedSeriesRows = queue.fetchBySeries(seriesId).filter { it.state == DownloadQueueState.PAUSED }
      val ids =
        (
          pausedSeriesRows.map { it.itemId } +
            itemSeries.filterValues { it == seriesId }.keys.filter { it in pausedIds }
        ).distinct()

      ids.forEach { id ->
        pausedIds.remove(id)
        registry.requestResume(id)
      }
      queue.resumeSeries(seriesId)
      ids.forEach { id ->
        val prev = _statuses.value[id] ?: CacheState(CacheStatus.Caching)
        publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
      }

      if (ids.isNotEmpty() && serviceStarter()) {
        startQueued()
      }
    }

    suspend fun resumeAll() {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      val pausedRows = queue.fetchAll().filter { it.state == DownloadQueueState.PAUSED }
      val ids =
        (
          pausedRows.map { it.itemId } +
            pausedIds.toList() +
            _statuses.value.filterValues { it.status == CacheStatus.Paused }.keys
        ).distinct()

      pausedIds.clear()
      ids.forEach { id -> registry.requestResume(id) }
      queue.resumeAll()
      ids.forEach { id ->
        val prev = _statuses.value[id] ?: CacheState(CacheStatus.Caching)
        publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
      }

      if (ids.isNotEmpty() && serviceStarter()) {
        startQueued()
      }
    }

    suspend fun retry(itemId: String) {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      pausedIds.remove(itemId)
      queue.retry(itemId)
      val prev = _statuses.value[itemId] ?: CacheState(CacheStatus.Caching)
      publishStatus(itemId, prev.copy(status = CacheStatus.Caching, message = null))

      if (serviceStarter()) {
        startQueued()
      }
    }

    suspend fun retryErrors() {
      suppressPersist = false
      stoppingReason = DownloadStoppingReason.NONE
      val errorRows = queue.fetchAll().filter { it.state == DownloadQueueState.ERROR }
      val ids =
        (
          errorRows.map { it.itemId } +
            _statuses.value.filterValues { it.status == CacheStatus.Error }.keys
        ).distinct()

      for (id in ids) {
        pausedIds.remove(id)
        queue.retry(id)
        val prev = _statuses.value[id] ?: CacheState(CacheStatus.Caching)
        publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
      }

      if (ids.isNotEmpty() && serviceStarter()) {
        startQueued()
      }
    }

    suspend fun stop(itemId: String) {
      nextGeneration(itemId)
      pausedIds.remove(itemId)
      activeCalls.remove(itemId)?.cancel()
      val job = activeJobs.remove(itemId)
      registry.requestStop(itemId)
      job?.cancelAndJoin()

      manager.removePartialFiles(itemId)
      queue.stop(itemId)

      synchronized(stateLock) {
        itemOrder.remove(itemId)
        itemSeries.remove(itemId)
        batchCompletedOrder.remove(itemId)
      }
      itemDetails.remove(itemId)
      removeStatus(itemId)
    }

    suspend fun stopSeries(seriesId: String) {
      val rows = queue.fetchBySeries(seriesId)
      val ids =
        (
          rows.map { it.itemId } +
            itemSeries.filterValues { it == seriesId }.keys
        ).distinct()

      val jobsToJoin = mutableListOf<Job>()
      for (id in ids) {
        nextGeneration(id)
        pausedIds.remove(id)
        activeCalls.remove(id)?.cancel()
        activeJobs.remove(id)?.let { jobsToJoin += it }
      }
      registry.requestStopSeries(seriesId)
      jobsToJoin.joinAll()

      for (id in ids) {
        manager.removePartialFiles(id)
      }
      queue.stopSeries(seriesId)

      synchronized(stateLock) {
        for (id in ids) {
          itemOrder.remove(id)
          itemSeries.remove(id)
          batchCompletedOrder.remove(id)
          itemDetails.remove(id)
        }
      }
      _statuses.update { current ->
        LinkedHashMap(current).apply { ids.forEach(::remove) }
      }
      ids.forEach { id -> scope.launch { progressBus.emit(id, CacheState(CacheStatus.Idle)) } }
      notifyStateChanged()
    }

    suspend fun stopAll() {
      val rows = queue.fetchAll()
      val ids =
        (
          rows.map { it.itemId } +
            activeJobs.keys +
            _statuses.value.keys
        ).distinct()

      val jobsToJoin = mutableListOf<Job>()
      for (id in ids) {
        nextGeneration(id)
        activeCalls.remove(id)?.cancel()
        activeJobs.remove(id)?.let { jobsToJoin += it }
      }
      pausedIds.clear()
      registry.drainAll()
      jobsToJoin.joinAll()

      for (id in ids) {
        manager.removePartialFiles(id)
      }
      queue.clearAll()

      synchronized(stateLock) {
        itemOrder.clear()
        itemSeries.clear()
        batchCompletedOrder.clear()
      }
      itemDetails.clear()
      _statuses.value = emptyMap()
      ids.forEach { id -> scope.launch { progressBus.emit(id, CacheState(CacheStatus.Idle)) } }
      notifyStateChanged()
    }

    suspend fun remove(itemId: String) {
      stop(itemId)
      manager.dropCache(itemId)
    }

    suspend fun removeSeries(seriesId: String) {
      val rows = queue.fetchBySeries(seriesId)
      val ids =
        (
          rows.map { it.itemId } +
            itemSeries.filterValues { it == seriesId }.keys
        ).distinct()
      stopSeries(seriesId)
      for (id in ids) {
        manager.dropCache(id)
      }
    }

    suspend fun stopAllAndJoin(suppressPersist: Boolean) {
      this.suppressPersist = suppressPersist
      stoppingReason =
        if (suppressPersist) {
          DownloadStoppingReason.ACCOUNT_RESET
        } else {
          DownloadStoppingReason.NONE
        }

      val allIds = (activeJobs.keys + activeCalls.keys + _statuses.value.keys).distinct()
      allIds.forEach { nextGeneration(it) }

      val calls = activeCalls.values.toList()
      activeCalls.clear()
      calls.forEach { it.cancel() }

      val jobs = activeJobs.values.toList()
      activeJobs.clear()
      registry.drainAll()
      jobs.forEach { it.cancel() }
      jobs.joinAll()
    }

    suspend fun clear() {
      pausedIds.clear()
      activeCalls.values.forEach { it.cancel() }
      activeCalls.clear()
      itemGenerations.clear()
      itemDetails.clear()
      synchronized(stateLock) {
        itemOrder.clear()
        itemSeries.clear()
        batchCompletedOrder.clear()
      }
      registry.drainAll()
      val previousIds = _statuses.value.keys.toList()
      _statuses.value = emptyMap()
      suppressPersist = false
      previousIds.forEach { id -> progressBus.emit(id, CacheState(CacheStatus.Idle)) }
      progressBus.clear()
      notifyStateChanged()
    }

    suspend fun clearAllAndDropCache() {
      stopAllAndJoin(suppressPersist = true)
      queue.clearAll()
      manager.removeAllPartialFiles()
      manager.dropAllCache()
      clear()
      try {
        context.stopService(Intent(context, ContentCachingService::class.java))
      } catch (ex: Exception) {
        Timber.w(ex, "Unable to stop caching service during cache reset")
      }
    }

    fun handleServiceTimeout(): Job {
      stoppingReason = DownloadStoppingReason.TIMEOUT
      return scope.launch {
        withContext(NonCancellable) {
          pauseAll()
        }
      }
    }

    fun handleServiceDestroyed(): Job? {
      if (
        suppressPersist ||
        stoppingReason == DownloadStoppingReason.TIMEOUT ||
        stoppingReason == DownloadStoppingReason.IDLE ||
        stoppingReason == DownloadStoppingReason.ACCOUNT_RESET
      ) {
        return null
      }
      if (!isTransferring()) return null
      return scope.launch {
        withContext(NonCancellable) {
          pauseAll()
        }
      }
    }

    private fun nextGeneration(itemId: String): Long {
      val next = generationCounter.incrementAndGet()
      itemGenerations[itemId] = next
      return next
    }

    private fun isCurrent(
      itemId: String,
      generation: Long,
    ): Boolean = !suppressPersist && itemId !in pausedIds && itemGenerations[itemId] == generation

    private suspend fun publishStatus(
      itemId: String,
      state: CacheState,
    ) {
      _statuses.update { current ->
        LinkedHashMap(current).apply { put(itemId, state) }
      }
      progressBus.emit(itemId, state)
      notifyStateChanged()
    }

    private suspend fun removeStatus(itemId: String) {
      _statuses.update { current ->
        if (!current.containsKey(itemId)) {
          current
        } else {
          LinkedHashMap(current).apply { remove(itemId) }
        }
      }
      progressBus.emit(itemId, CacheState(CacheStatus.Idle))
      notifyStateChanged()
    }

    private fun notifyStateChanged() {
      _stateChanges.tryEmit(Unit)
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

    private fun placeholderItem(
      id: String,
      title: String,
    ) = DetailedItem(
      id = id,
      title = title,
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = null,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

    private fun formatOperationError(error: OperationError): String =
      when (error) {
        is OperationError.HttpError -> "Server error (${error.code})"
        OperationError.NetworkError -> "Network error"
        OperationError.Unauthorized -> "Unauthorized"
        OperationError.NotFoundError -> "Book not found"
        else -> "Download failed"
      }

    companion object {
      private const val CHECKPOINT_INTERVAL_MS = 1_000L
    }
  }
