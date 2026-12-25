package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.ContentCachingProgress
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.temporary.CachedCoverProvider
import org.grakovne.lissen.content.cache.temporary.GroupCoverProvider
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookChapterState
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CachingModelViewTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val contentCachingProgress = mockk<ContentCachingProgress>(relaxed = true)
  private val contentCachingManager = mockk<ContentCachingManager>(relaxed = true)
  private val downloadCoordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val downloadQueueRepository = mockk<DownloadQueueRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val downloadPreferences = mockk<DownloadPreferences>(relaxed = true)
  private val cachedCoverProvider = mockk<CachedCoverProvider>(relaxed = true)
  private val groupCoverProvider = mockk<GroupCoverProvider>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)

  private val statusesFlow = MutableStateFlow<Map<String, CacheState>>(emptyMap())
  private val queueFlow = MutableStateFlow<List<DownloadQueueItem>>(emptyList())

  private lateinit var viewModel: CachingModelView

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { downloadCoordinator.statuses } returns statusesFlow
    every { downloadQueueRepository.observeAll() } returns queueFlow
    every { libraryPreferences.forceCacheFlow } returns flowOf(false)

    viewModel =
      CachingModelView(
        localCacheRepository = localCacheRepository,
        contentCachingProgress = contentCachingProgress,
        contentCachingManager = contentCachingManager,
        downloadCoordinator = downloadCoordinator,
        downloadQueueRepository = downloadQueueRepository,
        libraryPreferences = libraryPreferences,
        downloadPreferences = downloadPreferences,
        cachedCoverProvider = cachedCoverProvider,
        groupCoverProvider = groupCoverProvider,
        mediaProvider = mediaProvider,
      )
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
    unmockkAll()
  }

  @Nested
  inner class TotalCount {
    @Test
    fun `totalCount is initially 0`() {
      assertEquals(0, viewModel.totalCount.value)
    }

    @Test
    fun `downloadQueue exposes downloadQueueRepository observeAll`() =
      runTest(testDispatcher) {
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.downloadQueue.collect {} }
        assertEquals(emptyList<DownloadQueueItem>(), viewModel.downloadQueue.first())

        val queuedItem =
          DownloadQueueItem(
            itemId = "book-1",
            title = "Test Book",
            seriesId = "ser-1",
            seriesTitle = "Saga",
            option = AllItemsDownloadOption,
            currentPosition = 0.0,
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            state = DownloadQueueState.PAUSED,
            sequential = true,
            bytesDone = 50L,
            bytesTotal = 100L,
            attempts = 0,
            lastError = null,
            enqueuedAt = 1L,
            updatedAt = 2L,
          )
        queueFlow.value = listOf(queuedItem)

        assertEquals(listOf(queuedItem), viewModel.downloadQueue.value)
        collector.cancel()
      }
  }

  @Nested
  inner class CacheProgress {
    @Test
    fun `getProgress returns Idle for unknown book`() {
      val progress = viewModel.getProgress("unknown-book")
      assertEquals(CacheStatus.Idle, progress.value.status)
    }

    @Test
    fun `getProgress returns same flow for same book id`() {
      val first = viewModel.getProgress("book-1")
      val second = viewModel.getProgress("book-1")
      assertTrue(first === second)
    }

    @Test
    fun `observeStatus shares flow with getProgress and observes DownloadCoordinator statuses`() =
      runTest(testDispatcher) {
        val observed = viewModel.observeStatus("book-1")
        assertTrue(observed === viewModel.getProgress("book-1"))
        assertEquals(CacheStatus.Idle, observed.value.status)

        val state = CacheState(CacheStatus.Caching, 0.5, bytesPerSecond = 1_500_000L, etaSeconds = 45L)
        statusesFlow.value = mapOf("book-1" to state)

        assertEquals(CacheStatus.Caching, observed.value.status)
        assertEquals(0.5, observed.value.progress)
        assertEquals(1_500_000L, observed.value.bytesPerSecond)
        assertEquals(45L, observed.value.etaSeconds)

        statusesFlow.value = emptyMap()
        assertEquals(CacheStatus.Idle, observed.value.status)
      }
  }

  @Nested
  inner class ProvideCacheState {
    @Test
    fun `provideCacheState delegates to contentCachingManager`() {
      every { contentCachingManager.hasMetadataCached("book-1") } returns flowOf(true)

      viewModel.provideCacheState("book-1")

      verify { contentCachingManager.hasMetadataCached("book-1") }
    }

    @Test
    fun `provideCacheState with chapter delegates to contentCachingManager`() {
      every { contentCachingManager.hasMetadataCached("book-1", "ch-1") } returns flowOf(false)

      viewModel.provideCacheState("book-1", "ch-1")

      verify { contentCachingManager.hasMetadataCached("book-1", "ch-1") }
    }
  }

  @Nested
  inner class CacheForce {
    @Test
    fun `toggleCacheForce enables when currently disabled`() {
      every { libraryPreferences.isForceCache() } returns false

      viewModel.toggleCacheForce()

      verify { libraryPreferences.enableForceCache() }
    }

    @Test
    fun `toggleCacheForce disables when currently enabled`() {
      every { libraryPreferences.isForceCache() } returns true

      viewModel.toggleCacheForce()

      verify { libraryPreferences.disableForceCache() }
    }

    @Test
    fun `localCacheUsing delegates to preferences`() {
      every { libraryPreferences.isForceCache() } returns true
      assertTrue(viewModel.localCacheUsing())

      every { libraryPreferences.isForceCache() } returns false
      assertFalse(viewModel.localCacheUsing())
    }
  }

  @Nested
  inner class DownloadControls {
    @Test
    fun `cache delegates to downloadCoordinator enqueueBook`() =
      runTest(testDispatcher) {
        val item = detailedItem(id = "book-1")

        viewModel.cache(item, 42.5, CurrentItemDownloadOption)

        coVerify {
          downloadCoordinator.enqueueBook(
            mediaItem = item,
            option = CurrentItemDownloadOption,
            currentPosition = 42.5,
            libraryType = LibraryType.LIBRARY,
          )
        }
      }

    @Test
    fun `pause delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.pause("book-1")
        coVerify { downloadCoordinator.pause("book-1") }
      }

    @Test
    fun `resume delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.resume("book-1")
        coVerify { downloadCoordinator.resume("book-1") }
      }

    @Test
    fun `retry delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.retry("book-1")
        coVerify { downloadCoordinator.retry("book-1") }
      }

    @Test
    fun `stop delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.stop("book-1")
        coVerify { downloadCoordinator.stop("book-1") }
      }

    @Test
    fun `remove delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.remove("book-1")
        coVerify { downloadCoordinator.remove("book-1") }
      }

    @Test
    fun `pauseSeries delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.pauseSeries("series-1")
        coVerify { downloadCoordinator.pauseSeries("series-1") }
      }

    @Test
    fun `resumeSeries delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.resumeSeries("series-1")
        coVerify { downloadCoordinator.resumeSeries("series-1") }
      }

    @Test
    fun `stopSeries delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.stopSeries("series-1")
        coVerify { downloadCoordinator.stopSeries("series-1") }
      }

    @Test
    fun `removeSeries delegates to downloadCoordinator`() =
      runTest(testDispatcher) {
        viewModel.removeSeries("series-1")
        coVerify { downloadCoordinator.removeSeries("series-1") }
      }

    @Test
    fun `stopCaching delegates to downloadCoordinator stop`() =
      runTest(testDispatcher) {
        val item = detailedItem(id = "book-1")

        viewModel.stopCaching(item)

        coVerify { downloadCoordinator.stop("book-1") }
      }
  }

  @Nested
  inner class DropCache {
    @Test
    fun `dropCache by id routes through downloadCoordinator remove`() =
      runTest(testDispatcher) {
        viewModel.dropCache("book-1")
        coVerify { downloadCoordinator.remove("book-1") }
      }

    @Test
    fun `dropAllCache routes through downloadCoordinator clearAllAndDropCache`() =
      runTest(testDispatcher) {
        viewModel.dropAllCache()
        coVerify { downloadCoordinator.clearAllAndDropCache() }
      }

    @Test
    fun `dropCache by item and chapter delegates to contentCachingManager`() =
      runTest(testDispatcher) {
        val item = detailedItem(id = "book-1")
        val chapter = playingChapter(id = "ch-1")

        viewModel.dropCache(item, chapter)

        coVerify { contentCachingManager.dropCache(item, chapter) }
      }
  }

  @Nested
  inner class ClearCache {
    @Test
    fun `clearShortTermCache delegates to cover providers`() =
      runTest(testDispatcher) {
        viewModel.clearShortTermCache()
        coVerify { cachedCoverProvider.clearCache() }
        coVerify { groupCoverProvider.clearCache() }
      }
  }

  @Nested
  inner class FetchLatestUpdate {
    @Test
    fun `fetchLatestUpdate delegates to localCacheRepository`() =
      runTest(testDispatcher) {
        coEvery { localCacheRepository.fetchLatestUpdate("lib-1") } returns 12345L

        val result = viewModel.fetchLatestUpdate("lib-1")

        assertEquals(12345L, result)
      }
  }

  @Nested
  inner class DownloadChaptersCount {
    @Test
    fun `getDownloadChaptersCount delegates to preferences`() {
      every { downloadPreferences.getDownloadChaptersCount() } returns 5

      assertEquals(5, viewModel.getDownloadChaptersCount())
    }

    @Test
    fun `saveDownloadChaptersCount delegates to preferences`() {
      viewModel.saveDownloadChaptersCount(7)

      verify { downloadPreferences.saveDownloadChaptersCount(7) }
    }
  }

  @Nested
  inner class CacheSeries {
    @Test
    fun `enqueues every book of the series in series order via downloadCoordinator`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems("lib-1", "series-1", LibraryType.LIBRARY, includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-3", "Saga #3"), book("book-1", "Saga #1"), book("book-2", "Saga #2")))

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify {
          downloadCoordinator.enqueueSeries(
            seriesId = "series-1",
            seriesTitle = "Saga",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            books = listOf("book-1" to "book-1", "book-2" to "book-2", "book-3" to "book-3"),
          )
        }
      }

    @Test
    fun `enqueues unfinished books of the series and skips finished ones`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems("lib-1", "series-1", LibraryType.LIBRARY, includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-1", "Saga #1"), book("book-2", "Saga #2"), book("book-3", "Saga #3")))
        coEvery { localCacheRepository.fetchFinishedBookIds(listOf("book-1", "book-2", "book-3")) } returns setOf("book-2")

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify {
          downloadCoordinator.enqueueSeries(
            seriesId = "series-1",
            seriesTitle = "Saga",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            books = listOf("book-1" to "book-1", "book-3" to "book-3"),
          )
        }
      }

    @Test
    fun `cacheSeries overload by series metadata enqueues unfinished books`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems("lib-1", "series-1", LibraryType.LIBRARY, includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-2", "Saga #2"), book("book-1", "Saga #1")))
        coEvery { localCacheRepository.fetchFinishedBookIds(listOf("book-1", "book-2")) } returns setOf("book-1")

        viewModel.cacheSeries(
          seriesId = "series-1",
          seriesTitle = "Saga",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
        )

        coVerify {
          downloadCoordinator.enqueueSeries(
            seriesId = "series-1",
            seriesTitle = "Saga",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            books = listOf("book-2" to "book-2"),
          )
        }
      }

    @Test
    fun `skips already downloaded books when caching a series`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems("lib-1", "series-1", LibraryType.LIBRARY, includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-1", "Saga #1"), book("book-2", "Saga #2")))
        coEvery { localCacheRepository.fetchDownloadedIds(listOf("book-1", "book-2")) } returns setOf("book-1")

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify {
          downloadCoordinator.enqueueSeries(
            seriesId = "series-1",
            seriesTitle = "Saga",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            books = listOf("book-2" to "book-2"),
          )
        }
      }

    @Test
    fun `skips books that are already scheduled so a second tap does not restart them`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems(any(), any(), any(), includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-1", "Saga #1"), book("book-2", "Saga #2")))
        every { downloadCoordinator.isScheduled("book-1") } returns true

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify {
          downloadCoordinator.enqueueSeries(
            seriesId = "series-1",
            seriesTitle = "Saga",
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            books = listOf("book-2" to "book-2"),
          )
        }
      }

    @Test
    fun `does not enqueue when every book of the series is finished or scheduled`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems(any(), any(), any(), includeFinished = true) } returns
          OperationResult.Success(listOf(book("book-1", "Saga #1"), book("book-2", "Saga #2")))
        coEvery { localCacheRepository.fetchFinishedBookIds(listOf("book-1", "book-2")) } returns setOf("book-1")
        every { downloadCoordinator.isScheduled("book-2") } returns true

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify(exactly = 0) {
          downloadCoordinator.enqueueSeries(
            seriesId = any(),
            seriesTitle = any(),
            libraryId = any(),
            libraryType = any(),
            books = any(),
          )
        }
      }

    @Test
    fun `reports an error instead of downloading the playing book when the series is empty`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems(any(), any(), any(), includeFinished = true) } returns OperationResult.Success(emptyList())

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify(exactly = 0) {
          downloadCoordinator.enqueueSeries(
            seriesId = any(),
            seriesTitle = any(),
            libraryId = any(),
            libraryType = any(),
            books = any(),
          )
        }
        coVerify { contentCachingProgress.emit("book-1", CacheState(CacheStatus.Error)) }
      }

    @Test
    fun `does nothing for a book outside any series`() =
      runTest(testDispatcher) {
        viewModel.cacheSeries(detailedItem(series = emptyList()))

        coVerify(exactly = 0) { mediaProvider.fetchSeriesItems(any(), any(), any(), any()) }
        coVerify(exactly = 0) {
          downloadCoordinator.enqueueSeries(
            seriesId = any(),
            seriesTitle = any(),
            libraryId = any(),
            libraryType = any(),
            books = any(),
          )
        }
      }

    @Test
    fun `does nothing when the series has no server id`() =
      runTest(testDispatcher) {
        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", null))))

        coVerify(exactly = 0) { mediaProvider.fetchSeriesItems(any(), any(), any(), any()) }
        coVerify(exactly = 0) {
          downloadCoordinator.enqueueSeries(
            seriesId = any(),
            seriesTitle = any(),
            libraryId = any(),
            libraryType = any(),
            books = any(),
          )
        }
      }

    @Test
    fun `reports an error on the playing book when the series cannot be fetched`() =
      runTest(testDispatcher) {
        coEvery { mediaProvider.fetchSeriesItems(any(), any(), any(), includeFinished = true) } returns
          OperationResult.Error(OperationError.NetworkError)

        viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

        coVerify(exactly = 0) {
          downloadCoordinator.enqueueSeries(
            seriesId = any(),
            seriesTitle = any(),
            libraryId = any(),
            libraryType = any(),
            books = any(),
          )
        }
        coVerify { contentCachingProgress.emit("book-1", CacheState(CacheStatus.Error)) }
      }

    private fun book(
      id: String,
      series: String,
    ) = Book(id = id, subtitle = null, series = series, title = id, author = null)
  }

  private fun detailedItem(
    id: String = "book-1",
    series: List<BookSeries> = emptyList(),
  ) = DetailedItem(
    id = id,
    title = "Test Book",
    subtitle = null,
    author = "Author",
    narrator = null,
    publisher = null,
    series = series,
    year = null,
    abstract = null,
    files = emptyList(),
    chapters = emptyList(),
    progress = null,
    libraryId = "lib-1",
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
    libraryType = LibraryType.LIBRARY,
  )

  private fun playingChapter(id: String = "ch-1") =
    PlayingChapter(
      id = id,
      title = "Chapter 1",
      start = 0.0,
      end = 100.0,
      duration = 100.0,
      available = true,
      podcastEpisodeState = BookChapterState.FINISHED,
    )
}
