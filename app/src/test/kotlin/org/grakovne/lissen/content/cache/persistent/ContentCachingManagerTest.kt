package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import android.net.Uri
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

class ContentCachingManagerTest {
  private val bookRepository = mockk<CachedBookRepository>(relaxed = true)
  private val libraryRepository = mockk<CachedLibraryRepository>(relaxed = true)
  private val properties = mockk<OfflineBookStorageProperties>(relaxed = true)
  private val registry = mockk<CachingSessionRegistry>(relaxed = true)
  private val progress = mockk<ContentCachingProgress>(relaxed = true)
  private var availableSpaceBytes = Long.MAX_VALUE
  private val storageSpaceProvider = StorageSpaceProvider { availableSpaceBytes }
  private val context = mockk<Context>(relaxed = true)
  private val channel = mockk<MediaChannel>(relaxed = true)

  private lateinit var manager: ContentCachingManager

  @BeforeEach
  fun setUp() {
    availableSpaceBytes = Long.MAX_VALUE
    manager =
      ContentCachingManager(
        context = context,
        bookRepository = bookRepository,
        libraryRepository = libraryRepository,
        properties = properties,
        registry = registry,
        progress = progress,
        storageSpaceProvider = storageSpaceProvider,
      )
    manager.retryDelay = {}
  }

  private fun chapter(
    id: String,
    start: Double,
    end: Double,
    available: Boolean = true,
  ) = PlayingChapter(
    id = id,
    title = id,
    start = start,
    end = end,
    duration = end - start,
    available = available,
    podcastEpisodeState = null,
  )

  private fun file(
    id: String,
    duration: Double,
    size: Long = 0,
  ) = BookFile(
    id = id,
    name = id,
    duration = duration,
    size = size,
    mimeType = "audio/mpeg",
  )

  private fun item(
    chapters: List<PlayingChapter> = emptyList(),
    files: List<BookFile> = emptyList(),
  ) = DetailedItem(
    id = "book",
    title = "Book",
    subtitle = null,
    author = null,
    narrator = null,
    publisher = null,
    series = emptyList(),
    year = null,
    abstract = null,
    files = files,
    chapters = chapters,
    progress = null,
    libraryId = "lib",
    libraryType = LibraryType.LIBRARY,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )

  @Nested
  inner class DropChapter {
    private val chapters =
      listOf(
        chapter("c0", 0.0, 10.0),
        chapter("c1", 10.0, 20.0),
      )

    private val files = listOf(file("f0", 10.0), file("f1", 10.0))

    @Test
    fun `drops the chapter record and deletes its media file`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1

      manager.dropCache(item(chapters, files), chapter("c1", 10.0, 20.0))

      coVerify {
        bookRepository.cacheBook(
          book = item(chapters, files),
          fetchedChapters = emptyList(),
          droppedChapters = listOf(chapter("c1", 10.0, 20.0)),
        )
      }
      assertTrue(f0.exists())
      assertFalse(f1.exists())
    }

    @Test
    fun `tolerates missing media files on disk`() =
      runBlocking {
        every { properties.provideMediaCachePatch(any(), any()) } returns File("/definitely/not/here")

        manager.dropCache(item(chapters, files), chapter("c0", 0.0, 10.0))

        coVerify { bookRepository.cacheBook(any(), any(), any()) }
      }

    @Test
    fun `keeps a file that a remaining cached chapter still needs`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0

      val cached = chapter("c0", 0.0, 20.0)
      val dropped = chapter("c1", 20.0, 40.0)
      val sharedFileBook = item(listOf(cached, dropped), listOf(file("f0", 40.0)))
      coEvery { bookRepository.fetchBook("book") } returns sharedFileBook

      manager.dropCache(sharedFileBook, dropped)

