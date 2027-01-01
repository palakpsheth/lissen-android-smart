package org.grakovne.lissen.content

import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfChannelProvider
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.ProgressVersionTracker
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.common.ChannelAuthService
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.EpisodeOrderingConfiguration
import org.grakovne.lissen.common.EpisodeOrderingOption
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.temporary.CachedBookmarkProvider
import org.grakovne.lissen.content.cache.temporary.CachedCoverProvider
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.content.outbox.AccountDataResetter
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.FinishedMark
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.domain.UserAccount
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.File
import javax.inject.Provider

class LissenMediaProviderTest {
  private val preferences = mockk<LibraryPreferences>(relaxed = true)
  private val channelProvider = mockk<AudiobookshelfChannelProvider>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val cachedCoverProvider = mockk<CachedCoverProvider>(relaxed = true)
  private val cachedBookmarkProvider = mockk<CachedBookmarkProvider>(relaxed = true)
  private val conditionalCache = mockk<ConditionalCache>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val refreshScope = RefreshScope()
  private val apiHttpCache = mockk<ApiHttpCache>(relaxed = true)
  private val accountDataResetter = mockk<AccountDataResetter>(relaxed = true)
  private val outboxGate = OutboxGate()
  private val progressVersionTracker = spyk(ProgressVersionTracker())
  private val mediaChannel = mockk<MediaChannel>(relaxed = true)

  private lateinit var provider: LissenMediaProvider

  @BeforeEach
  fun setup() {
    coEvery { localCacheRepository.fetchFinishedMark(any()) } returns null
    coEvery { localCacheRepository.fetchPendingSyncBookIds() } returns emptySet()
    every { channelProvider.provideMediaChannel() } returns mediaChannel
    every { channelProvider.provideMediaChannel(any()) } returns mediaChannel
    provider =
      LissenMediaProvider(
        preferences,
        channelProvider,
        localCacheRepository,
        cachedCoverProvider,
        cachedBookmarkProvider,
        CachedFinishedMarkProvider(channelProvider, localCacheRepository),
        conditionalCache,
        catalogRepository,
        refreshScope,
        apiHttpCache,
        Provider { accountDataResetter },
        outboxGate,
        progressVersionTracker,
      )
  }

