package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationResult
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadCoordinatorTest {
  private lateinit var fakeDao: StatefulFakeDownloadQueueDao
  private lateinit var queue: DownloadQueueRepository
  private lateinit var manager: ContentCachingManager
  private lateinit var mediaProvider: LissenMediaProvider
  private lateinit var channel: MediaChannel
  private lateinit var context: Context
  private lateinit var coordinator: DownloadCoordinator

  @BeforeEach
  fun setUp() {
    fakeDao = StatefulFakeDownloadQueueDao()
    queue = DownloadQueueRepository(fakeDao)
    manager = mockk(relaxed = true)
    mediaProvider = mockk(relaxed = true)
    channel = mockk(relaxed = true)
    context = mockk(relaxed = true)

    every { mediaProvider.provideChannelFor(any()) } returns channel
    coEvery { mediaProvider.fetchBook(any(), any()) } answers {
      val id = firstArg<String>()
      OperationResult.Success(detailedItem(id))
    }

    coordinator =
      DownloadCoordinator(
        queue = queue,
        manager = manager,
        mediaProvider = mediaProvider,
        progressBus = ContentCachingProgress(),
        registry = CachingSessionRegistry(),
        context = context,
      ).also {
        it.serviceStarter = { true }
        it.retryDelay = {}
      }
  }

  @AfterEach
  fun tearDown() =
    runBlocking {
      coordinator.stopAllAndJoin(suppressPersist = true)
    }

  @Test
  fun `single-flight runnerMutex prevents duplicate writer jobs when startQueued fires twice concurrently`() =
    runBlocking {
      queue.enqueueBook(
        itemId = "book-1",
        title = "Book 1",
        option = AllItemsDownloadOption,
        currentPosition = 0.0,
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
      )

      val activeExecutions = AtomicInteger(0)
      val maxConcurrent = AtomicInteger(0)
      val totalExecutions = AtomicInteger(0)
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          val current = activeExecutions.incrementAndGet()
          maxConcurrent.updateAndGet { maxOf(it, current) }
          totalExecutions.incrementAndGet()
          emit(CacheState(CacheStatus.Caching, 0.25))
          started.complete(Unit)
          release.await()
          activeExecutions.decrementAndGet()
          emit(CacheState(CacheStatus.Completed, 1.0))
        }
      }

      coroutineScope {
        launch { coordinator.startQueued() }
        launch { coordinator.startQueued() }
      }

      withTimeout(2_000) { started.await() }
      delay(50)
      assertEquals(1, totalExecutions.get())
      assertEquals(1, maxConcurrent.get())

      release.complete(Unit)
      awaitCondition { !coordinator.isTransferring() && queue.fetchAll().isEmpty() }

      assertEquals(1, totalExecutions.get())
      assertEquals(CacheStatus.Completed, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `pause pauses only that book, not sibling series books, and cancels its active Call`() =
    runBlocking {
      queue.enqueueSeries(
        seriesId = "series-1",
        seriesTitle = "Saga",
        libraryId = "lib-1",
        libraryType = LibraryType.LIBRARY,
        books = listOf("book-1" to "Book 1", "book-2" to "Book 2"),
      )

      val activeCallBook1 = mockk<Call>(relaxed = true)
      val book1Started = CompletableDeferred<Unit>()
      val book2Completed = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        val item = firstArg<DetailedItem>()
        val onCall = arg<(Call) -> Unit>(5)
        flow {
          when (item.id) {
            "book-1" -> {
              onCall(activeCallBook1)
              emit(CacheState(CacheStatus.Caching, 0.4, bytesDone = 40, bytesTotal = 100))
              book1Started.complete(Unit)
              awaitCancellation()
            }

            "book-2" -> {
              emit(CacheState(CacheStatus.Caching, 0.5))
              emit(CacheState(CacheStatus.Completed, 1.0))
              book2Completed.complete(Unit)
            }
          }
        }
      }

      coordinator.startQueued()
      withTimeout(2_000) { book1Started.await() }

      coordinator.pause("book-1")

      verify { activeCallBook1.cancel() }
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)

      withTimeout(2_000) { book2Completed.await() }
      awaitCondition { queue.fetchById("book-2") == null }
      assertEquals(CacheStatus.Completed, coordinator.statuses.value["book-2"]?.status)
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `stop cancels and joins job before deleting partial files and queue row`() =
    runBlocking {
      val events = CopyOnWriteArrayList<String>()
      val started = CompletableDeferred<Unit>()
      val stillRunning = AtomicBoolean(false)

      every { manager.removePartialFiles("book-1") } answers {
        events += if (stillRunning.get()) "removePartial:whileRunning" else "removePartial:afterJoin"
      }

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          stillRunning.set(true)
          emit(CacheState(CacheStatus.Caching, 0.3))
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              delay(40)
              stillRunning.set(false)
              events += "jobFinished"
            }
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      coordinator.stop("book-1")

      assertEquals(listOf("jobFinished", "removePartial:afterJoin"), events)
      assertNull(queue.fetchById("book-1"))
      assertNull(coordinator.statuses.value["book-1"])
    }

  @Test
  fun `stopAllAndJoin with suppressPersist leaves zero rows after clear`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.2))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      coordinator.stopAllAndJoin(suppressPersist = true)
      queue.clearAll()
      coordinator.clear()

      assertTrue(queue.fetchAll().isEmpty())
      assertTrue(coordinator.statuses.value.isEmpty())
      assertFalse(coordinator.isTransferring())
    }

  @Test
  fun `isTransferring is false when all items are PAUSED`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.5, bytesDone = 50, bytesTotal = 100))
          started.complete(Unit)
          awaitCancellation()
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }
      assertTrue(coordinator.isTransferring())

      coordinator.pause("book-1")

      assertFalse(coordinator.isTransferring())
      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
    }

  @Test
  fun `late emissions from a cancelled or paused job cannot overwrite PAUSED or IDLE`() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val allowLateEmit = CompletableDeferred<Unit>()

      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.3))
          started.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            allowLateEmit.await()
            emit(CacheState(CacheStatus.Error, message = "late error"))
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-1", title = "Book 1", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started.await() }

      val pauseJob = launch { coordinator.pause("book-1") }
      delay(20)
      allowLateEmit.complete(Unit)
      pauseJob.join()
      delay(30)

      assertEquals(CacheStatus.Paused, coordinator.statuses.value["book-1"]?.status)
      assertEquals(DownloadQueueState.PAUSED, queue.fetchById("book-1")?.state)

      // Now verify late emission on stop() cannot overwrite IDLE either:
      val started2 = CompletableDeferred<Unit>()
      every { manager.cacheMediaItem(any(), any(), any(), any(), any(), any()) } answers {
        flow {
          emit(CacheState(CacheStatus.Caching, 0.4))
          started2.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            emit(CacheState(CacheStatus.Error, message = "late error after stop"))
          }
        }
      }

      coordinator.enqueueBook(BookActionTarget(bookId = "book-2", title = "Book 2", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))
      withTimeout(2_000) { started2.await() }
      coordinator.stop("book-2")

      assertNull(coordinator.statuses.value["book-2"])
      assertEquals(CacheStatus.Idle, coordinator.statusOf("book-2").status)
      assertNull(queue.fetchById("book-2"))
    }

  private suspend fun awaitCondition(predicate: suspend () -> Boolean) {
    withTimeout(2_000) {
      while (!predicate()) {
        delay(15)
      }
    }
  }

  private fun detailedItem(id: String) =
    DetailedItem(
      id = id,
      title = "Title $id",
      subtitle = null,
      author = "Author",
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
    )
}

