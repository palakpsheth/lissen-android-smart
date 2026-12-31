package org.grakovne.lissen.content.cache.persistent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.NetworkType
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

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

  private val book =
    DetailedItem(
      id = "book-1",
      title = "Zero Hour",
      subtitle = null,
      author = "Craig Alanson",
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
      localProvided = true,
      createdAt = 0L,
      updatedAt = 0L,
    )

  @BeforeEach
  fun setUp() {
    playingBookFlow.value = book
    isPlayingFlow.value = true
    totalPositionFlow.value = 123.0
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
      coEvery { contentCachingManager.isRequestedContentCached(book, any(), 123.0) } returns true

      for (option in options) {
        every { downloadPreferences.getAutoDownloadOption() } returns option
        val job = service.updatePlaybackCache(book, isPlaying = true)
        assertNull(job)
      }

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

  @Test
  fun `skips enqueue when book is already scheduled in coordinator`() =
    runBlocking {
      every { downloadCoordinator.isScheduled("book-1") } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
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

  @Test
  fun `skips enqueue when book is paused in coordinator`() =
    runBlocking {
      every { downloadCoordinator.isPaused("book-1") } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 0) { contentCachingManager.isRequestedContentCached(any(), any(), any()) }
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

  @Test
  fun `enqueues book when requested chapters are not yet cached`() =
    runBlocking {
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) } returns false

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      coVerify(exactly = 1) {
        downloadCoordinator.enqueueBook(
          mediaItem = book,
          option = AllItemsDownloadOption,
          currentPosition = 123.0,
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
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) } returns true

      val job = service.updatePlaybackCache(book, isPlaying = true)

      assertNull(job)
      assertFalse(delayInvoked)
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

  @Test
  fun `delayed auto-download re-checks cache after delay and skips enqueue if cached during delay`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      var cached = false
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) } answers { cached }
      service.autoDownloadDelay = { cached = true }

      val job = service.updatePlaybackCache(book, isPlaying = true)
      withTimeout(2_000) { job?.join() }

      coVerify(exactly = 2) { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) }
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

  @Test
  fun `delayed auto-download enqueues after delay when still uncached and playing`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) } returns false

      val job = service.updatePlaybackCache(book, isPlaying = true)
      withTimeout(2_000) { job?.join() }

      coVerify(exactly = 2) { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) }
      coVerify(exactly = 1) {
        downloadCoordinator.enqueueBook(
          mediaItem = book,
          option = AllItemsDownloadOption,
          currentPosition = 123.0,
          libraryType = LibraryType.LIBRARY,
        )
      }
    }

  @Test
  fun `delayed auto-download does not enqueue if playback stopped during delay`() =
    runBlocking {
      every { downloadPreferences.getAutoDownloadDelayed() } returns true
      coEvery { contentCachingManager.isRequestedContentCached(book, AllItemsDownloadOption, 123.0) } returns false
      service.autoDownloadDelay = { isPlayingFlow.value = false }

      val job = service.updatePlaybackCache(book, isPlaying = true)
      withTimeout(2_000) { job?.join() }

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
}
