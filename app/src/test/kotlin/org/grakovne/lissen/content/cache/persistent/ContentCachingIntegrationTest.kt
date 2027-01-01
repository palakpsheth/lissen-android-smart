package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import android.net.Uri
import com.squareup.moshi.Moshi
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cache
import okhttp3.OkHttpClient
import okio.Buffer
import okio.BufferedSink
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookShelfApiService
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepository
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.channel.audiobookshelf.common.api.library.AudioBookshelfLibrarySyncService
import org.grakovne.lissen.channel.audiobookshelf.common.client.AudiobookshelfApiClient
import org.grakovne.lissen.channel.audiobookshelf.common.converter.BookmarkItemResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.BookmarksResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryAuthorsResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryListResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryNarratorsResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryPageResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryPlaylistsResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryStatsResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LocalSessionSyncResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LoginResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.MediaProgressResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.OfflineSessionRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.PlaybackSessionResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.RecentListeningResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.library.LibraryAudiobookshelfChannel
import org.grakovne.lissen.channel.audiobookshelf.library.converter.BookResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryFilteringRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryOrderingRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibrarySearchItemsConverter
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.UserAccount
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ContentCachingIntegrationTest {
  private val server = MockWebServer()

  @TempDir
  lateinit var storageDir: File

  private val hostProvider = mockk<AudiobookshelfHostProvider>()
  private val session = mockk<SessionPreferences>(relaxed = true)
  private val connection = mockk<ConnectionPreferences>(relaxed = true)
  private val requestHeadersProvider = mockk<RequestHeadersProvider>()
  private val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)

  private val bookRepository = mockk<CachedBookRepository>(relaxed = true)
  private val libraryRepository = mockk<CachedLibraryRepository>(relaxed = true)
  private val downloadPreferences =
    mockk<DownloadPreferences> {
      every { getDownloadStoragePath() } returns null
    }

  private lateinit var context: Context
  private lateinit var properties: OfflineBookStorageProperties
  private lateinit var channel: LibraryAudiobookshelfChannel
  private lateinit var registry: CachingSessionRegistry
  private lateinit var manager: ContentCachingManager

  private val chapters =
    listOf(
      PlayingChapter(true, null, 10.0, 0.0, 10.0, "Chapter 1", "c0"),
      PlayingChapter(true, null, 10.0, 10.0, 20.0, "Chapter 2", "c1"),
    )

  private val book =
    DetailedItem(
      id = "book",
      title = "Book",
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files =
        listOf(
          BookFile("f0", "f0.mp3", 10.0, 100, "audio/mpeg"),
          BookFile("f1", "f1.mp3", 10.0, 100, "audio/mpeg"),
        ),
      chapters = chapters,
      progress = null,
      libraryId = "lib1",
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  @BeforeEach
  fun setUp() {
    server.start()
    stubUriParsing()

    context =
      mockk {
        every { getExternalFilesDir(OfflineBookStorageProperties.MEDIA_CACHE_FOLDER) } returns storageDir
        every { cacheDir } returns File(storageDir.parentFile, "cache")
        every { getSystemService(any<Class<Any>>()) } returns null
      }

    coEvery { hostProvider.resolveHost() } returns Host.external(server.url("").toString())
    every { hostProvider.provideHost() } returns Host.external(server.url("").toString())
    every { hostProvider.invalidateInternalHost() } just Runs
    every { session.getAccessToken() } returns "token"
    every { connection.getSslBypass() } returns false
    every { connection.getClientCertAlias() } returns null
    every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()

    val service =
      AudioBookShelfApiService(
        context = context,
        hostProvider = hostProvider,
        session = session,
        connection = connection,
        requestHeadersProvider = requestHeadersProvider,
        loginResponseConverter = loginResponseConverter,
        conditionalCache = ConditionalCache(),
        networkService = mockk<NetworkService>(relaxed = true),
        apiHttpCache = ApiHttpCache(Cache(File(storageDir, "http_cache"), 10L * 1024 * 1024)),
        refreshScope = RefreshScope(),
      )

    val http = OkHttpClient.Builder().build()

    val api =
      Retrofit
        .Builder()
        .baseUrl(server.url(""))
        .client(http)
        .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().build()))
        .build()
        .create(AudiobookshelfApiClient::class.java)

    service.clientFactory = { _ -> AudioBookShelfApiService.ChannelClients(api = api, http = http) }

    val repository = AudioBookshelfRepository(context, service)

    channel =
      LibraryAudiobookshelfChannel(
        hostProvider = hostProvider,
        repository = repository,
        recentListeningResponseConverter = RecentListeningResponseConverter(),
        preferences = mockk<LibraryPreferences>(relaxed = true),
        syncService = mockk<AudioBookshelfLibrarySyncService>(relaxed = true),
        sessionResponseConverter = PlaybackSessionResponseConverter(),
        libraryListResponseConverter = LibraryListResponseConverter(),
        libraryResponseConverter = LibraryResponseConverter(),
        bookmarksResponseConverter = BookmarksResponseConverter(BookmarkItemResponseConverter()),
        bookmarkItemResponseConverter = BookmarkItemResponseConverter(),
        offlineSessionRequestConverter = OfflineSessionRequestConverter(),
        localSessionSyncResponseConverter = LocalSessionSyncResponseConverter(),
        libraryOrderingRequestConverter = LibraryOrderingRequestConverter(),
        libraryFilteringRequestConverter = LibraryFilteringRequestConverter(),
        libraryPageResponseConverter = LibraryPageResponseConverter(),
        libraryAuthorsResponseConverter = LibraryAuthorsResponseConverter(),
        libraryStatsResponseConverter = LibraryStatsResponseConverter(),
        libraryNarratorsResponseConverter = LibraryNarratorsResponseConverter(),
        bookResponseConverter = BookResponseConverter(),
        librarySearchItemsConverter = LibrarySearchItemsConverter(),
        libraryPlaylistsResponseConverter = LibraryPlaylistsResponseConverter(),
        progressResponseConverter = MediaProgressResponseConverter(),
      )

    properties = OfflineBookStorageProperties(context, downloadPreferences)
    registry = CachingSessionRegistry()

    manager =
      ContentCachingManager(
        context = context,
        bookRepository = bookRepository,
        libraryRepository = libraryRepository,
        properties = properties,
        registry = registry,
        progress = ContentCachingProgress(),
        storageSpaceProvider = StorageSpaceProvider { Long.MAX_VALUE },
      )
    manager.retryDelay = {}
  }

  @AfterEach
  fun tearDown() {
    try {
      server.close()
    } catch (_: Exception) {
      // Best-effort server cleanup.
    }
    unmockkAll()
  }

  @Test
  fun `downloads all chapters into the hashed cache and records the book`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      server.enqueue(audio("bytes-f0"))
      server.enqueue(audio("bytes-f1"))
      server.enqueue(notFound())
      server.enqueue(libraries())
      server.enqueue(playlists())

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertTrue(states.any { it.status == CacheStatus.Caching })

      assertEquals("bytes-f0", properties.provideMediaCachePatch("book", "f0").readText())
      assertEquals("bytes-f1", properties.provideMediaCachePatch("book", "f1").readText())
      assertTrue(properties.provideBookCache("book").walkTopDown().none { it.name.endsWith(".tmp") })

      assertEquals("/api/items/book/file/f0", server.takeRequest().url.encodedPath)
      assertEquals("/api/items/book/file/f1", server.takeRequest().url.encodedPath)
      assertEquals("/api/items/book/cover", server.takeRequest().url.encodedPath)
      assertEquals("/api/libraries", server.takeRequest().url.encodedPath)
      assertEquals("/api/libraries/lib1/playlists", server.takeRequest().url.encodedPath)

      coVerify { bookRepository.cacheBook(book.copy(playlists = emptyList()), chapters, emptyList()) }
      coVerify { libraryRepository.cacheLibraries(listOf(Library("lib1", "Audio", LibraryType.LIBRARY))) }
    }

  @Test
  fun `serves already cached chapters without re-downloading them`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns
        book.copy(chapters = chapters.map { it.copy(available = it.id == "c0") })
      val alreadyThere = properties.provideMediaCachePatch("book", "f0")
      alreadyThere.parentFile?.mkdirs()
      alreadyThere.writeText("bytes-f0")
      server.enqueue(audio("bytes-f1"))
      server.enqueue(notFound())
      server.enqueue(libraries())
      server.enqueue(playlists())

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(4, server.requestCount)
      assertEquals("bytes-f0", alreadyThere.readText())
      assertEquals("bytes-f1", properties.provideMediaCachePatch("book", "f1").readText())
    }

  @Test
  fun `skips files that are already cached on disk`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      properties.provideMediaCachePatch("book", "f0").apply {
        parentFile?.mkdirs()
        writeText("already-cached")
      }
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/file/f0" -> audio("bytes-f0")
              "/api/items/book/file/f1" -> audio("bytes-f1")
              "/api/items/book/cover" -> notFound()
              "/api/libraries" -> libraries()
              "/api/libraries/lib1/playlists" -> playlists()
              else -> notFound()
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("already-cached", properties.provideMediaCachePatch("book", "f0").readText())
      assertEquals("bytes-f1", properties.provideMediaCachePatch("book", "f1").readText())
      assertEquals(
        listOf("/api/items/book/file/f1", "/api/items/book/cover", "/api/libraries", "/api/libraries/lib1/playlists"),
        List(server.requestCount) { server.takeRequest().url.encodedPath },
      )
    }

  @Test
  fun `reports an error instead of throwing when the cache directory cannot be created`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      properties.provideBookCache("book").apply {
        parentFile?.mkdirs()
        writeText("not a directory")
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Error, states.last().status)
      assertEquals(0, server.requestCount)
    }

  @Test
  fun `already cached chapters are recognised by id when the playing item is reordered`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns
        book.copy(chapters = chapters.map { it.copy(available = it.id == "c0") })
      val alreadyThere = properties.provideMediaCachePatch("book", "f0")
      alreadyThere.parentFile?.mkdirs()
      alreadyThere.writeText("bytes-f0")
      server.enqueue(audio("bytes-f1"))
      server.enqueue(notFound())
      server.enqueue(libraries())
      server.enqueue(playlists())

      val reordered =
        book.copy(
          chapters =
            listOf(
              chapters[1].copy(start = 0.0, end = 10.0),
              chapters[0].copy(start = 10.0, end = 20.0),
            ),
          files = book.files.reversed(),
        )

      val states = manager.cacheMediaItem(reordered, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(4, server.requestCount)
      assertEquals("bytes-f0", alreadyThere.readText())
      assertEquals("bytes-f1", properties.provideMediaCachePatch("book", "f1").readText())
    }

  @Test
  fun `a failed download keeps the chapters that were already on disk`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns
        book.copy(chapters = chapters.map { it.copy(available = it.id == "c0") })
      val alreadyThere = properties.provideMediaCachePatch("book", "f0")
      alreadyThere.parentFile?.mkdirs()
      alreadyThere.writeText("bytes-f0")
      repeat(4) { server.enqueue(MockResponse.Builder().code(500).build()) }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Error, states.last().status)
      assertEquals(4, server.requestCount)
      assertEquals("bytes-f0", alreadyThere.readText())
      assertFalse(properties.provideMediaCachePatch("book", "f1").exists())

      coVerify(exactly = 0) { bookRepository.cacheBook(any(), any(), match { dropped -> dropped.any { it.id == "c0" } }) }
    }

  @Test
  fun `reports an error and keeps no media when the download fails`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      repeat(4) { server.enqueue(MockResponse.Builder().code(500).build()) }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Error, states.last().status)
      assertEquals(4, server.requestCount)
      assertFalse(properties.provideMediaCachePatch("book", "f0").exists())
      assertTrue(properties.provideBookCache("book").walkTopDown().none { it.name.endsWith(".tmp") })
      coVerify(exactly = 0) { bookRepository.cacheBook(any(), any(), emptyList()) }
    }

  @Test
  fun `dropping a chapter removes its file from the disk and keeps the rest`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      server.enqueue(audio("bytes-f0"))
      server.enqueue(audio("bytes-f1"))
      server.enqueue(notFound())
      server.enqueue(libraries())
      server.enqueue(playlists())
      manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      manager.dropCache(book, chapters.last())

      assertEquals("bytes-f0", properties.provideMediaCachePatch("book", "f0").readText())
      assertFalse(properties.provideMediaCachePatch("book", "f1").exists())
      coVerify { bookRepository.cacheBook(book, emptyList(), listOf(chapters.last())) }
    }

  @Test
  fun `a fully cached book completes without requesting any file`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      book.files.forEach { file ->
        properties.provideMediaCachePatch("book", file.id).apply {
          parentFile?.mkdirs()
          writeText("cached")
        }
      }
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/cover" -> notFound()
              "/api/libraries" -> libraries()
              "/api/libraries/lib1/playlists" -> playlists()
              else -> notFound()
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(
        listOf("/api/items/book/cover", "/api/libraries", "/api/libraries/lib1/playlists"),
        List(server.requestCount) { server.takeRequest().url.encodedPath },
      )
    }

  @Test
  fun `resume progress counts the files that were already cached`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      properties.provideMediaCachePatch("book", "f0").apply {
        parentFile?.mkdirs()
        writeText("already-cached")
      }
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/file/f1" -> audio("bytes-f1")
              "/api/items/book/cover" -> notFound()
              "/api/libraries" -> libraries()
              "/api/libraries/lib1/playlists" -> playlists()
              else -> notFound()
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      val progressValues = states.filter { it.status == CacheStatus.Caching }.map { it.progress }
      // the resumed baseline must be published before the first byte
      assertEquals(0.5, progressValues.first { it > 0.0 }, 0.01)
      val lastProgress = progressValues.max()
      assertTrue(lastProgress > 0.5, "expected the cached file in the progress base, got $lastProgress")
    }

  @Test
  fun `stale temp files from a killed download are removed on the next run`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      val orphan =
        File.createTempFile(dest.name, ".tmp", dest.parentFile).apply {
          writeText("partial")
          setLastModified(System.currentTimeMillis() - 2L * 60L * 60L * 1000L)
        }
      val liveTemp = File.createTempFile(dest.name, ".tmp", dest.parentFile).apply { writeText("live") }
      assertTrue(orphan.exists())
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/file/f0" -> audio("bytes-f0")
              "/api/items/book/file/f1" -> audio("bytes-f1")
              "/api/items/book/cover" -> notFound()
              "/api/libraries" -> libraries()
              "/api/libraries/lib1/playlists" -> playlists()
              else -> notFound()
            }
        }

      manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertFalse(orphan.exists(), "orphan temp file must be cleaned on the next run: $orphan")
      assertTrue(liveTemp.exists(), "a fresh temp file may belong to a live download and must survive")
    }

  private fun singleFileBook(size: Long = 8): DetailedItem =
    book.copy(
      files = listOf(BookFile("f0", "f0.mp3", 10.0, size, "audio/mpeg")),
      chapters = listOf(PlayingChapter(true, null, 10.0, 0.0, 10.0, "Chapter", "c0")),
    )

  private fun audioDispatcher(
    rangeHeaders: MutableList<String?>,
    respond: (RecordedRequest) -> MockResponse,
  ) = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse =
      when (request.url.encodedPath) {
        "/api/items/book/file/f0" -> {
          rangeHeaders += request.headers["Range"]
          respond(request)
        }

        "/api/items/book/cover" -> {
          notFound()
        }

        "/api/libraries" -> {
          libraries()
        }

        "/api/libraries/lib1/playlists" -> {
          playlists()
        }

        else -> {
          notFound()
        }
      }
  }

  private fun pauseAfterBytes(
    content: String,
    threshold: Int,
    onThreshold: () -> Unit,
  ): MockResponseBody =
    object : MockResponseBody {
      private val bytes = content.encodeToByteArray()
      override val contentLength: Long = bytes.size.toLong()

      override fun writeTo(sink: BufferedSink) {
        val head = threshold.coerceIn(0, bytes.size)
        sink.write(bytes, 0, head)
        sink.flush()
        onThreshold()
        Thread.sleep(200)
        if (head < bytes.size) {
          val rest = Buffer().write(bytes, head, bytes.size - head)
          try {
            sink.write(rest, rest.size)
            sink.flush()
          } catch (_: Exception) {
          }
        }
      }
    }

  @Test
  fun `resumes a partial file with a Range header and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          MockResponse
            .Builder()
            .code(206)
            .addHeader("Content-Range", "bytes 4-7/8")
            .body("s-f0")
            .build()
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-"), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `mismatched Content-Range on 206 discards partial file and restarts from zero`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) { request ->
          when (request.headers["Range"]) {
            null -> {
              MockResponse
                .Builder()
                .code(200)
                .body("bytes-f0")
                .build()
            }

            else -> {
              MockResponse
                .Builder()
                .code(206)
                .addHeader("Content-Range", "bytes 0-7/8")
                .body("bytes-f0")
                .build()
            }
          }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-", null), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `server ignoring Range truncates the partial file and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          MockResponse
            .Builder()
            .code(200)
            .body("bytes-f0")
            .build()
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-"), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `416 deletes the partial file and retries once from zero`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) { request ->
          when (request.headers["Range"]) {
            null -> {
              MockResponse
                .Builder()
                .code(200)
                .body("bytes-f0")
                .build()
            }

            else -> {
              MockResponse
                .Builder()
                .code(416)
                .addHeader("Content-Range", "bytes */8")
                .build()
            }
          }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-", null), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `transient 500 is retried with backoff and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val rangeHeaders = mutableListOf<String?>()
      var failedOnce = false
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          when (failedOnce) {
            false -> {
              failedOnce = true
              MockResponse.Builder().code(500).build()
            }

            else -> {
              MockResponse
                .Builder()
                .code(200)
                .body("bytes-f0")
                .build()
            }
          }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(2, rangeHeaders.size)
    }

  @Test
  fun `permanent 404 fails without retrying`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          MockResponse.Builder().code(404).build()
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Error, states.last().status)
      assertEquals(1, rangeHeaders.size)
    }

  @Test
  fun `pausing keeps the partial file and emits Paused instead of Error`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          val body = pauseAfterBytes("bytes-f0", 4) { registry.requestPause("book") }
          MockResponse
            .Builder()
            .code(200)
            .body(body)
            .build()
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Paused, states.last().status)
      assertEquals(4L, partialFile(dest).length())
      assertFalse(dest.exists())
    }

  @Test
  fun `a book with unknown file sizes falls back to file-count progress`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book =
        book.copy(
          files =
            listOf(
              BookFile("f0", "f0.mp3", 5.0, 0, "audio/mpeg"),
              BookFile("f1", "f1.mp3", 5.0, 0, "audio/mpeg"),
            ),
          chapters = listOf(PlayingChapter(true, null, 10.0, 0.0, 10.0, "Chapter", "c0")),
        )
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/file/f0", "/api/items/book/file/f1" -> {
                MockResponse
                  .Builder()
                  .code(200)
                  .body("data")
                  .build()
              }

              "/api/items/book/cover" -> {
                notFound()
              }

              "/api/libraries" -> {
                libraries()
              }

              "/api/libraries/lib1/playlists" -> {
                playlists()
              }

              else -> {
                notFound()
              }
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertTrue(states.any { it.status == CacheStatus.Caching && it.progress == 0.5 })
    }

  @Test
  fun `401 refreshes access token once and retries to completion`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      every { session.getRefreshToken() } returns "refresh-token"
      every { loginResponseConverter.apply(any()) } returns
        UserAccount(
          token = null,
          accessToken = "fresh-access-token",
          refreshToken = "refresh-token",
          preferredLibraryId = "lib1",
          username = "user",
        )
      val book = singleFileBook(size = 8)
      var refreshed = false
      var fileAttempts = 0
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/auth/refresh" -> {
                refreshed = true
                MockResponse
                  .Builder()
                  .code(200)
                  .addHeader("Content-Type", "application/json")
                  .body("""{"user":{"id":"u1","username":"user","accessToken":"fresh-access-token","refreshToken":"refresh-token"}}""")
                  .build()
              }

              "/api/items/book/file/f0" -> {
                fileAttempts++
                if (!refreshed) {
                  MockResponse.Builder().code(401).build()
                } else {
                  MockResponse
                    .Builder()
                    .code(200)
                    .body("bytes-f0")
                    .build()
                }
              }

              "/api/items/book/cover" -> {
                notFound()
              }

              "/api/libraries" -> {
                libraries()
              }

              "/api/libraries/lib1/playlists" -> {
                playlists()
              }

              else -> {
                notFound()
              }
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertTrue(refreshed)
      assertEquals(2, fileAttempts)
    }

  @Test
  fun `windowed 206 sub-range is rejected instead of saving truncated file and restarts cleanly from zero`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) { request ->
          when (request.headers["Range"]) {
            "bytes=4-" -> {
              MockResponse
                .Builder()
                .code(206)
                .addHeader("Content-Range", "bytes 4-5/8")
                .body("s-")
                .build()
            }

            else -> {
              MockResponse
                .Builder()
                .code(200)
                .body("bytes-f0")
                .build()
            }
          }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(listOf("bytes=4-", null), rangeHeaders)
      assertEquals("bytes-f0", dest.readText())
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `resumes an uncompressed 44-byte RIFF WAVE PCM audiobook file across a mid-sample Range boundary intact`() =
    runBlocking {
      // Real-data provenance: real ABS collection includes uncompressed RIFF/WAVE (audio/wav) tracks (44-byte RIFF/fmt/data header + 16-bit LE PCM).
      coEvery { bookRepository.fetchBook("book") } returns null
      val pcmBytes = ByteArray(4_096) { index -> ((index * 37 + 13) and 0xFF).toByte() }
      val wavBytes = buildRiffWavePcm(pcmBytes)
      assertEquals(44 + pcmBytes.size, wavBytes.size)

      val wavBook =
        book.copy(
          files = listOf(BookFile("f0", "track01.wav", 12.0, wavBytes.size.toLong(), "audio/wav")),
          chapters = listOf(PlayingChapter(true, null, 12.0, 0.0, 12.0, "Track 1", "c0")),
        )
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      val splitOffset = 44 + 1_337 // Mid-sample odd byte boundary past the 44-byte RIFF/WAVE header.
      partialFile(dest).writeBytes(wavBytes.copyOfRange(0, splitOffset))

      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher =
        audioDispatcher(rangeHeaders) {
          val tail = wavBytes.copyOfRange(splitOffset, wavBytes.size)
          MockResponse
            .Builder()
            .code(206)
            .addHeader("Content-Type", "audio/wav")
            .addHeader("Content-Range", "bytes $splitOffset-${wavBytes.size - 1}/${wavBytes.size}")
            .body(Buffer().write(tail))
            .build()
        }

      val states = manager.cacheMediaItem(wavBook, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Completed, states.last().status)
      assertEquals(listOf("bytes=$splitOffset-"), rangeHeaders)
      assertFalse(partialFile(dest).exists())
      assertArrayEquals(wavBytes, dest.readBytes())
    }

  private fun buildRiffWavePcm(pcmData: ByteArray): ByteArray {
    val sampleRate = 44_100
    val channels = 2
    val bitsPerSample = 16
    val byteRate = sampleRate * channels * (bitsPerSample / 8)
    val blockAlign = channels * (bitsPerSample / 8)
    val buffer = ByteBuffer.allocate(44 + pcmData.size).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
    buffer.putInt(36 + pcmData.size)
    buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
    buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
    buffer.putInt(16)
    buffer.putShort(1) // PCM format = 1
    buffer.putShort(channels.toShort())
    buffer.putInt(sampleRate)
    buffer.putInt(byteRate)
    buffer.putShort(blockAlign.toShort())
    buffer.putShort(bitsPerSample.toShort())
    buffer.put("data".toByteArray(Charsets.US_ASCII))
    buffer.putInt(pcmData.size)
    buffer.put(pcmData)
    return buffer.array()
  }

  private fun audio(content: String) =
    MockResponse
      .Builder()
      .code(200)
      .body(content)
      .build()

  private fun notFound() = MockResponse.Builder().code(404).build()

  private fun libraries() =
    MockResponse
      .Builder()
      .code(200)
      .body("""{"libraries":[{"id":"lib1","name":"Audio","mediaType":"book","displayOrder":1}]}""")
      .addHeader("Content-Type", "application/json")
      .build()

  private fun playlists() =
    MockResponse
      .Builder()
      .code(200)
      .body("""{"results":[]}""")
      .addHeader("Content-Type", "application/json")
      .build()

  private fun stubUriParsing() {
    mockkStatic(Uri::class)

    every { Uri.parse(any()) } answers {
      val parts = mutableListOf(firstArg<String>().trimEnd('/'))

      val uri = mockk<Uri>()
      val builder = mockk<Uri.Builder>()
      every { uri.buildUpon() } returns builder
      every { builder.appendPath(any()) } answers {
        parts.add("/" + firstArg<String>())
        builder
      }
      every { builder.build() } answers {
        val built = mockk<Uri>()
        every { built.toString() } returns parts.joinToString("")
        built
      }

      uri
    }
  }
}
