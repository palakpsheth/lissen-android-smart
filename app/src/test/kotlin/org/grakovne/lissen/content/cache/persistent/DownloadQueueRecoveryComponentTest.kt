package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.dao.DownloadQueueDao
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class DownloadQueueRecoveryComponentTest {
  private lateinit var dao: RecoveryFakeDownloadQueueDao
  private lateinit var queue: DownloadQueueRepository
  private lateinit var manager: ContentCachingManager
  private lateinit var mediaProvider: LissenMediaProvider
  private lateinit var coordinator: DownloadCoordinator
  private lateinit var networkService: NetworkService
  private lateinit var sessionPreferences: SessionPreferences
  private lateinit var context: Context
  private lateinit var component: DownloadQueueRecoveryComponent
  private val serviceStarts = AtomicInteger(0)

  @BeforeEach
  fun setUp() {
    dao = RecoveryFakeDownloadQueueDao()
    queue = DownloadQueueRepository(dao)
    manager = mockk(relaxed = true)
    mediaProvider = mockk(relaxed = true)
    networkService = mockk(relaxed = true)
    sessionPreferences = mockk(relaxed = true)
    context = mockk(relaxed = true)
    serviceStarts.set(0)

    val channel = mockk<MediaChannel>(relaxed = true)
    every { mediaProvider.provideChannelFor(any()) } returns channel
    coEvery { mediaProvider.fetchBookFromServer(any(), any(), any()) } answers {
      val id = firstArg<String>()
      OperationResult.Success(
        DetailedItem(
          id = id,
          title = "Title $id",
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
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          localProvided = false,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )
    }

    coordinator =
      DownloadCoordinator(
        queue = queue,
        manager = manager,
        mediaProvider = mediaProvider,
        progressBus = ContentCachingProgress(),
        registry = CachingSessionRegistry(),
        notificationService = mockk(relaxed = true),
        localCacheRepository = mockk(relaxed = true),
        context = context,
      ).also {
        it.serviceStarter = { true }
        it.retryDelay = {}
      }

    component =
      DownloadQueueRecoveryComponent(
        context = context,
        queue = queue,
        coordinator = coordinator,
        networkService = networkService,
        sessionPreferences = sessionPreferences,
      ).also {
        it.serviceStarter = {
          serviceStarts.incrementAndGet()
          true
        }
      }
  }

  @AfterEach
  fun tearDown() =
    runBlocking {
      coordinator.stopAllAndJoin(suppressPersist = true)
    }

  @Test
  fun `recoverQueuedDownloads does not demote live ACTIVE downloads back to QUEUED on foreground resume`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.4, bytesDone = 400, bytesTotal = 1_000))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(
          bookId = "live-book",
          title = "Live Book",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        ),
      )
      withTimeout(2_000) { started.await() }
      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("live-book")?.state)

      // Simulate app foregrounding / network toggle while live-book is actively transferring.
      component.recoverQueuedDownloads()

      assertEquals(DownloadQueueState.ACTIVE, queue.fetchById("live-book")?.state)
      assertEquals(CacheStatus.Caching, coordinator.statusOf("live-book").status)
    }

  @Test
  fun `recoverQueuedDownloads transitions orphaned ACTIVE rows from dead process to QUEUED and starts service`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.1))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      queue.enqueueBook(
        itemId = "orphan-book",
        title = "Orphan Book",
        option = AllItemsDownloadOption,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )
      queue.updateState(
        itemId = "orphan-book",
        state = DownloadQueueState.ACTIVE,
        bytesDone = 250,
        bytesTotal = 1_000,
      )
      queue.enqueueBook(
        itemId = "paused-book",
        title = "Paused Book",
        option = AllItemsDownloadOption,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )
      queue.pause("paused-book")

      component.recoverQueuedDownloads()

      withTimeout(2_000) { started.await() }
      assertTrue(serviceStarts.get() >= 1)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("paused-book")?.state)
      assertEquals(CacheStatus.Paused, coordinator.statusOf("paused-book").status)
    }

  @Test
  fun `recoverQueuedDownloads does not requeue an item mid-pause or mid-stop`() =
    runBlocking {
      val pauseStarted = CompletableDeferred<Unit>()
      val pauseCleanupEntered = CompletableDeferred<Unit>()
      val pauseReleaseCleanup = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.2))
          pauseStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              pauseCleanupEntered.complete(Unit)
              pauseReleaseCleanup.await()
            }
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "pausing-book", title = "Pausing Book", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { pauseStarted.await() }

      val pauseJob = launch { coordinator.pause("pausing-book") }
      withTimeout(2_000) { pauseCleanupEntered.await() }

      component.recoverQueuedDownloads()
      pauseReleaseCleanup.complete(Unit)
      withTimeout(2_000) { pauseJob.join() }

      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("pausing-book")?.state)
      assertEquals(CacheStatus.Paused, coordinator.statusOf("pausing-book").status)
      assertEquals(0, serviceStarts.get())

      val stopStarted = CompletableDeferred<Unit>()
      val stopCleanupEntered = CompletableDeferred<Unit>()
      val stopReleaseCleanup = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, progress = 0.3))
          stopStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              stopCleanupEntered.complete(Unit)
              stopReleaseCleanup.await()
            }
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "stopping-book", title = "Stopping Book", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { stopStarted.await() }

      val stopJob = launch { coordinator.stop("stopping-book") }
      withTimeout(2_000) { stopCleanupEntered.await() }

      component.recoverQueuedDownloads()
      stopReleaseCleanup.complete(Unit)
      withTimeout(2_000) { stopJob.join() }

      assertNull(queue.fetchById("stopping-book"))
      assertEquals(CacheStatus.Idle, coordinator.statusOf("stopping-book").status)
      assertEquals(0, serviceStarts.get())
    }

  @Test
  fun `recoverQueuedDownloads preserves Caching status while a resumed book is still draining`() =
    runBlocking {
      val run1Started = CompletableDeferred<Unit>()
      val cleanupEntered = CompletableDeferred<Unit>()
      val releaseCleanup = CompletableDeferred<Unit>()
      val runs = AtomicInteger(0)

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val run = runs.incrementAndGet()
        flow {
          if (run == 1) {
            emit(CacheState(CacheStatus.Caching, progress = 0.25))
            run1Started.complete(Unit)
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) {
                cleanupEntered.complete(Unit)
                releaseCleanup.await()
              }
            }
          } else {
            emit(CacheState(CacheStatus.Completed, progress = 1.0))
          }
        }
      }

      coordinator.enqueueBook(
        BookActionTarget(bookId = "drain-book", title = "Drain Book", libraryId = "lib-1", libraryType = LibraryType.LIBRARY),
      )
      withTimeout(2_000) { run1Started.await() }

      val pauseJob = launch { coordinator.pause("drain-book") }
      withTimeout(2_000) { cleanupEntered.await() }

      coordinator.resume("drain-book")
      assertEquals(CacheStatus.Caching, coordinator.statusOf("drain-book").status)

      component.recoverQueuedDownloads()
      assertEquals(CacheStatus.Caching, coordinator.statusOf("drain-book").status)

      releaseCleanup.complete(Unit)
      withTimeout(2_000) { pauseJob.join() }
      withTimeout(2_000) {
        while (coordinator.isTransferring() || queue.fetchById("drain-book") != null) {
          kotlinx.coroutines.delay(15)
        }
      }
      assertEquals(CacheStatus.Completed, coordinator.statusOf("drain-book").status)
    }
}

