package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.NetworkType
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ContentAutoCachingServiceTest {
  private val playingBookFlow = MutableStateFlow<DetailedItem?>(null)
  private val isPlayingFlow = MutableStateFlow(false)
  private val totalPositionFlow = MutableStateFlow(0.0)
  private val currentChapterIndexFlow = MutableStateFlow(0)

  private val mediaRepository = mockk<MediaRepository>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val channel = mockk<MediaChannel>(relaxed = true)
  private val downloadPreferences = mockk<DownloadPreferences>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val downloadCoordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val contentCachingManager = mockk<ContentCachingManager>(relaxed = true)

  private lateinit var service: ContentAutoCachingService

  // Real-data provenance: "Zero Hour" (Expeditionary Force) multi-chapter single-.m4b layout, playing chapter 15 (index 14).
  private val zeroHourChapters =
    (0 until 16).map { index ->
      val start = index * 1_800.0
      PlayingChapter(
        id = "c$index",
        title = "%03d".format(index + 1),
        start = start,
        end = start + 1_800.0,
        duration = 1_800.0,
        available = index < 14,
        podcastEpisodeState = null,
        index = index,
      )
    }

  private val zeroHourFiles =
    listOf(
      BookFile(
        id = "f0",
        name = "Zero Hour.m4b",
        duration = 16 * 1_800.0,
        size = 500_000_000L,
        mimeType = "audio/mp4",
      ),
    )

  private val book =
    DetailedItem(
      id = "book-1",
      title = "Zero Hour",
      subtitle = null,
      author = "Craig Alanson",
      narrator = "R.C. Bray",
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = zeroHourFiles,
      chapters = zeroHourChapters,
      progress = null,
      libraryId = "lib-1",
      libraryType = LibraryType.LIBRARY,
      localProvided = true,
      createdAt = 0L,
      updatedAt = 0L,
    )

  @BeforeEach
  fun setUp() {
    playingBookFlow.value = book
    isPlayingFlow.value = true
    totalPositionFlow.value = CHAPTER_15_POSITION
    currentChapterIndexFlow.value = 14

    every { mediaRepository.playingBook } returns playingBookFlow
    every { mediaRepository.isPlaying } returns isPlayingFlow
    every { mediaRepository.totalPosition } returns totalPositionFlow
    every { mediaRepository.currentChapterIndex } returns currentChapterIndexFlow
    every { mediaProvider.providePreferredChannel() } returns channel
    every { downloadPreferences.getAutoDownloadOption() } returns AllItemsDownloadOption
    every { downloadPreferences.getAutoDownloadNetworkType() } returns NetworkTypeAutoCache.WIFI_ONLY
    every { downloadPreferences.getAutoDownloadLibraryTypes() } returns LibraryType.entries
    every { downloadPreferences.getAutoDownloadDelayed() } returns false
    every { libraryPreferences.isForceCache() } returns false
    every { networkService.isNetworkAvailable() } returns true
    every { networkService.getCurrentNetworkType() } returns NetworkType.WIFI
    every { downloadCoordinator.isPaused(any()) } returns false
    every { downloadCoordinator.isScheduled(any()) } returns false
    coEvery { contentCachingManager.isRequestedContentCached(any(), any(), any()) } returns false

    service =
      ContentAutoCachingService(
        mediaRepository = mediaRepository,
        mediaProvider = mediaProvider,
        downloadPreferences = downloadPreferences,
        libraryPreferences = libraryPreferences,
        networkService = networkService,
        downloadCoordinator = downloadCoordinator,
        contentCachingManager = contentCachingManager,
      ).also {
        it.autoDownloadDelay = {}
      }
  }

  @Test
  fun `skips enqueue when requested chapters are already cached`() =
    runBlocking {
      val options: List<DownloadOption> =
        listOf(
          AllItemsDownloadOption,
          CurrentItemDownloadOption,
          NumberItemDownloadOption(5),
          RemainingItemsDownloadOption,
        )
      coEvery { contentCachingManager.isRequestedContentCached(book, any(), CHAPTER_15_POSITION) } returns true

      for (option in options) {
        every { downloadPreferences.getAutoDownloadOption() } returns option
        val job = service.updatePlaybackCache(book, isPlaying = true)
        assertNull(job)
        coVerify(exactly = 1) { contentCachingManager.isRequestedContentCached(book, option, CHAPTER_15_POSITION) }
      }

      verifyNoEnqueue()
    }

  @Test
  fun `real ContentCachingManager with on-disk m4b skips enqueue on pause-to-play and marks chapter cached locally`(
    @TempDir dir: File,
  ) = runBlocking {
    val m4bFile = File(dir, "f0.m4b").apply { writeBytes(ByteArray(128) { 7 }) }
    val bookRepository = mockk<CachedBookRepository>(relaxed = true)
    val properties = mockk<OfflineBookStorageProperties>(relaxed = true)
    every { properties.provideMediaCachePatch("book-1", "f0") } returns m4bFile
    coEvery { bookRepository.fetchBook("book-1") } returns book

    val realManager =
      ContentCachingManager(
        context = mockk<Context>(relaxed = true),
        bookRepository = bookRepository,
        libraryRepository = mockk<CachedLibraryRepository>(relaxed = true),
        properties = properties,
        registry = CachingSessionRegistry(),
        progress = ContentCachingProgress(),
        storageSpaceProvider = StorageSpaceProvider { Long.MAX_VALUE },
      )
    val wiredService =
      ContentAutoCachingService(
        mediaRepository = mediaRepository,
        mediaProvider = mediaProvider,
        downloadPreferences = downloadPreferences,
        libraryPreferences = libraryPreferences,
        networkService = networkService,
        downloadCoordinator = downloadCoordinator,
        contentCachingManager = realManager,
      )
    every { downloadPreferences.getAutoDownloadOption() } returns CurrentItemDownloadOption

    val job = wiredService.updatePlaybackCache(book, isPlaying = true)

    assertNull(job)
    verifyNoEnqueue()
    coVerify(exactly = 1) { bookRepository.markChaptersCached("book-1", listOf("c14")) }
  }

  @Test
  fun `onCreate flow skips enqueue on pause-to-play and chapter transitions when cached and survives exceptions without dying`() =
    runBlocking {
      val attempts = AtomicInteger(0)
      val enqueued = AtomicInteger(0)
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, any()) } coAnswers {
        when (attempts.incrementAndGet()) {
          1 -> throw IllegalStateException("transient sqlite failure")
          2, 3 -> true
          else -> false
        }
      }
      coEvery {
        downloadCoordinator.enqueueBook(
          mediaItem = book,
          option = AllItemsDownloadOption,
          currentPosition = any(),
          libraryType = LibraryType.LIBRARY,
        )
      } answers {
        enqueued.incrementAndGet()
        mockk(relaxed = true)
      }

      isPlayingFlow.value = false
      service.onCreate()
      delay(30)

      // 1st play throws -> collector must stay alive.
      isPlayingFlow.value = true
      awaitCondition { attempts.get() >= 1 }
      delay(30)

      // Pause -> resume (cached) must skip enqueue.
      isPlayingFlow.value = false
      delay(20)
      isPlayingFlow.value = true
      awaitCondition { attempts.get() >= 2 }
      delay(20)

      // Chapter advance (cached) must skip enqueue.
      currentChapterIndexFlow.value = 15
      awaitCondition { attempts.get() >= 3 }
      delay(20)
      verifyNoEnqueue()

      // Pause -> resume (uncached) must enqueue, proving collector survived the earlier exception.
      isPlayingFlow.value = false
      delay(20)
      isPlayingFlow.value = true
      awaitCondition { enqueued.get() == 1 }
    }

  @Test
  fun `re-checks pause force-cache and network guards after suspending cache check before enqueueBook`() =
    runBlocking {
      var pausedAfterCheck = false
      var forceCacheAfterCheck = false
      var networkAfterCheck = true
      every { downloadCoordinator.isPaused("book-1") } answers { pausedAfterCheck }
      every { libraryPreferences.isForceCache() } answers { forceCacheAfterCheck }
      every { networkService.isNetworkAvailable() } answers { networkAfterCheck }

      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } answers {
        pausedAfterCheck = true
        false
      }
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      pausedAfterCheck = false
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } answers {
        forceCacheAfterCheck = true
        false
      }
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      forceCacheAfterCheck = false
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } answers {
        networkAfterCheck = false
        false
      }
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      verifyNoEnqueue()
    }

  @Test
  fun `skips enqueue when book is already scheduled in coordinator`() =
    runBlocking {
      every { downloadCoordinator.isScheduled("book-1") } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
      verifyNoEnqueue()
    }

  @Test
  fun `skips enqueue when book is paused in coordinator`() =
    runBlocking {
      every { downloadCoordinator.isPaused("book-1") } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
      verifyNoEnqueue()
    }

  @Test
  fun `skips enqueue and does not call fetchLibraries when not playing or force cache is enabled`() =
    runBlocking {
      val bookWithoutLibraryType = book.copy(libraryType = null)
      coEvery { channel.fetchLibraries() } returns
        OperationResult.Success(listOf(Library(id = "lib-1", title = "Audiobooks", type = LibraryType.LIBRARY)))

      assertNull(service.updatePlaybackCache(bookWithoutLibraryType, isPlaying = false))

      every { libraryPreferences.isForceCache() } returns true
      assertNull(service.updatePlaybackCache(bookWithoutLibraryType, isPlaying = true))

      coVerify(exactly = 0) { channel.fetchLibraries() }
      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
      verifyNoEnqueue()
    }

  @Test
  fun `skips enqueue when offline network type null cellular on wifi-only or library type disallowed`() =
    runBlocking {
      every { networkService.isNetworkAvailable() } returns false
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      every { networkService.isNetworkAvailable() } returns true
      every { networkService.getCurrentNetworkType() } returns null
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      every { networkService.getCurrentNetworkType() } returns NetworkType.CELLULAR
      every { downloadPreferences.getAutoDownloadNetworkType() } returns NetworkTypeAutoCache.WIFI_ONLY
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      every { networkService.getCurrentNetworkType() } returns NetworkType.WIFI
      every { downloadPreferences.getAutoDownloadLibraryTypes() } returns listOf(LibraryType.PODCAST)
      assertNull(service.updatePlaybackCache(book, isPlaying = true))

      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
      verifyNoEnqueue()
    }

  @Test
  fun `falls back to channel fetchLibraries when playingItem libraryType is null`() =
    runBlocking {
      val bookWithoutLibraryType = book.copy(libraryType = null)
      coEvery { channel.fetchLibraries() } returns
        OperationResult.Success(listOf(Library(id = "lib-1", title = "Audiobooks", type = LibraryType.LIBRARY)))
      coEvery {
        contentCachingManager.isRequestedContentCached(
          bookWithoutLibraryType,
          AllItemsDownloadOption,
          CHAPTER_15_POSITION,
        )
      } returns false

      assertNull(service.updatePlaybackCache(bookWithoutLibraryType, isPlaying = true))

      coVerify(exactly = 1) { channel.fetchLibraries() }
      coVerify(exactly = 1) {
        downloadCoordinator.enqueueBook(
          mediaItem = bookWithoutLibraryType,
          option = AllItemsDownloadOption,
          currentPosition = CHAPTER_15_POSITION,
          libraryType = LibraryType.LIBRARY,
        )
      }
    }

  @Test
  fun `enqueues book when requested chapters are not yet cached`() =
    runBlocking {
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } returns false

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 1) {
        downloadCoordinator.enqueueBook(
          mediaItem = book,
          option = AllItemsDownloadOption,
          currentPosition = CHAPTER_15_POSITION,
          libraryType = LibraryType.LIBRARY,
        )
      }
    }

  @Test
  fun `delayed auto-download skips delay and enqueue when already cached`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      var delayInvoked = false
      service.autoDownloadDelay = { delayInvoked = true }
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      assertFalse(delayInvoked)
      verifyNoEnqueue()
    }

  @Test
  fun `delayed auto-download re-checks cache after delay and skips enqueue if cached during delay`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      var cached = false
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } answers { cached }
      service.autoDownloadDelay = { cached = true }

      val job = service.updatePlaybackCache(book, isPlaying = true)
      withTimeout(2_000) { job?.join() }

      coVerify(exactly = 2) { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) }
      verifyNoEnqueue()
    }

  @Test
  fun `delayed auto-download enqueues after delay when still uncached and playing`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } returns false

      val job = service.updatePlaybackCache(book, isPlaying = true)
      withTimeout(2_000) { job?.join() }

      coVerify(exactly = 2) { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) }
      coVerify(exactly = 1) {
        downloadCoordinator.enqueueBook(
          mediaItem = book,
          option = AllItemsDownloadOption,
          currentPosition = CHAPTER_15_POSITION,
          libraryType = LibraryType.LIBRARY,
        )
      }
    }

  @Test
  fun `delayed auto-download does not enqueue if playback stopped or book changed during delay`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, CHAPTER_15_POSITION) } returns false

      service.autoDownloadDelay = { isPlayingFlow.value = false }
      withTimeout(2_000) { service.updatePlaybackCache(book, isPlaying = true)?.join() }

      isPlayingFlow.value = true
      service.autoDownloadDelay = { playingBookFlow.value = book.copy(id = "book-2") }
      withTimeout(2_000) { service.updatePlaybackCache(book, isPlaying = true)?.join() }

      verifyNoEnqueue()
    }

  private fun verifyNoEnqueue() {
    coVerify(exactly = 0) {
      downloadCoordinator.enqueueBook(
        mediaItem = any(),
        option = any(),
        currentPosition = any(),
        libraryType = any(),
        sequential = any(),
        seriesId = any(),
        seriesTitle = any(),
      )
    }
  }

  private suspend fun awaitCondition(predicate: () -> Boolean) {
    withTimeout(2_000) {
      while (!predicate()) {
        delay(10)
      }
    }
  }

  companion object {
    private const val CHAPTER_15_POSITION = 25_200.0
  }
}
