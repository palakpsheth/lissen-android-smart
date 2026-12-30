package org.grakovne.lissen.content.outbox

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.withTransaction
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.content.cache.persistent.CatalogSyncService
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.ContentCachingNotificationService
import org.grakovne.lissen.content.cache.persistent.ContentCachingService
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.temporary.CachedCoverProvider
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

interface AccountDataResetter {
  fun resetAsync(): Job

  suspend fun reset()
}

@Singleton
@OptIn(UnstableApi::class)
class AccountDataResetterImpl
  internal constructor(
    private val outboxGate: OutboxGate,
    private val playbackSynchronizationService: PlaybackSynchronizationService,
    private val pendingActionProcessor: PendingActionProcessor,
    private val catalogSyncServiceProvider: Provider<CatalogSyncService>,
    private val downloadCoordinator: DownloadCoordinator,
    private val database: LocalCacheStorage,
    private val pendingActions: PendingActionRepository,
    private val downloadQueue: DownloadQueueRepository,
    private val catalogRepository: CatalogRepository,
    private val localCache: LocalCacheRepository,
    private val bookmarks: CachedBookmarkRepository,
    private val conditionalCache: ConditionalCache,
    private val apiHttpCache: ApiHttpCache,
    private val contentCachingManager: ContentCachingManager,
    private val contentCachingNotificationService: ContentCachingNotificationService,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val cachedFinishedMarkProvider: CachedFinishedMarkProvider,
    private val context: Context,
    private val cachedLibraries: CachedLibraryRepository? = null,
    private val playbackPreferences: PlaybackPreferences? = null,
    private val mediaCacheProvider: Provider<Cache>? = null,
    private val mediaRepositoryProvider: Provider<MediaRepository>? = null,
    private val exoPlayerProvider: Provider<ExoPlayer>? = null,
    private val cachedCoverProvider: CachedCoverProvider? = null,
  ) : AccountDataResetter {
    @Inject
    constructor(
      outboxGate: OutboxGate,
      playbackSynchronizationService: PlaybackSynchronizationService,
      pendingActionProcessor: PendingActionProcessor,
      catalogSyncServiceProvider: Provider<CatalogSyncService>,
      downloadCoordinator: DownloadCoordinator,
      database: LocalCacheStorage,
      pendingActions: PendingActionRepository,
      downloadQueue: DownloadQueueRepository,
      catalogRepository: CatalogRepository,
      localCache: LocalCacheRepository,
      bookmarks: CachedBookmarkRepository,
      conditionalCache: ConditionalCache,
      apiHttpCache: ApiHttpCache,
      contentCachingManager: ContentCachingManager,
      contentCachingNotificationService: ContentCachingNotificationService,
      progressChangeNotifier: ProgressChangeNotifier,
      cachedFinishedMarkProvider: CachedFinishedMarkProvider,
      cachedLibraries: CachedLibraryRepository,
      playbackPreferences: PlaybackPreferences,
      mediaCacheProvider: Provider<Cache>,
      mediaRepositoryProvider: Provider<MediaRepository>,
      exoPlayerProvider: Provider<ExoPlayer>,
      cachedCoverProvider: CachedCoverProvider,
      @ApplicationContext context: Context,
    ) : this(
      outboxGate,
      playbackSynchronizationService,
      pendingActionProcessor,
      catalogSyncServiceProvider,
      downloadCoordinator,
      database,
      pendingActions,
      downloadQueue,
      catalogRepository,
      localCache,
      bookmarks,
      conditionalCache,
      apiHttpCache,
      contentCachingManager,
      contentCachingNotificationService,
      progressChangeNotifier,
      cachedFinishedMarkProvider,
      context,
      cachedLibraries,
      playbackPreferences,
      mediaCacheProvider,
      mediaRepositoryProvider,
      exoPlayerProvider,
      cachedCoverProvider,
    )

    private val resetMutex = Mutex()
    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Account data reset failed")
          },
      )

    override fun resetAsync(): Job =
      scope.launch {
        reset()
      }

    override suspend fun reset() {
      resetMutex.withLock {
        outboxGate.nextGeneration()

        withContext(Dispatchers.Main.immediate) {
          playbackSynchronizationService.cancelSynchronization()
          mediaRepositoryProvider?.get()?.clearPlayingBook()
          exoPlayerProvider?.get()?.let { player ->
            player.stop()
            player.clearMediaItems()
          }
        }
        pendingActionProcessor.cancelDrain()
        cachedFinishedMarkProvider.cancelPendingAndReset()
        catalogSyncServiceProvider.get().cancelAndJoin()
        downloadCoordinator.stopAllAndJoin(suppressPersist = true)

        playbackPreferences?.clearPlayingItems()
        contentCachingManager.removeAllPartialFiles()
        val cacheEviction =
          runCatching {
            val mediaCache = mediaCacheProvider?.get()
            mediaCache?.keys?.toList()?.forEach { key ->
              val _ = runCatching { mediaCache.removeResource(key) }
            }
          }
        cacheEviction.exceptionOrNull()?.let { ex ->
          Timber.w(ex, "Unable to clear media playback cache during account reset")
        }
        runCatching { cachedCoverProvider?.clearCache() }
          .exceptionOrNull()
          ?.let { ex -> Timber.w(ex, "Unable to clear cover short-term cache during account reset") }

        outboxGate.withDbLock {
          database.withTransaction {
            outboxGate.withHeldLockInCurrentJob {
              downloadQueue.clearAll()
              catalogRepository.clearAll()
              if (cachedLibraries != null) {
                cachedLibraries.cacheLibraries(emptyList())
              } else {
                localCache.updateLibraries(emptyList())
              }
              pendingActions.dropAll()
              bookmarks.dropPending()
              bookmarks.dropNonDownloaded()
              localCache.dropAllMediaProgress()
              localCache.dropAllFinishedMarks()
            }
          }
        }

        downloadCoordinator.clear()
        try {
          context.stopService(Intent(context, ContentCachingService::class.java))
        } catch (ex: Exception) {
          Timber.w(ex, "Unable to stop caching service during account reset")
        }
        contentCachingNotificationService.cancel()
        conditionalCache.invalidateAll()
        apiHttpCache.evictAll()
        progressChangeNotifier.clear()
      }
    }
  }

@Module
@InstallIn(SingletonComponent::class)
interface AccountDataResetterModule {
  @Binds
  @Singleton
  fun bindAccountDataResetter(impl: AccountDataResetterImpl): AccountDataResetter
}
