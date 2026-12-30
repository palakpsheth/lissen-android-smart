package org.grakovne.lissen.content.cache.persistent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogSyncServiceTest {
  private val mediaProvider = mockk<LissenMediaProvider>()
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)
  private val refreshScope = RefreshScope()

  private lateinit var service: CatalogSyncService

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    every { libraryPreferences.getPreferredLibrary() } returns Library("lib-1", "Audiobooks", LibraryType.LIBRARY)
    every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
    every { libraryPreferences.isForceCache() } returns false
    every { sessionPreferences.authenticatedFlow } returns flowOf(true)
    coEvery { catalogRepository.lastSyncedAt("lib-1") } returns null
    coEvery { pendingActionRepository.pendingBookIds() } returns setOf("pending-book")
  }

  @AfterEach
  fun tearDown() = Dispatchers.resetMain()

  @Test
  fun `sync fetches collapsed series before items and replaces the catalogue`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      var revalidatingDuringFetch = false
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } answers {
        revalidatingDuringFetch = refreshScope.isActive
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      assertTrue(service.syncOnce(force = true))
      assertTrue(revalidatingDuringFetch)
      assertFalse(refreshScope.isActive)

      coVerifyOrder {
        mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1")
        mediaProvider.fetchAllLibraryItems("lib-1")
        mediaProvider.fetchMediaProgress()
        catalogRepository.replaceCatalog("lib-1", any(), any(), any())
        catalogRepository.applyRemoteProgress("lib-1", emptyList(), setOf("pending-book"), any())
      }
      coVerify(exactly = 0) { catalogRepository.markSynced(any(), any()) }
    }

  @Test
  fun `non-forced sync of stale catalogue does not enter refreshScope revalidation`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      var revalidatingDuringFetch = true
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } answers {
        revalidatingDuringFetch = refreshScope.isActive
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      assertTrue(service.syncOnce(force = false))
      assertFalse(revalidatingDuringFetch)
    }

  @Test
  fun `fresh catalogue is skipped unless forced`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      coEvery { catalogRepository.lastSyncedAt("lib-1") } returns System.currentTimeMillis()

      assertFalse(service.syncOnce(force = false))
      coVerify(exactly = 0) { mediaProvider.fetchAllLibraryItems(any()) }
    }

  @Test
  fun `podcast library is skipped`() =
    runTest {
      every { libraryPreferences.getPreferredLibrary() } returns Library("pod-1", "Podcasts", LibraryType.PODCAST)
      every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.PODCAST
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )

      assertFalse(service.syncOnce(force = true))
      coVerify(exactly = 0) { mediaProvider.fetchAllLibraryItems(any()) }
    }

  @Test
  fun `failure keeps existing catalogue`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Error(OperationError.NetworkError)

      assertFalse(service.syncOnce(force = true))
      coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
      coVerify(exactly = 0) { catalogRepository.markSynced(any(), any()) }
    }

  @Test
  fun `cancelled sync does not commit`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      val deferred = CompletableDeferred<OperationResult<PagedItems<LibraryItem>>>()
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } coAnswers { deferred.await() }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      val job = async { service.syncOnce(force = true) }
      testScheduler.runCurrent()
      service.cancelAndJoin()
      deferred.complete(OperationResult.Success(PagedItems(emptyList(), 0, 0)))
      assertFalse(job.await())

      coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
    }

  @Test
  fun `concurrent non-forced requestSync triggers are single-flight`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      val gate = CompletableDeferred<OperationResult<PagedItems<LibraryItem>>>()
      val started = CompletableDeferred<Unit>()
      var calls = 0
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } coAnswers {
        calls++
        started.complete(Unit)
        gate.await()
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      service.requestSync(force = false)
      started.await()
      service.requestSync(force = false)
      gate.complete(OperationResult.Success(PagedItems(emptyList(), 0, 0)))
      service.cancelAndJoin()

      assertEquals(1, calls)
    }

  @Test
  fun `forced requestSync cancels an in-flight sync and launches a forced revalidating sync`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      val firstGate = CompletableDeferred<OperationResult<PagedItems<LibraryItem>>>()
      val firstStarted = CompletableDeferred<Unit>()
      val secondFinished = CompletableDeferred<Unit>()
      val observedRevalidating = mutableListOf<Boolean>()
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } coAnswers {
        val isRevalidating = refreshScope.isActive
        observedRevalidating += isRevalidating
        if (!firstStarted.isCompleted) {
          firstStarted.complete(Unit)
          firstGate.await()
        } else {
          OperationResult.Success(PagedItems(emptyList(), 0, 0))
        }
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } coAnswers {
        secondFinished.complete(Unit)
        OperationResult.Success(emptyList())
      }

      service.requestSync(force = false)
      firstStarted.await()
      service.requestSync(force = true)
      withContext(Dispatchers.Default) {
        withTimeoutOrNull(5_000L) { secondFinished.await() }
      }
      firstGate.complete(OperationResult.Success(PagedItems(emptyList(), 0, 0)))
      service.cancelAndJoin()

      assertEquals(listOf(false, true), observedRevalidating)
    }

  @Test
  fun `forced syncOnce cancels an in-flight non-forced requestSync job before acquiring syncMutex`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      val bgGate = CompletableDeferred<OperationResult<PagedItems<LibraryItem>>>()
      val bgStarted = CompletableDeferred<Unit>()
      val observedRevalidating = mutableListOf<Boolean>()
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } coAnswers {
        val isRevalidating = refreshScope.isActive
        observedRevalidating += isRevalidating
        if (!bgStarted.isCompleted) {
          bgStarted.complete(Unit)
          bgGate.await()
        } else {
          OperationResult.Success(PagedItems(emptyList(), 0, 0))
        }
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      service.requestSync(force = false)
      bgStarted.await()

      val committed =
        withContext(Dispatchers.Default) {
          withTimeoutOrNull(3_000L) { service.syncOnce(force = true) }
        }
      assertEquals(true, committed)
      assertEquals(listOf(false, true), observedRevalidating)
      service.cancelAndJoin()
    }

  @Test
  fun `syncOnce reads pendingBookIds and applies remote progress inside the same outboxGate dbMutex lock and aborts on generation bump`() =
    runTest {
      val outboxGate = OutboxGate()
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
          outboxGate = outboxGate,
        )
      var lockedDuringPendingRead = false
      var lockedDuringReplace = false
      var lockedDuringApplyProgress = false

      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())
      coEvery { pendingActionRepository.pendingBookIds() } answers {
        lockedDuringPendingRead = outboxGate.dbMutex.isLocked
        setOf("pending-book")
      }
      coEvery { catalogRepository.replaceCatalog("lib-1", any(), any(), any()) } answers {
        lockedDuringReplace = outboxGate.dbMutex.isLocked
      }
      coEvery { catalogRepository.applyRemoteProgress("lib-1", any(), any(), any()) } answers {
        lockedDuringApplyProgress = outboxGate.dbMutex.isLocked
      }

      assertTrue(service.syncOnce(force = true))
      assertTrue(lockedDuringPendingRead)
      assertTrue(lockedDuringReplace)
      assertTrue(lockedDuringApplyProgress)
      assertFalse(outboxGate.dbMutex.isLocked)

      coEvery { mediaProvider.fetchMediaProgress() } answers {
        outboxGate.nextGeneration()
        OperationResult.Success(emptyList())
      }

      assertFalse(service.syncOnce(force = true))
      coVerify(exactly = 1) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
      coVerify(exactly = 1) { catalogRepository.applyRemoteProgress(any(), any(), any(), any()) }
    }

  @Test
  fun `syncOnce passes union of pending outbox actions and pending finished marks to applyRemoteProgress`() =
    runTest {
      val localCacheRepository = mockk<LocalCacheRepository>()
      coEvery { localCacheRepository.fetchPendingSyncBookIds() } returns setOf("mark-book", "pending-book")
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
          outboxGate = OutboxGate(),
          localCacheRepository = localCacheRepository,
        )
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      assertTrue(service.syncOnce(force = true))

      coVerify(exactly = 1) { localCacheRepository.fetchPendingSyncBookIds() }
      coVerify(exactly = 0) { pendingActionRepository.pendingBookIds() }
      coVerify(exactly = 1) {
        catalogRepository.applyRemoteProgress("lib-1", emptyList(), setOf("pending-book", "mark-book"), any())
      }
    }

  @Test
  fun `catalogUpdated emits library id only after committed sync and does not replay`() =
    runTest {
      val outboxGate = OutboxGate()
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
          outboxGate = outboxGate,
        )
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      val emissions = mutableListOf<String>()
      val collector =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
          service.catalogUpdated.collect { emissions += it }
        }

      assertTrue(service.syncOnce(force = true))
      assertEquals(listOf("lib-1"), emissions)

      // Late collector must not receive replayed emission (replay = 0)
      val lateEmissions = mutableListOf<String>()
      val lateCollector =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
          service.catalogUpdated.collect { lateEmissions += it }
        }
      assertTrue(lateEmissions.isEmpty())

      // Aborted commit must not emit
      coEvery { mediaProvider.fetchMediaProgress() } answers {
        outboxGate.nextGeneration()
        OperationResult.Success(emptyList())
      }
      assertFalse(service.syncOnce(force = true))
      assertEquals(listOf("lib-1"), emissions)

      // Failed fetch must not emit
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Error(OperationError.NetworkError)
      assertFalse(service.syncOnce(force = true))
      assertEquals(listOf("lib-1"), emissions)

      collector.cancel()
      lateCollector.cancel()
    }

  @Test
  fun `syncOnce honors custom maxAgeMs including FOREGROUND_SYNC_STALE_MS`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      val baseNow = 10_000_000L
      service.nowProvider = { baseNow }
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

      // 20 minutes old: skipped under default 6h CATALOG_STALE_MS, synced under 15m FOREGROUND_SYNC_STALE_MS
      coEvery { catalogRepository.lastSyncedAt("lib-1") } returns baseNow - (20L * 60L * 1000L)
      assertFalse(service.syncOnce(force = false))
      assertTrue(service.syncOnce(force = false, maxAgeMs = CatalogSyncService.FOREGROUND_SYNC_STALE_MS))

      // 10 minutes old: skipped even under 15m FOREGROUND_SYNC_STALE_MS
      coEvery { catalogRepository.lastSyncedAt("lib-1") } returns baseNow - (10L * 60L * 1000L)
      assertFalse(service.syncOnce(force = false, maxAgeMs = CatalogSyncService.FOREGROUND_SYNC_STALE_MS))

      // requestSync forwards maxAgeMs to syncOnce
      val syncedViaRequest = CompletableDeferred<Unit>()
      coEvery { catalogRepository.lastSyncedAt("lib-1") } returns baseNow - (20L * 60L * 1000L)
      coEvery { mediaProvider.fetchMediaProgress() } coAnswers {
        syncedViaRequest.complete(Unit)
        OperationResult.Success(emptyList())
      }
      service.requestSync(force = false, maxAgeMs = CatalogSyncService.FOREGROUND_SYNC_STALE_MS)
      withContext(Dispatchers.Default) {
        withTimeoutOrNull(5_000L) { syncedViaRequest.await() }
      }
      assertTrue(syncedViaRequest.isCompleted)
      service.cancelAndJoin()
    }

  @Test
  fun `syncOnce captures fetchStartedAt right before fetchMediaProgress and forwards it to applyRemoteProgress`() =
    runTest {
      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )
      var clock = 1_000L
      service.nowProvider = { clock }

      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } answers {
        clock = 2_000L
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      }
      coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } answers {
        clock = 3_000L
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      }
      coEvery { mediaProvider.fetchMediaProgress() } answers {
        clock = 4_000L
        OperationResult.Success(emptyList())
      }

      val fetchStartedAtSlot = slot<Long>()
      coEvery { catalogRepository.applyRemoteProgress("lib-1", any(), any(), capture(fetchStartedAtSlot)) } returns Unit

      assertTrue(service.syncOnce(force = true))
      assertEquals(3_000L, fetchStartedAtSlot.captured)
    }

  @Test
  fun `onCreate combines preferredLibraryIdFlow so switching libraries cancels stale sync and syncs the new library`() =
    runTest {
      val onlineFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
      val authFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
      val forceCacheFlow = kotlinx.coroutines.flow.MutableStateFlow(false)
      val preferredLibIdFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("lib-1")

      every { networkService.networkAvailable } returns onlineFlow
      every { sessionPreferences.authenticatedFlow } returns authFlow
      every { libraryPreferences.forceCacheFlow } returns forceCacheFlow
      every { libraryPreferences.preferredLibraryIdFlow } returns preferredLibIdFlow
      every { libraryPreferences.getPreferredLibrary() } answers {
        preferredLibIdFlow.value?.let { id -> Library(id, "Library $id", LibraryType.LIBRARY) }
      }
      coEvery { catalogRepository.lastSyncedAt(any()) } returns null

      val lib1Synced = CompletableDeferred<Unit>()
      val lib2Synced = CompletableDeferred<Unit>()
      coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed(any()) } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchAllLibraryItems(any()) } returns
        OperationResult.Success(PagedItems(emptyList(), 0, 0))
      coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())
      coEvery { catalogRepository.replaceCatalog("lib-1", any(), any(), any()) } answers {
        lib1Synced.complete(Unit)
      }
      coEvery { catalogRepository.replaceCatalog("lib-2", any(), any(), any()) } answers {
        lib2Synced.complete(Unit)
      }

      service =
        CatalogSyncService(
          mediaProvider = mediaProvider,
          catalogRepository = catalogRepository,
          libraryPreferences = libraryPreferences,
          networkService = networkService,
          sessionPreferences = sessionPreferences,
          pendingActionRepository = pendingActionRepository,
          refreshScope = refreshScope,
        )

      service.onCreate()
      withContext(Dispatchers.Default) {
        assertNotNull(withTimeoutOrNull(5_000L) { lib1Synced.await() })
      }

      preferredLibIdFlow.value = "lib-2"
      withContext(Dispatchers.Default) {
        assertNotNull(withTimeoutOrNull(5_000L) { lib2Synced.await() })
      }

      onlineFlow.value = false
      service.cancelAndJoin()
      coVerify(exactly = 1) { catalogRepository.replaceCatalog("lib-1", any(), any(), any()) }
      coVerify(exactly = 1) { catalogRepository.replaceCatalog("lib-2", any(), any(), any()) }
    }
}
