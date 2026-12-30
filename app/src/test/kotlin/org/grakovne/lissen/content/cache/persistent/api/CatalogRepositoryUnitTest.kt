package org.grakovne.lissen.content.cache.persistent.api

import androidx.sqlite.db.SupportSQLiteQuery
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.content.cache.persistent.CatalogBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.dao.CachedBookDao
import org.grakovne.lissen.content.cache.persistent.dao.CachedFinishedMarkDao
import org.grakovne.lissen.content.cache.persistent.dao.CatalogDao
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogProgressRow
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CatalogRepositoryUnitTest {
  private val catalogDao = mockk<CatalogDao>(relaxed = true)
  private val cachedBookDao = mockk<CachedBookDao>(relaxed = true)
  private val converter = CatalogBookEntityConverter()
  private lateinit var repository: CatalogRepository

  @BeforeEach
  fun setUp() {
    repository = CatalogRepository(catalogDao, converter, cachedBookDao)
  }

  private fun item(
    id: String,
    title: String,
    seriesName: String? = null,
    collapsed: CollapsedSeries? = null,
  ) = LibraryItem(
    id = id,
    libraryId = "lib-1",
    media =
      Media(
        numChapters = 1,
        metadata = LibraryMetadata(title = title, subtitle = null, seriesName = seriesName, authorName = "Author"),
        duration = 100.0,
      ),
    collapsedSeries = collapsed,
  )

  @Test
  fun `replaceCatalog builds multi-series join rows with series-specific sequences`() =
    runBlocking {
      // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — Night Fall (aaf3c755-4065-42ea-8538-32c7e97754c4)
      // appears in both Secret Histories (Eddie Drood) #12 and Nightside #13 collapsedSeries.libraryItemIds.
      val bookSeriesSlot = slot<List<CatalogBookSeriesEntity>>()
      coEvery { catalogDao.replaceLibrary("lib-1", any(), capture(bookSeriesSlot), any(), 10L) } returns Unit

      val collapsedSh =
        item("b1", "Drood", collapsed = CollapsedSeries("ser-sh", "Secret Histories (Eddie Drood)", 2, listOf("b1", "nf")))
      val collapsedNs =
        item("b2", "Nightside 1", collapsed = CollapsedSeries("ser-ns", "Nightside", 2, listOf("b2", "nf")))

      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("b1", "Drood", "Secret Histories (Eddie Drood) #11"),
            item("b2", "Nightside 12", "Nightside #12"),
            item("nf", "Night Fall", "Secret Histories (Eddie Drood) #12, Nightside #13"),
          ),
        collapsedSeriesItems = listOf(collapsedSh, collapsedNs),
        now = 10L,
      )

      val linksByKey = bookSeriesSlot.captured.associateBy { it.bookId to it.seriesId }
      assertEquals("11", linksByKey["b1" to "ser-sh"]?.sequence)
      assertEquals("12", linksByKey["nf" to "ser-sh"]?.sequence)
      assertEquals("12", linksByKey["b2" to "ser-ns"]?.sequence)
      assertEquals("13", linksByKey["nf" to "ser-ns"]?.sequence)
    }

  @Test
  fun `fetchSeriesBooks sorts by join-row sequence for multi-series book`() =
    runBlocking {
      val nightFall =
        CatalogBookEntity(
          id = "nf",
          title = "Night Fall",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-sh",
          seriesNames = "Secret Histories (Eddie Drood) #12, Nightside #13",
        )
      val ns12 =
        CatalogBookEntity(
          id = "ns12",
          title = "A Walk on the Nightside 12",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-ns",
          seriesNames = "Nightside #12",
        )
      val ns14 =
        CatalogBookEntity(
          id = "ns14",
          title = "Nightside 14",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-ns",
          seriesNames = "Nightside #14",
        )

      coEvery { catalogDao.fetchBooksBySeries("ser-ns") } returns listOf(ns14, nightFall, ns12)
      coEvery { catalogDao.fetchBookSeriesLinks("ser-ns") } returns
        listOf(
          CatalogBookSeriesEntity("ns12", "ser-ns", "12"),
          CatalogBookSeriesEntity("nf", "ser-ns", "13"),
          CatalogBookSeriesEntity("ns14", "ser-ns", "14"),
        )
      coEvery { catalogDao.fetchSeriesById("ser-ns") } returns
        CatalogSeriesEntity("ser-ns", "lib-1", "Nightside", "Author", 3, "[]", null, 0L, 0L)

      val ordered = repository.fetchSeriesBooks("ser-ns")

      assertEquals(listOf("ns12", "nf", "ns14"), ordered.map { it.id })
    }

  @Test
  fun `upsertBooks merges non-destructively with existing rich metadata`() =
    runBlocking {
      val existing =
        CatalogBookEntity(
          id = "b1",
          title = "Old Title",
          subtitle = "Sub",
          author = "Author",
          narrator = "Narrator",
          publisher = "Pub",
          year = "2020",
          description = "Rich description",
          duration = 7200.0,
          libraryId = "lib-1",
          seriesId = "ser-1",
          seriesNames = "Saga #1",
          genresJson = """["Fantasy"]""",
          addedAt = 111L,
          updatedAt = 222L,
          syncedAt = 333L,
        )
      val savedSlot = slot<List<CatalogBookEntity>>()
      coEvery { catalogDao.fetchBooksByIds(listOf("b1")) } returns listOf(existing)
      coEvery { catalogDao.upsertBooks(capture(savedSlot)) } returns Unit

      repository.upsertBooks(
        books = listOf(Book(id = "b1", subtitle = null, series = null, title = "New Title", author = "Author")),
        libraryId = "lib-1",
        now = 999L,
      )

      val merged = savedSlot.captured.single()
      assertEquals("New Title", merged.title)
      assertEquals(7200.0, merged.duration)
      assertEquals("Rich description", merged.description)
      assertEquals("ser-1", merged.seriesId)
      assertEquals("Saga #1", merged.seriesNames)
      assertEquals("""["Fantasy"]""", merged.genresJson)
      assertEquals(111L, merged.addedAt)
      assertEquals(999L, merged.syncedAt)
    }

  @Test
  fun `applyRemoteProgress skips pending ids and older server timestamps`() =
    runBlocking {
      coEvery { cachedBookDao.fetchMediaProgress(any<List<String>>()) } returns
        listOf(
          MediaProgressEntity("b1", 50.0, false, 2000L, progressId = "mp-b1"),
          MediaProgressEntity("b2", 10.0, false, 500L, progressId = "mp-b2-existing"),
        )
      val upsertSlot = slot<List<MediaProgressEntity>>()
      coEvery { cachedBookDao.upsertMediaProgress(capture(upsertSlot)) } returns Unit

      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b1", 20.0, 0.2, false, 1000L, progressId = "mp-b1-old"),
            BookProgress("b2", 60.0, 0.6, false, 1500L, progressId = null),
            BookProgress("b3", 100.0, 1.0, true, 3000L, progressId = "mp-b3"),
            BookProgress("b4", 80.0, 0.8, false, 4000L, progressId = "mp-b4"),
          ),
        pendingBookIds = setOf("b3"),
      )

      assertEquals(
        listOf(
          MediaProgressEntity("b2", 60.0, false, 1500L, progressId = "mp-b2-existing"),
          MediaProgressEntity("b4", 80.0, false, 4000L, progressId = "mp-b4"),
        ),
        upsertSlot.captured,
      )
    }

  @Test
  fun `fetchLibraryPage groups authors genres narrators and returns empty for playlists`() =
    runBlocking {
      val rows =
        listOf(
          CatalogBookEntity(
            id = "b1",
            title = "",
            author = "Frank Herbert, Brian Herbert",
            narrator = "Scott Brick",
            genresJson = """["Sci-Fi","Classic"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
          CatalogBookEntity(
            id = "b2",
            title = "",
            author = "Frank Herbert",
            narrator = "Scott Brick, Cast",
            genresJson = """["Sci-Fi"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
          CatalogBookEntity(
            id = "b3",
            title = "",
            author = "Andy Weir",
            narrator = "Ray Porter",
            genresJson = """["Hard Sci-Fi"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
        )
      coEvery { catalogDao.fetchBooksRaw(any()) } returns rows

      val authors =
        repository.fetchLibraryPage(
          "lib-1",
          LibraryGrouping.AUTHOR,
          LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING),
          false,
          0,
          20,
        )
      assertEquals(
        listOf(
          LibraryEntry.AuthorEntry("Andy Weir", "Andy Weir", 1),
          LibraryEntry.AuthorEntry("Brian Herbert", "Brian Herbert", 1),
          LibraryEntry.AuthorEntry("Frank Herbert", "Frank Herbert", 2),
        ),
        authors.items,
      )

      val genres =
        repository.fetchLibraryPage(
          "lib-1",
          LibraryGrouping.GENRE,
          LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
          false,
          0,
          20,
        )
      assertEquals(
        listOf(
          LibraryEntry.GenreEntry("Classic", "Classic", 1),
          LibraryEntry.GenreEntry("Hard Sci-Fi", "Hard Sci-Fi", 1),
          LibraryEntry.GenreEntry("Sci-Fi", "Sci-Fi", 2),
        ),
        genres.items,
      )

      val narrators =
        repository.fetchLibraryPage(
          "lib-1",
          LibraryGrouping.NARRATOR,
          LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
          false,
          0,
          20,
        )
      assertEquals(
        listOf(
          LibraryEntry.NarratorEntry("Cast", "Cast", 1),
          LibraryEntry.NarratorEntry("Ray Porter", "Ray Porter", 1),
          LibraryEntry.NarratorEntry("Scott Brick", "Scott Brick", 2),
        ),
        narrators.items,
      )

      val playlists = repository.fetchLibraryPage("lib-1", LibraryGrouping.PLAYLIST, LibraryOrderingConfiguration.default, false, 0, 20)
      assertTrue(playlists.items.isEmpty())
      assertEquals(0, playlists.totalItems)
    }

  @Test
  fun `fetchSeriesInProgress uses join links for multi-series book and caps at limit`() =
    runBlocking {
      coEvery { catalogDao.fetchSeriesOfLibrary("lib-1") } returns
        listOf(
          CatalogSeriesEntity("ser-sh", "lib-1", "Secret Histories", "Author", 2, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-ns", "lib-1", "Nightside", "Author", 2, "[]", null, 0L, 0L),
        )
      coEvery { catalogDao.fetchProgressForLibrary("lib-1") } returns
        listOf(
          CatalogProgressRow("nf", "Night Fall", null, "Author", 200.0, "Secret Histories #12, Nightside #13", 100.0, false, 5000L),
        )
      coEvery { catalogDao.fetchBookSeriesLinksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookSeriesEntity("nf", "ser-sh", "12"),
          CatalogBookSeriesEntity("nf", "ser-ns", "13"),
        )
      coEvery { catalogDao.fetchSeriesBooksOfLibrary("lib-1") } returns emptyList()

      val all = repository.fetchSeriesInProgress("lib-1", limit = 10)
      assertEquals(2, all.size)
      assertEquals(SeriesInProgressKind.CURRENT, all[0].kind)
      assertEquals("13", all.first { it.seriesId == "ser-ns" }.sequence)
      assertEquals("12", all.first { it.seriesId == "ser-sh" }.sequence)

      val capped = repository.fetchSeriesInProgress("lib-1", limit = 1)
      assertEquals(1, capped.size)
      coVerify(atLeast = 1) { catalogDao.fetchProgressForLibrary("lib-1") }
    }

  @Test
  fun `searchBooks escapes sqlite LIKE metacharacters before querying dao`() =
    runBlocking {
      coEvery { catalogDao.searchBooks(any(), any(), any()) } returns emptyList()

      repository.searchBooks("lib-1", """  100%_test\book  """, limit = 15)

      coVerify(exactly = 1) {
        catalogDao.searchBooks(
          libraryId = "lib-1",
          pattern = """%100\%\_test\\book%""",
          limit = 15,
        )
      }
    }

  @Test
  fun `fetchSeriesBooks orders real-collection float-collision pairs and comma-series deterministically`() =
    runBlocking {
      // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — 3 float-collision series
      // (Star Wars: The New Jedi Order '01'/'1-19', Descendants of War '4'/'04',
      // Star Wars: Rise of the Empire Era (Legends) '01'/'01') and comma-series Fred, the Vampire Accountant.
      val njoSingle =
        CatalogBookEntity(
          "njo-1",
          "Vector Prime",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "s-njo",
          seriesNames = "Star Wars: The New Jedi Order #01",
        )
      val njoRange =
        CatalogBookEntity(
          "njo-all",
          "A Complete Omnibus",
          duration = 900.0,
          libraryId = "lib-1",
          seriesId = "s-njo",
          seriesNames = "Star Wars: The New Jedi Order #1-19",
        )
      coEvery { catalogDao.fetchBooksBySeries("s-njo") } returns listOf(njoRange, njoSingle)
      coEvery { catalogDao.fetchBookSeriesLinks("s-njo") } returns
        listOf(
          CatalogBookSeriesEntity("njo-all", "s-njo", "1-19"),
          CatalogBookSeriesEntity("njo-1", "s-njo", "01"),
        )
      coEvery { catalogDao.fetchSeriesById("s-njo") } returns
        CatalogSeriesEntity("s-njo", "lib-1", "Star Wars: The New Jedi Order", "Author", 2, "[]", null, 0L, 0L)

      assertEquals(listOf("njo-1", "njo-all"), repository.fetchSeriesBooks("s-njo").map { it.id })

      val fred2 =
        CatalogBookEntity(
          "fred-2",
          "Deadly Assessments",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "s-fred",
          seriesNames = "Fred, the Vampire Accountant #02",
        )
      val fred1 =
        CatalogBookEntity(
          "fred-1",
          "The Utterly Uninteresting and Unadventurous Tales of Fred, the Vampire Accountant",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "s-fred",
          seriesNames = "Fred, the Vampire Accountant #01",
        )
      coEvery { catalogDao.fetchBooksBySeries("s-fred") } returns listOf(fred2, fred1)
      coEvery { catalogDao.fetchBookSeriesLinks("s-fred") } returns emptyList()
      coEvery { catalogDao.fetchSeriesById("s-fred") } returns
        CatalogSeriesEntity("s-fred", "lib-1", "Fred, the Vampire Accountant", "Drew Hayes", 2, "[]", null, 0L, 0L)

      assertEquals(listOf("fred-1", "fred-2"), repository.fetchSeriesBooks("s-fred").map { it.id })
    }

  @Test
  fun `replaceCatalog resolves unnumbered series before numbered series via known catalog series names`() =
    runBlocking {
      val booksSlot = slot<List<CatalogBookEntity>>()
      val bookSeriesSlot = slot<List<CatalogBookSeriesEntity>>()
      coEvery { catalogDao.replaceLibrary("lib-1", capture(booksSlot), capture(bookSeriesSlot), any(), 10L) } returns Unit

      val collapsedA = item("ab", "Crossover", collapsed = CollapsedSeries("ser-a", "Series A", 1, listOf("ab")))
      val collapsedB = item("ab", "Crossover", collapsed = CollapsedSeries("ser-b", "Series B", 1, listOf("ab")))
      val collapsedFred =
        item("fred-1", "Fred 1", collapsed = CollapsedSeries("ser-fred", "Fred, the Vampire Accountant", 1, listOf("fred-1")))

      repository.replaceCatalog(
        libraryId = "lib-1",
        items =
          listOf(
            item("ab", "Crossover", "Series A, Series B #2"),
            item("fred-1", "Fred 1", "Fred, the Vampire Accountant #01"),
          ),
        collapsedSeriesItems = listOf(collapsedA, collapsedB, collapsedFred),
        now = 10L,
      )

      val linksByKey = bookSeriesSlot.captured.associateBy { it.bookId to it.seriesId }
      assertEquals(null, linksByKey["ab" to "ser-a"]?.sequence)
      assertEquals("2", linksByKey["ab" to "ser-b"]?.sequence)
      assertEquals("01", linksByKey["fred-1" to "ser-fred"]?.sequence)

      val abBook = booksSlot.captured.first { it.id == "ab" }
      assertEquals(2, converter.decodeSeriesDtos(abBook.seriesJson).size)
    }

  @Test
  fun `applyRemoteProgress reconciles absent rows on empty and partial snapshots while protecting pending book ids`() =
    runBlocking {
      coEvery { catalogDao.fetchBookIdsForLibrary("lib-1") } returns listOf("b1", "b2", "b3")
      coEvery { cachedBookDao.fetchBookIdsForLibrary("lib-1") } returns listOf("b2", "b4", "b5")

      val emptyDeletedSlot = slot<List<String>>()
      coEvery { cachedBookDao.deleteMediaProgress(capture(emptyDeletedSlot)) } returns 3

      // (a) Empty snapshot clears all non-pending books in libraryId, preserving pending progress (b3) & offline session (b5)
      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress = emptyList(),
        pendingBookIds = setOf("b3", "b5"),
      )

      assertEquals(setOf("b1", "b2", "b4"), emptyDeletedSlot.captured.toSet())

      // (b) Partial snapshot upserts returned non-pending b1 and clears only absent non-pending b2 & b4
      val partialDeletedSlot = slot<List<String>>()
      val upsertSlot = slot<List<MediaProgressEntity>>()
      coEvery { cachedBookDao.fetchMediaProgress(any<List<String>>()) } returns emptyList()
      coEvery { cachedBookDao.upsertMediaProgress(capture(upsertSlot)) } returns Unit
      coEvery { cachedBookDao.deleteMediaProgress(capture(partialDeletedSlot)) } returns 2

      repository.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("b1", 45.0, 0.45, false, 2000L, progressId = "mp-1"),
            BookProgress("b3", 10.0, 0.10, false, 2000L, progressId = "mp-3"),
          ),
        pendingBookIds = setOf("b3", "b5"),
      )

      assertEquals(listOf(MediaProgressEntity("b1", 45.0, false, 2000L, "mp-1")), upsertSlot.captured)
      assertEquals(setOf("b2", "b4"), partialDeletedSlot.captured.toSet())
    }

  @Test
  fun `applyRemoteProgress protects pending marks and chunk-deletes synced finished marks dropped elsewhere`() =
    runBlocking {
      val finishedMarkDao = mockk<CachedFinishedMarkDao>(relaxed = true)
      val repoWithMarks = CatalogRepository(catalogDao, converter, cachedBookDao, finishedMarkDao)

      val staleBooks = (1..505).map { "stale-$it" }
      coEvery { catalogDao.fetchBookIdsForLibrary("lib-1") } returns
        listOf("finished-remote", "unfinished-remote", "pending-unfinished", "pending-stale") + staleBooks
      coEvery { cachedBookDao.fetchBookIdsForLibrary("lib-1") } returns emptyList()
      coEvery { cachedBookDao.fetchMediaProgress(any<List<String>>()) } returns emptyList()

      val clearedChunks = mutableListOf<List<String>>()
      coEvery { finishedMarkDao.deleteSyncedByIds(capture(clearedChunks)) } answers {
        firstArg<List<String>>().size
      }

      repoWithMarks.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("finished-remote", 100.0, 1.0, isFinished = true, lastUpdate = 2000L),
            BookProgress("unfinished-remote", 30.0, 0.3, isFinished = false, lastUpdate = 2000L),
            BookProgress("pending-unfinished", 10.0, 0.1, isFinished = false, lastUpdate = 2000L),
          ),
        pendingBookIds = setOf("pending-unfinished", "pending-stale"),
      )

      assertEquals(listOf(500, 6), clearedChunks.map { it.size })
      val clearedSet = clearedChunks.flatten().toSet()
      assertEquals((staleBooks + "unfinished-remote").toSet(), clearedSet)
      assertTrue("finished-remote" !in clearedSet)
      assertTrue("pending-unfinished" !in clearedSet)
      assertTrue("pending-stale" !in clearedSet)
    }

  @Test
  fun `applyRemoteProgress preserves synced finished mark when remote unfinished snapshot is older than local progress`() =
    runBlocking {
      val finishedMarkDao = mockk<CachedFinishedMarkDao>(relaxed = true)
      val repoWithMarks = CatalogRepository(catalogDao, converter, cachedBookDao, finishedMarkDao)

      coEvery { catalogDao.fetchBookIdsForLibrary("lib-1") } returns
        listOf("older-unfinished-remote", "newer-unfinished-remote", "stale-synced")
      coEvery { cachedBookDao.fetchBookIdsForLibrary("lib-1") } returns emptyList()
      coEvery { cachedBookDao.fetchMediaProgress(any<List<String>>()) } returns
        listOf(
          MediaProgressEntity("older-unfinished-remote", currentTime = 100.0, isFinished = true, lastUpdate = 3000L),
          MediaProgressEntity("newer-unfinished-remote", currentTime = 100.0, isFinished = true, lastUpdate = 1000L),
        )

      val clearedChunks = mutableListOf<List<String>>()
      coEvery { finishedMarkDao.deleteSyncedByIds(capture(clearedChunks)) } answers {
        firstArg<List<String>>().size
      }

      repoWithMarks.applyRemoteProgress(
        libraryId = "lib-1",
        progress =
          listOf(
            BookProgress("older-unfinished-remote", 20.0, 0.2, isFinished = false, lastUpdate = 1500L),
            BookProgress("newer-unfinished-remote", 20.0, 0.2, isFinished = false, lastUpdate = 2500L),
          ),
        pendingBookIds = emptySet(),
      )

      val clearedSet = clearedChunks.flatten().toSet()
      assertEquals(setOf("newer-unfinished-remote", "stale-synced"), clearedSet)
      assertTrue("older-unfinished-remote" !in clearedSet)
    }

  @Test
  fun `fetchLibraryPage SERIES sorts by PUBLISHED_YEAR in ASC and DESC keeping yearless series and books last`() =
    runBlocking {
      coEvery { catalogDao.fetchSeriesOfLibrary("lib-1") } returns
        listOf(
          CatalogSeriesEntity("ser-null", "lib-1", "Null Saga", "Author", 1, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-2015", "lib-1", "Children of Time", "Adrian Tchaikovsky", 1, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-1965", "lib-1", "Dune", "Frank Herbert", 2, "[]", null, 0L, 0L),
        )
      val dune1 =
        CatalogBookEntity(
          id = "d1",
          title = "Dune",
          year = "1965",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-1965",
          seriesNames = "Dune #1",
        )
      val dune2 =
        CatalogBookEntity(
          id = "d2",
          title = "Dune Messiah",
          year = "1969",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-1965",
          seriesNames = "Dune #2",
        )
      val cot1 =
        CatalogBookEntity(
          id = "c1",
          title = "Children of Time",
          year = "2015",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-2015",
          seriesNames = "Children of Time #1",
        )
      val nullBook =
        CatalogBookEntity(
          id = "n1",
          title = "Mystery",
          year = "20201231",
          duration = 100.0,
          libraryId = "lib-1",
          seriesId = "ser-null",
          seriesNames = "Null Saga #1",
        )
      coEvery { catalogDao.fetchSeriesBooksOfLibrary("lib-1") } returns listOf(dune2, dune1, cot1, nullBook)
      coEvery { catalogDao.fetchBookSeriesLinksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookSeriesEntity("d2", "ser-1965", "2"),
          CatalogBookSeriesEntity("d1", "ser-1965", "1"),
          CatalogBookSeriesEntity("c1", "ser-2015", "1"),
          CatalogBookSeriesEntity("n1", "ser-null", "1"),
        )
      coEvery { catalogDao.fetchBooksByIds(any()) } returns listOf(dune2, dune1, cot1, nullBook)
      coEvery { catalogDao.fetchStandaloneBooksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookEntity(id = "solo-bad", title = "Sci", year = "1e4", duration = 100.0, libraryId = "lib-1"),
          CatalogBookEntity(id = "solo-2019", title = "Walking to Aldebaran", year = "2019", duration = 100.0, libraryId = "lib-1"),
          CatalogBookEntity(id = "solo-1984", title = "Neuromancer", year = "1984", duration = 100.0, libraryId = "lib-1"),
        )

      val asc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf("ser-1965", "solo-1984", "ser-2015", "solo-2019", "ser-null", "solo-bad"),
        asc.items.map {
          when (it) {
            is LibraryEntry.SeriesEntry -> it.id
            is LibraryEntry.BookEntry -> it.book.id
            else -> error("unexpected")
          }
        },
      )

      val desc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf("solo-2019", "ser-2015", "solo-1984", "ser-1965", "ser-null", "solo-bad"),
        desc.items.map {
          when (it) {
            is LibraryEntry.SeriesEntry -> it.id
            is LibraryEntry.BookEntry -> it.book.id
            else -> error("unexpected")
          }
        },
      )
    }

  @Test
  fun `fetchAuthorsPage dedupes duplicate segments per book and fetchAuthorBooks matches exact segments with hideCompleted`() =
    runBlocking {
      val rows =
        listOf(
          CatalogBookEntity(
            id = "pern-collab",
            title = "Dragon's Kin",
            author = "Todd McCaffrey, Anne McCaffrey, anne mccaffrey",
            year = "2003",
            duration = 100.0,
            libraryId = "lib-1",
          ),
          CatalogBookEntity(
            id = "pern-1",
            title = "Dragonflight",
            author = "Anne McCaffrey",
            year = "1968",
            duration = 100.0,
            libraryId = "lib-1",
          ),
        )
      coEvery { catalogDao.fetchBooksRaw(any()) } returns rows

      val page =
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
        page.items,
      )

      coEvery { catalogDao.fetchBooksByAuthorLike("lib-1", "%Anne McCaffrey%") } returns rows
      coEvery { catalogDao.fetchBooksByAuthorLike("lib-1", "%Ann%") } returns rows

      assertEquals(
        listOf("pern-collab", "pern-1"),
        repository.fetchAuthorBooks("lib-1", "Anne McCaffrey").map { it.id },
      )
      assertTrue(repository.fetchAuthorBooks("lib-1", "Ann").isEmpty())
    }

  @Test
  fun `upsertBooks updates incoming publishedYear createdAt and updatedAt when present`() =
    runBlocking {
      val savedSlot = slot<List<CatalogBookEntity>>()
      coEvery { catalogDao.fetchBooksByIds(listOf("b1")) } returns emptyList()
      coEvery { catalogDao.upsertBooks(capture(savedSlot)) } returns Unit

      repository.upsertBooks(
        books =
          listOf(
            Book(
              id = "b1",
              subtitle = "Sub",
              series = "Children of Time #01",
              title = "Children of Time",
              author = "Adrian Tchaikovsky",
              publishedYear = "2017",
              createdAt = 500L,
              updatedAt = 800L,
            ),
          ),
        libraryId = "lib-1",
        now = 1_000L,
      )

      val saved = savedSlot.captured.single()
      assertEquals("2017", saved.year)
      assertEquals(500L, saved.addedAt)
      assertEquals(800L, saved.updatedAt)
    }

  @Test
  fun `hasCatalog checks fetchLastSyncedAt instead of row count`() =
    runBlocking {
      coEvery { catalogDao.fetchLastSyncedAt("lib-empty-synced") } returns 12_345L
      coEvery { catalogDao.fetchLastSyncedAt("lib-unsynced") } returns null

      assertTrue(repository.hasCatalog("lib-empty-synced"))
      assertFalse(repository.hasCatalog("lib-unsynced"))
      coVerify(exactly = 0) { catalogDao.countRaw(any()) }
    }

  @Test
  fun `fetchRecentBooks maps rows and guards invalid or zero durations`() =
    runBlocking {
      coEvery { catalogDao.fetchRecentProgressForLibrary("lib-1", 10) } returns
        listOf(
          CatalogProgressRow("b1", "Normal", "Sub", "Author", 200.0, "Saga #1", 50.0, false, 5_000L),
          CatalogProgressRow("b2", "Zero", null, "Author", 0.0, null, 15.0, false, 4_000L),
          CatalogProgressRow("b3", "NaN", null, "Author", Double.NaN, null, 15.0, false, 3_000L),
          CatalogProgressRow("b4", "Inf", null, "Author", Double.POSITIVE_INFINITY, null, 15.0, false, 2_000L),
          CatalogProgressRow("b5", "Over", null, "Author", 100.0, null, 150.0, false, 1_000L),
        )

      val recent = repository.fetchRecentBooks("lib-1", limit = 10)
      assertEquals(listOf("b1", "b2", "b3", "b4", "b5"), recent.map { it.id })
      assertEquals(listOf(25, 0, 0, 0, 100), recent.map { it.listenedPercentage })
      assertEquals("Saga #1", recent[0].seriesName)
      assertEquals(5_000L, recent[0].listenedLastUpdate)

      assertTrue(repository.fetchRecentBooks("lib-1", limit = 0).isEmpty())
    }

  @Test
  fun `fetchLibraryPage SERIES interleaves series and standalone books by TITLE`() =
    runBlocking {
      coEvery { catalogDao.fetchSeriesOfLibrary("lib-1") } returns
        listOf(
          CatalogSeriesEntity("ser-b", "lib-1", "Beta Saga", "Author", 2, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-d", "lib-1", "Delta Saga", "Author", 2, "[]", null, 0L, 0L),
        )
      coEvery { catalogDao.fetchStandaloneBooksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookEntity(id = "solo-a", title = "Alpha", duration = 100.0, libraryId = "lib-1"),
          CatalogBookEntity(id = "solo-c", title = "Charlie", duration = 100.0, libraryId = "lib-1"),
        )

      val asc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf("solo-a", "ser-b", "solo-c", "ser-d"),
        asc.items.map {
          when (it) {
            is LibraryEntry.SeriesEntry -> it.id
            is LibraryEntry.BookEntry -> it.book.id
            else -> error("unexpected")
          }
        },
      )

      val desc =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
          hideCompleted = false,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf("ser-d", "solo-c", "ser-b", "solo-a"),
        desc.items.map {
          when (it) {
            is LibraryEntry.SeriesEntry -> it.id
            is LibraryEntry.BookEntry -> it.book.id
            else -> error("unexpected")
          }
        },
      )
    }

  @Test
  fun `fetchLibraryPage SERIES hides finished standalone books and only hides series when all members are finished`() =
    runBlocking {
      coEvery { catalogDao.fetchSeriesOfLibrary("lib-1") } returns
        listOf(
          CatalogSeriesEntity("ser-done", "lib-1", "All Done", "Author", 2, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-partial", "lib-1", "Partial", "Author", 2, "[]", null, 0L, 0L),
          CatalogSeriesEntity("ser-unread", "lib-1", "Unread", "Author", 1, "[]", null, 0L, 0L),
        )
      coEvery { catalogDao.fetchBookSeriesLinksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookSeriesEntity("d1", "ser-done", "1"),
          CatalogBookSeriesEntity("d2", "ser-done", "2"),
          CatalogBookSeriesEntity("p1", "ser-partial", "1"),
          CatalogBookSeriesEntity("p2", "ser-partial", "2"),
          CatalogBookSeriesEntity("u1", "ser-unread", "1"),
        )
      coEvery { catalogDao.fetchSeriesBooksOfLibrary("lib-1") } returns emptyList()
      coEvery { catalogDao.fetchStandaloneBooksOfLibrary("lib-1") } returns
        listOf(
          CatalogBookEntity(id = "solo-done", title = "Solo Done", duration = 100.0, libraryId = "lib-1"),
          CatalogBookEntity(id = "solo-open", title = "Solo Open", duration = 100.0, libraryId = "lib-1"),
        )
      coEvery { catalogDao.fetchFinishedBookIdsForLibrary("lib-1") } returns listOf("d1", "d2", "p1", "solo-done")

      val hidden =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
          hideCompleted = true,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf("ser-partial", "solo-open", "ser-unread"),
        hidden.items.map {
          when (it) {
            is LibraryEntry.SeriesEntry -> it.id
            is LibraryEntry.BookEntry -> it.book.id
            else -> error("unexpected")
          }
        },
      )
    }

  @Test
  fun `fetchLibraryPage GENRE and NARRATOR apply hideCompleted SQL filter and split all narrators case-insensitively`() =
    runBlocking {
      val rows =
        listOf(
          CatalogBookEntity(
            id = "b-finished",
            title = "",
            narrator = "Only Finished",
            genresJson = """["Done Genre","Shared"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
          CatalogBookEntity(
            id = "b-open-1",
            title = "",
            narrator = "  Scott Brick , scott brick , Ray Porter , , Full Cast ",
            genresJson = """["Shared","Sci-Fi"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
          CatalogBookEntity(
            id = "b-open-2",
            title = "",
            narrator = "ray porter",
            genresJson = """["Sci-Fi"]""",
            duration = 0.0,
            libraryId = "lib-1",
          ),
        )
      val finishedIds = setOf("b-finished")
      val capturedQueries = mutableListOf<SupportSQLiteQuery>()
      coEvery { catalogDao.fetchBooksRaw(capture(capturedQueries)) } answers {
        val sql = firstArg<SupportSQLiteQuery>().sql
        if (sql.contains("media_progress") && sql.contains("isFinished = 1")) {
          rows.filterNot { it.id in finishedIds }
        } else {
          rows
        }
      }

      val genresHidden =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.GENRE,
          ordering = LibraryOrderingConfiguration.default,
          hideCompleted = true,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf(
          LibraryEntry.GenreEntry("Sci-Fi", "Sci-Fi", 2),
          LibraryEntry.GenreEntry("Shared", "Shared", 1),
        ),
        genresHidden.items,
      )

      val narratorsHidden =
        repository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.NARRATOR,
          ordering = LibraryOrderingConfiguration.default,
          hideCompleted = true,
          page = 0,
          pageSize = 20,
        )
      assertEquals(
        listOf(
          LibraryEntry.NarratorEntry("Full Cast", "Full Cast", 1),
          LibraryEntry.NarratorEntry("Ray Porter", "Ray Porter", 2),
          LibraryEntry.NarratorEntry("Scott Brick", "Scott Brick", 1),
        ),
        narratorsHidden.items,
      )

      assertTrue(capturedQueries.all { it.sql.contains("media_progress") && it.sql.contains("isFinished = 1") })
    }

  @Test
  fun `fetchGenreBooks and fetchNarratorBooks escape LIKE patterns and exact-match trimmed case-insensitively`() =
    runBlocking {
      val artBook =
        CatalogBookEntity(
          id = "b-art",
          title = "Art History",
          genresJson = """[" Art ","History"]""",
          duration = 100.0,
          libraryId = "lib-1",
        )
      val martialBook =
        CatalogBookEntity(id = "b-martial", title = "Karate", genresJson = """["Martial Arts"]""", duration = 100.0, libraryId = "lib-1")
      val specialGenreBook =
        CatalogBookEntity(
          id = "b-special",
          title = "Special",
          genresJson = """["100%_Sci\\Fi"]""",
          duration = 100.0,
          libraryId = "lib-1",
        )
      coEvery { catalogDao.fetchBooksByGenreLike("lib-1", "%art%") } returns listOf(artBook, martialBook)
      coEvery { catalogDao.fetchBooksByGenreLike("lib-1", """%100\%\_Sci\\\\Fi%""") } returns listOf(specialGenreBook)

      assertEquals(listOf("b-art"), repository.fetchGenreBooks("lib-1", "art").map { it.id })
      assertEquals(listOf("b-special"), repository.fetchGenreBooks("lib-1", """100%_Sci\Fi""").map { it.id })
      assertTrue(repository.fetchGenreBooks("lib-1", "   ").isEmpty())

      val raySolo =
        CatalogBookEntity(id = "n-ray", title = "Short", narrator = "Scott Brick,  Ray ", duration = 100.0, libraryId = "lib-1")
      val rayPorter =
        CatalogBookEntity(id = "n-porter", title = "Martian", narrator = "Ray Porter", duration = 100.0, libraryId = "lib-1")
      val specialNarrator =
        CatalogBookEntity(id = "n-special", title = "Spec", narrator = """100%_Nar\A""", duration = 100.0, libraryId = "lib-1")
      coEvery { catalogDao.fetchBooksByNarratorLike("lib-1", "%ray%") } returns listOf(raySolo, rayPorter)
      coEvery { catalogDao.fetchBooksByNarratorLike("lib-1", """%100\%\_Nar\\A%""") } returns listOf(specialNarrator)

      assertEquals(listOf("n-ray"), repository.fetchNarratorBooks("lib-1", "ray").map { it.id })
      assertEquals(listOf("n-special"), repository.fetchNarratorBooks("lib-1", """100%_Nar\A""").map { it.id })
      assertTrue(repository.fetchNarratorBooks("lib-1", "   ").isEmpty())
    }

  @Test
  fun `fetchLibraryPage caches grouping projections across pages and invalidates on writes and progress updates`() =
    runBlocking {
      coEvery { catalogDao.fetchLastSyncedAt("lib-1") } returns 1_000L
      val rows =
        listOf(
          CatalogBookEntity(id = "b1", title = "", genresJson = """["A","B","C"]""", duration = 0.0, libraryId = "lib-1"),
        )
      coEvery { catalogDao.fetchBooksRaw(any()) } returns rows

      val page0 = repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      val page1 = repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 1, 2)
      assertEquals(listOf("A", "B"), page0.items.map { (it as LibraryEntry.GenreEntry).name })
      assertEquals(listOf("C"), page1.items.map { (it as LibraryEntry.GenreEntry).name })
      assertEquals(3, page0.totalItems)
      coVerify(exactly = 1) { catalogDao.fetchBooksRaw(any()) }

      // Progress invalidation clears hideCompleted = true entries while keeping hideCompleted = false
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, true, 0, 2)
      coVerify(exactly = 2) { catalogDao.fetchBooksRaw(any()) }

      // Changing ordering on name-sorted groupings (GENRE/NARRATOR/AUTHOR) reuses the same cache entry
      repository.fetchLibraryPage(
        "lib-1",
        LibraryGrouping.GENRE,
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING),
        false,
        0,
        2,
      )
      coVerify(exactly = 2) { catalogDao.fetchBooksRaw(any()) }

      repository.invalidateHideCompletedGroupingCache("lib-1")
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 2) { catalogDao.fetchBooksRaw(any()) }
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, true, 0, 2)
      coVerify(exactly = 3) { catalogDao.fetchBooksRaw(any()) }

      repository.applyRemoteProgress("lib-1", emptyList(), emptySet())
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 3) { catalogDao.fetchBooksRaw(any()) }
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, true, 0, 2)
      coVerify(exactly = 4) { catalogDao.fetchBooksRaw(any()) }

      // upsertBooks invalidates all entries for the library
      repository.upsertBooks(listOf(Book("b2", null, null, "Two", "Author")), "lib-1", 2_000L)
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 5) { catalogDao.fetchBooksRaw(any()) }

      // clearAll invalidates everything
      repository.clearAll()
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 6) { catalogDao.fetchBooksRaw(any()) }

      // Switching libraries evicts prior library cache entries
      coEvery { catalogDao.fetchLastSyncedAt("lib-2") } returns 2_000L
      repository.fetchLibraryPage("lib-2", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 7) { catalogDao.fetchBooksRaw(any()) }
      repository.fetchLibraryPage("lib-1", LibraryGrouping.GENRE, LibraryOrderingConfiguration.default, false, 0, 2)
      coVerify(exactly = 8) { catalogDao.fetchBooksRaw(any()) }
    }

  @Test
  fun `applyRemoteProgress excludes media_progress rows updated at or after fetchStartedAt from staleIds`() =
    runBlocking {
      val finishedMarkDao = mockk<CachedFinishedMarkDao>(relaxed = true)
      val repoWithMarks = CatalogRepository(catalogDao, converter, cachedBookDao, finishedMarkDao)

      coEvery { catalogDao.fetchBookIdsForLibrary("lib-1") } returns
        listOf("b-remote", "b-old-stale", "b-boundary", "b-newer", "b-no-local")
      coEvery { cachedBookDao.fetchBookIdsForLibrary("lib-1") } returns emptyList()
      coEvery { cachedBookDao.fetchMediaProgress(any<List<String>>()) } answers {
        val requested = firstArg<List<String>>().toSet()
        listOf(
          MediaProgressEntity("b-old-stale", 20.0, false, lastUpdate = 999L),
          MediaProgressEntity("b-boundary", 30.0, false, lastUpdate = 1_000L),
          MediaProgressEntity("b-newer", 40.0, true, lastUpdate = 1_050L),
        ).filter { it.bookId in requested }
      }

      val deletedProgressSlot = slot<List<String>>()
      coEvery { cachedBookDao.deleteMediaProgress(capture(deletedProgressSlot)) } returns 2
      val clearedMarksSlot = slot<List<String>>()
      coEvery { finishedMarkDao.deleteSyncedByIds(capture(clearedMarksSlot)) } returns 2

      repoWithMarks.applyRemoteProgress(
        libraryId = "lib-1",
        progress = listOf(BookProgress("b-remote", 50.0, 0.5, isFinished = true, lastUpdate = 900L)),
        pendingBookIds = emptySet(),
        fetchStartedAt = 1_000L,
      )

      assertEquals(setOf("b-old-stale", "b-no-local"), deletedProgressSlot.captured.toSet())
      assertEquals(setOf("b-old-stale", "b-no-local"), clearedMarksSlot.captured.toSet())
    }
}
