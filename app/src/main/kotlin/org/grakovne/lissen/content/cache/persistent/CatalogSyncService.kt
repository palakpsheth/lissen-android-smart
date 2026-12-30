package org.grakovne.lissen.content.cache.persistent

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogSyncService
  private constructor(
    private val mediaProvider: LissenMediaProvider,
    private val catalogRepository: CatalogRepository,
    private val libraryPreferences: LibraryPreferences,
    private val networkService: NetworkService,
    private val sessionPreferences: SessionPreferences,
    private val pendingActionRepository: PendingActionRepository,
    private val refreshScope: RefreshScope,
    private val localCacheRepository: LocalCacheRepository?,
    private val outboxGate: OutboxGate,
  ) : RunningComponent {
    @Inject
    constructor(
      mediaProvider: LissenMediaProvider,
      catalogRepository: CatalogRepository,
      libraryPreferences: LibraryPreferences,
      networkService: NetworkService,
      sessionPreferences: SessionPreferences,
      pendingActionRepository: PendingActionRepository,
      refreshScope: RefreshScope,
      outboxGate: OutboxGate,
      localCacheRepository: LocalCacheRepository,
    ) : this(
      mediaProvider,
      catalogRepository,
      libraryPreferences,
      networkService,
      sessionPreferences,
      pendingActionRepository,
      refreshScope,
      localCacheRepository,
      outboxGate,
    )

    constructor(
      mediaProvider: LissenMediaProvider,
      catalogRepository: CatalogRepository,
      libraryPreferences: LibraryPreferences,
      networkService: NetworkService,
      sessionPreferences: SessionPreferences,
      pendingActionRepository: PendingActionRepository,
      refreshScope: RefreshScope,
      outboxGate: OutboxGate,
    ) : this(
      mediaProvider,
      catalogRepository,
      libraryPreferences,
      networkService,
      sessionPreferences,
      pendingActionRepository,
      refreshScope,
      null,
      outboxGate,
    )

    constructor(
      mediaProvider: LissenMediaProvider,
      catalogRepository: CatalogRepository,
      libraryPreferences: LibraryPreferences,
      networkService: NetworkService,
      sessionPreferences: SessionPreferences,
      pendingActionRepository: PendingActionRepository,
      refreshScope: RefreshScope,
    ) : this(
      mediaProvider,
      catalogRepository,
      libraryPreferences,
      networkService,
      sessionPreferences,
      pendingActionRepository,
      refreshScope,
      null,
      OutboxGate(),
    )

    private val syncMutex = Mutex()
    private val commitMutex = Mutex()
    private val jobLock = Any()
    private var currentJob: Job? = null
    private var currentJobForced: Boolean = false
    private val sessionGeneration = AtomicLong(0L)

    private val _catalogUpdated =
      MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )
    val catalogUpdated: SharedFlow<String> = _catalogUpdated.asSharedFlow()

    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Background catalog sync failed")
          },
      )

    internal var nowProvider: () -> Long = System::currentTimeMillis

    override fun onCreate() {
      scope.launch {
        var activeLibraryId: String? = null
        combine(
          networkService.networkAvailable,
          sessionPreferences.authenticatedFlow,
          libraryPreferences.forceCacheFlow,
          libraryPreferences.preferredLibraryIdFlow,
        ) { online, authed, forceCache, libraryId ->
          val trimmedId = libraryId?.takeIf { it.isNotBlank() }
          if (online && authed && !forceCache) trimmedId else null
        }.distinctUntilChanged()
          .collectLatest { readyLibraryId ->
            if (readyLibraryId != null) {
              if (activeLibraryId != null && activeLibraryId != readyLibraryId) {
                cancel()
              }
              activeLibraryId = readyLibraryId
              delay(CATALOG_SYNC_START_DELAY_MS)
              requestSync(force = false)
            } else {
              activeLibraryId = null
              cancel()
            }
          }
      }
    }

    fun requestSync(
      force: Boolean = false,
      maxAgeMs: Long = CATALOG_STALE_MS,
    ) {
      synchronized(jobLock) {
        val existingJob = currentJob?.takeIf { it.isActive }
        if (existingJob != null && !force) return
        existingJob?.cancel()
        currentJobForced = force
        val launched =
          scope.launch {
            try {
              existingJob?.join()
              syncOnceInternal(force = force, maxAgeMs = maxAgeMs)
            } finally {
              synchronized(jobLock) {
                if (currentJob === coroutineContext[Job]) {
                  currentJob = null
                  currentJobForced = false
                }
              }
            }
          }
        currentJob = launched
      }
    }

    suspend fun syncOnce(
      force: Boolean = false,
      maxAgeMs: Long = CATALOG_STALE_MS,
    ): Boolean {
      if (force) {
        val callerJob = currentCoroutineContext()[Job]
        val nonForcedJob =
          synchronized(jobLock) {
            currentJob
              ?.takeIf { it.isActive && !currentJobForced && it !== callerJob }
              ?.also {
                currentJob = null
                currentJobForced = false
              }
          }
        nonForcedJob?.cancelAndJoin()
      }
      return syncOnceInternal(force = force, maxAgeMs = maxAgeMs)
    }

    private suspend fun syncOnceInternal(
      force: Boolean = false,
      maxAgeMs: Long = CATALOG_STALE_MS,
    ): Boolean =
      syncMutex.withLock {
        val library = libraryPreferences.getPreferredLibrary() ?: return@withLock false
        if (library.type != LibraryType.LIBRARY || libraryPreferences.getPreferredLibraryType() != LibraryType.LIBRARY) {
          return@withLock false
        }
        if (libraryPreferences.isForceCache()) {
          return@withLock false
        }
        if (!isAuthenticated()) {
          return@withLock false
        }

        val startNow = nowProvider()
        if (!force) {
          val lastSynced = catalogRepository.lastSyncedAt(library.id)
          if (lastSynced != null && (startNow - lastSynced) < maxAgeMs) {
            return@withLock false
          }
        }

        val syncGeneration = sessionGeneration.get()
        val outboxGeneration = outboxGate.generation()

        val fetched =
          if (force) {
            refreshScope.revalidating { fetchCatalogSnapshot(library.id, syncGeneration, outboxGeneration) }
          } else {
            fetchCatalogSnapshot(library.id, syncGeneration, outboxGeneration)
          } ?: return@withLock false

        currentCoroutineContext().ensureActive()

        val committed =
          commitMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (
              sessionGeneration.get() != syncGeneration ||
              outboxGate.generation() != outboxGeneration ||
              !isAuthenticated() ||
              libraryPreferences.isForceCache()
            ) {
              return@withLock false
            }

            val activeLibrary = libraryPreferences.getPreferredLibrary()
            if (activeLibrary == null || activeLibrary.id != library.id || activeLibrary.type != LibraryType.LIBRARY) {
              return@withLock false
            }

            val result =
              outboxGate.withDbLockIfGeneration(outboxGeneration) {
                if (sessionGeneration.get() != syncGeneration) {
                  return@withDbLockIfGeneration false
                }
                val commitNow = nowProvider()
                val pendingIds = localCacheRepository?.fetchPendingSyncBookIds() ?: pendingActionRepository.pendingBookIds()
                catalogRepository.replaceCatalog(
                  libraryId = library.id,
                  items = fetched.items,
                  collapsedSeriesItems = fetched.collapsedSeries,
                  now = commitNow,
                )
                catalogRepository.applyRemoteProgress(
                  libraryId = library.id,
                  progress = fetched.progress,
                  pendingBookIds = pendingIds,
                  fetchStartedAt = fetched.fetchStartedAt,
                )
                true
              }
            result == true
          }
        if (committed) {
          _catalogUpdated.tryEmit(library.id)
        }
        committed
      }

    suspend fun cancel() {
      sessionGeneration.incrementAndGet()
      val jobToCancel =
        synchronized(jobLock) {
          currentJobForced = false
          currentJob.also { currentJob = null }
        }
      jobToCancel?.cancelAndJoin()
      commitMutex.withLock { }
    }

    suspend fun cancelAndJoin() = cancel()

    private suspend fun isAuthenticated(): Boolean = sessionPreferences.authenticatedFlow.firstOrNull() == true

    private suspend fun fetchCatalogSnapshot(
      libraryId: String,
      syncGeneration: Long,
      outboxGeneration: Long,
    ): FetchedCatalogSnapshot? {
      val collapsedResult = mediaProvider.fetchAllLibrarySeriesCollapsed(libraryId)
      if (collapsedResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != syncGeneration || outboxGate.generation() != outboxGeneration) return null

      val itemsResult = mediaProvider.fetchAllLibraryItems(libraryId)
      if (itemsResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != syncGeneration || outboxGate.generation() != outboxGeneration) return null

      val fetchStartedAt = nowProvider()
      val progressResult = mediaProvider.fetchMediaProgress()
      if (progressResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != syncGeneration || outboxGate.generation() != outboxGeneration) return null

      return FetchedCatalogSnapshot(
        collapsedSeries = collapsedResult.data.items,
        items = itemsResult.data.items,
        progress = progressResult.data,
        fetchStartedAt = fetchStartedAt,
      )
    }

    private data class FetchedCatalogSnapshot(
      val collapsedSeries: List<LibraryItem>,
      val items: List<LibraryItem>,
      val progress: List<BookProgress>,
      val fetchStartedAt: Long,
    )

    companion object {
      const val CATALOG_STALE_MS = 6L * 60L * 60L * 1000L
      const val FOREGROUND_SYNC_STALE_MS = 15L * 60L * 1000L
      internal const val CATALOG_SYNC_START_DELAY_MS = 2_000L
    }
  }
