package org.grakovne.lissen.content.cache.persistent.api

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.common.parseSeriesLabels
import org.grakovne.lissen.content.cache.persistent.CatalogBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.OfflineBookStorageProperties
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityDetailedConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityRecentConverter
import org.grakovne.lissen.content.cache.persistent.converter.MediaProgressEntityConverter
import org.grakovne.lissen.content.cache.persistent.entity.BookEntity
import org.grakovne.lissen.content.cache.persistent.entity.BookSeriesDto
import org.grakovne.lissen.content.cache.persistent.entity.CachedBookmarkEntity
import org.grakovne.lissen.content.cache.persistent.entity.CachedFinishedMarkEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogRepositoryTest {
  private lateinit var database: LocalCacheStorage
  private lateinit var repository: CatalogRepository
  private lateinit var converter: CatalogBookEntityConverter

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    database =
      Room
        .inMemoryDatabaseBuilder(context, LocalCacheStorage::class.java)
        .allowMainThreadQueries()
        .build()
    converter = CatalogBookEntityConverter()
    repository =
      CatalogRepository(
        dao = database.catalogDao(),
        converter = converter,
        cachedBookDao = database.cachedBookDao(),
        outboxGate = OutboxGate(),
        cachedFinishedMarkDao = database.cachedFinishedMarkDao(),
        database = database,
      )
  }

  @After
  fun tearDown() = database.close()

  private fun item(
    id: String,
    title: String,
    seriesName: String? = null,
    authorName: String? = "Author",
    narratorName: String? = "Narrator",
    genres: List<String>? = listOf("Sci-Fi"),
    collapsed: CollapsedSeries? = null,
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
            seriesName = seriesName,
            authorName = authorName,
            narratorName = narratorName,
            genres = genres,
          ),
        duration = 100.0,
      ),
    collapsedSeries = collapsed,
  )

  private fun catalogBook(
    id: String,
    libraryId: String,
    seriesId: String?,
    seriesName: String?,
  ): CatalogBookEntity {
    val dtos = parseSeriesLabels(seriesName).map { BookSeriesDto(title = it.name, sequence = it.sequence, id = null) }
    return CatalogBookEntity(
      id = id,
      title = "Title $id",
      subtitle = null,
      author = "Author",
      duration = 100.0,
      libraryId = libraryId,
      seriesJson = converter.encodeSeriesDtos(dtos),
      seriesNames = seriesName,
      seriesId = seriesId,
      genresJson = "[]",
    )
  }

  @Test
  fun replaceCatalogStoresSeriesAndResolvesBookSeriesId() =
    runBlocking {
      val collapsed = item("b1", "Dune", collapsed = CollapsedSeries("ser-1", "Dune", 2, listOf("b1", "b2")))

      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("b1", "Dune", "Dune #1"),
            item("b2", "Dune Messiah", "Dune #2"),
            item("b3", "Standalone"),
          ),
        collapsedSeriesItems = listOf(collapsed),
        now = 1L,
      )

      val books = repository.fetchSeriesBooks("ser-1")
      assertEquals(setOf("b1", "b2"), books.map { it.id }.toSet())
      assertEquals(2, repository.fetchSeries("ser-1")?.bookCount)
    }

  @Test
  fun replaceCatalogPreservesMultiSeriesBookInBothSeriesWithDistinctSequences() =
    runBlocking {
      // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — Night Fall (aaf3c755-4065-42ea-8538-32c7e97754c4)
      // belongs to Secret Histories (Eddie Drood) #12 and Nightside #13 in collapsedSeries.libraryItemIds.
      val collapsedSh =
        item("sh11", "Drood 11", collapsed = CollapsedSeries("ser-sh", "Secret Histories (Eddie Drood)", 3, listOf("sh11", "nf", "sh13")))
      val collapsedNs =
        item("ns12", "Nightside 12", collapsed = CollapsedSeries("ser-ns", "Nightside", 3, listOf("ns12", "nf", "ns14")))

      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("sh11", "Drood 11", "Secret Histories (Eddie Drood) #11"),
            item("sh13", "Drood 13", "Secret Histories (Eddie Drood) #13"),
            item("ns12", "Nightside 12", "Nightside #12"),
            item("ns14", "Nightside 14", "Nightside #14"),
            item("nf", "Night Fall", "Secret Histories (Eddie Drood) #12, Nightside #13"),
          ),
        collapsedSeriesItems = listOf(collapsedSh, collapsedNs),
        now = 10L,
      )

      assertEquals(listOf("sh11", "nf", "sh13"), repository.fetchSeriesBooks("ser-sh").map { it.id })
      assertEquals(listOf("ns12", "nf", "ns14"), repository.fetchSeriesBooks("ser-ns").map { it.id })
    }

  @Test
  fun seriesGroupingIncludesStandaloneBooks() =
    runBlocking {
      val collapsed = item("b1", "Dune", collapsed = CollapsedSeries("ser-1", "Dune", 1, listOf("b1")))
      repository.replaceCatalog(
        libraryId = "lib-1",
        items = listOf(item("b1", "Dune", "Dune #1"), item("b9", "Standalone")),
        collapsedSeriesItems = listOf(collapsed),
        now = 1L,
      )

      val page =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration.default,
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )

      assertEquals(2, page.items.size)
      assertEquals(1, page.items.count { it is LibraryEntry.SeriesEntry })
      assertEquals(1, page.items.count { it is LibraryEntry.BookEntry })
    }

  @Test
  fun noneGroupingHonorsOrderingAndHideCompleted() =
    runBlocking {
      repository.replaceCatalog(
        libraryId = "lib-1",
        items = listOf(item("b1", "Alpha"), item("b2", "Beta"), item("b3", "Gamma")),
        collapsedSeriesItems = emptyList(),
        now = 1L,
      )
      database.cachedBookDao().upsertMediaProgress(MediaProgressEntity("b2", 100.0, isFinished = true, lastUpdate = 10L))

      val descending =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.NONE,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
          hideCompleted = true,
          page = 0,
          pageSize = 20,
        )

      assertEquals(2, descending.totalItems)
      assertEquals(listOf("b3", "b1"), descending.items.map { (it as LibraryEntry.BookEntry).book.id })
    }

  @Test
  fun searchAndNameGroupingsReadFromCatalog() =
    runBlocking {
      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("b1", "Dune", "Dune #1", authorName = "Frank Herbert", narratorName = "Scott Brick", genres = listOf("Sci-Fi")),
            item("b2", "The Martian", null, authorName = "Andy Weir", narratorName = "R.C. Bray", genres = listOf("Sci-Fi", "Thriller")),
          ),
        collapsedSeriesItems = emptyList(),
        now = 1L,
      )

      assertEquals(listOf("b1"), repository.searchBooks("lib-1", "herbert", 10).map { it.id })

      val genres =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.GENRE,
          ordering = LibraryOrderingConfiguration.default,
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf(
          LibraryEntry.GenreEntry("Sci-Fi", "Sci-Fi", 2),
          LibraryEntry.GenreEntry("Thriller", "Thriller", 1),
        ),
        genres.items,
      )
    }

  @Test
  fun fetchSeriesInProgressChoosesTheCurrentBookAndNextUnreadBook() =
    runBlocking {
      val dao = database.catalogDao()
      dao.upsertSeries(
        listOf(
          CatalogSeriesEntity("s1", "lib-1", "Saga One", "Author", 3, """["b1","b2","b3"]""", null, 0L, 0L),
          CatalogSeriesEntity("s2", "lib-1", "Saga Two", "Author", 2, """["b4","b5"]""", null, 0L, 0L),
          CatalogSeriesEntity("s3", "lib-1", "Finished Saga", "Author", 1, """["b6"]""", null, 0L, 0L),
          CatalogSeriesEntity("s4", "lib-1", "Untouched Saga", "Author", 1, """["b7"]""", null, 0L, 0L),
        ),
      )
      dao.upsertBooks(
        listOf(
          catalogBook("b1", "lib-1", "s1", "Saga One #1"),
          catalogBook("b2", "lib-1", "s1", "Saga One #2"),
          catalogBook("b3", "lib-1", "s1", "Saga One #3"),
          catalogBook("b4", "lib-1", "s2", "Saga Two #1"),
          catalogBook("b5", "lib-1", "s2", "Saga Two #2"),
          catalogBook("b6", "lib-1", "s3", "Finished Saga #1"),
          catalogBook("b7", "lib-1", "s4", "Untouched Saga #1"),
        ),
      )
      database.cachedBookDao().upsertMediaProgress(
        listOf(
          MediaProgressEntity("b1", 100.0, true, 1000L),
          MediaProgressEntity("b2", 50.0, false, 2000L),
          MediaProgressEntity("b4", 100.0, true, 500L),
          MediaProgressEntity("b6", 100.0, true, 9000L),
        ),
      )

      val result = repository.fetchSeriesInProgress("lib-1")

      assertEquals(2, result.size)
      assertEquals(SeriesInProgressKind.CURRENT, result[0].kind)
      assertEquals("b2", result[0].book.id)
      assertEquals(50, result[0].book.listenedPercentage)
      assertEquals(SeriesInProgressKind.NEXT, result[1].kind)
      assertEquals("b5", result[1].book.id)
      assertNull(result[1].book.listenedPercentage)
    }

  @Test
  fun applyRemoteProgressRespectsPendingAndNewerLocalRows() =
    runBlocking {
      database.cachedBookDao().upsertMediaProgress(
        listOf(
          MediaProgressEntity("b1", 50.0, false, 2000L),
          MediaProgressEntity("b2", 10.0, false, 500L),
        ),
      )

      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b1", 20.0, 0.2, false, 1000L),
            BookProgress("b2", 80.0, 0.8, false, 1500L),
            BookProgress("b3", 100.0, 1.0, true, 3000L),
          ),
        pendingBookIds = setOf("b3"),
      )

      assertEquals(50.0, database.cachedBookDao().fetchMediaProgress("b1")?.currentTime)
      assertEquals(80.0, database.cachedBookDao().fetchMediaProgress("b2")?.currentTime)
      assertNull(database.cachedBookDao().fetchMediaProgress("b3"))
    }

  @Test
  fun applyRemoteProgressReconcilesAbsentRowsAndProtectsPendingProgressAndOfflineSessions() =
    runBlocking {
      val catalogDao = database.catalogDao()
      val cachedDao = database.cachedBookDao()
      val pendingRepo = PendingActionRepository(database.pendingActionDao())

      catalogDao.upsertBooks(
        listOf(
          catalogBook("b1", "lib-1", null, null),
          catalogBook("b2", "lib-1", null, null),
          catalogBook("b-pending-mark", "lib-1", null, null),
          catalogBook("b-other-lib", "lib-2", null, null),
        ),
      )
      cachedDao.upsertBook(
        BookEntity(
          id = "b-offline-dl",
          title = "Offline Downloaded",
          subtitle = null,
          author = null,
          narrator = null,
          year = null,
          abstract = null,
          publisher = null,
          duration = 100,
          libraryId = "lib-1",
          seriesJson = null,
          seriesNames = null,
          seriesId = null,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )
      cachedDao.upsertBook(
        BookEntity(
          id = "b-stale-dl",
          title = "Stale Downloaded",
          subtitle = null,
          author = null,
          narrator = null,
          year = null,
          abstract = null,
          publisher = null,
          duration = 100,
          libraryId = "lib-1",
          seriesJson = null,
          seriesNames = null,
          seriesId = null,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )

      cachedDao.upsertMediaProgress(
        listOf(
          MediaProgressEntity("b1", 30.0, false, 100L),
          MediaProgressEntity("b2", 100.0, true, 200L),
          MediaProgressEntity("b-stale-dl", 50.0, false, 300L),
          MediaProgressEntity("b-pending-mark", 0.0, true, 400L),
          MediaProgressEntity("b-offline-dl", 75.0, false, 500L),
          MediaProgressEntity("b-other-lib", 20.0, false, 600L),
        ),
      )

      pendingRepo.enqueueProgressUpdates(
        listOf(ProgressUpdatePayload("b-pending-mark", isFinished = true)),
        now = 1_000L,
      )
      pendingRepo.enqueueOfflineSession(
        OfflineSession(
          id = "sess-dl",
          libraryItemId = "b-offline-dl",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Offline Downloaded",
          displayAuthor = null,
          duration = 100.0,
          startTime = 0.0,
          currentTime = 75.0,
          timeListening = 75.0,
          startedAt = 900L,
          updatedAt = 1_000L,
        ),
        now = 1_000L,
      )

      val protectedIds = pendingRepo.pendingBookIds()
      assertEquals(setOf("b-pending-mark", "b-offline-dl"), protectedIds)

      // Partial snapshot: keeps b1 (updated), deletes absent b2 & b-stale-dl, preserves protected & other-library rows
      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress = listOf(BookProgress("b1", 40.0, 0.4, false, 1_500L, progressId = "mp-1")),
        pendingBookIds = protectedIds,
      )

      assertEquals(40.0, cachedDao.fetchMediaProgress("b1")?.currentTime)
      assertNull(cachedDao.fetchMediaProgress("b2"))
      assertNull(cachedDao.fetchMediaProgress("b-stale-dl"))
      assertEquals(true, cachedDao.fetchMediaProgress("b-pending-mark")?.isFinished)
      assertEquals(75.0, cachedDao.fetchMediaProgress("b-offline-dl")?.currentTime)
      assertEquals(20.0, cachedDao.fetchMediaProgress("b-other-lib")?.currentTime)

      // Empty snapshot: clears b1 too while still preserving protected & other-library rows
      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress = emptyList(),
        pendingBookIds = protectedIds,
      )

      assertNull(cachedDao.fetchMediaProgress("b1"))
      assertEquals(true, cachedDao.fetchMediaProgress("b-pending-mark")?.isFinished)
      assertEquals(75.0, cachedDao.fetchMediaProgress("b-offline-dl")?.currentTime)
      assertEquals(20.0, cachedDao.fetchMediaProgress("b-other-lib")?.currentTime)
    }

  @Test
  fun dropCachePreservesProgressForCatalogBooksAndDeletesNonCatalogProgress() =
    runBlocking {
      val cachedDao = database.cachedBookDao()
      database.catalogDao().upsertBook(catalogBook("in-cat", "lib-1", null, null))
      cachedDao.upsertBook(
        BookEntity(
          id = "in-cat",
          title = "In Cat",
          subtitle = null,
          author = null,
          narrator = null,
          year = null,
          abstract = null,
          publisher = null,
          duration = 100,
          libraryId = "lib-1",
          seriesJson = null,
          seriesNames = null,
          seriesId = null,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )
      cachedDao.upsertBook(
        BookEntity(
          id = "only-dl",
          title = "Only Downloaded",
          subtitle = null,
          author = null,
          narrator = null,
          year = null,
          abstract = null,
          publisher = null,
          duration = 100,
          libraryId = "lib-1",
          seriesJson = null,
          seriesNames = null,
          seriesId = null,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )
      cachedDao.upsertMediaProgress(
        listOf(
          MediaProgressEntity("in-cat", 30.0, false, 100L),
          MediaProgressEntity("only-dl", 40.0, false, 200L),
        ),
      )

      assertTrue(cachedDao.isInCatalog("in-cat"))
      cachedDao.dropCache()

      assertNotNull(cachedDao.fetchMediaProgress("in-cat"))
      assertNull(cachedDao.fetchMediaProgress("only-dl"))
    }

  @Test
  fun applyProgressMarkAtomicallyPersistsProgressOutboxAndRemovesStaleOfflineSessions() =
    runBlocking {
      val outboxGate = OutboxGate()
      val cachedBookRepository =
        CachedBookRepository(
          bookDao = database.cachedBookDao(),
          properties = mockk<OfflineBookStorageProperties>(relaxed = true),
          cachedBookEntityConverter = CachedBookEntityConverter(),
          cachedBookEntityDetailedConverter = mockk<CachedBookEntityDetailedConverter>(relaxed = true),
          cachedBookEntityRecentConverter = CachedBookEntityRecentConverter(),
          mediaProgressEntityConverter = MediaProgressEntityConverter(),
          cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true),
          preferences = mockk<LibraryPreferences>(relaxed = true),
        )
      val localCacheRepository =
        LocalCacheRepository(
          cachedBookRepository = cachedBookRepository,
          cachedLibraryRepository = mockk(relaxed = true),
          cachedBookmarkRepository = mockk(relaxed = true),
          cachedFinishedMarkRepository = CachedFinishedMarkRepository(database.cachedFinishedMarkDao()),
          offlineSessionRepository = mockk(relaxed = true),
          catalogRepository = repository,
          database = database,
          pendingActionDao = database.pendingActionDao(),
          outboxGate = outboxGate,
        )

      database.cachedFinishedMarkDao().upsert(
        CachedFinishedMarkEntity(
          libraryItemId = "b1",
          currentTime = 40.0,
          duration = 100.0,
          markedAt = 10L,
          syncState = FinishedMarkSyncState.SYNCED,
        ),
      )

      val sessionAdapter = moshi.adapter(OfflineSession::class.java)
      val staleSession =
        OfflineSession(
          id = "s-stale",
          libraryItemId = "b1",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Book 1",
          displayAuthor = null,
          duration = 100.0,
          startTime = 0.0,
          currentTime = 40.0,
          timeListening = 40.0,
          startedAt = 1L,
          updatedAt = 2L,
        )
      database.pendingActionDao().upsert(
        PendingActionEntity(
          id = "offline_session:s-stale",
          type = PendingActionType.OFFLINE_SESSION.name,
          payload = sessionAdapter.toJson(staleSession),
          createdAt = 1L,
          updatedAt = 2L,
          attempts = 0,
          lastError = null,
          state = PendingActionState.PENDING.name,
        ),
      )

      localCacheRepository.applyProgressMark(
        bookIds = listOf("b1"),
        isFinished = true,
        outboxPayload = ProgressUpdatePayload("b1", isFinished = true),
        now = 999L,
      )

      val progress = database.cachedBookDao().fetchMediaProgress("b1")
      assertEquals(true, progress?.isFinished)
      assertEquals(0.0, progress?.currentTime)
      assertEquals(999L, progress?.lastUpdate)
      assertNotNull(database.pendingActionDao().fetchById("progress:b1"))
      assertNull(database.cachedFinishedMarkDao().fetchByLibraryItemId("b1"))
      assertNull(database.pendingActionDao().fetchById("offline_session:s-stale"))

      repository.upsertBooks(listOf(Book("b1", null, null, "Book 1", "Author")), "lib-1", 1000L)
      assertEquals(listOf("b1"), repository.searchBooks("lib-1", "Book 1", 10).map { it.id })
    }

  @Test
  fun applyRemoteProgressPersistsProgressIdAndFetchBookProgressMapReturnsIt() =
    runBlocking {
      val cachedBookRepository =
        CachedBookRepository(
          bookDao = database.cachedBookDao(),
          properties = mockk<OfflineBookStorageProperties>(relaxed = true),
          cachedBookEntityConverter = CachedBookEntityConverter(),
          cachedBookEntityDetailedConverter = mockk<CachedBookEntityDetailedConverter>(relaxed = true),
          cachedBookEntityRecentConverter = CachedBookEntityRecentConverter(),
          mediaProgressEntityConverter = MediaProgressEntityConverter(),
          cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true),
          preferences = mockk<LibraryPreferences>(relaxed = true),
        )

      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b1", currentTime = 42.5, progress = 0.425, isFinished = false, lastUpdate = 1000L, progressId = "mp-server-1"),
            BookProgress("b2", currentTime = 100.0, progress = 1.0, isFinished = true, lastUpdate = 2000L, progressId = "mp-server-2"),
          ),
        pendingBookIds = emptySet(),
      )

      val progressMap = cachedBookRepository.fetchBookProgressMap(listOf("b1", "b2"))
      assertEquals("mp-server-1", progressMap["b1"]?.progressId)
      assertEquals(42.5, progressMap["b1"]?.currentTime)
      assertEquals("mp-server-2", progressMap["b2"]?.progressId)
      assertEquals(true, progressMap["b2"]?.isFinished)

      cachedBookRepository.applyMediaProgress(listOf("b1"), currentTime = 0.0, isFinished = true, lastUpdate = 3000L)
      assertEquals("mp-server-1", cachedBookRepository.fetchBookProgressMap(listOf("b1"))["b1"]?.progressId)

      cachedBookRepository.applyMediaProgress(listOf("b1"), currentTime = 0.0, isFinished = false, lastUpdate = 4000L)
      assertNull(cachedBookRepository.fetchBookProgressMap(listOf("b1"))["b1"]?.progressId)
    }

  @Test
  fun realCollectionFloatCollisionsCommaSeriesZeroChaptersAndLikeEscapingBehaveDeterministically() =
    runBlocking {
      // Real-data provenance: ABS 2.37.1 live DB (2026-12-24):
      // - 3 float-collision series: Star Wars: The New Jedi Order ('01'/'1-19'),
      //   Descendants of War ('4'/'04'), Star Wars: Rise of the Empire Era (Legends) ('01'/'01').
      // - 3 comma-in-name series: Fred, the Vampire Accountant (9 books),
      //   Fred, the Vampire Accountant (GraphicAudio) (8 books), Have Sword, Will Travel (2 books).
      // - 291/1,943 books have numChapters = 0 with valid audioFiles duration.
      val collapsedNjo =
        item(
          "njo-all",
          "A Complete Omnibus",
          collapsed = CollapsedSeries("ser-njo", "Star Wars: The New Jedi Order", 2, listOf("njo-all", "njo-1")),
        )
      val collapsedDow =
        item(
          "dow-4",
          "Beta Book",
          collapsed = CollapsedSeries("ser-dow", "Descendants of War", 2, listOf("dow-4", "dow-04")),
        )
      val collapsedRise =
        item(
          "rise-b",
          "Same Title",
          collapsed = CollapsedSeries("ser-rise", "Star Wars: Rise of the Empire Era (Legends)", 2, listOf("rise-b", "rise-a")),
        )
      val collapsedFred =
        item(
          "fred-2",
          "Deadly Assessments",
          collapsed = CollapsedSeries("ser-fred", "Fred, the Vampire Accountant", 2, listOf("fred-2", "fred-1")),
        )
      val zeroChapterBook =
        LibraryItem(
          id = "zero-ch",
          libraryId = "lib-1",
          media =
            Media(
              numChapters = 0,
              metadata =
                LibraryMetadata(
                  title = "100% Pure_Audio\\Edition",
                  subtitle = null,
                  seriesName = null,
                  authorName = "Author",
                ),
              duration = 36_000.0,
            ),
        )

      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("njo-all", "A Complete Omnibus", "Star Wars: The New Jedi Order #1-19"),
            item("njo-1", "Vector Prime", "Star Wars: The New Jedi Order #01"),
            item("dow-4", "Beta Book", "Descendants of War #4"),
            item("dow-04", "Alpha Book", "Descendants of War #04"),
            item("rise-b", "Same Title", "Star Wars: Rise of the Empire Era (Legends) #01"),
            item("rise-a", "Same Title", "Star Wars: Rise of the Empire Era (Legends) #01"),
            item("fred-2", "Deadly Assessments", "Fred, the Vampire Accountant #02"),
            item(
              "fred-1",
              "The Utterly Uninteresting and Unadventurous Tales of Fred, the Vampire Accountant",
              "Fred, the Vampire Accountant #01",
            ),
            zeroChapterBook,
          ),
        collapsedSeriesItems = listOf(collapsedNjo, collapsedDow, collapsedRise, collapsedFred),
        now = 100L,
      )

      assertEquals(listOf("njo-1", "njo-all"), repository.fetchSeriesBooks("ser-njo").map { it.id })
      assertEquals(listOf("dow-04", "dow-4"), repository.fetchSeriesBooks("ser-dow").map { it.id })
      assertEquals(listOf("rise-a", "rise-b"), repository.fetchSeriesBooks("ser-rise").map { it.id })
      assertEquals(listOf("fred-1", "fred-2"), repository.fetchSeriesBooks("ser-fred").map { it.id })
      assertEquals(36_000.0, repository.fetchDurations(listOf("zero-ch"))["zero-ch"])

      // Literal %, _, and \ search terms must not match unrelated books via SQLite LIKE wildcards
      assertEquals(listOf("zero-ch"), repository.searchBooks("lib-1", "100%", 10).map { it.id })
      assertEquals(listOf("zero-ch"), repository.searchBooks("lib-1", "Pure_Audio", 10).map { it.id })
      assertEquals(listOf("zero-ch"), repository.searchBooks("lib-1", """Audio\Edition""", 10).map { it.id })
    }

  @Test
  fun cachedBookmarkCleanupDeletesPendingAndNonDownloadedSyncedWhilePreservingDownloadedSynced() =
    runBlocking {
      database.cachedBookDao().upsertBook(
        BookEntity(
          id = "dl-book",
          title = "Downloaded",
          subtitle = null,
          author = null,
          narrator = null,
          year = null,
          abstract = null,
          publisher = null,
          duration = 100,
          libraryId = "lib-1",
          seriesJson = null,
          seriesNames = null,
          seriesId = null,
          createdAt = 0L,
          updatedAt = 0L,
        ),
      )
      val bookmarkDao = database.cachedBookmarkDao()
      bookmarkDao.upsert(CachedBookmarkEntity("dl-book:10", "Keep Synced", "dl-book", 1L, 10L, syncState = 1))
      bookmarkDao.upsert(CachedBookmarkEntity("dl-book:20", "Drop Pending", "dl-book", 2L, 20L, syncState = 2))
      bookmarkDao.upsert(CachedBookmarkEntity("remote-book:10", "Drop Remote Synced", "remote-book", 3L, 10L, syncState = 1))

      bookmarkDao.deletePending()
      bookmarkDao.deleteNonDownloaded()

      assertEquals(listOf("dl-book:10"), bookmarkDao.fetchByLibraryItemId("dl-book").map { it.id })
      assertTrue(bookmarkDao.fetchByLibraryItemId("remote-book").isEmpty())
    }

  @Test
  fun applyRemoteProgressProtectsUnsyncedFinishedMarksAndClearsStaleSyncedMarks() =
    runBlocking {
      val catalogDao = database.catalogDao()
      val cachedDao = database.cachedBookDao()
      val markDao = database.cachedFinishedMarkDao()
      val outboxGate = OutboxGate()
      val localCacheRepository =
        LocalCacheRepository(
          cachedBookRepository = mockk(relaxed = true),
          cachedLibraryRepository = mockk(relaxed = true),
          cachedBookmarkRepository = mockk(relaxed = true),
          cachedFinishedMarkRepository = CachedFinishedMarkRepository(markDao),
          offlineSessionRepository = mockk(relaxed = true),
          catalogRepository = repository,
          database = database,
          pendingActionDao = database.pendingActionDao(),
          outboxGate = outboxGate,
        )

      catalogDao.upsertBooks(
        listOf(
          catalogBook("b-pending-create", "lib-1", null, null),
          catalogBook("b-pending-delete", "lib-1", null, null),
          catalogBook("b-synced-reopened", "lib-1", null, null),
          catalogBook("b-synced-older-remote", "lib-1", null, null),
          catalogBook("b-synced-stale", "lib-1", null, null),
          catalogBook("b-synced-finished", "lib-1", null, null),
          catalogBook("b-other-lib", "lib-2", null, null),
        ),
      )

      cachedDao.upsertMediaProgress(
        listOf(
          MediaProgressEntity("b-pending-create", 0.0, true, 100L),
          MediaProgressEntity("b-pending-delete", 20.0, false, 100L),
          MediaProgressEntity("b-synced-reopened", 100.0, true, 100L),
          MediaProgressEntity("b-synced-older-remote", 100.0, true, 1_000L),
          MediaProgressEntity("b-synced-stale", 100.0, true, 100L),
          MediaProgressEntity("b-synced-finished", 100.0, true, 100L),
          MediaProgressEntity("b-other-lib", 100.0, true, 100L),
        ),
      )

      markDao.upsert(CachedFinishedMarkEntity("b-pending-create", 0.0, 100.0, 100L, FinishedMarkSyncState.PENDING_CREATE))
      markDao.upsert(CachedFinishedMarkEntity("b-pending-delete", 20.0, 100.0, 100L, FinishedMarkSyncState.PENDING_DELETE))
      markDao.upsert(CachedFinishedMarkEntity("b-synced-reopened", 100.0, 100.0, 100L, FinishedMarkSyncState.SYNCED))
      markDao.upsert(CachedFinishedMarkEntity("b-synced-older-remote", 100.0, 100.0, 1_000L, FinishedMarkSyncState.SYNCED))
      markDao.upsert(CachedFinishedMarkEntity("b-synced-stale", 100.0, 100.0, 100L, FinishedMarkSyncState.SYNCED))
      markDao.upsert(CachedFinishedMarkEntity("b-synced-finished", 100.0, 100.0, 100L, FinishedMarkSyncState.SYNCED))
      markDao.upsert(CachedFinishedMarkEntity("b-other-lib", 100.0, 100.0, 100L, FinishedMarkSyncState.SYNCED))

      val pendingBookIds = localCacheRepository.fetchPendingSyncBookIds()
      assertEquals(setOf("b-pending-create", "b-pending-delete"), pendingBookIds)

      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b-pending-create", 10.0, 0.1, isFinished = false, lastUpdate = 500L),
            BookProgress("b-pending-delete", 100.0, 1.0, isFinished = true, lastUpdate = 500L),
            BookProgress("b-synced-reopened", 30.0, 0.3, isFinished = false, lastUpdate = 500L),
            BookProgress("b-synced-older-remote", 15.0, 0.15, isFinished = false, lastUpdate = 500L),
            BookProgress("b-synced-finished", 100.0, 1.0, isFinished = true, lastUpdate = 500L),
          ),
        pendingBookIds = pendingBookIds,
      )

      assertEquals(true, cachedDao.fetchMediaProgress("b-pending-create")?.isFinished)
      assertEquals(FinishedMarkSyncState.PENDING_CREATE, markDao.fetchByLibraryItemId("b-pending-create")?.syncState)

      assertEquals(false, cachedDao.fetchMediaProgress("b-pending-delete")?.isFinished)
      assertEquals(20.0, cachedDao.fetchMediaProgress("b-pending-delete")?.currentTime)
      assertEquals(FinishedMarkSyncState.PENDING_DELETE, markDao.fetchByLibraryItemId("b-pending-delete")?.syncState)

      assertEquals(false, cachedDao.fetchMediaProgress("b-synced-reopened")?.isFinished)
      assertEquals(30.0, cachedDao.fetchMediaProgress("b-synced-reopened")?.currentTime)
      assertNull(markDao.fetchByLibraryItemId("b-synced-reopened"))

      assertEquals(true, cachedDao.fetchMediaProgress("b-synced-older-remote")?.isFinished)
      assertEquals(100.0, cachedDao.fetchMediaProgress("b-synced-older-remote")?.currentTime)
      assertEquals(FinishedMarkSyncState.SYNCED, markDao.fetchByLibraryItemId("b-synced-older-remote")?.syncState)

      assertNull(cachedDao.fetchMediaProgress("b-synced-stale"))
      assertNull(markDao.fetchByLibraryItemId("b-synced-stale"))

      assertEquals(true, cachedDao.fetchMediaProgress("b-synced-finished")?.isFinished)
      assertEquals(FinishedMarkSyncState.SYNCED, markDao.fetchByLibraryItemId("b-synced-finished")?.syncState)

      assertEquals(true, cachedDao.fetchMediaProgress("b-other-lib")?.isFinished)
      assertEquals(FinishedMarkSyncState.SYNCED, markDao.fetchByLibraryItemId("b-other-lib")?.syncState)
    }

  @Test
  fun fetchLibraryPagePublishedYearOrderingSortsValidYearsAndKeepsInvalidYearsLastInSqlite() =
    runBlocking {
      database.catalogDao().upsertBooks(
        listOf(
          catalogBook("c-8digit", "lib-1", null, null).copy(title = "Eight Digit", year = "20201231"),
          catalogBook("c-sci", "lib-1", null, null).copy(title = "Scientific", year = "1e4"),
          catalogBook("c-zero", "lib-1", null, null).copy(title = "Zero", year = "0"),
          catalogBook("c-empty", "lib-1", null, null).copy(title = "Empty", year = ""),
          catalogBook("c-null", "lib-1", null, null).copy(title = "Null", year = null),
          catalogBook("c-1965", "lib-1", null, null).copy(title = "Dune", year = "1965"),
          catalogBook("c-1999-tab", "lib-1", null, null).copy(title = "Vector Prime", year = "\t1999\n"),
          catalogBook("c-2017", "lib-1", null, null).copy(title = "Children of Time", year = "2017"),
        ),
      )

      val asc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.NONE,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(listOf("c-1965", "c-1999-tab", "c-2017"), asc.items.take(3).map { (it as LibraryEntry.BookEntry).book.id })

      val desc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.NONE,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(listOf("c-2017", "c-1999-tab", "c-1965"), desc.items.take(3).map { (it as LibraryEntry.BookEntry).book.id })
    }

  @Test
  fun fetchAuthorsPageIndexesCoAuthorsAndFetchAuthorBooksRejectsSubstringsInSqlite() =
    runBlocking {
      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("p1", "Dragonflight", "Dragonriders of Pern #1", authorName = "Anne McCaffrey"),
            item("p2", "Dragon's Kin", "Dragonriders of Pern #20", authorName = "Todd McCaffrey, Anne McCaffrey"),
          ),
        collapsedSeriesItems = emptyList(),
        now = 1L,
      )

      val authors =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.AUTHOR,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf(
          LibraryEntry.AuthorEntry("Anne McCaffrey", "Anne McCaffrey", 2),
          LibraryEntry.AuthorEntry("Todd McCaffrey", "Todd McCaffrey", 1),
        ),
        authors.items,
      )

      assertEquals(listOf("p2", "p1"), repository.fetchAuthorBooks("lib-1", "Anne McCaffrey").map { it.id })
      assertEquals(listOf("p2"), repository.fetchAuthorBooks("lib-1", "Todd McCaffrey").map { it.id })
      assertTrue(repository.fetchAuthorBooks("lib-1", "Ann").isEmpty())
    }
}