private class RecoveryFakeDownloadQueueDao : DownloadQueueDao {
  private val rows = MutableStateFlow<LinkedHashMap<String, DownloadQueueEntity>>(linkedMapOf())

  override fun observeAll(): Flow<List<DownloadQueueEntity>> = rows.map { it.values.toList() }

  override fun observeById(itemId: String): Flow<DownloadQueueEntity?> = rows.map { it[itemId] }

  override suspend fun fetchAll(): List<DownloadQueueEntity> = rows.value.values.toList()

  override suspend fun fetchById(itemId: String): DownloadQueueEntity? = rows.value[itemId]

  override suspend fun fetchBySeries(seriesId: String): List<DownloadQueueEntity> = rows.value.values.filter { it.seriesId == seriesId }

  override suspend fun upsert(entity: DownloadQueueEntity) {
    rows.update { current -> LinkedHashMap(current).apply { put(entity.itemId, entity) } }
  }

  override suspend fun updateState(
    itemId: String,
    state: String,
    bytesDone: Long,
    bytesTotal: Long,
    attempts: Int,
    lastError: String?,
    updatedAt: Long,
  ): Int {
    val existing = rows.value[itemId] ?: return 0
    rows.update { current ->
      LinkedHashMap(current).apply {
        put(
          itemId,
          existing.copy(
            state = state,
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            attempts = attempts,
            lastError = lastError,
            updatedAt = updatedAt,
          ),
        )
      }
    }
    return 1
  }

  override suspend fun delete(itemId: String): Int {
    val removed = rows.value.containsKey(itemId)
    rows.update { current -> LinkedHashMap(current).apply { remove(itemId) } }
    return if (removed) 1 else 0
  }

  override suspend fun deleteBySeries(seriesId: String): Int {
    var count = 0
    rows.update { current ->
      val next = LinkedHashMap<String, DownloadQueueEntity>()
      for ((k, v) in current) {
        if (v.seriesId == seriesId) count++ else next[k] = v
      }
      next
    }
    return count
  }

  override suspend fun deleteAll(): Int {
    val count = rows.value.size
    rows.value = linkedMapOf()
    return count
  }
}