      assertTrue(
        f0.exists(),
        "dropping one chapter must not delete a file a cached chapter still needs",
      )
    }

    @Test
    fun `deletes the file when no remaining chapter is cached`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0

      val uncached = chapter("c0", 0.0, 20.0, available = false)
      val dropped = chapter("c1", 20.0, 40.0)
      val sharedFileBook = item(listOf(uncached, dropped), listOf(file("f0", 40.0)))
      coEvery { bookRepository.fetchBook("book") } returns sharedFileBook

      manager.dropCache(sharedFileBook, dropped)

      assertFalse(f0.exists())
    }
  }

  @Nested
  inner class DropWholeBook {
    @Test
    fun `removes the book record and its folder`(
      @TempDir dir: File,
    ) = runBlocking {
      val bookDir = File(dir, "book").apply { mkdir() }
      File(bookDir, "media").writeText("data")
      every { properties.provideBookCache("book") } returns bookDir

      manager.dropCache("book")

      coVerify { bookRepository.removeBook("book") }
      assertFalse(bookDir.exists())
    }

    @Test
    fun `tolerates an already removed folder`() =
      runBlocking {
        every { properties.provideBookCache("book") } returns File("/definitely/not/here")

        manager.dropCache("book")

        coVerify { bookRepository.removeBook("book") }
      }
  }

  @Nested
  inner class DropAll {
    @Test
    fun `cancels sessions, notifies idle and wipes the storage`(
      @TempDir dir: File,
    ) = runBlocking {
      coEvery { registry.cancelAll() } returns listOf("b1", "b2")
      val storage = File(dir, "media_cache").apply { mkdir() }
      File(storage, "leftover").writeText("data")
      every { properties.provideActiveStorage() } returns storage

      manager.dropAllCache()

      coVerify { progress.emit("b1", CacheState(CacheStatus.Idle)) }
      coVerify { progress.emit("b2", CacheState(CacheStatus.Idle)) }
      coVerify { bookRepository.dropCache() }
      assertFalse(storage.exists())
    }
  }

  @Nested
  inner class CacheStateQueries {
    @Test
    fun `metadata queries are delegated to the book repository`() {
      manager.hasMetadataCached("book")
      verify { bookRepository.provideCacheState("book") }

      manager.hasMetadataCached("book", "c0")
      verify { bookRepository.provideCacheState("book", "c0") }

      manager.provideCachedChapterIds("book")
      verify { bookRepository.provideCachedChapterIds("book") }
    }
  }

  @Nested
  inner class CacheMediaItem {
    @Test
    fun `a shared file is probed once for the requested chapter`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0), chapter("c2", 20.0, 30.0))
      val files = listOf(file("f0", 30.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)

      manager.cacheMediaItem(item(chapters, files), CurrentItemDownloadOption, channel, 25.0).toList()

      verify(exactly = 1) { properties.provideMediaCachePatch("book", "f0") }
    }

    @Test
    fun `files outside the requested chapters are not probed`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      val f1 = File(dir, "f1.mp4").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0), chapter("c2", 20.0, 30.0))
      val files = listOf(file("f0", 10.0), file("f1", 20.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)

      manager.cacheMediaItem(item(chapters, files), CurrentItemDownloadOption, channel, 25.0).toList()

      verify(exactly = 0) { properties.provideMediaCachePatch("book", "f0") }
      verify(exactly = 1) { properties.provideMediaCachePatch("book", "f1") }
    }

    @Test
    fun `a chapter marked cached whose file is gone is downloaded again`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      coEvery { bookRepository.fetchBook("book") } returns
        item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0)))

      val client =
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("bytes".toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()
      coEvery { channel.provideDownloadClient() } returns client
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      manager
        .cacheMediaItem(
          item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0))),
          CurrentItemDownloadOption,
          channel,
          0.0,
        ).toList()

      assertTrue(f0.exists())
      assertEquals("bytes", f0.readText())
    }

    @Test
    fun `a sub-epsilon tail file is not requested for download`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4").apply { writeText("data") }
      val f1 = File(dir, "f1.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      // the chapter ends 6 ms past f0: f1 would only play a clip the player drops
      val chapters = listOf(chapter("c0", 0.0, 10.006))
      val files = listOf(file("f0", 10.0), file("f1", 10.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("bytes".toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f1"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      manager.cacheMediaItem(item(chapters, files), CurrentItemDownloadOption, channel, 0.0).toList()

      verify(exactly = 0) { channel.provideFileUri(any(), "f1") }
    }

    @Test
    fun `a cached chapter with a sub-epsilon tail into an uncached file short-circuits without fetching cover or libraries`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4").apply { writeText("data") }
      val f1 = File(dir, "f1.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val chapters = listOf(chapter("c0", 0.0, 10.006))
      val files = listOf(file("f0", 10.0), file("f1", 10.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)

      val states = manager.cacheMediaItem(item(chapters, files), CurrentItemDownloadOption, channel, 0.0).toList()

      assertEquals(listOf(CacheState(CacheStatus.Completed)), states)
      coVerify(exactly = 0) { channel.fetchBookCover(any(), any()) }
      coVerify(exactly = 0) { channel.fetchLibraries() }
    }

    @Test
    fun `re-downloads a corrupt zero-byte cached file instead of short-circuiting`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b").apply { createNewFile() }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book = item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 5L)))
      coEvery { bookRepository.fetchBook("book") } returns book
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("bytes".toResponseBody("audio/mp4".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri("book", "f0") } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val states = manager.cacheMediaItem(book, CurrentItemDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes", f0.readText())
    }

    @Test
    fun `downloads the backing file for a sub-epsilon-only 0_006s chapter`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book = item(chapters = listOf(chapter("c0", 0.0, 0.006, available = false)), files = listOf(file("f0", 10.0, size = 5L)))
      coEvery { bookRepository.fetchBook("book") } returns book
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("bytes".toResponseBody("audio/mp4".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri("book", "f0") } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes", f0.readText())
    }

    @Test
    fun `a failed download does not delete a file this request never downloaded`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      val f1 = File(dir, "f1.mp4").apply { writeText("keep") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val chapters = listOf(chapter("c0", 0.0, 10.006))
      val files = listOf(file("f0", 10.0), file("f1", 10.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(500)
              .message("Server Error")
              .body("".toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val states = manager.cacheMediaItem(item(chapters, files), CurrentItemDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Error, states.last().status)
      assertTrue(f1.exists(), "the rollback must not delete a file the request never downloaded")
    }

    @Test
    fun `a file shared by two requested chapters is probed once`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0))
      val files = listOf(file("f0", 20.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)

      manager.cacheMediaItem(item(chapters, files), AllItemsDownloadOption, channel, 0.0).toList()

      verify(exactly = 1) { properties.provideMediaCachePatch("book", "f0") }
    }

    @Test
    fun `a missing file shared by two requested chapters is probed and downloaded once`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0))
      val files = listOf(file("f0", 20.0))
      coEvery { bookRepository.fetchBook("book") } returns item(chapters, files)
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("bytes".toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      manager.cacheMediaItem(item(chapters, files), AllItemsDownloadOption, channel, 0.0).toList()

      verify(exactly = 1) { channel.provideFileUri("book", "f0") }
    }

    @Test
    fun `progress includes bytesDone and bytesTotal`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      coEvery { bookRepository.fetchBook("book") } returns null
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(200)
              .message("OK")
              .body("byte".toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val states =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 4))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertTrue(states.any { it.status == CacheStatus.Caching && it.bytesDone == 4L && it.bytesTotal == 4L })
    }

    @Test
    fun `pause flag aborts with Paused and keeps the partial file`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      val part = partialFile(f0)
      part.writeText("pa")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { registry.isPaused("book") } returns true
      coEvery { bookRepository.fetchBook("book") } returns null
      coEvery { channel.provideDownloadClient() } returns OkHttpClient.Builder().build()

      val states =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 4))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertEquals(CacheStatus.Paused, states.last().status)
      assertTrue(part.exists())
      assertEquals("pa", part.readText())
      assertFalse(f0.exists())
    }

    @Test
    fun `delete removes partial files`(
      @TempDir dir: File,
    ) = runBlocking {
      val bookDir = File(dir, "book").apply { mkdirs() }
      val dest = File(bookDir, "f0.mp3")
      val part = partialFile(dest).apply { writeText("partial") }
      every { properties.provideBookCache("book") } returns bookDir
      every { properties.provideActiveStorage() } returns dir

      manager.removePartialFiles("book")
      assertFalse(part.exists())

      val anotherPart = partialFile(File(bookDir, "f1.mp3")).apply { writeText("partial2") }
      manager.removeAllPartialFiles()
      assertFalse(anotherPart.exists())
    }

    @Test
    fun `free space check subtracts existing partial file bytes before failing`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4")
      val mb = 1024L * 1024L
      partialFile(f0).writeBytes(ByteArray((3 * mb).toInt()))
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      coEvery { bookRepository.fetchBook("book") } returns null

      // Book needs 5 MB total, 3 MB is already in .part -> remaining 2 MB + 100 MB headroom = 102 MB required.
      availableSpaceBytes = 101 * mb
      coEvery { channel.provideDownloadClient() } returns OkHttpClient.Builder().build()

      val failedStates =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 5 * mb))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertEquals(CacheStatus.Error, failedStates.last().status)
      assertEquals("Not enough free space", failedStates.last().message)
      assertTrue(partialFile(f0).exists())

      // With 103 MB free (which would fail if the 3 MB .part weren't subtracted!), resume succeeds.
      availableSpaceBytes = 103 * mb
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(206)
              .message("Partial Content")
              .header("Content-Range", "bytes ${3 * mb}-${5 * mb - 1}/${5 * mb}")
              .body(ByteArray((2 * mb).toInt()).toResponseBody("audio/mpeg".toMediaType()))
              .build()
          }.build()

      val resumedStates =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 5 * mb))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertEquals(CacheStatus.Completed, resumedStates.last().status)
      assertEquals(5 * mb, f0.length())
      assertFalse(partialFile(f0).exists())
    }

    @Test
    fun `collecting on Dispatchers IO with CoroutineExceptionHandler emits progress and completes`(
      @TempDir dir: File,
    ) = runBlocking {
      val server = MockWebServer()
      server.start()
      try {
        val payload = "a".repeat(128 * 1024)
        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "audio/mpeg")
            .body(payload)
            .build(),
        )
        val f0 = File(dir, "f0.mp4")
        every { properties.provideMediaCachePatch("book", "f0") } returns f0
        coEvery { bookRepository.fetchBook("book") } returns null
        coEvery { channel.provideDownloadClient() } returns OkHttpClient.Builder().build()
        val fileUri = mockk<Uri>()
        every { fileUri.toString() } returns server.url("/api/items/book/file/f0").toString()
        every { channel.provideFileUri("book", "f0") } returns fileUri
        coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

        var failure: Throwable? = null
        val collected = mutableListOf<CacheState>()
        val scope =
          CoroutineScope(
            SupervisorJob() + Dispatchers.IO +
              CoroutineExceptionHandler { _, throwable ->
                failure = throwable
              },
          )
        val job =
          scope.launch(start = CoroutineStart.LAZY) {
            try {
              manager
                .cacheMediaItem(
                  item(
                    chapters = listOf(chapter("c0", 0.0, 20.0)),
                    files = listOf(file("f0", 20.0, size = payload.length.toLong())),
                  ),
                  AllItemsDownloadOption,
                  channel,
                  0.0,
                ).collect { state ->
                  collected += state
                }
            } catch (ex: Throwable) {
              failure = ex
            }
          }
        job.start()
        job.join()

        failure?.let { throw it }
        assertTrue(collected.any { it.status == CacheStatus.Caching && it.bytesDone > 0L && it.bytesTotal == payload.length.toLong() })
        assertEquals(CacheStatus.Completed, collected.last().status)
        assertTrue(f0.exists())
        assertEquals(payload.length.toLong(), f0.length())
      } finally {
        server.close()
      }
    }

    @Test
    fun `isValidContentRange rejects windowed 206 sub-ranges where end is before total minus one`() {
      assertFalse(isValidContentRange("bytes 0-99/1000", expectedOffset = 0L, expectedTotal = 1000L))
      assertFalse(isValidContentRange("bytes 400-799/1000", expectedOffset = 400L, expectedTotal = 1000L))
      assertFalse(isValidContentRange("bytes 400-799/*", expectedOffset = 400L, expectedTotal = 1000L))
      assertTrue(isValidContentRange("bytes 400-999/1000", expectedOffset = 400L, expectedTotal = 1000L))
      assertTrue(isValidContentRange("bytes 0-6174015487/6174015488", expectedOffset = 0L, expectedTotal = 6_174_015_488L))
    }

    @Test
    fun `short chunked response preserves partial file and retries via Range resume instead of finalizing truncated audio`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      coEvery { bookRepository.fetchBook("book") } returns null
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val seenRanges = mutableListOf<String?>()
      val attempts = AtomicInteger(0)
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            val req = chain.request()
            seenRanges += req.header("Range")
            if (attempts.getAndIncrement() == 0) {
              val unknownLengthShortBody =
                object : ResponseBody() {
                  override fun contentType(): MediaType = "audio/mp4".toMediaType()

                  override fun contentLength(): Long = -1L

                  override fun source(): BufferedSource = ByteArrayInputStream("byte".toByteArray()).source().buffer()
                }
              Response
                .Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(unknownLengthShortBody)
                .build()
            } else {
              Response
                .Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Range", "bytes 4-7/8")
                .body("s-f0".toResponseBody("audio/mp4".toMediaType()))
                .build()
            }
          }.build()

      val states =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 8L))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(listOf(null, "bytes=4-"), seenRanges)
      assertEquals("bytes-f0", f0.readText())
      assertFalse(partialFile(f0).exists())
    }

    @Test
    fun `partial file already at 100 percent of expectedFileSize skips HTTP Range call and finalizes directly`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b")
      partialFile(f0).writeText("bytes-f0")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      coEvery { bookRepository.fetchBook("book") } returns null
      coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

      val httpCalls = AtomicInteger(0)
      val fileUri = mockk<Uri>()
      every { fileUri.toString() } returns "https://example.test/f0"
      every { channel.provideFileUri(any(), any()) } returns fileUri
      coEvery { channel.provideDownloadClient() } returns
        OkHttpClient
          .Builder()
          .addInterceptor { chain ->
            httpCalls.incrementAndGet()
            Response
              .Builder()
              .request(chain.request())
              .protocol(Protocol.HTTP_1_1)
              .code(416)
              .message("Range Not Satisfiable")
              .body("".toResponseBody("audio/mp4".toMediaType()))
              .build()
          }.build()

      val states =
        manager
          .cacheMediaItem(
            item(chapters = listOf(chapter("c0", 0.0, 20.0)), files = listOf(file("f0", 20.0, size = 8L))),
            AllItemsDownloadOption,
            channel,
            0.0,
          ).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(0, httpCalls.get())
      assertEquals("bytes-f0", f0.readText())
      assertFalse(partialFile(f0).exists())
    }

    @Test
    fun `5_75 GB Long free-space check subtracts partial bytes and finalizes 100 percent partial`(
      @TempDir dir: File,
    ) = runBlocking {
      // Real-data provenance: user ABS library largest single audiobook file size = 5.75 GB (6,174,015,488 bytes, > Int.MAX_VALUE).
      val totalBytes = 6_174_015_488L
      val partialBytes = 4_000_000_000L
      val headroom = 100L * 1024L * 1024L
      val f0 = File(dir, "giant.m4b")
      val part = partialFile(f0)
      try {
        RandomAccessFile(part, "rw").use { it.setLength(partialBytes) }
        every { properties.provideMediaCachePatch("book", "f0") } returns f0
        coEvery { bookRepository.fetchBook("book") } returns null
        coEvery { channel.provideDownloadClient() } returns OkHttpClient.Builder().build()

        // Remaining needed = (6,174,015,488 - 4,000,000,000) + 100 MiB = 2,278,873,088 bytes (> Int.MAX_VALUE).
        val requiredRemaining = (totalBytes - partialBytes) + headroom
        availableSpaceBytes = requiredRemaining - 1L

        val outOfSpaceStates =
          manager
            .cacheMediaItem(
              item(chapters = listOf(chapter("c0", 0.0, 36_000.0)), files = listOf(file("f0", 36_000.0, size = totalBytes))),
              AllItemsDownloadOption,
              channel,
              0.0,
            ).toList()

        assertEquals(CacheStatus.Error, outOfSpaceStates.last().status)
        assertEquals("Not enough free space", outOfSpaceStates.last().message)
        assertEquals(partialBytes, part.length())

        // Once all 5.75 GB are already in .part and only the 100 MiB headroom remains free, resume finalizes directly without HTTP 416.
        RandomAccessFile(part, "rw").use { it.setLength(totalBytes) }
        availableSpaceBytes = headroom
        val httpCalls = AtomicInteger(0)
        coEvery { channel.fetchBookCover(any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { channel.provideDownloadClient() } returns
          OkHttpClient
            .Builder()
            .addInterceptor { chain ->
              httpCalls.incrementAndGet()
              Response
                .Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(416)
                .message("Range Not Satisfiable")
                .body("".toResponseBody("audio/mp4".toMediaType()))
                .build()
            }.build()

        val completedStates =
          manager
            .cacheMediaItem(
              item(chapters = listOf(chapter("c0", 0.0, 36_000.0)), files = listOf(file("f0", 36_000.0, size = totalBytes))),
              AllItemsDownloadOption,
              channel,
              0.0,
            ).toList()

        assertEquals(CacheStatus.Completed, completedStates.last().status)
        assertEquals(0, httpCalls.get())
        assertEquals(totalBytes, f0.length())
        assertFalse(part.exists())
      } finally {
        part.delete()
        f0.delete()
      }
    }
  }

  @Nested
  inner class IsRequestedContentCached {
    @Test
    fun `returns true when all requested chapters and files are cached on disk and probes shared files once`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0))
      val files = listOf(file("f0", 20.0))
      val book = item(chapters, files)
      coEvery { bookRepository.fetchBook("book") } returns book

      val cached = manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0)

      assertTrue(cached)
      verify(exactly = 1) { properties.provideMediaCachePatch("book", "f0") }
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns false when book is not in bookRepository even if audio files exist on disk`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book = item(listOf(chapter("c0", 0.0, 10.0)), listOf(file("f0", 10.0)))
      coEvery { bookRepository.fetchBook("book") } returns null

      assertFalse(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns false when a requested chapter audio file is missing on disk`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val book =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0)),
          files = listOf(file("f0", 10.0), file("f1", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns book

      assertFalse(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns false when a requested chapter id is missing from cachedBook such as a new podcast episode`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val cachedBook = item(listOf(chapter("c0", 0.0, 10.0)), listOf(file("f0", 10.0)))
      val playingBook =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0), chapter("ep-new", 10.0, 20.0)),
          files = listOf(file("f0", 10.0), file("f1", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertFalse(manager.isRequestedContentCached(playingBook, AllItemsDownloadOption, 0.0))
    }

    @Test
    fun `returns false when cachedBook has no files for a chapter that has files in mediaItem`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val cachedBook = item(listOf(chapter("c0", 0.0, 10.0)), emptyList())
      val playingBook = item(listOf(chapter("c0", 0.0, 10.0)), listOf(file("f0", 10.0)))
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertFalse(manager.isRequestedContentCached(playingBook, AllItemsDownloadOption, 0.0))
    }

    @Test
    fun `returns true and marks unmarked chapters cached locally when shared file is already on disk`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val cachedBook =
        item(
          chapters =
            listOf(
              chapter("c0", 0.0, 10.0, available = true),
              chapter("c1", 10.0, 20.0, available = false),
              chapter("c2", 20.0, 30.0, available = false),
            ),
          files = listOf(file("f0", 30.0)),
        )
      val playingBook =
        item(
          chapters =
            listOf(
              chapter("c0", 0.0, 10.0, available = true),
              chapter("c1", 10.0, 20.0, available = true),
              chapter("c2", 20.0, 30.0, available = true),
            ),
          files = listOf(file("f0", 30.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertTrue(manager.isRequestedContentCached(playingBook, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 1) { bookRepository.markChaptersCached("book", listOf("c1", "c2")) }
    }

    @Test
    fun `returns false and does not mark chapters cached when another requested chapter file is missing from disk`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val cachedBook =
        item(
          chapters =
            listOf(
              chapter("c0", 0.0, 10.0, available = false),
              chapter("c1", 10.0, 20.0, available = false),
            ),
          files = listOf(file("f0", 10.0), file("f1", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertFalse(manager.isRequestedContentCached(cachedBook, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns true for sub-epsilon tail overlap when primary file is cached on disk`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp4").apply { writeText("data") }
      val f1 = File(dir, "f1.mp4")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val chapters = listOf(chapter("c0", 0.0, 10.006))
      val files = listOf(file("f0", 10.0), file("f1", 10.0))
      val book = item(chapters, files)
      coEvery { bookRepository.fetchBook("book") } returns book

      assertTrue(manager.isRequestedContentCached(book, CurrentItemDownloadOption, 0.0))
    }

    @Test
    fun `returns true when requested chapters are cached for a reordered podcast item`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val canonicalBook =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0)),
          files = listOf(file("f0", 10.0), file("f1", 10.0)),
        )
      val reorderedBook =
        item(
          chapters = listOf(chapter("c1", 0.0, 10.0), chapter("c0", 10.0, 20.0)),
          files = listOf(file("f1", 10.0), file("f0", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns canonicalBook

      assertTrue(manager.isRequestedContentCached(reorderedBook, AllItemsDownloadOption, 0.0))
    }

    @Test
    fun `returns false and does not mark cached when book has empty files list`() =
      runBlocking {
        val book =
          item(
            chapters = listOf(chapter("c0", 0.0, 10.0, available = false)),
            files = emptyList(),
          )
        coEvery { bookRepository.fetchBook("book") } returns book

        assertFalse(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
        coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
      }

    @Test
    fun `falls back to zero-overlap lookup for sub-epsilon chapters and returns false when file is missing`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book =
        item(
          chapters = listOf(chapter("c0", 0.0, 0.006, available = false)),
          files = listOf(file("f0", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns book

      assertFalse(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }

      f0.writeText("audio")
      assertTrue(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 1) { bookRepository.markChaptersCached("book", listOf("c0")) }
    }

    @Test
    fun `returns false when file on disk is empty zero bytes`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.m4b").apply { createNewFile() }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0, available = false)),
          files = listOf(file("f0", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns book

      assertFalse(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns false when mediaItem requires an additional missing file not in cachedBook`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val cachedBook =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0, available = true)),
          files = listOf(file("f0", 10.0)),
        )
      val playingBook =
        item(
          chapters = listOf(chapter("c0", 0.0, 20.0, available = true)),
          files = listOf(file("f0", 10.0), file("f1", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertFalse(manager.isRequestedContentCached(playingBook, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `returns false when duplicate chapter ids include an entry whose file is missing`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      val f1 = File(dir, "f1.mp3")
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      val cachedBook =
        item(
          chapters =
            listOf(
              chapter("c0", 0.0, 10.0, available = false),
              chapter("c0", 10.0, 20.0, available = false),
            ),
          files = listOf(file("f1", 10.0), file("f0", 10.0)),
        )
      val playingBook =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0, available = true)),
          files = listOf(file("f0", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertFalse(manager.isRequestedContentCached(playingBook, AllItemsDownloadOption, 0.0))
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }

    @Test
    fun `NumberItem and RemainingItems at non-zero position skip probing and marking unrequested chapters`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3")
      val f1 = File(dir, "f1.mp3").apply { writeText("data") }
      val f2 = File(dir, "f2.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      every { properties.provideMediaCachePatch("book", "f1") } returns f1
      every { properties.provideMediaCachePatch("book", "f2") } returns f2
      val cachedBook =
        item(
          chapters =
            listOf(
              chapter("c0", 0.0, 10.0, available = false),
              chapter("c1", 10.0, 20.0, available = true),
              chapter("c2", 20.0, 30.0, available = false),
            ),
          files = listOf(file("f0", 10.0), file("f1", 10.0), file("f2", 10.0)),
        )
      coEvery { bookRepository.fetchBook("book") } returns cachedBook

      assertTrue(manager.isRequestedContentCached(cachedBook, NumberItemDownloadOption(2), 15.0))
      assertTrue(manager.isRequestedContentCached(cachedBook, RemainingItemsDownloadOption, 15.0))
      verify(exactly = 0) { properties.provideMediaCachePatch("book", "f0") }
      coVerify(exactly = 2) { bookRepository.markChaptersCached("book", listOf("c2")) }
    }

    @Test
    fun `serializes dropCache and isRequestedContentCached so concurrent drop cannot be resurrected`(
      @TempDir dir: File,
    ) = runBlocking {
      val f0 = File(dir, "f0.mp3").apply { writeText("data") }
      every { properties.provideMediaCachePatch("book", "f0") } returns f0
      val book =
        item(
          chapters = listOf(chapter("c0", 0.0, 10.0, available = true)),
          files = listOf(file("f0", 10.0)),
        )
      val dropEnteredRepo = CompletableDeferred<Unit>()
      val allowDropFinish = CompletableDeferred<Unit>()
      coEvery { bookRepository.fetchBook("book") } returns book
      coEvery {
        bookRepository.cacheBook(
          book = book,
          fetchedChapters = emptyList(),
          droppedChapters = listOf(chapter("c0", 0.0, 10.0)),
        )
      } coAnswers {
        dropEnteredRepo.complete(Unit)
        allowDropFinish.await()
      }

      val dropJob = launch(Dispatchers.IO) { manager.dropCache(book, chapter("c0", 0.0, 10.0)) }
      withTimeout(2_000) { dropEnteredRepo.await() }

      val checkResult = CompletableDeferred<Boolean>()
      val checkJob =
        launch(Dispatchers.IO) {
          checkResult.complete(manager.isRequestedContentCached(book, AllItemsDownloadOption, 0.0))
        }

      delay(50)
      assertFalse(checkResult.isCompleted, "isRequestedContentCached must wait for in-flight dropCache")
      allowDropFinish.complete(Unit)
      withTimeout(2_000) {
        dropJob.join()
        checkJob.join()
      }

      assertFalse(f0.exists())
      assertFalse(checkResult.await())
      coVerify(exactly = 0) { bookRepository.markChaptersCached(any(), any()) }
    }
  }
}
