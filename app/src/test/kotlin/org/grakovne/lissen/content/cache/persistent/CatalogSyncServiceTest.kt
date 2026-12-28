package org.grakovne.lissen.content.cache.persistent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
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
        catalogRepository.applyRemoteProgress("lib-1", emptyList(), setOf("pending-book"))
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
      coEvery { catalogRepository.applyRemoteProgress("lib-1", any(), any()) } answers {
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
      coVerify(exactly = 1) { catalogRepository.applyRemoteProgress(any(), any(), any()) }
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
        catalogRepository.applyRemoteProgress("lib-1", emptyList(), setOf("pending-book", "mark-book"))
      }
    }
}
