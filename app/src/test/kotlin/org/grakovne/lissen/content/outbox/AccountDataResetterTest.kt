package org.grakovne.lissen.content.outbox

import android.content.Context
import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.content.cache.persistent.CatalogSyncService
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.ContentCachingNotificationService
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class AccountDataResetterTest {
  private val outboxGate = OutboxGate()
  private val syncService = mockk<PlaybackSynchronizationService>(relaxed = true)
  private val processor = mockk<PendingActionProcessor>(relaxed = true)
  private val catalogSync = mockk<CatalogSyncService>(relaxed = true)
  private val coordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val database = mockk<LocalCacheStorage>(relaxed = true)
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val downloadQueue = mockk<DownloadQueueRepository>(relaxed = true)
  private val catalog = mockk<CatalogRepository>(relaxed = true)
  private val localCache = mockk<LocalCacheRepository>(relaxed = true)
  private val bookmarks = mockk<CachedBookmarkRepository>(relaxed = true)
  private val cachedLibraries = mockk<CachedLibraryRepository>(relaxed = true)
  private val playbackPreferences = mockk<PlaybackPreferences>(relaxed = true)
  private val mediaCache = mockk<Cache>(relaxed = true)
  private val mediaRepository = mockk<MediaRepository>(relaxed = true)
  private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
  private val cachedCoverProvider = mockk<CachedCoverProvider>(relaxed = true)
  private val conditionalCache = mockk<ConditionalCache>(relaxed = true)
  private val apiHttpCache = mockk<ApiHttpCache>(relaxed = true)
  private val contentCachingManager = mockk<ContentCachingManager>(relaxed = true)
  private val notificationService = mockk<ContentCachingNotificationService>(relaxed = true)
  private val notifier = mockk<ProgressChangeNotifier>(relaxed = true)
  private val cachedFinishedMarkProvider = mockk<CachedFinishedMarkProvider>(relaxed = true)
  private val context = mockk<Context>(relaxed = true)

  private lateinit var resetter: AccountDataResetterImpl

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    mockkConstructor(Intent::class)
    mockkStatic("androidx.room.RoomDatabaseKt")
    val txSlot = slot<suspend () -> Any?>()
    coEvery { database.withTransaction(capture(txSlot)) } coAnswers { txSlot.captured.invoke() }

    resetter =
      AccountDataResetterImpl(
        outboxGate = outboxGate,
        playbackSynchronizationService = syncService,
        pendingActionProcessor = processor,
        catalogSyncServiceProvider = { catalogSync },
        downloadCoordinator = coordinator,
        database = database,
        pendingActions = pendingActions,
        downloadQueue = downloadQueue,
        catalogRepository = catalog,
        localCache = localCache,
        bookmarks = bookmarks,
        conditionalCache = conditionalCache,
        apiHttpCache = apiHttpCache,
        contentCachingManager = contentCachingManager,
        contentCachingNotificationService = notificationService,
        progressChangeNotifier = notifier,
        cachedFinishedMarkProvider = cachedFinishedMarkProvider,
        cachedLibraries = cachedLibraries,
        playbackPreferences = playbackPreferences,
        mediaCacheProvider = { mediaCache },
        mediaRepositoryProvider = { mediaRepository },
        exoPlayerProvider = { exoPlayer },
        cachedCoverProvider = cachedCoverProvider,
        context = context,
      )
  }

  @AfterEach
  fun teardown() {
    unmockkStatic("androidx.room.RoomDatabaseKt")
    unmockkConstructor(Intent::class)
    Dispatchers.resetMain()
  }

  @Test
  fun `reset advances generation, stops workers outside dbMutex, wipes stores in one transaction and clears caches`() =
    runTest {
      var generationDuringCancel = -1L
      var dbLockedDuringCancel = true
      var dbLockedDuringTx = false

      coEvery { processor.cancelDrain() } coAnswers {
        generationDuringCancel = outboxGate.generation()
        dbLockedDuringCancel = outboxGate.dbMutex.isLocked
      }
      coEvery { cachedFinishedMarkProvider.cancelPendingAndReset() } coAnswers {
        assertFalse(outboxGate.dbMutex.isLocked)
      }
      coEvery { catalogSync.cancelAndJoin() } coAnswers {
        assertFalse(outboxGate.dbMutex.isLocked)
      }
      coEvery { coordinator.stopAllAndJoin(suppressPersist = true) } coAnswers {
        assertFalse(outboxGate.dbMutex.isLocked)
      }
      coEvery { downloadQueue.clearAll() } coAnswers {
        dbLockedDuringTx = outboxGate.dbMutex.isLocked
      }
      coEvery { localCache.dropAllFinishedMarks() } coAnswers {
        assertTrue(outboxGate.dbMutex.isLocked)
      }

      assertEquals(0L, outboxGate.generation())

      resetter.reset()

      assertEquals(1L, outboxGate.generation())
      assertEquals(1L, generationDuringCancel)
      assertFalse(dbLockedDuringCancel)
      assertTrue(dbLockedDuringTx)

      coVerifyOrder {
        syncService.cancelSynchronization()
        processor.cancelDrain()
        cachedFinishedMarkProvider.cancelPendingAndReset()
        catalogSync.cancelAndJoin()
        coordinator.stopAllAndJoin(suppressPersist = true)
        contentCachingManager.removeAllPartialFiles()
        downloadQueue.clearAll()
        catalog.clearAll()
        pendingActions.dropAll()
        bookmarks.dropPending()
        bookmarks.dropNonDownloaded()
        localCache.dropAllMediaProgress()
        localCache.dropAllFinishedMarks()
        coordinator.clear()
        context.stopService(any())
        notificationService.cancel()
        conditionalCache.invalidateAll()
        apiHttpCache.evictAll()
        notifier.clear()
      }
      coVerify(exactly = 1) { database.withTransaction(any<suspend () -> Any?>()) }
    }

  @Test
  fun `resetMutex serializes concurrent resetAsync and suspend reset calls`() =
    runTest {
      val firstInsideCancel = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()
      val activeResets = AtomicInteger(0)
      val maxConcurrentResets = AtomicInteger(0)

      coEvery { processor.cancelDrain() } coAnswers {
        val current = activeResets.incrementAndGet()
        maxConcurrentResets.updateAndGet { maxOf(it, current) }
        if (!firstInsideCancel.isCompleted) {
          firstInsideCancel.complete(Unit)
          releaseFirst.await()
        }
      }
      coEvery { notifier.clear() } answers {
        activeResets.decrementAndGet()
      }

      val asyncJob = resetter.resetAsync()
      firstInsideCancel.await()

      val secondReset = async { resetter.reset() }
      releaseFirst.complete(Unit)

      asyncJob.join()
      secondReset.await()

      assertEquals(1, maxConcurrentResets.get())
      assertEquals(2L, outboxGate.generation())
      coVerify(exactly = 2) { downloadQueue.clearAll() }
      coVerify(exactly = 2) { apiHttpCache.evictAll() }
    }

  @Test
  fun `reset runs cancelSynchronization on Main and does not deadlock when withTransaction switches Job`() =
    runTest {
      val mainSingleThread =
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
          Thread(runnable, "test-main-thread")
        }
      try {
        val mainDispatcher = mainSingleThread.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)

        var syncCancelledThreadName: String? = null
        io.mockk.every { syncService.cancelSynchronization() } answers {
          syncCancelledThreadName = Thread.currentThread().name
        }

        val txSlot = slot<suspend () -> Any?>()
        coEvery { database.withTransaction(capture(txSlot)) } coAnswers {
          withContext(Job()) {
            txSlot.captured.invoke()
          }
        }
        coEvery { pendingActions.dropAll() } coAnswers {
          outboxGate.withDbLock { }
        }

        withContext(Dispatchers.Default) {
          resetter.reset()
        }

        assertEquals("test-main-thread", syncCancelledThreadName)
        coVerify(exactly = 1) { bookmarks.dropPending() }
        coVerify(exactly = 1) { bookmarks.dropNonDownloaded() }
        coVerify(exactly = 1) { notificationService.cancel() }
      } finally {
        mainSingleThread.shutdownNow()
      }
    }

  @Test
  fun `reset clears cached libraries playing items and all Media3 cache keys even if eviction throws`() =
    runTest {
      val liveKeys = linkedSetOf("lissen:hostA:b1:f1", "lissen:hostA:b2:f2")
      every { mediaCache.keys } returns liveKeys
      every { mediaCache.removeResource("lissen:hostA:b1:f1") } answers {
        liveKeys.remove("lissen:hostA:b1:f1")
      }
      every { mediaCache.removeResource("lissen:hostA:b2:f2") } throws RuntimeException("cache io failure")

      var librariesClearedInsideTx = false
      coEvery { cachedLibraries.cacheLibraries(emptyList()) } coAnswers {
        librariesClearedInsideTx = outboxGate.dbMutex.isLocked
      }

      resetter.reset()

      assertTrue(librariesClearedInsideTx)
      coVerify(exactly = 1) { cachedLibraries.cacheLibraries(emptyList()) }
      verify(exactly = 1) { playbackPreferences.clearPlayingItems() }
      verify(exactly = 1) { mediaRepository.clearPlayingBook() }
      verify(exactly = 1) { exoPlayer.stop() }
      verify(exactly = 1) { exoPlayer.clearMediaItems() }
      verify(exactly = 1) { cachedCoverProvider.clearCache() }
      coVerifyOrder {
        mediaRepository.clearPlayingBook()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        mediaCache.removeResource("lissen:hostA:b1:f1")
      }
      verify(exactly = 1) { mediaCache.removeResource("lissen:hostA:b1:f1") }
      verify(exactly = 1) { mediaCache.removeResource("lissen:hostA:b2:f2") }
      coVerify(exactly = 1) { notifier.clear() }
    }
}