  @Nested
  inner class FetchBook {
    @Test
    fun `returns from local cache when force cache enabled and cache hit`() =
      runBlocking {
        val item = detailedItem("book-1")
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        assertEquals("book-1", (result as OperationResult.Success).data.id)
      }

    @Test
    fun `returns Error when force cache enabled and cache miss`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns null

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Error::class.java, result)
        assertEquals(OperationError.InternalError, (result as OperationResult.Error).code)
      }

    @Test
    fun `does not call channel when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook(any()) } returns null

        provider.fetchBook("book-1")

        coVerify(exactly = 0) { mediaChannel.fetchBook(any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        val item = detailedItem("book-1")
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { mediaChannel.fetchBook("book-1") }
      }

    @Test
    fun `moves progress to the first available chapter when the current one is dropped`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 10.0, available = false),
                chapter("c1", 1, 10.0, available = false),
                chapter("c2", 2, 10.0),
              ),
          ).copy(progress = MediaProgress(currentTime = 15.0, isFinished = false, lastUpdate = 1L))
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(20.0, result.data.progress?.currentTime)
        assertEquals(false, result.data.progress?.isFinished)
      }

    @Test
    fun `moving to an available chapter prefers the nearest one over the first`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val item =
          detailedItem(
            chapters = (0 until 5).map { chapter("c$it", it, 20.0) },
            files = (0 until 5).map { BookFile("c$it", "0$it.mp3", 20.0, 0, "audio/mpeg") },
            localProvided = true,
            progress = MediaProgress(currentTime = 45.0, isFinished = false, lastUpdate = 1L),
          )
        coEvery { localCacheRepository.fetchBook("book-1") } returns item
        (0 until 5).forEach { i ->
          every { localCacheRepository.provideFileUri("book-1", "c$i") } returns
            if (i == 2) null else mockk(relaxed = true)
        }

        val result = provider.fetchBook("book-1") as OperationResult.Success

        // c2 is missing; c1 (one away) wins over c0 (two away)
        assertEquals(20.0, result.data.progress?.currentTime)
      }

    @Test
    fun `a fully uncached book stays openable with its progress unchanged`() =
      runBlocking {
        val item =
          detailedItem(chapters = listOf(chapter("c0", 0, 10.0, available = false)))
            .copy(progress = MediaProgress(currentTime = 5.0, isFinished = false, lastUpdate = 1L))
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        assertEquals(5.0, (result as OperationResult.Success).data.progress?.currentTime)
      }

    @Test
    fun `applies the stored episode ordering to podcasts`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 10.0, publishedAt = 1L),
                chapter("c1", 1, 10.0, publishedAt = 2L),
              ),
          ).copy(libraryType = LibraryType.PODCAST)
        every { preferences.isForceCache() } returns false
        every { preferences.getEpisodeOrdering("book-1") } returns
          EpisodeOrderingConfiguration(EpisodeOrderingOption.PUBLISHED_AT, LibraryOrderingDirection.DESCENDING)
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf("c1", "c0"), result.data.chapters.map { it.id })
      }

    @Test
    fun `a stored item without indices is reordered like any other`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 10.0),
                chapter("c1", 0, 10.0).copy(start = 10.0, end = 20.0),
              ),
          ).copy(libraryType = LibraryType.PODCAST)
        every { preferences.isForceCache() } returns true
        every { preferences.getEpisodeOrdering("book-1") } returns
          EpisodeOrderingConfiguration(EpisodeOrderingOption.PUBLISHED_AT, LibraryOrderingDirection.DESCENDING)
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf("c1", "c0"), result.data.chapters.map { it.id })
      }

    @Test
    fun `applies a stored ordering even when the cached item lost its library type`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 10.0, publishedAt = 1L),
                chapter("c1", 1, 10.0, publishedAt = 2L),
              ),
          ).copy(libraryType = null)
        every { preferences.isForceCache() } returns true
        every { preferences.getEpisodeOrdering("book-1") } returns
          EpisodeOrderingConfiguration(EpisodeOrderingOption.PUBLISHED_AT, LibraryOrderingDirection.DESCENDING)
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf("c1", "c0"), result.data.chapters.map { it.id })
      }

    @Test
    fun `channel item is canonicalized before the cached progress is merged in`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c1", 0, 10.0, publishedAt = 2L),
                chapter("c0", 1, 10.0, publishedAt = 1L),
              ),
          ).copy(
            libraryType = LibraryType.PODCAST,
            progress = MediaProgress(currentTime = 5.0, isFinished = false, lastUpdate = 1L),
          )
        every { preferences.isForceCache() } returns false
        every { preferences.getEpisodeOrdering("book-1") } returns null
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)

        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 15.0, isFinished = false, lastUpdate = 2L)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf("c0", "c1"), result.data.chapters.map { it.id })
        assertEquals(15.0, result.data.progress?.currentTime)
      }

    @Test
    fun `channel progress is translated into canonical coordinates when it wins the merge`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c1", 0, 10.0, publishedAt = 2L),
                chapter("c0", 1, 10.0, publishedAt = 1L),
              ),
          ).copy(
            libraryType = LibraryType.PODCAST,
            progress = MediaProgress(currentTime = 5.0, isFinished = false, lastUpdate = 2L),
          )
        every { preferences.isForceCache() } returns false
        every { preferences.getEpisodeOrdering("book-1") } returns null
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 3.0, isFinished = false, lastUpdate = 1L)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(15.0, result.data.progress?.currentTime)
      }

    @Test
    fun `restores the canonical order for books whatever order the cache returns`() =
      runBlocking {
        val item =
          detailedItem(
            chapters =
              listOf(
                chapter("c1", 1, 10.0),
                chapter("c0", 0, 10.0),
              ),
          ).copy(libraryType = LibraryType.LIBRARY)
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf("c0", "c1"), result.data.chapters.map { it.id })
        assertEquals(listOf(0.0, 10.0), result.data.chapters.map { it.start })
      }

    @Test
    fun `falls back to local cache when channel fails and force cache disabled`() =
      runBlocking {
        val item = detailedItem("book-1")
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("book-1") } returns
          OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchBook("book-1") } returns item

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        assertEquals("book-1", (result as OperationResult.Success).data.id)
      }

    @Test
    fun `returns Error when channel fails and no cached copy exists`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook(any()) } returns
          OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchBook(any()) } returns null

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Error::class.java, result)
        assertEquals(OperationError.NetworkError, (result as OperationResult.Error).code)
      }

    @Test
    fun `checks local cache first and returns cached book without network call when force cache disabled`() =
      runBlocking {
        val cached = detailedItem("book-1", chapters = listOf(chapter("c0", 0, 20.0)), localProvided = true)
        every { preferences.isForceCache() } returns false
        coEvery { localCacheRepository.fetchBook("book-1") } returns cached
        every { localCacheRepository.provideFileUri("book-1", "c0") } returns mockk(relaxed = true)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals("book-1", result.data.id)
        assertTrue(result.data.localProvided)
        coVerify(exactly = 0) { mediaChannel.fetchBook(any()) }
      }

    @Test
    fun `checks local cache first and falls through to channel on local miss when force cache disabled`() =
      runBlocking {
        val item = detailedItem("book-1")
        every { preferences.isForceCache() } returns false
        coEvery { localCacheRepository.fetchBook("book-1") } returns null
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.fetchBook("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify(atLeast = 1) { localCacheRepository.fetchBook("book-1") }
        coVerify(exactly = 1) { mediaChannel.fetchBook("book-1") }
      }

    @Test
    fun `a cached shared file keeps progress in an unmarked chapter`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val item =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 20.0), chapter("c1", 1, 20.0, available = false)),
            files = listOf(BookFile("f0", "book.m4b", 40.0, 0, "audio/mp4")),
            localProvided = true,
            progress = MediaProgress(currentTime = 25.0, isFinished = false, lastUpdate = 1L),
          )
        coEvery { localCacheRepository.fetchBook("book-1") } returns item
        every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(25.0, result.data.progress?.currentTime)
        assertEquals(listOf(true, true), result.data.chapters.map { it.available })
      }

    @Test
    fun `a cached multi-file book still redirects away from a missing file`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val item =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 20.0), chapter("c1", 1, 20.0)),
            files = listOf(BookFile("f0", "01.mp3", 20.0, 0, "audio/mpeg"), BookFile("f1", "02.mp3", 20.0, 0, "audio/mpeg")),
            localProvided = true,
            progress = MediaProgress(currentTime = 25.0, isFinished = false, lastUpdate = 1L),
          )
        coEvery { localCacheRepository.fetchBook("book-1") } returns item
        every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
        every { localCacheRepository.provideFileUri("book-1", "f1") } returns null

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertEquals(listOf(true, false), result.data.chapters.map { it.available })
        assertNull(result.data.progress)
      }

    @Test
    fun `the unmarked tail is probed with the last chapter`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val item =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 10.0)),
            files = listOf(BookFile("f0", "01.mp3", 10.0, 0, "audio/mpeg"), BookFile("f1", "02.mp3", 10.0, 0, "audio/mpeg")),
            localProvided = true,
          )
        coEvery { localCacheRepository.fetchBook("book-1") } returns item
        every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
        every { localCacheRepository.provideFileUri("book-1", "f1") } returns null

        val result = provider.fetchBook("book-1") as OperationResult.Success

        // the 10s chapter is extended to the 20s of files, so f1 is part of it and its
        // absence makes the chapter unavailable instead of silently truncating the audio
        verify(exactly = 1) { localCacheRepository.provideFileUri(any(), "f1") }
        assertEquals(listOf(false), result.data.chapters.map { it.available })
      }

    @Test
    fun `a clip below the player epsilon does not make the chapter unavailable`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val item =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 10.006), chapter("c1", 1, 9.994)),
            files =
              listOf(
                BookFile("f0", "01.mp3", 10.0, 0, "audio/mpeg"),
                BookFile("f1", "02.mp3", 10.0, 0, "audio/mpeg"),
              ),
            localProvided = true,
          )
        coEvery { localCacheRepository.fetchBook("book-1") } returns item
        every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
        every { localCacheRepository.provideFileUri("book-1", "f1") } returns null

        val result = provider.fetchBook("book-1") as OperationResult.Success

        // the 6 ms tail of c0 in f1 is below the player epsilon, so only c1 is unavailable
        assertTrue(result.data.chapters[0].available)
        assertFalse(result.data.chapters[1].available)
      }

    @Test
    fun `an unfinished position past the timeline end is pinned and kept`() =
      runBlocking {
        val stored =
          detailedItem(chapters = listOf(chapter("c0", 0, 100.0)))
            .copy(progress = MediaProgress(currentTime = 150.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.withLatestProgress(stored)

        assertEquals(100.0, result.progress?.currentTime)
        assertFalse(result.progress?.isFinished == true)
      }

    @Test
    fun `a server item is not reconciled against the local cache`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val item = detailedItem(chapters = listOf(chapter("c0", 0, 20.0)))
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)

        val result = provider.fetchBook("book-1") as OperationResult.Success

        assertTrue(
          result.data.chapters
            .single()
            .available,
        )
        verify(exactly = 0) { localCacheRepository.provideFileUri(any(), any()) }
      }
  }

  @Nested
  inner class FetchBookFromServer {
    @Test
    fun `goes to the channel even when force cache is enabled`() =
      runBlocking {
        val item = detailedItem("book-1")
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchBook("book-1") } returns detailedItem("book-1").copy(progress = MediaProgress(1.0, false, 1L))
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.fetchBookFromServer("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { mediaChannel.fetchBook("book-1") }
        coVerify(exactly = 0) { localCacheRepository.fetchBook(any()) }
      }

    @Test
    fun `returns Error instead of falling back to the cached book`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchBook("book-1") } returns detailedItem("book-1")

        val result = provider.fetchBookFromServer("book-1")

        assertInstanceOf(OperationResult.Error::class.java, result)
        assertEquals(OperationError.NetworkError, (result as OperationResult.Error).code)
        coVerify(exactly = 0) { localCacheRepository.fetchBook(any()) }
      }

    @Test
    fun `preserves finished progress for foreground refresh`() =
      runBlocking {
        val item =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 100.0)),
            progress = MediaProgress(currentTime = 100.0, isFinished = true, lastUpdate = 2_000L),
          )
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.fetchBookFromServer("book-1") as OperationResult.Success

        assertEquals(true, result.data.progress?.isFinished)
        assertEquals(100.0, result.data.progress?.currentTime)
      }
  }

  @Nested
  inner class LatestProgress {
    private val item = detailedItem("book-1", chapters = listOf(chapter("c0", 0, 100.0), chapter("c1", 1, 100.0)))

    @Test
    fun `a fresher cached progress replaces the stored one`() =
      runBlocking {
        val stored = item.copy(progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 150.0, isFinished = false, lastUpdate = 2_000L)

        val result = provider.withLatestProgress(stored)

        assertEquals(150.0, result.progress?.currentTime)
      }

    @Test
    fun `an older cached progress is ignored`() =
      runBlocking {
        val stored = item.copy(progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 2_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 150.0, isFinished = false, lastUpdate = 1_000L)

        val result = provider.withLatestProgress(stored)

        assertEquals(30.0, result.progress?.currentTime)
      }

    @Test
    fun `position 0 left by an interrupted drop of the mark does not replace the cached one`() =
      runBlocking {
        val stored = item.copy(progress = MediaProgress(currentTime = 0.0, isFinished = false, lastUpdate = 2_000L))
        coEvery { localCacheRepository.isFinishedMarkDropPending("book-1") } returns true
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 150.0, isFinished = false, lastUpdate = 1_000L)

        val result = provider.withLatestProgress(stored)

        assertEquals(150.0, result.progress?.currentTime)
      }

    @Test
    fun `without a cached progress the stored one stays`() =
      runBlocking {
        val stored = item.copy(progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.withLatestProgress(stored)

        assertEquals(30.0, result.progress?.currentTime)
      }

    @Test
    fun `a stored podcast in the user's order gets the cached position translated into that order`() =
      runBlocking {
        val stored =
          detailedItem(
            chapters =
              listOf(
                chapter("c1", 1, 10.0, publishedAt = 2L).copy(start = 0.0, end = 10.0),
                chapter("c0", 0, 10.0, publishedAt = 1L).copy(start = 10.0, end = 20.0),
              ),
          ).copy(libraryType = LibraryType.PODCAST, progress = MediaProgress(currentTime = 5.0, isFinished = false, lastUpdate = 1_000L))
        every { preferences.getEpisodeOrdering("book-1") } returns
          EpisodeOrderingConfiguration(EpisodeOrderingOption.PUBLISHED_AT, LibraryOrderingDirection.DESCENDING)

        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 3.0, isFinished = false, lastUpdate = 2_000L)

        val result = provider.withLatestProgress(stored)

        assertEquals(listOf("c1", "c0"), result.chapters.map { it.id })
        assertEquals(13.0, result.progress?.currentTime)
      }

    @Test
    fun `a cached progress inside a chapter that is not on the device moves to one that is`() =
      runBlocking {
        val partial =
          detailedItem(
            chapters = listOf(chapter("c0", 0, 100.0), chapter("c1", 1, 100.0, available = false)),
          ).copy(progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 150.0, isFinished = false, lastUpdate = 2_000L)

        val result = provider.withLatestProgress(partial)

        assertEquals(0.0, result.progress?.currentTime ?: 0.0)
      }

    @Test
    fun `a leading gap does not reset an unfinished position`() =
      runBlocking {
        val gapped =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 40.0).copy(start = 10.0, end = 50.0),
                chapter("c1", 1, 40.0).copy(start = 50.0, end = 90.0),
              ),
          ).copy(progress = MediaProgress(currentTime = 85.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.withLatestProgress(gapped)

        assertEquals(85.0, result.progress?.currentTime)
      }

    @Test
    fun `a trailing mark does not pin an unfinished position backwards`() =
      runBlocking {
        val stored =
          detailedItem(
            chapters =
              listOf(
                chapter("c0", 0, 100.0),
                chapter("mark", 1, 0.0).copy(start = 50.0, end = 50.0),
              ),
          ).copy(progress = MediaProgress(currentTime = 70.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.withLatestProgress(stored)

        assertEquals(70.0, result.progress?.currentTime)
      }

    @Test
    fun `a non-finite position is dropped`() =
      runBlocking {
        val stored =
          detailedItem(chapters = listOf(chapter("c0", 0, 100.0)))
            .copy(progress = MediaProgress(currentTime = Double.NaN, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.withLatestProgress(stored)

        assertNull(result.progress)
      }

    @Test
    fun `a cached progress at the very end is trimmed like a fetched one`() =
      runBlocking {
        val stored = item.copy(progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns
          MediaProgress(currentTime = 200.0, isFinished = true, lastUpdate = 2_000L)

        val result = provider.withLatestProgress(stored)

        assertNull(result.progress)
      }

    @Test
    fun `a mid-book finished mark keeps its position while an end-of-book or zero-duration finished mark trims to null`() =
      runBlocking {
        val midBook = item.copy(progress = MediaProgress(currentTime = 50.0, isFinished = true, lastUpdate = 1_000L))
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val kept = provider.withLatestProgress(midBook)
        assertEquals(MediaProgress(currentTime = 50.0, isFinished = true, lastUpdate = 1_000L), kept.progress)

        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(midBook)
        val fetched = provider.fetchBook("book-1") as OperationResult.Success
        assertEquals(MediaProgress(currentTime = 50.0, isFinished = true, lastUpdate = 1_000L), fetched.data.progress)

        val pastEnd = item.copy(progress = MediaProgress(currentTime = 220.0, isFinished = true, lastUpdate = 1_000L))
        assertNull(provider.withLatestProgress(pastEnd).progress)

        val zeroDuration =
          detailedItem(id = "book-1", chapters = emptyList(), files = emptyList())
            .copy(progress = MediaProgress(currentTime = 50.0, isFinished = true, lastUpdate = 1_000L))
        assertNull(provider.withLatestProgress(zeroDuration).progress)
      }
  }

  @Nested
  inner class FetchLibraries {
    @Test
    fun `uses local cache when force cache enabled`() =
      runBlocking {
        val libs = listOf(Library("l1", "Books", LibraryType.LIBRARY))
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchLibraries() } returns OperationResult.Success(libs)

        val result = provider.fetchLibraries()

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { localCacheRepository.fetchLibraries() }
        coVerify(exactly = 0) { mediaChannel.fetchLibraries() }
      }

    @Test
    fun `uses channel and updates local cache when force cache disabled`() =
      runBlocking {
        val libs = listOf(Library("l1", "Books", LibraryType.LIBRARY))
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(libs)

        val result = provider.fetchLibraries()

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { mediaChannel.fetchLibraries() }
        coVerify { localCacheRepository.updateLibraries(libs) }
      }

    @Test
    fun `does not update local cache on channel failure`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibraries() } returns
          OperationResult.Error(OperationError.NetworkError)

        provider.fetchLibraries()

        coVerify(exactly = 0) { localCacheRepository.updateLibraries(any()) }
      }
  }

  @Nested
  inner class FetchBooks {
    @Test
    fun `uses local cache when force cache enabled`() =
      runBlocking {
        val paged = PagedItems(items = listOf<Book>(), currentPage = 0, totalItems = 0)
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchBooks(libraryId = "l1", pageSize = 10, pageNumber = 0)
        } returns OperationResult.Success(paged)

        provider.fetchBooks("l1", 10, 0)

        coVerify { localCacheRepository.fetchBooks("l1", 10, 0) }
        coVerify(exactly = 0) { mediaChannel.fetchBooks(any(), any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        val paged = PagedItems(items = listOf<Book>(), currentPage = 0, totalItems = 0)
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.fetchBooks(libraryId = "l1", pageSize = 10, pageNumber = 0)
        } returns OperationResult.Success(paged)

        provider.fetchBooks("l1", 10, 0)

        coVerify { mediaChannel.fetchBooks("l1", 10, 0) }
      }
  }

  @Nested
  inner class SearchBooks {
    @Test
    fun `uses local cache when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.searchBooks(libraryId = "l1", query = "test", limit = 10)
        } returns OperationResult.Success(emptyList())

        provider.searchBooks("l1", "test", 10)

        coVerify { localCacheRepository.searchBooks("l1", "test", 10) }
        coVerify(exactly = 0) { mediaChannel.searchBooks(any(), any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.searchBooks(libraryId = "l1", query = "test", limit = 10)
        } returns OperationResult.Success(emptyList())

        provider.searchBooks("l1", "test", 10)

        coVerify { mediaChannel.searchBooks("l1", "test", 10) }
      }
  }

  @Nested
  inner class FetchLibrary {
    @Test
    fun `uses local cache without calling channel when force cache enabled`() =
      runBlocking {
        val paged = PagedItems(items = listOf<LibraryEntry>(), currentPage = 0, totalItems = 0)
        every { preferences.isForceCache() } returns true
        every { preferences.getLibraryGrouping("l1") } returns LibraryGrouping.NONE
        coEvery {
          localCacheRepository.fetchLibrary("l1", 10, 0, LibraryGrouping.NONE)
        } returns OperationResult.Success(paged)

        provider.fetchLibrary("l1", 10, 0)

        coVerify { localCacheRepository.fetchLibrary("l1", 10, 0, LibraryGrouping.NONE) }
        coVerify(exactly = 0) { mediaChannel.fetchLibrary(any(), any(), any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        val paged = PagedItems(items = listOf<LibraryEntry>(), currentPage = 0, totalItems = 0)
        every { preferences.isForceCache() } returns false
        every { preferences.getLibraryGrouping("l1") } returns LibraryGrouping.NONE
        coEvery {
          mediaChannel.fetchLibrary("l1", 10, 0, LibraryGrouping.NONE)
        } returns OperationResult.Success(paged)

        provider.fetchLibrary("l1", 10, 0)

        coVerify { mediaChannel.fetchLibrary("l1", 10, 0, LibraryGrouping.NONE) }
      }
  }

  @Nested
  inner class FetchSeriesItems {
    @Test
    fun `passes includeFinished to the local cache`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchSeriesItems(libraryId = "l1", seriesId = "s1", includeFinished = true)
        } returns OperationResult.Success(emptyList())

        provider.fetchSeriesItems("l1", "s1", includeFinished = true)

        coVerify { localCacheRepository.fetchSeriesItems("l1", "s1", includeFinished = true) }
      }

    @Test
    fun `uses local cache without calling channel when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchSeriesItems(libraryId = "l1", seriesId = "s1")
        } returns OperationResult.Success(emptyList())

        provider.fetchSeriesItems("l1", "s1")

        coVerify { localCacheRepository.fetchSeriesItems("l1", "s1") }
        coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.fetchSeriesItems(libraryId = "l1", seriesId = "s1")
        } returns OperationResult.Success(emptyList())

        provider.fetchSeriesItems("l1", "s1")

        coVerify { mediaChannel.fetchSeriesItems("l1", "s1") }
      }
  }

  @Nested
  inner class FetchAuthorBooks {
    @Test
    fun `uses local cache without calling channel when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchAuthorItems(libraryId = "l1", authorId = "a1")
        } returns OperationResult.Success(emptyList())

        provider.fetchAuthorBooks("l1", "a1")

        coVerify { localCacheRepository.fetchAuthorItems("l1", "a1") }
        coVerify(exactly = 0) { mediaChannel.fetchAuthorBooks(any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.fetchAuthorBooks(libraryId = "l1", authorId = "a1")
        } returns OperationResult.Success(emptyList())

        provider.fetchAuthorBooks("l1", "a1")

        coVerify { mediaChannel.fetchAuthorBooks("l1", "a1") }
      }

    @Test
    fun `routes via requested libraryType upserts catalog on success and falls back by authorName offline`() =
      runBlocking {
        val audiobookChannel = mockk<MediaChannel>(relaxed = true)
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.PODCAST
        every { preferences.getHideCompleted() } returns true
        every { channelProvider.provideMediaChannel(LibraryType.LIBRARY) } returns audiobookChannel

        val pernBooks =
          listOf(
            Book(
              id = "pern-1",
              subtitle = null,
              series = "Dragonriders of Pern #1",
              title = "Dragonflight",
              author = "Anne McCaffrey",
              publishedYear = "1968",
            ),
          )
        coEvery { audiobookChannel.fetchAuthorBooks("l1", "abs-uuid-anne") } returns OperationResult.Success(pernBooks)

        val online =
          provider.fetchAuthorBooks(
            libraryId = "l1",
            authorId = "abs-uuid-anne",
            authorName = "Anne McCaffrey",
            libraryType = LibraryType.LIBRARY,
          )
        assertEquals(OperationResult.Success(pernBooks), online)
        coVerify(exactly = 1) { catalogRepository.upsertBooks(pernBooks, "l1", any()) }

        coEvery { audiobookChannel.fetchAuthorBooks("l1", "abs-uuid-anne") } returns
          OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.fetchAuthorBooks("l1", "Anne McCaffrey") } returns pernBooks

        val offline =
          provider.fetchAuthorBooks(
            libraryId = "l1",
            authorId = "abs-uuid-anne",
            authorName = "Anne McCaffrey",
            libraryType = LibraryType.LIBRARY,
          )
        assertEquals(OperationResult.Success(pernBooks), offline)
        coVerify(exactly = 1) { catalogRepository.fetchAuthorBooks("l1", "Anne McCaffrey") }
      }
  }

  @Nested
  inner class FetchGenreBooks {
    @Test
    fun `uses local cache without calling channel when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchGenreItems(libraryId = "l1", genre = "Fantasy")
        } returns OperationResult.Success(emptyList())

        provider.fetchGenreBooks("l1", "Fantasy")

        coVerify { localCacheRepository.fetchGenreItems("l1", "Fantasy") }
        coVerify(exactly = 0) { mediaChannel.fetchGenreBooks(any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.fetchGenreBooks(libraryId = "l1", genre = "Fantasy")
        } returns OperationResult.Success(emptyList())

        provider.fetchGenreBooks("l1", "Fantasy")

        coVerify { mediaChannel.fetchGenreBooks("l1", "Fantasy") }
      }
  }

  @Nested
  inner class FetchNarratorBooks {
    @Test
    fun `uses local cache without calling channel when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchNarratorItems(libraryId = "l1", narrator = "Jim Dale")
        } returns OperationResult.Success(emptyList())

        provider.fetchNarratorBooks("l1", "Jim Dale")

        coVerify { localCacheRepository.fetchNarratorItems("l1", "Jim Dale") }
        coVerify(exactly = 0) { mediaChannel.fetchNarratorBooks(any(), any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          mediaChannel.fetchNarratorBooks(libraryId = "l1", narrator = "Jim Dale")
        } returns OperationResult.Success(emptyList())

        provider.fetchNarratorBooks("l1", "Jim Dale")

        coVerify { mediaChannel.fetchNarratorBooks("l1", "Jim Dale") }
      }
  }

  @Nested
  inner class FetchCovers {
    @Test
    fun `book cover comes from local cache without cover provider when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        every { localCacheRepository.fetchBookCover("book-1") } returns
          OperationResult.Success(File("cover.jpg"))

        provider.fetchBookCover("book-1")

        verify { localCacheRepository.fetchBookCover("book-1") }
        coVerify(exactly = 0) { cachedCoverProvider.provideCover(any(), any()) }
      }

    @Test
    fun `book cover comes from cover provider when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          cachedCoverProvider.provideCover(mediaChannel, "book-1")
        } returns OperationResult.Success(File("cover.jpg"))

        provider.fetchBookCover("book-1")

        coVerify { cachedCoverProvider.provideCover(mediaChannel, "book-1") }
      }

    @Test
    fun `author cover comes from local cache without cover provider when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        every { localCacheRepository.fetchAuthorCover("a1") } returns
          OperationResult.Success(File("author.jpg"))

        provider.fetchAuthorCover("a1")

        verify { localCacheRepository.fetchAuthorCover("a1") }
        coVerify(exactly = 0) { cachedCoverProvider.provideAuthorCover(any(), any()) }
      }

    @Test
    fun `author cover comes from cover provider when force cache disabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery {
          cachedCoverProvider.provideAuthorCover(mediaChannel, "a1")
        } returns OperationResult.Success(File("author.jpg"))

        provider.fetchAuthorCover("a1")

        coVerify { cachedCoverProvider.provideAuthorCover(mediaChannel, "a1") }
      }
  }

  @Nested
  inner class FetchRecentListenedBooks {
    @Test
    fun `uses local cache when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          localCacheRepository.fetchRecentListenedBooks("l1")
        } returns OperationResult.Success(emptyList())

        provider.fetchRecentListenedBooks("l1")

        coVerify { localCacheRepository.fetchRecentListenedBooks("l1") }
        coVerify(exactly = 0) { mediaChannel.fetchRecentListenedBooks(any()) }
      }

    @Test
    fun `uses channel when force cache disabled`() =
      runBlocking {
        val books = listOf(recentBook("book-1"))
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchRecentListenedBooks("l1") } returns
          OperationResult.Success(books)
        coEvery { localCacheRepository.fetchRecentListenedBooks("l1") } returns
          OperationResult.Success(emptyList())

        val result = provider.fetchRecentListenedBooks("l1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { mediaChannel.fetchRecentListenedBooks("l1") }
      }
  }

  @Nested
  inner class StartPlayback {
    @Test
    fun `returns local session without calling channel when force cache enabled or preferLocal is true`() =
      runBlocking {
        every { preferences.isForceCache() } returns true

        val forceCacheResult = provider.startPlayback("book-1", "ep-1", listOf("audio/mp3"), "device-1")
        assertInstanceOf(OperationResult.Success::class.java, forceCacheResult)
        assertEquals(PlaybackSessionSource.LOCAL, (forceCacheResult as OperationResult.Success).data.sessionSource)

        every { preferences.isForceCache() } returns false
        val preferLocalResult =
          provider.startPlayback("book-1", "ep-1", listOf("audio/mp3"), "device-1", preferLocal = true)
        assertInstanceOf(OperationResult.Success::class.java, preferLocalResult)
        assertEquals(PlaybackSessionSource.LOCAL, (preferLocalResult as OperationResult.Success).data.sessionSource)

        coVerify(exactly = 0) { mediaChannel.startPlayback(any(), any(), any(), any()) }
      }

    @Test
    fun `falls back to local session on channel failure when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery {
          mediaChannel.startPlayback(any(), any(), any(), any())
        } returns OperationResult.Error(OperationError.NetworkError)

        val result = provider.startPlayback("book-1", "ep-1", listOf("audio/mp3"), "device-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        val session = (result as OperationResult.Success).data
        assertEquals("book-1", session.itemId)
        assertEquals(PlaybackSessionSource.LOCAL, session.sessionSource)
      }

    @Test
    fun `returns remote session on channel success`() =
      runBlocking {
        val session = PlaybackSession.remote("session-1", "book-1")
        coEvery {
          mediaChannel.startPlayback(
            bookId = "book-1",
            episodeId = "ep-1",
            supportedMimeTypes = any(),
            deviceId = any(),
          )
        } returns OperationResult.Success(session)

        val result = provider.startPlayback("book-1", "ep-1", listOf("audio/mp3"), "device-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        assertEquals("session-1", (result as OperationResult.Success).data.sessionId)
      }

    @Test
    fun `returns local session on channel failure`() =
      runBlocking {
        coEvery {
          mediaChannel.startPlayback(any(), any(), any(), any())
        } returns OperationResult.Error(OperationError.NetworkError)

        val result = provider.startPlayback("book-1", "ep-1", listOf("audio/mp3"), "device-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        val session = (result as OperationResult.Success).data
        assertEquals("book-1", session.itemId)
        assertEquals(PlaybackSessionSource.LOCAL, session.sessionSource)
      }
  }

  @Nested
  inner class SyncProgress {
    private val item = detailedItem("book-1")
    private val progress = PlaybackProgress(currentChapterTime = 10.0, currentTotalTime = 100.0)
    private val remote = PlaybackSession.remote("session-1", "book-1")
    private val local = PlaybackSession.local("book-1")

    @Test
    fun `a remote session writes the local cache and reports to the channel`() =
      runBlocking {
        coEvery { mediaChannel.syncProgress("session-1", progress, 42.0) } returns OperationResult.Success(Unit)

        val result = provider.syncProgress(remote, item, 0, progress, 42.0)

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { localCacheRepository.syncProgress(item, progress) }
        coVerify(exactly = 1) { mediaChannel.syncProgress("session-1", progress, 42.0) }
        coVerify(exactly = 0) { localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any()) }
      }

    @Test
    fun `a channel failure is reported after the local cache was written`() =
      runBlocking {
        coEvery { mediaChannel.syncProgress("session-1", progress, 42.0) } returns OperationResult.Error(OperationError.NetworkError)

        val result = provider.syncProgress(remote, item, 0, progress, 42.0)

        assertEquals(OperationError.NetworkError, (result as OperationResult.Error).code)
        coVerify { localCacheRepository.syncProgress(item, progress) }
      }

    @Test
    fun `a local session writes the local cache and the offline row with the item's own library type`() =
      runBlocking {
        val podcast = item.copy(libraryType = LibraryType.PODCAST)
        every { channelProvider.resolveLibraryType(LibraryType.PODCAST) } returns LibraryType.PODCAST
        coEvery {
          localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any(), any(), any())
        } returns true

        val result = provider.syncProgress(local, podcast, 2, progress, 42.0)

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify { localCacheRepository.syncProgress(podcast, progress) }
        coVerify {
          localCacheRepository.recordOfflineSession(
            sessionId = local.sessionId,
            detailedItem = podcast,
            libraryType = LibraryType.PODCAST,
            chapterIndex = 2,
            progress = progress,
            timeListened = 42.0,
            allowZeroListening = false,
            notifyEnqueued = false,
          )
        }
        coVerify(exactly = 0) { mediaChannel.syncProgress(any(), any(), any()) }
      }

    @Test
    fun `a local session of an item without a library type takes the active library's`() =
      runBlocking {
        every { channelProvider.resolveLibraryType(null) } returns LibraryType.PODCAST
        coEvery {
          localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any(), any(), any())
        } returns true

        provider.syncProgress(local, item, 0, progress, 42.0)

        coVerify {
          localCacheRepository.recordOfflineSession(
            sessionId = local.sessionId,
            detailedItem = item,
            libraryType = LibraryType.PODCAST,
            chapterIndex = 0,
            progress = progress,
            timeListened = 42.0,
            allowZeroListening = false,
            notifyEnqueued = false,
          )
        }
      }

    @Test
    fun `a zero-listening paused audiobook seek enqueues position sync when recordOfflineSession returns false`() =
      runBlocking {
        val audiobook = item.copy(libraryType = LibraryType.LIBRARY)
        every { channelProvider.resolveLibraryType(LibraryType.LIBRARY) } returns LibraryType.LIBRARY
        coEvery {
          localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any(), any(), any())
        } returns false

        provider.syncProgress(local, audiobook, 0, progress, 0.0, allowZeroListening = false)

        coVerify(exactly = 1) { localCacheRepository.enqueuePositionSync(audiobook, progress, any(), true) }
      }

    @Test
    fun `syncProgress with explicit expectedGeneration skips writes after OutboxGate bump and threads generation when current`() =
      runBlocking {
        val audiobook = item.copy(libraryType = LibraryType.LIBRARY)
        every { channelProvider.resolveLibraryType(LibraryType.LIBRARY) } returns LibraryType.LIBRARY
        val genBeforeReset = outboxGate.generation()
        val _ = outboxGate.nextGeneration()

        val staleResult =
          provider.syncProgress(
            session = local,
            detailedItem = audiobook,
            chapterIndex = 0,
            progress = progress,
            timeListened = 12.0,
            allowZeroListening = false,
            expectedGeneration = genBeforeReset,
          )

        assertInstanceOf(OperationResult.Success::class.java, staleResult)
        coVerify(exactly = 0) { localCacheRepository.syncProgress(any(), any(), any()) }
        coVerify(exactly = 0) {
          localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }

        val currentGen = outboxGate.generation()
        coEvery {
          localCacheRepository.recordOfflineSession(any(), any(), any(), any(), any(), any(), any(), any(), currentGen)
        } returns false

        provider.syncProgress(
          session = local,
          detailedItem = audiobook,
          chapterIndex = 0,
          progress = progress,
          timeListened = 0.0,
          allowZeroListening = false,
          expectedGeneration = currentGen,
        )

        coVerify(exactly = 1) { localCacheRepository.syncProgress(audiobook, progress, currentGen) }
        coVerify(exactly = 1) {
          localCacheRepository.recordOfflineSession(
            sessionId = local.sessionId,
            detailedItem = audiobook,
            libraryType = LibraryType.LIBRARY,
            chapterIndex = 0,
            progress = progress,
            timeListened = 0.0,
            allowZeroListening = false,
            notifyEnqueued = false,
            expectedGeneration = currentGen,
          )
        }
        coVerify(exactly = 1) { localCacheRepository.enqueuePositionSync(audiobook, progress, any(), true, currentGen) }
      }
  }

  @Nested
  inner class OfflineSessions {
    @Test
    fun `offline sessions are uploaded through the preferred channel`() =
      runBlocking {
        val sessions = listOf(offlineSession("s1"))
        coEvery { mediaChannel.syncOfflineSessions(sessions, "device") } returns OperationResult.Success(emptyList())

        val result = provider.syncOfflineSessions(sessions, "device")

        assertInstanceOf(OperationResult.Success::class.java, result)
        coVerify(exactly = 1) { mediaChannel.syncOfflineSessions(sessions, "device") }
      }

    @Test
    fun `login resets account data before the credentials are stored`() =
      runBlocking {
        val authService = mockk<ChannelAuthService>(relaxed = true)
        every { channelProvider.provideChannelAuth() } returns authService
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(emptyList())
        val account = UserAccount(token = "jwt", accessToken = null, refreshToken = null, username = "reader", preferredLibraryId = null)

        provider.onPostLogin("https://abs.example", account)

        coVerifyOrder {
          accountDataResetter.reset()
          authService.persistCredentials("https://abs.example", "reader", "jwt", null, null)
        }
      }

    private fun offlineSession(id: String) =
      OfflineSession(
        id = id,
        libraryItemId = "book-1",
        episodeId = null,
        libraryType = LibraryType.LIBRARY,
        displayTitle = "Test Book",
        displayAuthor = "Author",
        duration = 300.0,
        startTime = 0.0,
        currentTime = 10.0,
        timeListening = 10.0,
        startedAt = 0L,
        updatedAt = 1L,
      )
  }

  @Nested
  inner class ProvideFileUri {
    @Test
    fun `returns cached URI when local cache has it`() {
      val uri = mockk<Uri>()
      every { preferences.isForceCache() } returns false
      every { localCacheRepository.provideFileUri("book-1", "chapter-1") } returns uri

      val result = provider.provideFileUri("book-1", "chapter-1")

      assertInstanceOf(OperationResult.Success::class.java, result)
      assertEquals(uri, (result as OperationResult.Success).data)
    }

    @Test
    fun `returns Error when force cache enabled and no local URI`() {
      every { preferences.isForceCache() } returns true
      every { localCacheRepository.provideFileUri(any(), any()) } returns null

      val result = provider.provideFileUri("book-1", "chapter-1")

      assertInstanceOf(OperationResult.Error::class.java, result)
      assertEquals(OperationError.InternalError, (result as OperationResult.Error).code)
    }

    @Test
    fun `falls back to channel URI when force cache disabled and no local URI`() {
      val channelUri = mockk<Uri>()
      every { preferences.isForceCache() } returns false
      every { localCacheRepository.provideFileUri(any(), any()) } returns null
      every { mediaChannel.provideFileUri("book-1", "chapter-1") } returns channelUri

      val result = provider.provideFileUri("book-1", "chapter-1")

      assertInstanceOf(OperationResult.Success::class.java, result)
      assertEquals(channelUri, (result as OperationResult.Success).data)
    }

    @Test
    fun `prefers local cache URI over channel URI when both available`() {
      val localUri = mockk<Uri>()
      val channelUri = mockk<Uri>()
      every { preferences.isForceCache() } returns false
      every { localCacheRepository.provideFileUri("book-1", "file-1") } returns localUri
      every { mediaChannel.provideFileUri("book-1", "file-1") } returns channelUri

      val result = provider.provideFileUri("book-1", "file-1")

      assertInstanceOf(OperationResult.Success::class.java, result)
      assertEquals(localUri, (result as OperationResult.Success).data)
    }

    @Test
    fun `force cache returns cached URI when available`() {
      val localUri = mockk<Uri>()
      every { preferences.isForceCache() } returns true
      every { localCacheRepository.provideFileUri("book-1", "file-1") } returns localUri

      val result = provider.provideFileUri("book-1", "file-1")

      assertInstanceOf(OperationResult.Success::class.java, result)
      assertEquals(localUri, (result as OperationResult.Success).data)
    }

    @Test
    fun `channel fallback always succeeds when force cache disabled`() {
      val channelUri = mockk<Uri>()
      every { preferences.isForceCache() } returns false
      every { localCacheRepository.provideFileUri(any(), any()) } returns null
      every { mediaChannel.provideFileUri("book-1", "file-1") } returns channelUri

      val result = provider.provideFileUri("book-1", "file-1")

      assertInstanceOf(OperationResult.Success::class.java, result)
    }

    @Test
    fun `does not call channel when force cache enabled`() {
      every { preferences.isForceCache() } returns true
      every { localCacheRepository.provideFileUri(any(), any()) } returns null

      provider.provideFileUri("book-1", "file-1")

      verify(exactly = 0) { mediaChannel.provideFileUri(any(), any()) }
    }

    @Test
    fun `does not call channel when local cache has URI and force cache disabled`() {
      val localUri = mockk<Uri>()
      every { preferences.isForceCache() } returns false
      every { localCacheRepository.provideFileUri("book-1", "file-1") } returns localUri

      provider.provideFileUri("book-1", "file-1")

      verify(exactly = 0) { mediaChannel.provideFileUri(any(), any()) }
    }
  }

  @Nested
  inner class Bookmarks {
    @Test
    fun `provideBookmarks deduplicates bookmarks with same libraryItemId and totalPosition`() =
      runBlocking {
        val bm1 = bookmark(libraryItemId = "book-1", totalPosition = 100.0, createdAt = 1L)
        val bm2 = bookmark(libraryItemId = "book-1", totalPosition = 100.0, createdAt = 2L)
        coEvery { cachedBookmarkProvider.provideBookmarks("book-1") } returns listOf(bm1, bm2)

        val result = provider.provideBookmarks("book-1")

        assertEquals(1, result.size)
      }

    @Test
    fun `provideBookmarks sorts by createdAt descending`() =
      runBlocking {
        val bm1 = bookmark(libraryItemId = "book-1", totalPosition = 100.0, createdAt = 1L)
        val bm2 = bookmark(libraryItemId = "book-1", totalPosition = 200.0, createdAt = 5L)
        val bm3 = bookmark(libraryItemId = "book-1", totalPosition = 300.0, createdAt = 3L)
        coEvery { cachedBookmarkProvider.provideBookmarks("book-1") } returns listOf(bm1, bm2, bm3)

        val result = provider.provideBookmarks("book-1")

        assertEquals(listOf(200.0, 300.0, 100.0), result.map { it.totalPosition })
      }
  }

  @Nested
  inner class MediaProgressAndCatalogPassThroughs {
    @Test
    fun `fetchMediaProgress delegates to preferred channel even when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val progress = listOf(BookProgress("b1", 12.0, 0.2, false, 1000L, "p1"))
        coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(progress)

        val result = provider.fetchMediaProgress()

        assertEquals(OperationResult.Success(progress), result)
        coVerify(exactly = 1) { mediaChannel.fetchMediaProgress() }
      }

    @Test
    fun `updateMediaProgress delegates to preferred channel even when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val request = UpdateMediaProgressRequest(isFinished = true)
        coEvery { mediaChannel.updateMediaProgress("b1", request) } returns OperationResult.Success(Unit)

        val result = provider.updateMediaProgress("b1", request)

        assertEquals(OperationResult.Success(Unit), result)
        coVerify(exactly = 1) { mediaChannel.updateMediaProgress("b1", request) }
      }

    @Test
    fun `batchUpdateMediaProgress delegates to preferred channel even when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val requests = listOf(UpdateMediaProgressRequest("b1", isFinished = true))
        coEvery { mediaChannel.batchUpdateMediaProgress(requests) } returns OperationResult.Success(Unit)

        val result = provider.batchUpdateMediaProgress(requests)

        assertEquals(OperationResult.Success(Unit), result)
        coVerify(exactly = 1) { mediaChannel.batchUpdateMediaProgress(requests) }
      }

    @Test
    fun `deleteMediaProgress delegates to preferred channel even when force cache enabled`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery { mediaChannel.deleteMediaProgress("prog-1") } returns OperationResult.Success(Unit)

        val result = provider.deleteMediaProgress("prog-1")

        assertEquals(OperationResult.Success(Unit), result)
        coVerify(exactly = 1) { mediaChannel.deleteMediaProgress("prog-1") }
      }

    @Test
    fun `fetchAllLibraryItems delegates to library channel without mutating catalog`() =
      runBlocking {
        val paged = PagedItems<LibraryItem>(emptyList(), 0, 0)
        coEvery { mediaChannel.fetchAllLibraryItems("l1") } returns OperationResult.Success(paged)

        val result = provider.fetchAllLibraryItems("l1")

        assertEquals(OperationResult.Success(paged), result)
        verify { channelProvider.provideMediaChannel(LibraryType.LIBRARY) }
        coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
        coVerify(exactly = 0) { catalogRepository.upsertBooks(any(), any(), any(), any()) }
      }

    @Test
    fun `fetchAllLibrarySeriesCollapsed delegates to library channel without mutating catalog`() =
      runBlocking {
        val paged = PagedItems<LibraryItem>(emptyList(), 0, 0)
        coEvery { mediaChannel.fetchAllLibrarySeriesCollapsed("l1") } returns OperationResult.Success(paged)

        val result = provider.fetchAllLibrarySeriesCollapsed("l1")

        assertEquals(OperationResult.Success(paged), result)
        verify { channelProvider.provideMediaChannel(LibraryType.LIBRARY) }
        coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
        coVerify(exactly = 0) { catalogRepository.upsertLibraryEntries(any(), any(), any()) }
      }
  }

  @Nested
  inner class CacheInvalidationAndRevalidation {
    @Test
    fun `invalidateProgressCache clears conditional cache and evicts http progress paths`() =
      runBlocking {
        coEvery { apiHttpCache.evictProgressPaths() } returns 2

        provider.invalidateProgressCache()

        verify(exactly = 1) { conditionalCache.invalidateAll() }
        verify(exactly = 1) { catalogRepository.invalidateHideCompletedGroupingCache(null) }
        coVerify(exactly = 1) { apiHttpCache.evictProgressPaths() }
      }

    @Test
    fun `revalidating activates refreshScope for block execution`() =
      runBlocking {
        assertFalse(refreshScope.isActive)

        val activeInside = provider.revalidating { refreshScope.isActive }

        assertTrue(activeInside)
        assertFalse(refreshScope.isActive)
      }

    @Test
    fun `fetchBookFromServer wraps channel call in refreshScope revalidating`() =
      runBlocking {
        var wasRevalidating = false
        val item = detailedItem("book-1")
        coEvery { mediaChannel.fetchBook("book-1") } coAnswers {
          wasRevalidating = refreshScope.isActive
          OperationResult.Success(item)
        }
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        val result = provider.fetchBookFromServer("book-1")

        assertInstanceOf(OperationResult.Success::class.java, result)
        assertTrue(wasRevalidating)
        assertFalse(refreshScope.isActive)
      }
  }

  @Nested
  inner class FetchContinueListening {
    @Test
    fun `force cache uses the local repository with forceCache true`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val local = ContinueListening(books = listOf(recent("b1")))
        coEvery { localCacheRepository.fetchContinueListening("l1", forceCache = true) } returns OperationResult.Success(local)

        assertEquals(OperationResult.Success(local), provider.fetchContinueListening("l1"))
        coVerify(exactly = 0) { mediaChannel.fetchContinueListening(any()) }
        coVerify(exactly = 0) { catalogRepository.upsertContinueListening(any(), any(), any()) }
      }

    @Test
    fun `remote success is returned and upserted for audiobook library`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        val feed = ContinueListening(series = listOf(SeriesInProgress("s1", "Dune", "1", recent("b1"), SeriesInProgressKind.CURRENT)))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Success(feed)
        coEvery { localCacheRepository.fetchRecentListenedBooks("l1") } returns OperationResult.Success(emptyList())

        assertEquals(OperationResult.Success(feed), provider.fetchContinueListening("l1"))
        coVerify(exactly = 1) { catalogRepository.upsertContinueListening(feed, "l1", any()) }
      }

    @Test
    fun `remote success merges newer local recent progress into continue listening books and series`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        val remoteBook = recent("b1", listenedPercentage = 20, lastUpdate = 1000L)
        val remoteSeriesBook = recent("b2", listenedPercentage = 10, lastUpdate = 1000L)
        val localBook = recent("b1", listenedPercentage = 75, lastUpdate = 2000L)
        val localSeriesBook = recent("b2", listenedPercentage = 60, lastUpdate = 2500L)
        val remoteProgress = listOf(BookProgress("b1", 20.0, 0.2, false, 1000L, "mp-1"))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns
          OperationResult.Success(
            ContinueListening(
              books = listOf(remoteBook),
              series = listOf(SeriesInProgress("s1", "Dune", "2", remoteSeriesBook, SeriesInProgressKind.CURRENT)),
            ),
          )
        coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(remoteProgress)
        coEvery { localCacheRepository.fetchPendingSyncBookIds() } returns setOf("pending-1")
        coEvery { localCacheRepository.fetchRecentListenedBooks("l1") } returns
          OperationResult.Success(listOf(localBook, localSeriesBook))

        val beforeFetch = System.currentTimeMillis()
        val result = provider.fetchContinueListening("l1") as OperationResult.Success
        val afterFetch = System.currentTimeMillis()

        assertEquals(
          75,
          result.data.books
            .single()
            .listenedPercentage,
        )
        assertEquals(
          60,
          result.data.series
            .single()
            .book.listenedPercentage,
        )
        coVerify(exactly = 1) {
          catalogRepository.applyRemoteProgress(
            "l1",
            remoteProgress,
            setOf("pending-1"),
            match { it in beforeFetch..afterFetch && it < Long.MAX_VALUE },
          )
        }
      }

    @Test
    fun `mergeRecentBooksWithLocal keeps remote listenedPercentage when local percentage is null`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        val remoteBook = recent("b1", listenedPercentage = 45, lastUpdate = 1000L)
        val localBook = recent("b1", listenedPercentage = null, lastUpdate = 2000L)
        coEvery { mediaChannel.fetchContinueListening("l1") } returns
          OperationResult.Success(ContinueListening(books = listOf(remoteBook), series = emptyList()))
        coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(emptyList())
        coEvery { localCacheRepository.fetchPendingSyncBookIds() } returns emptySet()
        coEvery { localCacheRepository.fetchRecentListenedBooks("l1") } returns
          OperationResult.Success(listOf(localBook))

        val result = provider.fetchContinueListening("l1") as OperationResult.Success

        assertEquals(
          45,
          result.data.books
            .single()
            .listenedPercentage,
        )
      }

    @Test
    fun `remote success reconciles empty remote progress snapshot for audiobook library`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        val feed = ContinueListening()
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Success(feed)
        coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(emptyList())
        coEvery { localCacheRepository.fetchPendingSyncBookIds() } returns setOf("pending-offline", "pending-mark")

        val beforeFetch = System.currentTimeMillis()
        assertEquals(OperationResult.Success(feed), provider.fetchContinueListening("l1"))
        val afterFetch = System.currentTimeMillis()
        coVerify(exactly = 1) { localCacheRepository.fetchPendingSyncBookIds() }
        coVerify(exactly = 1) {
          catalogRepository.applyRemoteProgress(
            "l1",
            emptyList(),
            setOf("pending-offline", "pending-mark"),
            match { it in beforeFetch..afterFetch && it < Long.MAX_VALUE },
          )
        }
      }

    @Test
    fun `remote success skips catalog upsert for podcast library`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.PODCAST
        val feed = ContinueListening(books = listOf(recent("p1")))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Success(feed)
        coEvery { localCacheRepository.fetchRecentListenedBooks("l1") } returns OperationResult.Success(emptyList())

        assertEquals(OperationResult.Success(feed), provider.fetchContinueListening("l1"))
        coVerify(exactly = 0) { catalogRepository.upsertContinueListening(any(), any(), any()) }
      }

    @Test
    fun `network failure falls back to the local repository when books are non-empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val local = ContinueListening(books = listOf(recent("b1")))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchContinueListening("l1", forceCache = false) } returns OperationResult.Success(local)

        assertEquals(OperationResult.Success(local), provider.fetchContinueListening("l1"))
      }

    @Test
    fun `network failure falls back to the local repository when series are non-empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val local = ContinueListening(series = listOf(SeriesInProgress("s1", "Dune", "1", recent("b1"), SeriesInProgressKind.CURRENT)))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchContinueListening("l1", forceCache = false) } returns OperationResult.Success(local)

        assertEquals(OperationResult.Success(local), provider.fetchContinueListening("l1"))
      }

    @Test
    fun `network failure keeps the error when nothing is cached locally`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchContinueListening("l1", forceCache = false) } returns
          OperationResult.Success(ContinueListening())

        assertEquals(OperationResult.Error<ContinueListening>(OperationError.NetworkError), provider.fetchContinueListening("l1"))
      }
  }

  @Nested
  inner class OpportunisticCatalogUpserts {
    @Test
    fun `fetchLibrary upserts entries into catalog for audiobook library`() =
      runBlocking {
        val entry: LibraryEntry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        val paged = PagedItems(listOf(entry), 0, 1)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE) } returns OperationResult.Success(paged)

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(paged), result)
        coVerify(exactly = 1) { catalogRepository.upsertLibraryEntries(listOf(entry), "l1", any()) }
      }

    @Test
    fun `fetchLibrary skips catalog upsert for podcast library`() =
      runBlocking {
        val entry: LibraryEntry = LibraryEntry.BookEntry(Book("p1", null, null, "Podcast", "Host"))
        val paged = PagedItems(listOf(entry), 0, 1)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE) } returns OperationResult.Success(paged)

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.PODCAST)

        assertEquals(OperationResult.Success(paged), result)
        coVerify(exactly = 0) { catalogRepository.upsertLibraryEntries(any(), any(), any()) }
      }

    @Test
    fun `fetchLibrary succeeds even when opportunistic catalog upsert fails`() =
      runBlocking {
        val entry: LibraryEntry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        val paged = PagedItems(listOf(entry), 0, 1)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE) } returns OperationResult.Success(paged)
        coEvery { catalogRepository.upsertLibraryEntries(any(), any(), any()) } throws IllegalStateException("db busy")

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(paged), result)
      }

    @Test
    fun `fetchSeriesItems upserts books with seriesId for audiobook library`() =
      runBlocking {
        val books = listOf(Book("b1", null, "Dune #1", "Dune", "Frank Herbert"))
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchSeriesItems("l1", "s1") } returns OperationResult.Success(books)

        val result = provider.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(books), result)
        coVerify(exactly = 1) { catalogRepository.upsertBooks(books, "l1", any(), "s1") }
      }

    @Test
    fun `fetchSeriesItems skips catalog upsert for podcast library`() =
      runBlocking {
        val books = listOf(Book("p1", null, null, "Podcast", "Host"))
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchSeriesItems("l1", "s1") } returns OperationResult.Success(books)

        provider.fetchSeriesItems("l1", "s1", LibraryType.PODCAST)

        coVerify(exactly = 0) { catalogRepository.upsertBooks(any(), any(), any(), any()) }
      }

    @Test
    fun `fetchBook upserts canonical detailed item for audiobook library`() =
      runBlocking {
        val item = detailedItem("book-1").copy(libraryType = LibraryType.LIBRARY)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("book-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("book-1") } returns null

        provider.fetchBook("book-1")

        coVerify(exactly = 1) { catalogRepository.upsertDetailedItem(match { it.id == "book-1" }, any()) }
      }

    @Test
    fun `fetchBook skips catalog upsert for podcast item`() =
      runBlocking {
        val item = detailedItem("pod-1").copy(libraryType = LibraryType.PODCAST)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchBook("pod-1") } returns OperationResult.Success(item)
        coEvery { localCacheRepository.fetchPlayingItemProgress("pod-1") } returns null

        provider.fetchBook("pod-1")

        coVerify(exactly = 0) { catalogRepository.upsertDetailedItem(any(), any()) }
      }

    @Test
    fun `searchBooks upserts books for audiobook library`() =
      runBlocking {
        val books = listOf(Book("b1", null, null, "Dune", "Frank Herbert"))
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        coEvery { mediaChannel.searchBooks("l1", "dune", 20) } returns OperationResult.Success(books)

        val result = provider.searchBooks("l1", "dune", 20)

        assertEquals(OperationResult.Success(books), result)
        coVerify(exactly = 1) { catalogRepository.upsertBooks(books, "l1", any()) }
      }

    @Test
    fun `searchBooks skips catalog upsert for podcast library`() =
      runBlocking {
        val books = listOf(Book("p1", null, null, "Pod", "Host"))
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.PODCAST
        coEvery { mediaChannel.searchBooks("l1", "pod", 20) } returns OperationResult.Success(books)

        provider.searchBooks("l1", "pod", 20)

        coVerify(exactly = 0) { catalogRepository.upsertBooks(any(), any(), any(), any()) }
      }

    @Test
    fun `generation advance mid-fetch prevents stale opportunistic catalog writes`() =
      runBlocking {
        val entry: LibraryEntry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        val paged = PagedItems(listOf(entry), 0, 1)
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE) } answers {
          outboxGate.nextGeneration()
          OperationResult.Success(paged)
        }

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(paged), result)
        coVerify(exactly = 0) { catalogRepository.upsertLibraryEntries(any(), any(), any()) }
      }
  }

  @Nested
  inner class OfflineCatalogFallbacks {
    @Test
    fun `fetchLibrary falls back to the catalogue when the network fails`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibrary() } returns Library("l1", "Books", LibraryType.LIBRARY)
        every { preferences.getLibraryGrouping("l1") } returns LibraryGrouping.NONE
        every { preferences.getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
        every { preferences.getHideCompleted() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", any(), any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
        val entry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        coEvery {
          catalogRepository.fetchLibraryPage("l1", LibraryGrouping.NONE, LibraryOrderingConfiguration.default, false, 0, 20)
        } returns PagedItems(listOf(entry), 0, 1)

        val result =
          provider.fetchLibrary(
            libraryId = "l1",
            pageSize = 20,
            pageNumber = 0,
            grouping = LibraryGrouping.NONE,
            libraryType = LibraryType.LIBRARY,
          )

        assertEquals(OperationResult.Success(PagedItems(listOf(entry), 0, 1)), result)
      }

    @Test
    fun `fetchLibrary keeps the error when the catalogue is empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
        every { preferences.getHideCompleted() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", any(), any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.fetchLibraryPage("l1", any(), any(), any(), any(), any()) } returns PagedItems(emptyList(), 0, 0)

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY)

        assertEquals(OperationResult.Error<PagedItems<LibraryEntry>>(OperationError.NetworkError), result)
      }

    @Test
    fun `fetchLibrary does not use catalogue fallback for podcast library`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchLibrary("l1", any(), any(), any()) } returns OperationResult.Error(OperationError.NetworkError)

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.PODCAST)

        assertEquals(OperationResult.Error<PagedItems<LibraryEntry>>(OperationError.NetworkError), result)
        coVerify(exactly = 0) { catalogRepository.fetchLibraryPage(any(), any(), any(), any(), any(), any()) }
      }

    @Test
    fun `fetchLibrary with force cache enabled ignores populated catalogue`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val downloaded = PagedItems(emptyList<LibraryEntry>(), 0, 0)
        val catalogEntry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        coEvery { localCacheRepository.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE) } returns OperationResult.Success(downloaded)
        coEvery { catalogRepository.fetchLibraryPage(any(), any(), any(), any(), any(), any()) } returns
          PagedItems(listOf(catalogEntry), 0, 1)

        val result = provider.fetchLibrary("l1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(downloaded), result)
        coVerify(exactly = 0) { catalogRepository.fetchLibraryPage(any(), any(), any(), any(), any(), any()) }
      }

    @Test
    fun `fetchSeriesItems falls back to the catalogue when the network fails`() =
      runBlocking {
        val books = listOf(Book("b1", null, "Saga #1", "Dune", "Author"))
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchSeriesItems("l1", "s1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.fetchSeriesBooks("s1") } returns books

        val result = provider.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(books), result)
      }

    @Test
    fun `fetchSeriesItems keeps the error when the catalogue is empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchSeriesItems("l1", "s1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.fetchSeriesBooks("s1") } returns emptyList()

        val result = provider.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY)

        assertEquals(OperationResult.Error<List<Book>>(OperationError.NetworkError), result)
      }

    @Test
    fun `fetchSeriesItems with force cache enabled ignores populated catalogue`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.fetchSeriesItems("l1", "s1", includeFinished = false) } returns
          OperationResult.Success(emptyList())
        coEvery { catalogRepository.fetchSeriesBooks("s1") } returns listOf(Book("b1", null, "Saga #1", "Dune", "Author"))

        val result = provider.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY)

        assertEquals(OperationResult.Success(emptyList<Book>()), result)
        coVerify(exactly = 0) { catalogRepository.fetchSeriesBooks(any()) }
      }

    @Test
    fun `searchBooks falls back to the catalogue when the network fails`() =
      runBlocking {
        val books = listOf(Book("b1", null, null, "Dune", "Author"))
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        coEvery { mediaChannel.searchBooks("l1", "dune", 20) } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.searchBooks("l1", "dune", 20) } returns books

        assertEquals(OperationResult.Success(books), provider.searchBooks("l1", "dune", 20))
      }

    @Test
    fun `searchBooks keeps the error when the catalogue is empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        every { preferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
        coEvery { mediaChannel.searchBooks("l1", "dune", 20) } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { catalogRepository.searchBooks("l1", "dune", 20) } returns emptyList()

        assertEquals(OperationResult.Error<List<Book>>(OperationError.NetworkError), provider.searchBooks("l1", "dune", 20))
      }

    @Test
    fun `searchBooks with force cache enabled ignores populated catalogue`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        coEvery { localCacheRepository.searchBooks("l1", "dune", 20) } returns OperationResult.Success(emptyList())
        coEvery { catalogRepository.searchBooks("l1", "dune", 20) } returns listOf(Book("b1", null, null, "Dune", "Author"))

        assertEquals(OperationResult.Success(emptyList<Book>()), provider.searchBooks("l1", "dune", 20))
        coVerify(exactly = 0) { catalogRepository.searchBooks(any(), any(), any()) }
      }
  }

  private fun chapter(
    id: String,
    index: Int,
    duration: Double,
    available: Boolean = true,
    publishedAt: Long? = null,
  ) = PlayingChapter(
    available = available,
    podcastEpisodeState = null,
    duration = duration,
    start = index * duration,
    end = (index + 1) * duration,
    title = id,
    id = id,
    index = index,
    publishedAt = publishedAt,
  )

  private fun detailedItem(
    id: String = "book-1",
    chapters: List<PlayingChapter> = emptyList(),
    files: List<BookFile> = chapters.map { BookFile(id = it.id, name = it.id, duration = it.duration, size = 0, mimeType = "audio/mpeg") },
    localProvided: Boolean = false,
    progress: MediaProgress? = null,
  ) = DetailedItem(
    id = id,
    title = "Test Book",
    subtitle = null,
    author = "Author",
    narrator = null,
    publisher = null,
    series = emptyList(),
    year = null,
    abstract = null,
    files = files,
    chapters = chapters,
    progress = progress,
    libraryId = "lib-1",
    localProvided = localProvided,
    createdAt = 0L,
    updatedAt = 0L,
  )

  private fun recentBook(id: String) =
    RecentBook(
      id = id,
      title = "Book $id",
      subtitle = null,
      author = "Author",
      listenedPercentage = null,
      listenedLastUpdate = null,
    )

  private fun recent(
    id: String,
    listenedPercentage: Int? = 50,
    lastUpdate: Long? = 1000L,
  ) = RecentBook(
    id = id,
    title = "Title",
    subtitle = null,
    author = "Author",
    listenedPercentage = listenedPercentage,
    listenedLastUpdate = lastUpdate,
  )

  private fun bookmark(
    libraryItemId: String,
    totalPosition: Double,
    createdAt: Long,
  ) = Bookmark(
    libraryItemId = libraryItemId,
    title = "Bookmark",
    totalPosition = totalPosition,
    createdAt = createdAt,
    syncState = BookmarkSyncState.SYNCED,
  )

  @Nested
  inner class Finished {
    private val book = detailedItem("book-1").copy(libraryType = LibraryType.LIBRARY)
    private val podcast = detailedItem("podcast-1").copy(libraryType = LibraryType.PODCAST)
    private val progress = PlaybackProgress(currentChapterTime = 10.0, currentTotalTime = 100.0)
    private val pending =
      FinishedMark("book-1", currentTime = 100.0, duration = 1_000.0, markedAt = 7L, syncState = FinishedMarkSyncState.PENDING_CREATE)

    @BeforeEach
    fun setUp() {
      every { channelProvider.resolveLibraryType(any()) } answers { firstArg<LibraryType?>() ?: LibraryType.LIBRARY }
      coEvery { mediaChannel.createFinishedMark(any(), any()) } returns OperationResult.Success(Unit)
    }

    @Test
    fun `a remote sync is followed by the mark it dropped`() =
      runBlocking {
        coEvery { localCacheRepository.fetchFinishedMark("book-1") } returns pending
        coEvery { mediaChannel.syncProgress("session-1", progress, 42.0) } returns OperationResult.Success(Unit)

        provider.syncProgress(PlaybackSession.remote("session-1", "book-1"), book, 0, progress, 42.0)

        coVerify(timeout = 1_000) { mediaChannel.createFinishedMark("book-1", 7L) }
        coVerifyOrder {
          mediaChannel.syncProgress("session-1", progress, 42.0)
          mediaChannel.createFinishedMark("book-1", 7L)
        }
      }

    @Test
    fun `an offline upload leaves the mark pending for after the last batch`() =
      runBlocking {
        val sessions = listOf(mockk<OfflineSession> { every { libraryItemId } returns "book-1" })
        coEvery { mediaChannel.syncOfflineSessions(sessions, "device") } returns OperationResult.Success(emptyList())

        provider.syncOfflineSessions(sessions, "device")

        coVerifyOrder {
          localCacheRepository.updateFinishedMark("book-1", FinishedMarkSyncState.SYNCED, FinishedMarkSyncState.PENDING_CREATE)
          mediaChannel.syncOfflineSessions(sessions, "device")
        }
        coVerify(exactly = 0) { mediaChannel.createFinishedMark(any(), any()) }
      }

    @Test
    fun `a podcast can not be marked and is not refreshed`() =
      runBlocking {
        provider.setFinished(podcast, finished = true, totalPosition = 1.0)
        provider.updateFinished(podcast)

        coVerify(exactly = 0) { localCacheRepository.setFinished(any(), any(), any()) }
        coVerify(exactly = 0) { mediaChannel.fetchProgress(any()) }
      }

    @Test
    fun `an item without a type belongs to the active library`() =
      runBlocking {
        val untyped = book.copy(libraryType = null)

        provider.setFinished(untyped, finished = true, totalPosition = 1.0)

        coVerify(exactly = 1) { localCacheRepository.setFinished(untyped, true, 1.0) }
      }

    @Test
    fun `invalidateProgressCache invalidates progressVersionTracker, conditionalCache, and apiHttpCache`() =
      runBlocking {
        provider.invalidateProgressCache()

        coVerifyOrder {
          progressVersionTracker.invalidate()
          conditionalCache.invalidateAll()
          apiHttpCache.evictProgressPaths()
        }
      }

    @Test
    fun `local-first covers, libraries, catalog delegation, and chapter download predicates behave deterministically`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val coverFile = File("local-cover.jpg")
        val authorFile = File("local-author.jpg")

        // 1. Persistent book cover & author cover (by authorName fallback) take priority even when !isForceCache()
        every { localCacheRepository.fetchBookCover("book-1") } returns OperationResult.Success(coverFile)
        assertEquals(OperationResult.Success(coverFile), provider.fetchBookCover("book-1"))
        coVerify(exactly = 0) { cachedCoverProvider.provideCover(any(), any()) }

        every { localCacheRepository.fetchAuthorCover("aut-uuid") } returns OperationResult.Error(OperationError.InternalError)
        every { localCacheRepository.fetchAuthorCover("Frank Herbert") } returns OperationResult.Success(authorFile)
        // Without versioned updatedAt, persistent local cover serves without hitting cachedCoverProvider
        assertEquals(OperationResult.Success(authorFile), provider.fetchAuthorCover("aut-uuid", null, "Frank Herbert"))
        coVerify(exactly = 0) { cachedCoverProvider.provideAuthorCover(any(), any(), any()) }

        // With versioned updatedAt > 0, cachedCoverProvider is checked first so fresh portraits win, with persistent fallback on error
        val refreshedAuthorFile = File("refreshed-author.jpg")
        coEvery { cachedCoverProvider.provideAuthorCover(mediaChannel, "aut-uuid", 123L) } returns
          OperationResult.Success(refreshedAuthorFile)
        assertEquals(OperationResult.Success(refreshedAuthorFile), provider.fetchAuthorCover("aut-uuid", 123L, "Frank Herbert"))
        coEvery { cachedCoverProvider.provideAuthorCover(mediaChannel, "aut-uuid", 456L) } returns
          OperationResult.Error(OperationError.NetworkError)
        assertEquals(OperationResult.Success(authorFile), provider.fetchAuthorCover("aut-uuid", 456L, "Frank Herbert"))

        // 2. fetchLibraries serves non-empty cached libraries local-first, bypasses on revalidating, and falls back on error
        val cachedLibs = listOf(Library("lib-1", "Audiobooks", LibraryType.LIBRARY))
        coEvery { localCacheRepository.fetchLibraries() } returns OperationResult.Success(cachedLibs)
        assertEquals(OperationResult.Success(cachedLibs), provider.fetchLibraries())
        coVerify(exactly = 0) { mediaChannel.fetchLibraries() }

        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
        val revalidatedFallback = provider.revalidating { provider.fetchLibraries() }
        assertEquals(OperationResult.Success(cachedLibs), revalidatedFallback)
        coVerify(exactly = 1) { mediaChannel.fetchLibraries() }

        // 3. LocalFirstCatalogDelegate serves NONE/SERIES/GENRE/NARRATOR local-first when synced, while AUTHOR stays on remote
        every { preferences.getPreferredLibrary() } returns Library("lib-1", "Audiobooks", LibraryType.LIBRARY)
        every { preferences.getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
        every { preferences.getHideCompleted() } returns false
        coEvery { catalogRepository.hasCatalog("lib-1") } returns true
        val catalogEntry: LibraryEntry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
        val catalogPage = PagedItems(listOf(catalogEntry), 0, 1)
        coEvery { catalogRepository.fetchLibraryPage("lib-1", LibraryGrouping.NONE, any(), false, 0, 20) } returns catalogPage

        assertEquals(
          OperationResult.Success(catalogPage),
          provider.fetchLibrary("lib-1", 20, 0, LibraryGrouping.NONE, LibraryType.LIBRARY),
        )
        coVerify(exactly = 0) { mediaChannel.fetchLibrary("lib-1", 20, 0, LibraryGrouping.NONE) }

        val authorPage = PagedItems<LibraryEntry>(listOf(LibraryEntry.AuthorEntry("a1", "Frank Herbert", 6)), 0, 1)
        coEvery { mediaChannel.fetchLibrary("lib-1", 20, 0, LibraryGrouping.AUTHOR) } returns OperationResult.Success(authorPage)
        assertEquals(
          OperationResult.Success(authorPage),
          provider.fetchLibrary("lib-1", 20, 0, LibraryGrouping.AUTHOR, LibraryType.LIBRARY),
        )
        coVerify(exactly = 1) { mediaChannel.fetchLibrary("lib-1", 20, 0, LibraryGrouping.AUTHOR) }

        // 4. searchBooksByAuthors skips second HTTP page ONLY when searchBooks actually served locally for that (libraryId, query)
        val localHit = listOf(Book("b1", null, null, "Dune", "Frank Herbert"))
        coEvery { catalogRepository.searchBooks("lib-1", "frank", 20) } returns localHit
        assertEquals(OperationResult.Success(localHit), provider.searchBooks("lib-1", "frank", 20))
        assertEquals(OperationResult.Success(emptyList<Book>()), provider.searchBooksByAuthors("lib-1", "frank", 20))
        coVerify(exactly = 0) { mediaChannel.searchBooksByAuthors(any(), any(), any(), any()) }

        // When local search misses (0 local hits) and falls through to remote /search, searchBooksByAuthors MUST run on remote!
        val remoteAuthorBook = Book("b-new", null, null, "Unindexed Book", "Brand New Author")
        coEvery { catalogRepository.searchBooks("lib-1", "Brand New Author", 20) } returns emptyList()
        coEvery { mediaChannel.searchBooks("lib-1", "Brand New Author", 20) } returns OperationResult.Success(emptyList())
        coEvery { mediaChannel.searchBooksByAuthors("lib-1", "Brand New Author", 20, emptySet()) } returns
          OperationResult.Success(listOf(remoteAuthorBook))
        assertEquals(OperationResult.Success(emptyList<Book>()), provider.searchBooks("lib-1", "Brand New Author", 20))
        assertEquals(
          OperationResult.Success(listOf(remoteAuthorBook)),
          provider.searchBooksByAuthors("lib-1", "Brand New Author", 20),
        )
        coVerify(exactly = 1) { mediaChannel.searchBooksByAuthors("lib-1", "Brand New Author", 20, emptySet()) }

        // 5. isChapterDownloadedLocally resolves chapterIndex directly (including duplicate chapter IDs) without false match
        val duplicateIdItem =
          detailedItem(
            id = "book-dup",
            chapters =
              listOf(
                chapter("p4", 0, 30.0),
                chapter("p4", 1, 30.0),
              ),
            files =
              listOf(
                BookFile("f0", "01.mp3", 30.0, 100L, "audio/mpeg"),
                BookFile("f1", "02.mp3", 30.0, 100L, "audio/mpeg"),
              ),
          )
        every { localCacheRepository.provideFileUri("book-dup", "f0") } returns mockk(relaxed = true)
        every { localCacheRepository.provideFileUri("book-dup", "f1") } returns null
        assertTrue(provider.isChapterDownloadedLocally(duplicateIdItem, 0))
        assertFalse(provider.isChapterDownloadedLocally(duplicateIdItem, 1))

        // 6. fetchBook bypasses cached short-circuit for online PODCAST so newly published episodes appear
        val cachedPodcast =
          detailedItem(
            id = "pod-dl",
            chapters = listOf(chapter("ep1", 0, 60.0)),
            files = listOf(BookFile("ep1-file", "ep1.mp3", 60.0, 100L, "audio/mpeg")),
            localProvided = true,
          ).copy(libraryType = LibraryType.PODCAST)
        val freshPodcast =
          cachedPodcast.copy(
            localProvided = false,
            chapters = listOf(chapter("ep1", 0, 60.0), chapter("ep2", 1, 60.0)),
            files =
              listOf(
                BookFile("ep1-file", "ep1.mp3", 60.0, 100L, "audio/mpeg"),
                BookFile("ep2-file", "ep2.mp3", 60.0, 100L, "audio/mpeg"),
              ),
          )
        coEvery { localCacheRepository.fetchBook("pod-dl") } returns cachedPodcast
        every { localCacheRepository.provideFileUri("pod-dl", "ep1-file") } returns mockk(relaxed = true)
        coEvery { mediaChannel.fetchBook("pod-dl") } returns OperationResult.Success(freshPodcast)

        val fetchedOnlinePodcast = provider.fetchBook("pod-dl", LibraryType.PODCAST) as OperationResult.Success
        assertEquals(listOf("ep1", "ep2"), fetchedOnlinePodcast.data.chapters.map { it.id })
        coVerify(exactly = 1) { mediaChannel.fetchBook("pod-dl") }
      }
  }
}
