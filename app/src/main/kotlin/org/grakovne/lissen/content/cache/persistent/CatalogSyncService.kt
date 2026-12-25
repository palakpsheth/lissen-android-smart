package org.grakovne.lissen.content.cache.persistent

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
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
  @Inject
  constructor(
    private val mediaProvider: LissenMediaProvider,
    private val catalogRepository: CatalogRepository,
    private val libraryPreferences: LibraryPreferences,
    private val networkService: NetworkService,
    private val sessionPreferences: SessionPreferences,
    private val pendingActionRepository: PendingActionRepository,
    private val refreshScope: RefreshScope,
  ) : RunningComponent {
    private val syncMutex = Mutex()
    private val commitMutex = Mutex()
    private val jobLock = Any()
    private var currentJob: Job? = null
    private val sessionGeneration = AtomicLong(0L)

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
        combine(
          networkService.networkAvailable,
          sessionPreferences.authenticatedFlow,
          libraryPreferences.forceCacheFlow,
        ) { online, authed, forceCache ->
          online && authed && !forceCache
        }.distinctUntilChanged()
          .collectLatest { ready ->
            if (ready) {
              delay(CATALOG_SYNC_START_DELAY_MS)
              requestSync(force = false)
            } else {
              cancel()
            }
          }
      }
    }

    fun requestSync(force: Boolean = false) {
      synchronized(jobLock) {
        if (currentJob?.isActive == true) return
        val launched =
          scope.launch {
            try {
              syncOnce(force = force)
            } finally {
              synchronized(jobLock) {
                if (currentJob === coroutineContext[Job]) {
                  currentJob = null
                }
              }
            }
          }
        currentJob = launched
      }
    }

    suspend fun syncOnce(force: Boolean = false): Boolean =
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
          if (lastSynced != null && (startNow - lastSynced) < CATALOG_STALE_MS) {
            return@withLock false
          }
        }

        val generation = sessionGeneration.get()

        val fetched =
          if (force) {
            refreshScope.revalidating { fetchCatalogSnapshot(library.id, generation) }
          } else {
            fetchCatalogSnapshot(library.id, generation)
          } ?: return@withLock false

        commitMutex.withLock {
          if (
            sessionGeneration.get() != generation ||
            !isAuthenticated() ||
            libraryPreferences.isForceCache()
          ) {
            return@withLock false
          }

          val activeLibrary = libraryPreferences.getPreferredLibrary()
          if (activeLibrary == null || activeLibrary.id != library.id || activeLibrary.type != LibraryType.LIBRARY) {
            return@withLock false
          }

          val commitNow = nowProvider()
          val pendingIds = pendingActionRepository.pendingBookIds()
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
          )
          catalogRepository.markSynced(library.id, commitNow)
          true
        }
      }

    suspend fun cancel() {
      sessionGeneration.incrementAndGet()
      val jobToCancel =
        synchronized(jobLock) {
          currentJob.also { currentJob = null }
        }
      jobToCancel?.cancelAndJoin()
      commitMutex.withLock { }
    }

    suspend fun cancelAndJoin() = cancel()

    private suspend fun isAuthenticated(): Boolean = sessionPreferences.authenticatedFlow.firstOrNull() == true

    private suspend fun fetchCatalogSnapshot(
      libraryId: String,
      generation: Long,
    ): FetchedCatalogSnapshot? {
      val collapsedResult = mediaProvider.fetchAllLibrarySeriesCollapsed(libraryId)
      if (collapsedResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != generation) return null

      val itemsResult = mediaProvider.fetchAllLibraryItems(libraryId)
      if (itemsResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != generation) return null

      val progressResult = mediaProvider.fetchMediaProgress()
      if (progressResult !is OperationResult.Success) return null
      if (sessionGeneration.get() != generation) return null

      return FetchedCatalogSnapshot(
        collapsedSeries = collapsedResult.data.items,
        items = itemsResult.data.items,
        progress = progressResult.data,
      )
    }

    private data class FetchedCatalogSnapshot(
      val collapsedSeries: List<LibraryItem>,
      val items: List<LibraryItem>,
      val progress: List<BookProgress>,
    )

    companion object {
      internal const val CATALOG_STALE_MS = 6L * 60L * 60L * 1000L
      internal const val CATALOG_SYNC_START_DELAY_MS = 2_000L
    }
  }
