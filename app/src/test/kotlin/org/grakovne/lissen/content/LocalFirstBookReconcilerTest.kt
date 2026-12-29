package org.grakovne.lissen.content

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.cache.common.ensureSrgb
import org.grakovne.lissen.content.cache.common.withBlur
import org.grakovne.lissen.content.cache.persistent.CachingSessionRegistry
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.ContentCachingProgress
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.OfflineBookStorageProperties
import org.grakovne.lissen.content.cache.persistent.StorageSpaceProvider
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.BookAuthor
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LocalFirstBookReconcilerTest {
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val preferences = mockk<LibraryPreferences>(relaxed = true)
  private val cachedBookRepository = mockk<CachedBookRepository>(relaxed = true)
  private val database = mockk<LocalCacheStorage>(relaxed = true)
  private val outboxGate = OutboxGate()
  private var online = true

  private lateinit var reconciler: LocalFirstBookReconciler

  @BeforeEach
  fun setUp() {
    online = true
    every { preferences.isForceCache() } returns false
    coEvery { localCacheRepository.fetchPlayingItemProgress(any()) } returns null
    coEvery { localCacheRepository.isFinishedMarkDropPending(any()) } returns false
    mockkStatic("androidx.room.RoomDatabaseKt")
    mockkStatic(File::withBlur, File::ensureSrgb)
    every { any<File>().withBlur(any()) } answers { firstArg() }
    every { any<File>().ensureSrgb() } answers { firstArg() }
    val txSlot = slot<suspend () -> Any?>()
    coEvery { database.withTransaction(capture(txSlot)) } coAnswers { txSlot.captured.invoke() }

    reconciler =
      LocalFirstBookReconciler(
        localCacheRepository = localCacheRepository,
        preferences = preferences,
        outboxGate = outboxGate,
        cachedBookRepository = cachedBookRepository,
        database = database,
        isOnline = { online },
      )
  }

  @AfterEach
  fun tearDown() {
    unmockkStatic(File::withBlur, File::ensureSrgb)
    unmockkStatic("androidx.room.RoomDatabaseKt")
  }

  @Test
  fun `full download returns localProvided true with all chapters available even when online`() =
    runBlocking {
      val cached =
        makeBook(
          files = listOf(bookFile("f0", 30.0), bookFile("f1", 30.0)),
          chapters = listOf(chapter("c0", 0.0, 30.0), chapter("c1", 30.0, 60.0)),
          localProvided = true,
        )
      coEvery { localCacheRepository.fetchBook("book-1") } returns cached
      every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
      every { localCacheRepository.provideFileUri("book-1", "f1") } returns mockk(relaxed = true)

      val prepared = reconciler.fetchCachedBookPrepared("book-1")

      assertNotNull(prepared)
      assertTrue(prepared!!.localProvided)
      assertEquals(listOf(true, true), prepared.chapters.map { it.available })
    }

  @Test
  fun `partial download when online and not force cache marks localProvided false and keeps undownloaded chapters streamable`() =
    runBlocking {
      val cached =
        makeBook(
          files = listOf(bookFile("f0", 30.0), bookFile("f1", 30.0)),
          chapters = listOf(chapter("c0", 0.0, 30.0), chapter("c1", 30.0, 60.0, available = false)),
          localProvided = true,
          progress = MediaProgress(currentTime = 45.0, isFinished = false, lastUpdate = 10L),
        )
      coEvery { localCacheRepository.fetchBook("book-1") } returns cached
      every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
      every { localCacheRepository.provideFileUri("book-1", "f1") } returns null

      val prepared = reconciler.fetchCachedBookPrepared("book-1", forceCache = false)

      assertNotNull(prepared)
      assertFalse(prepared!!.localProvided)
      assertEquals(listOf(true, true), prepared.chapters.map { it.available })
      assertEquals(45.0, prepared.progress?.currentTime)
    }

  @Test
  fun `partial download when offline or force cache keeps localProvided true and redirects progress to downloaded chapter`() =
    runBlocking {
      val cached =
        makeBook(
          files = listOf(bookFile("f0", 30.0), bookFile("f1", 30.0)),
          chapters = listOf(chapter("c0", 0.0, 30.0), chapter("c1", 30.0, 60.0)),
          localProvided = true,
          progress = MediaProgress(currentTime = 45.0, isFinished = false, lastUpdate = 10L),
        )
      coEvery { localCacheRepository.fetchBook("book-1") } returns cached
      every { localCacheRepository.provideFileUri("book-1", "f0") } returns mockk(relaxed = true)
      every { localCacheRepository.provideFileUri("book-1", "f1") } returns null

      online = false
      val offlinePrepared = reconciler.fetchCachedBookPrepared("book-1", forceCache = false)
      assertNotNull(offlinePrepared)
      assertTrue(offlinePrepared!!.localProvided)
      assertEquals(listOf(true, false), offlinePrepared.chapters.map { it.available })
      assertNull(offlinePrepared.progress)

      online = true
      val forceCachePrepared = reconciler.fetchCachedBookPrepared("book-1", forceCache = true)
      assertNotNull(forceCachePrepared)
      assertTrue(forceCachePrepared!!.localProvided)
      assertEquals(listOf(true, false), forceCachePrepared.chapters.map { it.available })
      assertNull(forceCachePrepared.progress)
    }

  @Test
  fun `reconcileServerBookFiles remaps drifted file and chapter-less ids when local files exist on disk`() =
    runBlocking {
      val cached =
        makeBook(
          files = listOf(bookFile("old-ino-1", 120.0, size = 1024L)),
          chapters = listOf(chapter("old-ino-1", 0.0, 120.0)),
          localProvided = true,
        )
      val remote =
        makeBook(
          files = listOf(bookFile("new-ino-1", 120.0, size = 1024L)),
          chapters = listOf(chapter("new-ino-1", 0.0, 120.0)),
          localProvided = false,
        )
      coEvery { localCacheRepository.fetchBook("book-1") } returns cached
      every { localCacheRepository.provideFileUri("book-1", "old-ino-1") } returns mockk(relaxed = true)
      every { localCacheRepository.provideFileUri("book-1", "new-ino-1") } returns null

      val reconciled = reconciler.reconcileServerBookFiles(remote)

      assertEquals(listOf("old-ino-1"), reconciled.files.map { it.id })
      assertEquals(listOf("old-ino-1"), reconciled.chapters.map { it.id })
    }

  @Test
  fun `persistReconciledCachedBook updates metadata with null progress inside transaction and never resurrects deleted books`() =
    runBlocking {
      val cached =
        makeBook(
          files = listOf(bookFile("local-ino", 60.0, size = 500L)),
          chapters = listOf(chapter("c0", 0.0, 60.0)),
          localProvided = true,
        )
      val remote =
        makeBook(
          title = "Updated Title",
          files = listOf(bookFile("drifted-ino", 60.0, size = 500L)),
          chapters = listOf(chapter("c0", 0.0, 60.0)),
          progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 999L),
        )

      // 1. Deleted or non-downloaded book (fetchBook == null) bails without upserting
      coEvery { localCacheRepository.fetchBook("book-1") } returns null
      reconciler.persistReconciledCachedBook(remote)
      coVerify(exactly = 0) { cachedBookRepository.cacheBook(any(), any(), any()) }

      // 2. Generation mismatch bails without running transaction or upserting
      coEvery { localCacheRepository.fetchBook("book-1") } returns cached
      val staleGen = outboxGate.generation()
      outboxGate.nextGeneration()
      reconciler.persistReconciledCachedBook(remote, expectedGeneration = staleGen)
      coVerify(exactly = 0) { cachedBookRepository.cacheBook(any(), any(), any()) }

      // 3. Cached book reconciles file IDs inside dbMutex + Room transaction and clears progress = null
      var lockedInsideCacheBook = false
      every { localCacheRepository.provideFileUri("book-1", "local-ino") } returns mockk(relaxed = true)
      every { localCacheRepository.provideFileUri("book-1", "drifted-ino") } returns null
      val persistedBookSlot = slot<DetailedItem>()
      coEvery { cachedBookRepository.cacheBook(capture(persistedBookSlot), emptyList(), emptyList()) } coAnswers {
        lockedInsideCacheBook = outboxGate.dbMutex.isLocked
      }

      reconciler.persistReconciledCachedBook(remote)

      assertTrue(lockedInsideCacheBook)
      assertEquals("Updated Title", persistedBookSlot.captured.title)
      assertEquals(listOf("local-ino"), persistedBookSlot.captured.files.map { it.id })
      assertNull(persistedBookSlot.captured.progress)
    }

  @Test
  fun `ContentCachingManager reconciles drifted file ids on incremental chapter download and caches author image by id and name`(
    @TempDir dir: File,
  ) = runBlocking {
    val context = mockk<Context>(relaxed = true)
    val bookRepo = mockk<CachedBookRepository>(relaxed = true)
    val libRepo = mockk<CachedLibraryRepository>(relaxed = true)
    val properties = mockk<OfflineBookStorageProperties>(relaxed = true)
    val channel = mockk<MediaChannel>(relaxed = true)

    val existingF0 = File(dir, "old-f0.mp3").apply { writeText("existing-chapter-0") }
    val newF1 = File(dir, "new-f1.mp3")
    val coverDest = File(dir, "cover.img")
    val authorByNameDest = File(dir, "authors/name_Frank_Herbert.img")
    val authorByIdDest = File(dir, "authors/id_aut-uuid-1.img")
    val fetchedAuthorTemp = File(dir, "fetched_author.img").apply { writeText("portrait-bytes") }

    every { properties.provideMediaCachePatch("book-1", "old-f0") } returns existingF0
    every { properties.provideMediaCachePatch("book-1", "drifted-f0") } returns File(dir, "drifted-f0.mp3")
    every { properties.provideMediaCachePatch("book-1", "new-f1") } returns newF1
    every { properties.provideBookCoverPath("book-1") } returns coverDest
    every { properties.provideAuthorImagePath("Frank Herbert") } returns authorByNameDest
    every { properties.provideAuthorImagePath("aut-uuid-1") } returns authorByIdDest

    val previouslyCached =
      makeBook(
        files = listOf(bookFile("old-f0", 30.0, size = 18L), bookFile("old-f1", 30.0, size = 14L)),
        chapters = listOf(chapter("c0", 0.0, 30.0, available = true), chapter("c1", 30.0, 60.0, available = false)),
        localProvided = true,
      )
    val driftedIncoming =
      makeBook(
        files = listOf(bookFile("drifted-f0", 30.0, size = 18L), bookFile("new-f1", 30.0, size = 14L)),
        chapters = listOf(chapter("c0", 0.0, 30.0, available = true), chapter("c1", 30.0, 60.0, available = true)),
        authors = listOf(BookAuthor(id = "aut-uuid-1", name = "Frank Herbert")),
      )
    coEvery { bookRepo.fetchBook("book-1") } returns previouslyCached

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
            .body("new-chapter-01".toResponseBody("audio/mpeg".toMediaType()))
            .build()
        }.build()
    coEvery { channel.provideDownloadClient() } returns client
    val uriF1 = mockk<Uri>()
    every { uriF1.toString() } returns "https://abs.example/api/items/book-1/file/new-f1"
    every { channel.provideFileUri("book-1", "new-f1") } returns uriF1
    coEvery { channel.fetchBookCover("book-1", any()) } returns OperationResult.Error(OperationError.NotFoundError)
    coEvery { channel.fetchAuthorCover("aut-uuid-1") } returns OperationResult.Success(fetchedAuthorTemp)
    coEvery { channel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)

    val manager =
      ContentCachingManager(
        context = context,
        bookRepository = bookRepo,
        libraryRepository = libRepo,
        properties = properties,
        registry = CachingSessionRegistry(),
        progress = ContentCachingProgress(),
        storageSpaceProvider = StorageSpaceProvider { Long.MAX_VALUE },
      )

    val states = manager.cacheMediaItem(driftedIncoming, CurrentItemDownloadOption, channel, 40.0).toList()

    assertEquals(CacheStatus.Completed, states.last().status)
    val savedBookSlot = slot<DetailedItem>()
    coVerify(exactly = 1) { bookRepo.cacheBook(capture(savedBookSlot), any(), emptyList()) }
    assertEquals(listOf("old-f0", "new-f1"), savedBookSlot.captured.files.map { it.id })
    assertTrue(authorByNameDest.exists(), "Author portrait must be saved under author.name")
    assertTrue(authorByIdDest.exists(), "Author portrait must also be saved under author.id")
  }

  private fun bookFile(
    id: String,
    duration: Double,
    size: Long = 100L,
  ) = BookFile(
    id = id,
    name = "$id.mp3",
    duration = duration,
    size = size,
    mimeType = "audio/mpeg",
  )

  private fun chapter(
    id: String,
    start: Double,
    end: Double,
    available: Boolean = true,
  ) = PlayingChapter(
    available = available,
    podcastEpisodeState = null,
    duration = end - start,
    start = start,
    end = end,
    title = id,
    id = id,
  )

  private fun makeBook(
    id: String = "book-1",
    title: String = "Test Book",
    files: List<BookFile>,
    chapters: List<PlayingChapter>,
    localProvided: Boolean = false,
    progress: MediaProgress? = null,
    authors: List<BookAuthor> = emptyList(),
  ) = DetailedItem(
    id = id,
    title = title,
    subtitle = null,
    author = "Author",
    authors = authors,
    narrator = null,
    publisher = null,
    series = emptyList(),
    year = null,
    abstract = null,
    files = files,
    chapters = chapters,
    progress = progress,
    libraryId = "lib-1",
    libraryType = LibraryType.LIBRARY,
    localProvided = localProvided,
    createdAt = 0L,
    updatedAt = 0L,
  )
}
