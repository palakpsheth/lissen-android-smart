package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LocalFirstBookReconciler
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedFinishedMarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityDetailedConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityRecentConverter
import org.grakovne.lissen.content.cache.persistent.converter.MediaProgressEntityConverter
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.StoragePath
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalFirstRoomOutboxIntegrationTest {
  private lateinit var context: Context
  private lateinit var mediaDir: File
  private lateinit var database: LocalCacheStorage
  private lateinit var outboxGate: OutboxGate
  private lateinit var storageProperties: OfflineBookStorageProperties
  private lateinit var cachedBookRepository: CachedBookRepository
  private lateinit var pendingActionRepository: PendingActionRepository
  private lateinit var offlineSessionRepository: OfflineSessionRepository
  private lateinit var catalogRepository: CatalogRepository
  private lateinit var localCacheRepository: LocalCacheRepository
  private lateinit var reconciler: LocalFirstBookReconciler

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    mediaDir = File(context.cacheDir, "local-first-room-media-${UUID.randomUUID()}").apply { mkdirs() }
    database =
      Room
        .inMemoryDatabaseBuilder(context, LocalCacheStorage::class.java)
        .allowMainThreadQueries()
        .build()

    outboxGate = OutboxGate()

    val downloadPreferences = mockk<DownloadPreferences>(relaxed = true)
    every { downloadPreferences.getDownloadStoragePath() } returns StoragePath(mediaDir.absolutePath, "TestStorage")

    val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
    every { libraryPreferences.isForceCache() } returns false
    every { libraryPreferences.getHideCompleted() } returns false

    storageProperties = OfflineBookStorageProperties(context, downloadPreferences)
    val mediaProgressConverter = MediaProgressEntityConverter()
    val cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true)
    coEvery { cachedLibraryRepository.fetchLibraryType(any()) } returns LibraryType.LIBRARY

    cachedBookRepository =
      CachedBookRepository(
        bookDao = database.cachedBookDao(),
        properties = storageProperties,
        cachedBookEntityConverter = CachedBookEntityConverter(),
        cachedBookEntityDetailedConverter = CachedBookEntityDetailedConverter(mediaProgressConverter),
        cachedBookEntityRecentConverter = CachedBookEntityRecentConverter(),
        mediaProgressEntityConverter = mediaProgressConverter,
        cachedLibraryRepository = cachedLibraryRepository,
        preferences = libraryPreferences,
      )
    pendingActionRepository = PendingActionRepository(database.pendingActionDao(), outboxGate)
    offlineSessionRepository = OfflineSessionRepository(pendingActionRepository, outboxGate)
    catalogRepository =
      CatalogRepository(
        dao = database.catalogDao(),
        converter = CatalogBookEntityConverter(),
        cachedBookDao = database.cachedBookDao(),
        outboxGate = outboxGate,
        cachedFinishedMarkDao = database.cachedFinishedMarkDao(),
        database = database,
      )
    localCacheRepository =
      LocalCacheRepository(
        cachedBookRepository = cachedBookRepository,
        cachedLibraryRepository = cachedLibraryRepository,
        cachedBookmarkRepository = mockk<CachedBookmarkRepository>(relaxed = true),
        cachedFinishedMarkRepository = CachedFinishedMarkRepository(database.cachedFinishedMarkDao()),
        offlineSessionRepository = offlineSessionRepository,
        catalogRepository = catalogRepository,
        database = database,
        pendingActionDao = database.pendingActionDao(),
        pendingActionRepository = pendingActionRepository,
        outboxGate = outboxGate,
      )
    reconciler =
      LocalFirstBookReconciler(
        localCacheRepository = localCacheRepository,
        preferences = libraryPreferences,
        outboxGate = outboxGate,
        cachedBookRepository = cachedBookRepository,
        database = database,
        isOnline = { true },
      )
  }

  @After
  fun tearDown() {
    database.close()
    mediaDir.deleteRecursively()
  }

  @Test
  fun persistReconciledCachedBookPreservesLocalFileIdAndChapterlessChapterIdOnInoDrift() =
    runBlocking {
      val bookId = "book-chapterless-drift"
      val localFileId = "ino-old-1"
      val driftedFileId = "ino-new-1"

      val cachedBook =
        detailedBook(
          id = bookId,
          title = "Old Title",
          files = listOf(BookFile(id = localFileId, name = "nocturne.wav", duration = 300.0, mimeType = "audio/wav", size = 4096L)),
          chapters = listOf(chapter(id = localFileId, title = "Track 1", start = 0.0, end = 300.0)),
        )
      cachedBookRepository.cacheBook(
        book = cachedBook,
        fetchedChapters = cachedBook.chapters,
        droppedChapters = emptyList(),
      )
      createCachedMediaFile(bookId, localFileId)

      val remoteDrifted =
        detailedBook(
          id = bookId,
          title = "Updated Server Title",
          files = listOf(BookFile(id = driftedFileId, name = "nocturne.wav", duration = 300.0, mimeType = "audio/wav", size = 4096L)),
          chapters = listOf(chapter(id = driftedFileId, title = "Track 1", start = 0.0, end = 300.0)),
        )

      reconciler.persistReconciledCachedBook(remoteDrifted)

      val stored = database.cachedBookDao().fetchCachedBook(bookId)
      assertNotNull(stored)
      assertEquals("Updated Server Title", stored!!.detailedBook.title)
      assertEquals(listOf(localFileId), stored.files.map { it.bookFileId })
      assertEquals(listOf(localFileId), stored.chapters.map { it.bookChapterId })
      assertTrue(stored.chapters.all { it.isCached })
      assertTrue(database.cachedBookDao().isBookChapterCached(bookId, localFileId).first())
      assertNotNull(localCacheRepository.provideFileUri(bookId, localFileId))
    }

  @Test
  fun persistReconciledCachedBookDoesNotResurrectRowsAfterRemoveBookOrDropCache() =
    runBlocking {
      val removedBook =
        detailedBook(
          id = "book-removed",
          title = "Removed Book",
          files = listOf(BookFile(id = "f-rem", name = "rem.wav", duration = 120.0, mimeType = "audio/wav", size = 1024L)),
          chapters = listOf(chapter(id = "c-rem", title = "Ch 1", start = 0.0, end = 120.0)),
        )
      val droppedBook =
        detailedBook(
          id = "book-dropped",
          title = "Dropped Book",
          files = listOf(BookFile(id = "f-drop", name = "drop.wav", duration = 120.0, mimeType = "audio/wav", size = 1024L)),
          chapters = listOf(chapter(id = "c-drop", title = "Ch 1", start = 0.0, end = 120.0)),
        )

      cachedBookRepository.cacheBook(removedBook, removedBook.chapters, emptyList())
      cachedBookRepository.cacheBook(droppedBook, droppedBook.chapters, emptyList())

      cachedBookRepository.removeBook("book-removed")
      reconciler.persistReconciledCachedBook(removedBook.copy(title = "Should Not Resurrect"))
      assertNull(database.cachedBookDao().fetchCachedBook("book-removed"))

      cachedBookRepository.dropCache()
      reconciler.persistReconciledCachedBook(droppedBook.copy(title = "Should Not Resurrect Either"))
      assertNull(database.cachedBookDao().fetchCachedBook("book-dropped"))
    }

  @Test
  fun persistReconciledCachedBookLeavesNewerMediaProgressUntouched() =
    runBlocking {
      val bookId = "book-progress-guard"
      val initial =
        detailedBook(
          id = bookId,
          title = "Initial Title",
          files = listOf(BookFile(id = "f-1", name = "part.wav", duration = 300.0, mimeType = "audio/wav", size = 2048L)),
          chapters = listOf(chapter(id = "c-1", title = "Ch 1", start = 0.0, end = 300.0)),
        )
      cachedBookRepository.cacheBook(initial, initial.chapters, emptyList())
      createCachedMediaFile(bookId, "f-1")

      database.cachedBookDao().upsertMediaProgress(
        MediaProgressEntity(
          bookId = bookId,
          currentTime = 240.0,
          isFinished = false,
          lastUpdate = 5_000L,
          progressId = "mp-local",
        ),
      )

      val remote =
        initial.copy(
          title = "Refreshed Title",
          progress = MediaProgress(currentTime = 30.0, isFinished = false, lastUpdate = 2_000L),
        )
      reconciler.persistReconciledCachedBook(remote)

      val progress = database.cachedBookDao().fetchMediaProgress(bookId)
      assertNotNull(progress)
      assertEquals(240.0, progress!!.currentTime, 0.001)
      assertEquals(5_000L, progress.lastUpdate)
      assertEquals("mp-local", progress.progressId)
      assertEquals(
        "Refreshed Title",
        database
          .cachedBookDao()
          .fetchCachedBook(bookId)
          ?.detailedBook
          ?.title,
      )
    }

  @Test
  fun outboxPositionSyncSupersedesNonDeleteManualMarkCoexistsWithDeleteMarkUsesFreshCreatedAtAndIsClearedByOfflineSession() =
    runBlocking {
      val markedBook =
        detailedBook(
          id = "book-manual-mark",
          title = "Marked Book",
          files = listOf(BookFile(id = "f-m", name = "m.wav", duration = 300.0, mimeType = "audio/wav", size = 1024L)),
          chapters = listOf(chapter(id = "c-m", title = "Ch 1", start = 0.0, end = 300.0)),
        )
      val positionBook =
        detailedBook(
          id = "book-pos-sync",
          title = "Position Book",
          files = listOf(BookFile(id = "f-p", name = "p.wav", duration = 300.0, mimeType = "audio/wav", size = 1024L)),
          chapters = listOf(chapter(id = "c-p", title = "Ch 1", start = 0.0, end = 300.0)),
        )

      // 1a. Non-delete manual progress:<id> PATCH action is superseded by newer enqueuePositionSync.
      pendingActionRepository.enqueueProgressUpdates(
        listOf(ProgressUpdatePayload(libraryItemId = markedBook.id, isFinished = true)),
        now = 1_000L,
      )
      localCacheRepository.enqueuePositionSync(
        detailedItem = markedBook,
        progress = PlaybackProgress(currentChapterTime = 50.0, currentTotalTime = 50.0),
        now = 2_000L,
        notifyEnqueued = false,
      )
      assertNull(database.pendingActionDao().fetchById(PendingActionRepository.progressActionId(markedBook.id)))
      assertNotNull(database.pendingActionDao().fetchById(PendingActionRepository.positionActionId(markedBook.id)))
      assertTrue(localCacheRepository.hasPendingProgressAction(markedBook.id))

      // 1b. Delete manual progress:<id> (deleteProgressId != null) coexists ahead of position:<id>.
      pendingActionRepository.enqueueProgressUpdates(
        listOf(ProgressUpdatePayload(libraryItemId = markedBook.id, deleteProgressId = "mp-1")),
        now = 2_500L,
      )
      localCacheRepository.enqueuePositionSync(
        detailedItem = markedBook,
        progress = PlaybackProgress(currentChapterTime = 75.0, currentTotalTime = 75.0),
        now = 3_000L,
        notifyEnqueued = false,
      )
      val deleteRow = database.pendingActionDao().fetchById(PendingActionRepository.progressActionId(markedBook.id))
      val coexistingPosRow = database.pendingActionDao().fetchById(PendingActionRepository.positionActionId(markedBook.id))
      assertNotNull(deleteRow)
      assertEquals(2_500L, deleteRow!!.createdAt)
      assertNotNull(coexistingPosRow)
      assertTrue(coexistingPosRow!!.createdAt > deleteRow.createdAt)
      assertTrue(localCacheRepository.hasPendingProgressAction(markedBook.id))

      // 2. enqueuePositionSync writes position:<id> with fresh createdAt on subsequent overwrites.
      localCacheRepository.enqueuePositionSync(
        detailedItem = positionBook,
        progress = PlaybackProgress(currentChapterTime = 30.0, currentTotalTime = 30.0),
        now = 1_500L,
        notifyEnqueued = false,
      )
      val firstPosRow = database.pendingActionDao().fetchById(PendingActionRepository.positionActionId(positionBook.id))
      assertNotNull(firstPosRow)
      assertEquals(1_500L, firstPosRow!!.createdAt)
      assertTrue(localCacheRepository.hasPendingProgressAction(positionBook.id))
      assertFalse(localCacheRepository.hasPendingProgressAction("book-none"))

      localCacheRepository.enqueuePositionSync(
        detailedItem = positionBook,
        progress = PlaybackProgress(currentChapterTime = 90.0, currentTotalTime = 90.0),
        now = 4_000L,
        notifyEnqueued = false,
      )
      val updatedPosRow = database.pendingActionDao().fetchById(PendingActionRepository.positionActionId(positionBook.id))
      assertNotNull(updatedPosRow)
      assertEquals(4_000L, updatedPosRow!!.createdAt)
      assertTrue(updatedPosRow.updatedAt >= 4_000L)
      val decodedPayload = moshi.adapter(ProgressUpdatePayload::class.java).fromJson(updatedPosRow.payload)!!
      assertEquals(90.0, decodedPayload.currentTime!!, 0.001)
      assertEquals(300.0, decodedPayload.duration!!, 0.001)
      assertNull(decodedPayload.isFinished)

      // 3. recordOfflineSession atomically deletes stale position:<id> for the same book.
      val recorded =
        localCacheRepository.recordOfflineSession(
          sessionId = "sess-pos-1",
          detailedItem = positionBook,
          libraryType = LibraryType.LIBRARY,
          chapterIndex = 0,
          progress = PlaybackProgress(currentChapterTime = 120.0, currentTotalTime = 120.0),
          timeListened = 30.0,
          notifyEnqueued = false,
        )
      assertTrue(recorded)
      assertNull(database.pendingActionDao().fetchById(PendingActionRepository.positionActionId(positionBook.id)))
      assertNotNull(database.pendingActionDao().fetchById(PendingActionRepository.offlineSessionActionId("sess-pos-1")))
      assertFalse(localCacheRepository.hasPendingProgressAction(positionBook.id))
    }

  @Test
  fun catalogHasCatalogIsFalseAfterOpportunisticUpsertBooksAndTrueOnlyAfterReplaceCatalog() =
    runBlocking {
      assertFalse(catalogRepository.hasCatalog("lib-1"))
      assertNull(catalogRepository.lastSyncedAt("lib-1"))

      catalogRepository.upsertBooks(
        books = listOf(Book(id = "b-opp", subtitle = null, series = null, title = "Opportunistic", author = "Author")),
        libraryId = "lib-1",
        now = 1_000L,
      )
      assertFalse(catalogRepository.hasCatalog("lib-1"))
      assertNull(catalogRepository.lastSyncedAt("lib-1"))

      catalogRepository.replaceCatalog(
        libraryId = "lib-1",
        items = listOf(libraryItem(id = "b-full", title = "Synced Full Book")),
        collapsedSeriesItems = emptyList(),
        now = 2_500L,
      )
      assertTrue(catalogRepository.hasCatalog("lib-1"))
      assertEquals(2_500L, catalogRepository.lastSyncedAt("lib-1"))
    }

  @Test
  fun applyRemoteProgressWithFetchStartedAtPreservesNewerLocalMediaProgress() =
    runBlocking {
      catalogRepository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            libraryItem(id = "b-stale", title = "Stale Absent"),
            libraryItem(id = "b-local-newer", title = "Started During Fetch"),
            libraryItem(id = "b-remote-newer", title = "Updated On Other Device"),
            libraryItem(id = "b-local-ahead", title = "Ahead Locally"),
          ),
        collapsedSeriesItems = emptyList(),
        now = 1_000L,
      )

      database.cachedBookDao().upsertMediaProgress(
        listOf(
          MediaProgressEntity("b-stale", currentTime = 20.0, isFinished = false, lastUpdate = 1_000L),
          MediaProgressEntity("b-local-newer", currentTime = 115.0, isFinished = false, lastUpdate = 6_000L),
          MediaProgressEntity("b-remote-newer", currentTime = 40.0, isFinished = false, lastUpdate = 4_000L),
          MediaProgressEntity("b-local-ahead", currentTime = 200.0, isFinished = false, lastUpdate = 7_500L),
        ),
      )

      catalogRepository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b-remote-newer", currentTime = 85.0, progress = 0.28, isFinished = false, lastUpdate = 5_500L),
            BookProgress("b-local-ahead", currentTime = 90.0, progress = 0.30, isFinished = false, lastUpdate = 5_200L),
          ),
        pendingBookIds = emptySet(),
        fetchStartedAt = 5_000L,
      )

      assertNull(database.cachedBookDao().fetchMediaProgress("b-stale"))
      assertEquals(115.0, database.cachedBookDao().fetchMediaProgress("b-local-newer")!!.currentTime, 0.001)
      assertEquals(6_000L, database.cachedBookDao().fetchMediaProgress("b-local-newer")!!.lastUpdate)
      assertEquals(85.0, database.cachedBookDao().fetchMediaProgress("b-remote-newer")!!.currentTime, 0.001)
      assertEquals(200.0, database.cachedBookDao().fetchMediaProgress("b-local-ahead")!!.currentTime, 0.001)
    }

  @Test
  fun catalogFetchRecentBooksAndExactGenreAndNarratorFiltersRejectSubstrings() =
    runBlocking {
      catalogRepository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            libraryItem(
              id = "b-art",
              title = "Art History",
              narratorName = "Sam",
              genres = listOf("Art", "History"),
              duration = 200.0,
            ),
            libraryItem(
              id = "b-martial",
              title = "Dragon Kick",
              narratorName = "Samuel Jackson",
              genres = listOf("Martial Arts", "Action"),
              duration = 400.0,
            ),
            libraryItem(
              id = "b-co-narrator",
              title = "Co-Narrated Saga",
              narratorName = "Jane Doe, Sam",
              genres = listOf("Science Fiction"),
              duration = 300.0,
            ),
          ),
        collapsedSeriesItems = emptyList(),
        now = 1_000L,
      )

      assertEquals(listOf("b-art"), catalogRepository.fetchGenreBooks("lib-1", "Art").map { it.id })
      assertEquals(listOf("b-martial"), catalogRepository.fetchGenreBooks("lib-1", "Martial Arts").map { it.id })
      assertEquals(
        setOf("b-art", "b-co-narrator"),
        catalogRepository.fetchNarratorBooks("lib-1", "Sam").map { it.id }.toSet(),
      )
      assertEquals(
        listOf("b-martial"),
        catalogRepository.fetchNarratorBooks("lib-1", "Samuel Jackson").map { it.id },
      )

      database.cachedBookDao().upsertMediaProgress(
        listOf(
          MediaProgressEntity("b-art", currentTime = 100.0, isFinished = false, lastUpdate = 2_000L),
          MediaProgressEntity("b-martial", currentTime = 100.0, isFinished = false, lastUpdate = 5_000L),
          MediaProgressEntity("b-co-narrator", currentTime = 300.0, isFinished = true, lastUpdate = 9_000L),
        ),
      )

      val recent = catalogRepository.fetchRecentBooks("lib-1")
      assertEquals(listOf("b-martial", "b-art"), recent.map { it.id })
      assertEquals(listOf(25, 50), recent.map { it.listenedPercentage })
    }

  @Test
  fun markChaptersCachedUpdatesOnlyTargetBookAcrossOver999ChaptersAndReloadsInFetchBook() =
    runBlocking {
      val targetChapters =
        (1..1_005).map { idx ->
          chapter(id = "ch-%04d".format(idx), title = "Chapter $idx", start = (idx - 1) * 10.0, end = idx * 10.0)
        }
      val targetBook =
        detailedBook(
          id = "book-target",
          title = "Large Chapter Book",
          files = listOf(BookFile(id = "f-target", name = "target.m4b", duration = 10_050.0, size = 100_000L, mimeType = "audio/mp4")),
          chapters = targetChapters,
        )
      val otherChapters =
        listOf(
          chapter(id = "ch-0001", title = "Other 1", start = 0.0, end = 10.0),
          chapter(id = "ch-0002", title = "Other 2", start = 10.0, end = 20.0),
        )
      val otherBook =
        detailedBook(
          id = "book-other",
          title = "Other Book",
          files = listOf(BookFile(id = "f-other", name = "other.m4b", duration = 20.0, size = 1_000L, mimeType = "audio/mp4")),
          chapters = otherChapters,
        )

      cachedBookRepository.cacheBook(targetBook, fetchedChapters = listOf(targetChapters.first()), droppedChapters = emptyList())
      cachedBookRepository.cacheBook(otherBook, fetchedChapters = emptyList(), droppedChapters = emptyList())

      val idsToMark = (2..1_005).map { idx -> "ch-%04d".format(idx) }
      cachedBookRepository.markChaptersCached("book-target", idsToMark)

      assertEquals(1_005, cachedBookRepository.provideCachedChapterIds("book-target").first().size)
      assertTrue(cachedBookRepository.fetchBook("book-target")!!.chapters.all { it.available })
      assertTrue(cachedBookRepository.provideCachedChapterIds("book-other").first().isEmpty())
    }

  private fun createCachedMediaFile(
    bookId: String,
    fileId: String,
  ) {
    val file = storageProperties.provideMediaCachePatch(bookId, fileId)
    file.parentFile?.mkdirs()
    file.writeBytes(ByteArray(64) { 1 })
  }

  private fun detailedBook(
    id: String,
    title: String,
    files: List<BookFile>,
    chapters: List<PlayingChapter>,
    progress: MediaProgress? = null,
  ) = DetailedItem(
    id = id,
    title = title,
    subtitle = null,
    author = "Test Author",
    narrator = "Test Narrator",
    publisher = null,
    series = emptyList(),
    year = "2026",
    abstract = null,
    files = files,
    chapters = chapters,
    progress = progress,
    libraryId = "lib-1",
    libraryType = LibraryType.LIBRARY,
    localProvided = true,
    createdAt = 100L,
    updatedAt = 200L,
  )

  private fun chapter(
    id: String,
    title: String,
    start: Double,
    end: Double,
  ) = PlayingChapter(
    id = id,
    title = title,
    start = start,
    end = end,
    duration = end - start,
    available = true,
    podcastEpisodeState = null,
  )

  private fun libraryItem(
    id: String,
    title: String,
    narratorName: String = "Narrator",
    genres: List<String> = listOf("Fiction"),
    duration: Double = 300.0,
  ) = LibraryItem(
    id = id,
    libraryId = "lib-1",
    media =
      Media(
        numChapters = 1,
        metadata =
          LibraryMetadata(
            title = title,
            subtitle = null,
            seriesName = null,
            authorName = "Author",
            narratorName = narratorName,
            genres = genres,
          ),
        duration = duration,
      ),
    collapsedSeries = null,
  )
}
