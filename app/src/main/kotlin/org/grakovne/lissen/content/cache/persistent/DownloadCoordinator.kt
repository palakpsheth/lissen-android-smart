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
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.channel.common.makeText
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
import kotlin.coroutines.coroutineContext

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
    private val notificationService: ContentCachingNotificationService,
    private val localCacheRepository: LocalCacheRepository,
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
    private val stateLock = Any()

    private val generationCounter = AtomicLong(0L)
    private val itemGenerations = ConcurrentHashMap<String, Long>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val activeSequentialJobs = ConcurrentHashMap<String, Job>()
    private val queuedIds = ConcurrentHashMap.newKeySet<String>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val stoppingTokens = ConcurrentHashMap<String, Set<Long>>()
    private val drainingJobs = ConcurrentHashMap<String, Job>()
    private val drainingDispatchArmed = ConcurrentHashMap.newKeySet<Job>()
    private val itemDetails = ConcurrentHashMap<String, DetailedItem>()
    private val itemSeries = ConcurrentHashMap<String, String>()
    private val batchCompletedOrder = LinkedHashMap<String, DetailedItem>()
    private val itemOrder = LinkedHashMap<String, String>()

    @Volatile
    private var suppressPersist = false

    @Volatile
    private var isDispatching = false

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

    internal fun activeItemIds(): Set<String> =
      activeJobs
        .entries
        .filter { (id, job) -> id !in pausedIds && !isStopping(id) && !job.isCompleted && !job.isCancelled }
        .map { it.key }
        .toSet()

    internal fun hasQueuedWork(): Boolean = queuedIds.any { it !in pausedIds && !isStopping(it) }

    fun isScheduled(itemId: String): Boolean =
      itemId !in pausedIds &&
        !isStopping(itemId) &&
        (
          activeJobs[itemId]?.let { !it.isCompleted && !it.isCancelled } == true ||
            itemId in queuedIds ||
            _statuses.value[itemId]?.status == CacheStatus.Caching
        )

    fun isTransferring(): Boolean {
      if (suppressPersist) return false
      if (activeJobs.any { (id, job) -> id !in pausedIds && !job.isCompleted && !job.isCancelled }) return true
      return _statuses.value.any { (id, state) -> id !in pausedIds && state.status == CacheStatus.Caching }
    }

    fun isIdle(): Boolean =
      !isTransferring() &&
        !hasQueuedWork() &&
        _statuses.value.values.none { it.status == CacheStatus.Paused || it.status == CacheStatus.Error }

    fun hasNotificationWork(): Boolean =
      _statuses.value.values.any { state ->
        state.status == CacheStatus.Caching ||
          state.status == CacheStatus.Paused ||
          state.status == CacheStatus.Error
      }

    fun reportError(
      itemId: String,
      message: String = downloadFailedMessage(),
    ) {
      val resolvedMessage = message.takeIf { it.isNotBlank() } ?: downloadFailedMessage()
      val state = CacheState(status = CacheStatus.Error, message = resolvedMessage)
      _statuses.update { current ->
        LinkedHashMap(current).apply { put(itemId, state) }
      }
      notifyStateChanged()
      scope.launch {
        progressBus.emit(itemId, state)
      }
    }

    fun registerCall(
      itemId: String,
      call: Call,
    ) {
      if (suppressPersist || itemId in pausedIds || isStopping(itemId)) {
        call.cancel()
        return
      }
      activeCalls[itemId] = call
      if (suppressPersist || itemId in pausedIds || isStopping(itemId)) {
        if (activeCalls.remove(itemId, call)) {
          call.cancel()
        }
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
      runnerMutex.withLock {
        val rows = queue.fetchAll()
        if (suppressPersist) return@withLock
        reconcileQueueRowsLocked(rows, preserveCachingQueued = false)
        notifyStateChanged()
      }
    }

    internal suspend fun recoverQueuedItems(
      recover: suspend (excludeItemIds: Set<String>) -> List<DownloadQueueItem>,
    ): List<DownloadQueueItem> =
      runnerMutex.withLock {
        val excluded = activeItemIds() + pausedIds + stoppingTokens.keys + drainingJobs.keys
        val runnable = recover(excluded)
        if (!suppressPersist) {
          reconcileQueueRowsLocked(queue.fetchAll(), preserveCachingQueued = false)
          notifyStateChanged()
        }
        runnable
      }

    private fun reconcileQueueRowsLocked(
      rows: List<DownloadQueueItem>,
      preserveCachingQueued: Boolean,
    ) {
      synchronized(stateLock) {
        val runnableIds = HashSet<String>()
        for (row in rows) {
          if (isStopping(row.itemId)) continue
          itemOrder[row.itemId] = row.title
          if (row.seriesId != null) {
            itemSeries[row.itemId] = row.seriesId
          }
          when (row.state) {
            DownloadQueueState.PAUSED -> {
              pausedIds += row.itemId
            }

            DownloadQueueState.QUEUED,
            DownloadQueueState.ACTIVE,
            -> {
              if (row.itemId !in pausedIds) {
                runnableIds += row.itemId
              }
            }

            DownloadQueueState.ERROR -> {}
          }
        }
        queuedIds.retainAll(runnableIds)
        queuedIds.addAll(runnableIds)
      }

      _statuses.update { current ->
        val next = LinkedHashMap(current)
        for (row in rows) {
          if (isStopping(row.itemId)) continue
          val isLiveJob = activeJobs[row.itemId]?.let { !it.isCompleted && !it.isCancelled } == true
          val isDrainingJob = drainingJobs[row.itemId]?.let { !it.isCompleted } == true
          val keepCaching = (preserveCachingQueued || isDrainingJob) && next[row.itemId]?.status == CacheStatus.Caching
          when (row.state) {
            DownloadQueueState.PAUSED,
            DownloadQueueState.ERROR,
            -> {
              next[row.itemId] = row.toCacheState()
            }

            DownloadQueueState.ACTIVE -> {
              if (row.itemId !in pausedIds && !preserveCachingQueued) {
                if (isLiveJob) {
                  next.putIfAbsent(row.itemId, row.toCacheState())
                } else if (!keepCaching) {
                  next.remove(row.itemId)
                }
              }
            }

            DownloadQueueState.QUEUED -> {
              if (row.itemId !in pausedIds && !isLiveJob && !keepCaching) {
                next.remove(row.itemId)
              }
            }
          }
        }
        next
      }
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
      val (queued, started) =
        runnerMutex.withLock {
          suppressPersist = false
          if (stoppingTokens.remove(itemId) != null) {
            nextGeneration(itemId)
          }
          pausedIds.remove(itemId)
          queuedIds += itemId
          synchronized(stateLock) {
            itemOrder[itemId] = title
            batchCompletedOrder.remove(itemId)
            if (seriesId != null) {
              itemSeries[itemId] = seriesId
            }
          }

          val item =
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

          if (serviceStarter()) {
            stoppingReason = DownloadStoppingReason.NONE
            if (!sequential || !hasActiveSequentialJob()) {
              if (activeJobs[itemId]?.isActive != true) {
                publishStatus(itemId, CacheState(CacheStatus.Caching))
              }
            }
            item to true
          } else {
            if (activeJobs[itemId]?.isActive != true) {
              queuedIds.remove(itemId)
              if (_statuses.value[itemId]?.status == CacheStatus.Caching) {
                removeStatus(itemId)
              }
            }
            item to false
          }
        }

      if (started) {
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
      val (queued, started) =
        runnerMutex.withLock {
          val unscheduledBooks =
            books.filterNot { (bookId, _) -> isScheduled(bookId) }
          if (unscheduledBooks.isEmpty()) return@withLock emptyList<DownloadQueueItem>() to false

          suppressPersist = false
          synchronized(stateLock) {
            for ((bookId, bookTitle) in unscheduledBooks) {
              if (stoppingTokens.remove(bookId) != null) {
                nextGeneration(bookId)
              }
              pausedIds.remove(bookId)
              queuedIds += bookId
              itemOrder[bookId] = bookTitle
              itemSeries[bookId] = seriesId
              batchCompletedOrder.remove(bookId)
            }
          }

          val items =
            queue.enqueueSeries(
              seriesId = seriesId,
              seriesTitle = seriesTitle,
              libraryId = libraryId,
              libraryType = libraryType,
              books = unscheduledBooks,
            )

          if (serviceStarter()) {
            stoppingReason = DownloadStoppingReason.NONE
            val firstId = items.firstOrNull()?.itemId
            if (firstId != null && !hasActiveSequentialJob() && activeJobs[firstId]?.isActive != true) {
              publishStatus(firstId, CacheState(CacheStatus.Caching))
            }
            items to true
          } else {
            for ((bookId, _) in unscheduledBooks) {
              if (activeJobs[bookId]?.isActive != true) {
                queuedIds.remove(bookId)
                if (_statuses.value[bookId]?.status == CacheStatus.Caching) {
                  removeStatus(bookId)
                }
              }
            }
            items to false
          }
        }

      if (started) {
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

    private fun hasActiveSequentialJob(): Boolean =
      activeSequentialJobs.any { (id, job) ->
        id !in pausedIds && !isStopping(id) && !job.isCompleted && !job.isCancelled
      }

    private suspend fun dispatchQueuedItems() {
      runnerMutex.withLock {
        if (
          suppressPersist ||
          stoppingReason == DownloadStoppingReason.TIMEOUT ||
          stoppingReason == DownloadStoppingReason.ACCOUNT_RESET
        ) {
          return@withLock
        }
        isDispatching = true
        try {
          stoppingReason = DownloadStoppingReason.NONE
          val rows = queue.fetchAll()
          reconcileQueueRowsLocked(rows, preserveCachingQueued = true)

          var sequentialRunning =
            hasActiveSequentialJob() ||
              rows.any { row ->
                row.sequential &&
                  row.itemId !in pausedIds &&
                  !isStopping(row.itemId) &&
                  activeJobs[row.itemId]?.let { !it.isCompleted && !it.isCancelled } == true
              }

          for (row in rows) {
            if (suppressPersist) break
            val runnable = row.state == DownloadQueueState.QUEUED || row.state == DownloadQueueState.ACTIVE
            if (!runnable) continue
            if (row.itemId in pausedIds) continue
            if (isStopping(row.itemId)) continue
            if (activeJobs[row.itemId]?.let { !it.isCompleted && !it.isCancelled } == true) continue

            val draining = drainingJobs[row.itemId]
            if (draining != null && !draining.isCompleted) {
              if (row.sequential) {
                sequentialRunning = true
              }
              if (drainingDispatchArmed.add(draining)) {
                draining.invokeOnCompletion {
                  drainingDispatchArmed.remove(draining)
                  if (!suppressPersist) {
                    startQueued()
                  }
                }
              }
              continue
            }

            if (row.sequential && sequentialRunning) {
              if (_statuses.value[row.itemId]?.status == CacheStatus.Caching) {
                removeStatus(row.itemId)
              }
              continue
            }

            val generation = nextGeneration(row.itemId)
            val registeredCalls = ConcurrentHashMap.newKeySet<Call>()
            val job =
              scope.launch(start = CoroutineStart.LAZY) {
                runQueueItem(row, generation, registeredCalls)
              }
            if (row.sequential) {
              sequentialRunning = true
              activeSequentialJobs[row.itemId] = job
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
              activeSequentialJobs.remove(row.itemId, job)
              activeJobs.remove(row.itemId, job)
              registeredCalls.forEach { call -> activeCalls.remove(row.itemId, call) }
              registry.settle(row.itemId, job)
              if (!suppressPersist) {
                if (!isDispatching) {
                  settleIdleStateIfStopped()
                }
                notifyStateChanged()
              }
            }
            job.start()
          }
          notifyStateChanged()
        } finally {
          isDispatching = false
          if (!suppressPersist) {
            settleIdleStateIfStopped()
          }
        }
      }
    }

    private fun settleIdleStateIfStopped() {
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
    }

    private suspend fun runQueueItem(
      row: DownloadQueueItem,
      generation: Long,
      registeredCalls: MutableSet<Call>,
    ) {
      val currentJob = coroutineContext[Job]
      var completedNormally = false
      try {
        executeQueueItem(row, generation, registeredCalls)
        completedNormally = true
      } finally {
        if (currentJob != null) {
          activeSequentialJobs.remove(row.itemId, currentJob)
        }
      }

      if (
        row.sequential &&
        completedNormally &&
        !suppressPersist &&
        stoppingReason != DownloadStoppingReason.TIMEOUT &&
        stoppingReason != DownloadStoppingReason.ACCOUNT_RESET
      ) {
        dispatchQueuedItems()
      }
    }

    private suspend fun executeQueueItem(
      row: DownloadQueueItem,
      generation: Long,
      registeredCalls: MutableSet<Call>,
    ) {
      if (!isCurrent(row.itemId, generation)) return

      try {
        val markedActive =
          runnerMutex.withLock {
            if (!isCurrent(row.itemId, generation)) return@withLock false
            queue.updateState(
              itemId = row.itemId,
              state = DownloadQueueState.ACTIVE,
              bytesDone = row.bytesDone,
              bytesTotal = row.bytesTotal,
              attempts = row.attempts,
            )
            true
          }
        if (!markedActive) return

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
            onCall = { call ->
              registeredCalls += call
              registerCall(row.itemId, call)
            },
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
                    val checkpointed =
                      runnerMutex.withLock {
                        if (!isCurrent(row.itemId, generation)) return@withLock false
                        queue.updateState(
                          itemId = row.itemId,
                          state = DownloadQueueState.ACTIVE,
                          bytesDone = latestBytesDone,
                          bytesTotal = latestBytesTotal,
                          attempts = attemptsUsed,
                          updatedAt = now,
                        )
                        true
                      }
                    if (!checkpointed) return@collect
                  }
                }
                if (!isCurrent(row.itemId, generation)) return@collect
                registry.updateStatus(item, state)
                publishStatus(row.itemId, state)
              }

              CacheStatus.Paused -> {
                runnerMutex.withLock {
                  if (!isCurrent(row.itemId, generation)) return@withLock
                  pausedIds += row.itemId
                  queuedIds.remove(row.itemId)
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
              }

              CacheStatus.Completed -> {
                runnerMutex.withLock {
                  if (!isCurrent(row.itemId, generation)) return@withLock
                  queuedIds.remove(row.itemId)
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
              }

              CacheStatus.Error -> {
                runnerMutex.withLock {
                  if (!isCurrent(row.itemId, generation)) return@withLock
                  queuedIds.remove(row.itemId)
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

                  val isOutOfSpace = state.outOfSpace || state.message == manager.outOfSpaceMessage()
                  if (row.sequential && isOutOfSpace) {
                    pauseRemainingSequentialSiblings(row)
                  }
                }
              }

              CacheStatus.Idle -> {
                publishStatus(row.itemId, state)
              }
            }
          }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (ex: Exception) {
        runnerMutex.withLock {
          if (!isCurrent(row.itemId, generation)) return@withLock
          Timber.e(ex, "Unexpected download failure for ${row.itemId}")
          queuedIds.remove(row.itemId)
          val errorState = CacheState(CacheStatus.Error, message = ex.message ?: downloadFailedMessage())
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
    }

    private suspend fun pauseRemainingSequentialSiblings(failedRow: DownloadQueueItem) {
      val remainingSiblings =
        queue
          .fetchAll()
          .filter { candidate ->
            candidate.sequential &&
              candidate.itemId != failedRow.itemId &&
              (failedRow.seriesId == null || candidate.seriesId == failedRow.seriesId) &&
              candidate.state == DownloadQueueState.QUEUED &&
              !isStopping(candidate.itemId)
          }
      for (sibling in remainingSiblings) {
        pausedIds += sibling.itemId
        queuedIds.remove(sibling.itemId)
        queue.pause(sibling.itemId)
        publishStatus(sibling.itemId, sibling.copy(state = DownloadQueueState.PAUSED).toCacheState())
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
        when (val result = mediaProvider.fetchBookFromServer(row.itemId, row.libraryType, preserveLocalFileIds = true)) {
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
            runnerMutex.withLock {
              if (!isCurrent(row.itemId, generation)) return@withLock
              queuedIds.remove(row.itemId)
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
            }
            return null
          }
        }
      }
    }

    suspend fun pause(itemId: String) {
      pauseItems(
        selectTargets = { listOf(itemId) },
        advanceSequential = true,
      )
      syncDetachedNotification()
    }

    suspend fun pauseSeries(seriesId: String) {
      pauseItems(
        selectTargets = {
          val seriesRows = queue.fetchBySeries(seriesId)
          val targetIds =
            (
              seriesRows.map { it.itemId } +
                itemSeries.filterValues { it == seriesId }.keys
            ).distinct()
          targetIds.filter { id ->
            val currentStatus = _statuses.value[id]?.status
            val rowState = seriesRows.find { it.itemId == id }?.state
            currentStatus == CacheStatus.Caching ||
              rowState == DownloadQueueState.QUEUED ||
              rowState == DownloadQueueState.ACTIVE
          }
        },
        advanceSequential = false,
      )
      notifyStateChanged()
      syncDetachedNotification()
    }

    suspend fun pauseAll() {
      pauseItems(
        selectTargets = {
          val rows = queue.fetchAll()
          (
            rows
              .filter { it.state == DownloadQueueState.QUEUED || it.state == DownloadQueueState.ACTIVE }
              .map { it.itemId } +
              _statuses.value.filterValues { it.status == CacheStatus.Caching }.keys +
              activeJobs.keys
          ).distinct()
        },
        advanceSequential = false,
      )
      notifyStateChanged()
      syncDetachedNotification()
    }

    private suspend fun pauseItems(
      selectTargets: suspend () -> List<String>,
      advanceSequential: Boolean,
    ) {
      val targets = mutableListOf<PauseTarget>()
      val jobsToJoin = LinkedHashSet<Job>()
      runnerMutex.withLock {
        val ids = selectTargets().filterNot(::isStopping)
        if (ids.isEmpty()) return@withLock

        for (id in ids) {
          val pauseGen = nextGeneration(id)
          pausedIds += id
          queuedIds.remove(id)

          val current = _statuses.value[id]
          val existingRow = queue.fetchById(id)
          val initialDone = current?.bytesDone?.takeIf { it > 0L } ?: existingRow?.bytesDone ?: 0L
          val initialTotal = current?.bytesTotal?.takeIf { it > 0L } ?: existingRow?.bytesTotal ?: 0L
          val pausedState =
            (current ?: existingRow?.toCacheState() ?: CacheState(CacheStatus.Paused))
              .copy(
                status = CacheStatus.Paused,
                bytesDone = initialDone,
                bytesTotal = initialTotal,
                bytesPerSecond = 0L,
                etaSeconds = null,
              )
          publishStatus(id, pausedState)

          activeCalls.remove(id)?.cancel()
          drainingJobs[id]?.let { jobsToJoin += it }
          val activeJob = activeJobs.remove(id)
          if (activeJob != null) {
            activeSequentialJobs.remove(id, activeJob)
            if (!activeJob.isCompleted) {
              drainingJobs[id] = activeJob
              activeJob.invokeOnCompletion { drainingJobs.remove(id, activeJob) }
            }
            jobsToJoin += activeJob
          } else {
            activeSequentialJobs.remove(id)
          }
          registry.requestPause(id)
          targets += PauseTarget(id, pauseGen, existingRow, initialDone, initialTotal, pausedState)
        }
      }
      if (targets.isEmpty()) return

      val shouldStartRemaining =
        withContext(NonCancellable) {
          jobsToJoin.forEach { it.cancel() }
          jobsToJoin.joinAll()

          runnerMutex.withLock {
            for (target in targets) {
              if (itemGenerations[target.id] != target.generation || target.id !in pausedIds || isStopping(target.id)) {
                continue
              }

              val latestRow = queue.fetchById(target.id) ?: target.existingRow
              val finalDone = maxOf(target.initialDone, latestRow?.bytesDone ?: 0L)
              val finalTotal = target.initialTotal.takeIf { it > 0L } ?: latestRow?.bytesTotal ?: 0L
              if (latestRow != null && finalTotal > 0L) {
                queue.updateState(
                  itemId = target.id,
                  state = latestRow.state,
                  bytesDone = finalDone,
                  bytesTotal = finalTotal,
                  attempts = latestRow.attempts,
                  lastError = latestRow.lastError,
                )
              }
              queue.pause(target.id)

              val finalFraction =
                if (finalTotal > 0L) {
                  (finalDone.toDouble() / finalTotal.toDouble()).coerceIn(0.0, 1.0)
                } else {
                  target.pausedState.progress
                }
              publishStatus(
                target.id,
                target.pausedState.copy(
                  progress = finalFraction,
                  bytesDone = finalDone,
                  bytesTotal = finalTotal,
                ),
              )
            }

            if (
              advanceSequential &&
              !suppressPersist &&
              stoppingReason != DownloadStoppingReason.TIMEOUT &&
              stoppingReason != DownloadStoppingReason.ACCOUNT_RESET
            ) {
              val hasRunnableRemaining =
                queue.fetchAll().any { row ->
                  (row.state == DownloadQueueState.QUEUED || row.state == DownloadQueueState.ACTIVE) &&
                    row.itemId !in pausedIds &&
                    !isStopping(row.itemId)
                }
              hasRunnableRemaining && serviceStarter()
            } else {
              false
            }
          }
        }

      if (shouldStartRemaining) {
        startQueued()
      }
    }

    suspend fun resume(itemId: String) {
      val started =
        runnerMutex.withLock {
          if (isStopping(itemId)) return@withLock null
          val existingRow = queue.fetchById(itemId)
          val current = _statuses.value[itemId]

          pausedIds.remove(itemId)
          queuedIds += itemId

          if (!serviceStarter()) {
            pausedIds += itemId
            queuedIds.remove(itemId)
            queue.pause(itemId)
            val pausedState =
              (current ?: existingRow?.toCacheState() ?: CacheState(CacheStatus.Paused))
                .copy(status = CacheStatus.Paused, bytesPerSecond = 0L, etaSeconds = null)
            publishStatus(itemId, pausedState)
            false
          } else {
            suppressPersist = false
            stoppingReason = DownloadStoppingReason.NONE
            registry.requestResume(itemId)
            queue.resume(itemId)

            if (existingRow?.sequential == true && hasActiveSequentialJob()) {
              removeStatus(itemId)
            } else {
              val resumedState =
                (current ?: existingRow?.toCacheState() ?: CacheState(CacheStatus.Caching)).copy(
                  status = CacheStatus.Caching,
                  message = null,
                )
              publishStatus(itemId, resumedState)
            }
            true
          }
        } ?: return

      if (started) {
        startQueued()
      } else {
        syncDetachedNotification()
      }
    }

    suspend fun resumeSeries(seriesId: String) {
      val started =
        runnerMutex.withLock {
          val pausedSeriesRows = queue.fetchBySeries(seriesId).filter { it.state == DownloadQueueState.PAUSED }
          val ids =
            (
              pausedSeriesRows.map { it.itemId } +
                itemSeries.filterValues { it == seriesId }.keys.filter { it in pausedIds }
            ).distinct()
              .filterNot(::isStopping)
          if (ids.isEmpty()) return@withLock null

          ids.forEach { id ->
            pausedIds.remove(id)
            queuedIds += id
          }

          if (!serviceStarter()) {
            for (id in ids) {
              pausedIds += id
              queuedIds.remove(id)
              val row = pausedSeriesRows.find { it.itemId == id }
              val prev = _statuses.value[id] ?: row?.toCacheState() ?: CacheState(CacheStatus.Paused)
              publishStatus(id, prev.copy(status = CacheStatus.Paused, bytesPerSecond = 0L, etaSeconds = null))
            }
            false
          } else {
            suppressPersist = false
            stoppingReason = DownloadStoppingReason.NONE
            ids.forEach { id ->
              registry.requestResume(id)
            }
            queue.resumeSeries(seriesId)

            val firstId = ids.firstOrNull()
            val shouldPublishFirst = firstId != null && !hasActiveSequentialJob()
            for (id in ids) {
              if (shouldPublishFirst && id == firstId) {
                val prev =
                  _statuses.value[id]
                    ?: pausedSeriesRows.find { it.itemId == id }?.toCacheState()
                    ?: CacheState(CacheStatus.Caching)
                publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
              } else {
                removeStatus(id)
              }
            }
            true
          }
        } ?: return

      if (started) {
        startQueued()
      } else {
        syncDetachedNotification()
      }
    }

    suspend fun resumeAll() {
      val started =
        runnerMutex.withLock {
          val pausedRows = queue.fetchAll().filter { it.state == DownloadQueueState.PAUSED }
          val ids =
            (
              pausedRows.map { it.itemId } +
                pausedIds.toList() +
                _statuses.value.filterValues { it.status == CacheStatus.Paused }.keys
            ).distinct()
              .filterNot(::isStopping)
          if (ids.isEmpty()) return@withLock null

          ids.forEach { id ->
            pausedIds.remove(id)
            queuedIds += id
          }

          if (!serviceStarter()) {
            for (id in ids) {
              pausedIds += id
              queuedIds.remove(id)
              val row = pausedRows.find { it.itemId == id }
              val prev = _statuses.value[id] ?: row?.toCacheState() ?: CacheState(CacheStatus.Paused)
              publishStatus(id, prev.copy(status = CacheStatus.Paused, bytesPerSecond = 0L, etaSeconds = null))
            }
            false
          } else {
            suppressPersist = false
            stoppingReason = DownloadStoppingReason.NONE
            ids.forEach { id ->
              registry.requestResume(id)
            }
            queue.resumeAll()

            var sequentialPublished = hasActiveSequentialJob()
            for (id in ids) {
              val row = pausedRows.find { it.itemId == id }
              val isSeq = row?.sequential == true
              if (!isSeq || !sequentialPublished) {
                if (isSeq) sequentialPublished = true
                val prev = _statuses.value[id] ?: row?.toCacheState() ?: CacheState(CacheStatus.Caching)
                publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
              } else {
                removeStatus(id)
              }
            }
            true
          }
        } ?: return

      if (started) {
        startQueued()
      } else {
        syncDetachedNotification()
      }
    }

    suspend fun retry(itemId: String) {
      val started =
        runnerMutex.withLock {
          if (isStopping(itemId)) return@withLock null
          val existingRow = queue.fetchById(itemId)
          val current = _statuses.value[itemId]
          val wasPaused = pausedIds.remove(itemId)
          queuedIds += itemId

          if (!serviceStarter()) {
            if (activeJobs[itemId]?.isActive != true) {
              queuedIds.remove(itemId)
            }
            if (wasPaused) {
              pausedIds += itemId
            }
            val errorState =
              current?.takeIf { it.status == CacheStatus.Error }
                ?: existingRow?.takeIf { it.state == DownloadQueueState.ERROR }?.toCacheState()
            if (errorState != null) {
              publishStatus(itemId, errorState)
            }
            false
          } else {
            suppressPersist = false
            stoppingReason = DownloadStoppingReason.NONE
            queue.retry(itemId)
            if (existingRow?.sequential == true && hasActiveSequentialJob()) {
              removeStatus(itemId)
            } else {
              val prev = current ?: existingRow?.toCacheState() ?: CacheState(CacheStatus.Caching)
              publishStatus(itemId, prev.copy(status = CacheStatus.Caching, message = null))
            }
            true
          }
        } ?: return

      if (started) {
        startQueued()
      } else {
        syncDetachedNotification()
      }
    }

    suspend fun retryErrors() {
      val started =
        runnerMutex.withLock {
          val errorRows = queue.fetchAll().filter { it.state == DownloadQueueState.ERROR }
          val ids =
            (
              errorRows.map { it.itemId } +
                _statuses.value.filterValues { it.status == CacheStatus.Error }.keys
            ).distinct()
              .filterNot(::isStopping)
          if (ids.isEmpty()) return@withLock null

          val removedFromPaused = ids.filter { pausedIds.remove(it) }
          ids.forEach { queuedIds += it }

          if (!serviceStarter()) {
            for (id in ids) {
              if (activeJobs[id]?.isActive != true) {
                queuedIds.remove(id)
              }
            }
            pausedIds.addAll(removedFromPaused)
            for (id in ids) {
              val row = errorRows.find { it.itemId == id }
              val errorState =
                _statuses.value[id]?.takeIf { it.status == CacheStatus.Error }
                  ?: row?.toCacheState()
              if (errorState != null) {
                publishStatus(id, errorState)
              }
            }
            false
          } else {
            suppressPersist = false
            stoppingReason = DownloadStoppingReason.NONE
            for (id in ids) {
              queue.retry(id)
            }
            var sequentialPublished = hasActiveSequentialJob()
            for (id in ids) {
              val row = errorRows.find { it.itemId == id }
              val isSeq = row?.sequential == true
              if (!isSeq || !sequentialPublished) {
                if (isSeq) sequentialPublished = true
                val prev = _statuses.value[id] ?: row?.toCacheState() ?: CacheState(CacheStatus.Caching)
                publishStatus(id, prev.copy(status = CacheStatus.Caching, message = null))
              } else {
                removeStatus(id)
              }
            }
            true
          }
        } ?: return

      if (started) {
        startQueued()
      } else {
        syncDetachedNotification()
      }
    }

    suspend fun stop(itemId: String) {
      stopItems(
        selectTargets = { listOf(itemId) },
        onRegistryStop = { registry.requestStop(itemId) },
      )
    }

    suspend fun stopSeries(seriesId: String) {
      stopItems(
        selectTargets = {
          val rows = queue.fetchBySeries(seriesId)
          (
            rows.map { it.itemId } +
              itemSeries.filterValues { it == seriesId }.keys
          ).distinct()
        },
        onRegistryStop = { registry.requestStopSeries(seriesId) },
      )
    }

    suspend fun stopAll() {
      stopItems(
        selectTargets = {
          (
            queue.fetchAll().map { it.itemId } +
              activeJobs.keys +
              _statuses.value.keys +
              pausedIds +
              queuedIds
          ).distinct()
        },
        onRegistryStop = { registry.drainAll() },
      )
    }

    private suspend fun stopItems(
      selectTargets: suspend () -> List<String>,
      onRegistryStop: () -> Unit,
    ) {
      val ids: List<String>
      val stopGenerations = LinkedHashMap<String, Long>()
      val jobsToJoin = LinkedHashSet<Job>()
      runnerMutex.withLock {
        try {
          ids = selectTargets()
          for (id in ids) {
            val gen = nextGeneration(id)
            stopGenerations[id] = gen
            addStoppingToken(id, gen)
            pausedIds.remove(id)
            queuedIds.remove(id)
            activeCalls.remove(id)?.cancel()
            drainingJobs[id]?.let { jobsToJoin += it }
            val activeJob = activeJobs.remove(id)
            if (activeJob != null) {
              activeSequentialJobs.remove(id, activeJob)
              if (!activeJob.isCompleted) {
                drainingJobs[id] = activeJob
                activeJob.invokeOnCompletion { drainingJobs.remove(id, activeJob) }
              }
              jobsToJoin += activeJob
            } else {
              activeSequentialJobs.remove(id)
            }
          }
          onRegistryStop()
        } catch (ex: Throwable) {
          for ((id, gen) in stopGenerations) {
            removeStoppingToken(id, gen)
          }
          throw ex
        }
      }

      withContext(NonCancellable) {
        try {
          jobsToJoin.forEach { it.cancel() }
          jobsToJoin.joinAll()

          runnerMutex.withLock {
            val matchingIds = ids.filter { itemGenerations[it] == stopGenerations[it] }
            for (id in matchingIds) {
              manager.removePartialFiles(id)
              queue.stop(id)
            }
            synchronized(stateLock) {
              for (id in matchingIds) {
                itemOrder.remove(id)
                itemSeries.remove(id)
                batchCompletedOrder.remove(id)
              }
            }
            for (id in matchingIds) {
              itemDetails.remove(id)
            }
            _statuses.update { current ->
              LinkedHashMap(current).apply { matchingIds.forEach(::remove) }
            }
            for ((id, gen) in stopGenerations) {
              removeStoppingToken(id, gen)
            }
            for (id in matchingIds) {
              progressBus.emit(id, CacheState(CacheStatus.Idle))
            }
            notifyStateChanged()
          }
        } finally {
          for ((id, gen) in stopGenerations) {
            removeStoppingToken(id, gen)
          }
        }
        syncDetachedNotification()
      }
    }

    suspend fun remove(itemId: String) {
      stop(itemId)
      manager.dropCache(itemId)
    }

    suspend fun removeSeries(seriesId: String) = removeSeries(seriesId = seriesId, bookIds = emptyList())

    suspend fun removeSeries(
      seriesId: String,
      bookIds: List<String>,
    ) {
      val rows = queue.fetchBySeries(seriesId)
      val downloadedIds = downloadedSeriesBookIds(seriesId, rows)
      val ids =
        (
          bookIds +
            rows.map { it.itemId } +
            itemSeries.filterValues { it == seriesId }.keys +
            downloadedIds
        ).map { it.trim() }
          .filter { it.isNotEmpty() }
          .distinct()

      stopSeries(seriesId)
      for (id in ids) {
        if (activeJobs.containsKey(id) || _statuses.value.containsKey(id) || id in queuedIds || id in pausedIds) {
          stop(id)
        }
        manager.dropCache(id)
      }
    }

    private suspend fun downloadedSeriesBookIds(
      seriesId: String,
      queuedRows: List<DownloadQueueItem>,
    ): List<String> {
      val cachedLibraries =
        (localCacheRepository.fetchLibraries() as? OperationResult.Success)
          ?.data
          .orEmpty()
          .map { it.id }
      val candidateLibraryIds =
        (queuedRows.mapNotNull { it.libraryId } + cachedLibraries)
          .filter { it.isNotBlank() }
          .distinct()
          .ifEmpty { listOf("") }

      val result = LinkedHashSet<String>()
      for (libraryId in candidateLibraryIds) {
        val books =
          (localCacheRepository.fetchSeriesItems(libraryId, seriesId, includeFinished = true) as? OperationResult.Success)
            ?.data
            .orEmpty()
        books.mapTo(result) { it.id }
      }
      return result.toList()
    }

    suspend fun stopAllAndJoin(suppressPersist: Boolean) {
      val jobs: List<Job>
      runnerMutex.withLock {
        this.suppressPersist = suppressPersist
        stoppingReason =
          if (suppressPersist) {
            DownloadStoppingReason.ACCOUNT_RESET
          } else {
            DownloadStoppingReason.NONE
          }

        val allIds =
          (
            activeJobs.keys +
              drainingJobs.keys +
              stoppingTokens.keys +
              activeCalls.keys +
              _statuses.value.keys +
              queuedIds
          ).distinct()
        allIds.forEach { nextGeneration(it) }

        val calls = activeCalls.values.toList()
        activeCalls.clear()
        calls.forEach { it.cancel() }

        jobs = (activeJobs.values + drainingJobs.values).distinct()
        activeJobs.clear()
        activeSequentialJobs.clear()
        queuedIds.clear()
        registry.drainAll()
      }
      jobs.forEach { it.cancel() }
      jobs.joinAll()
    }

    suspend fun clear() {
      val previousIds: List<String>
      runnerMutex.withLock {
        pausedIds.clear()
        queuedIds.clear()
        stoppingTokens.clear()
        drainingJobs.clear()
        drainingDispatchArmed.clear()
        activeSequentialJobs.clear()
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
        previousIds = _statuses.value.keys.toList()
        _statuses.value = emptyMap()
        suppressPersist = false
      }
      previousIds.forEach { id -> progressBus.emit(id, CacheState(CacheStatus.Idle)) }
      progressBus.clear()
      notificationService.cancel()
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
          syncDetachedNotification()
        }
      }
    }

    fun handleForegroundStartDenied(): Job =
      scope.launch {
        withContext(NonCancellable) {
          pauseAll()
          syncDetachedNotification()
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
          syncDetachedNotification()
        }
      }
    }

    private fun syncDetachedNotification() {
      if (isTransferring()) return
      if (hasNotificationWork()) {
        notificationService.updateCachingNotification(notificationItems(), force = true)
      } else {
        notificationService.cancel()
      }
    }

    private fun isStopping(itemId: String): Boolean = stoppingTokens.containsKey(itemId)

    private fun addStoppingToken(
      itemId: String,
      token: Long,
    ) {
      stoppingTokens.compute(itemId) { _, existing -> (existing ?: emptySet()) + token }
    }

    private fun removeStoppingToken(
      itemId: String,
      token: Long,
    ) {
      stoppingTokens.compute(itemId) { _, existing ->
        val next = existing.orEmpty() - token
        next.ifEmpty { null }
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
    ): Boolean = !suppressPersist && itemId !in pausedIds && !isStopping(itemId) && itemGenerations[itemId] == generation

    private data class PauseTarget(
      val id: String,
      val generation: Long,
      val existingRow: DownloadQueueItem?,
      val initialDone: Long,
      val initialTotal: Long,
      val pausedState: CacheState,
    )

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

    private fun downloadFailedMessage(): String =
      runCatching { context.getString(R.string.download_state_error) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "Download failed"

    internal fun formatOperationError(error: OperationError): String =
      when (error) {
        is OperationError.HttpError -> {
          runCatching { context.getString(R.string.download_error_http, error.code) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Server error (${error.code})"
        }

        else -> {
          runCatching { error.makeText(context) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: when (error) {
              OperationError.NetworkError -> "Network error"
              OperationError.Unauthorized -> "Unauthorized"
              OperationError.NotFoundError -> "Book not found"
              else -> downloadFailedMessage()
            }
        }
      }

    companion object {
      private const val CHECKPOINT_INTERVAL_MS = 1_000L
    }
  }