private class StatefulFakeDownloadQueueDao : DownloadQueueDao {
  private val rows = MutableStateFlow<LinkedHashMap<String, DownloadQueueEntity>>(linkedMapOf())

  private fun ordered(map: Map<String, DownloadQueueEntity>): List<DownloadQueueEntity> =
    map.values.sortedWith(compareBy<DownloadQueueEntity> { it.enqueuedAt }.thenBy { it.itemId })

  override fun observeAll(): Flow<List<DownloadQueueEntity>> = rows.map(::ordered)

  override fun observeById(itemId: String): Flow<DownloadQueueEntity?> = rows.map { it[itemId] }

  override suspend fun fetchAll(): List<DownloadQueueEntity> = ordered(rows.value)

  override suspend fun fetchById(itemId: String): DownloadQueueEntity? = rows.value[itemId]

  override suspend fun fetchBySeries(seriesId: String): List<DownloadQueueEntity> = ordered(rows.value).filter { it.seriesId == seriesId }

  override suspend fun upsert(entity: DownloadQueueEntity) {
    rows.update { current ->
      LinkedHashMap(current).apply { put(entity.itemId, entity) }
    }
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
    var count = 0
    rows.update { current ->
      val existing = current[itemId] ?: return@update current
      count = 1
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
    return count
  }

  override suspend fun updateProgress(
    itemId: String,
    bytesDone: Long,
    bytesTotal: Long,
    updatedAt: Long,
  ): Int {
    var count = 0
    rows.update { current ->
      val existing = current[itemId] ?: return@update current
      count = 1
      LinkedHashMap(current).apply {
        put(
          itemId,
          existing.copy(
            bytesDone = bytesDone,
            bytesTotal = bytesTotal,
            updatedAt = updatedAt,
          ),
        )
      }
    }
    return count
  }

  override suspend fun delete(itemId: String): Int {
    var removed = 0
    rows.update { current ->
      if (!current.containsKey(itemId)) return@update current
      removed = 1
      LinkedHashMap(current).apply { remove(itemId) }
    }
    return removed
  }

  override suspend fun deleteBySeries(seriesId: String): Int {
    var removed = 0
    rows.update { current ->
      val next = LinkedHashMap<String, DownloadQueueEntity>()
      for ((k, v) in current) {
        if (v.seriesId == seriesId) removed++ else next[k] = v
      }
      next
    }
    return removed
  }

  override suspend fun deleteAll(): Int {
    val size = rows.value.size
    rows.value = linkedMapOf()
    return size
  }
}
