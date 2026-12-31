package org.grakovne.lissen.content.cache.persistent.api

import androidx.sqlite.db.SupportSQLiteQuery
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.content.cache.persistent.OfflineBookStorageProperties
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityDetailedConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityRecentConverter
import org.grakovne.lissen.content.cache.persistent.converter.MediaProgressEntityConverter
import org.grakovne.lissen.content.cache.persistent.dao.CachedBookDao
import org.grakovne.lissen.content.cache.persistent.entity.BookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CachedBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.GroupedEntry
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.cache.persistent.entity.NameGroupEntry
import org.grakovne.lissen.content.cache.persistent.entity.PlaylistGroupEntry
import org.grakovne.lissen.content.cache.persistent.entity.PlaylistMemberEntry
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.PlaylistItem
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CachedBookRepositoryTest {
  private val bookDao = mockk<CachedBookDao>(relaxed = true)
  private val properties = mockk<OfflineBookStorageProperties>(relaxed = true)
  private val cachedBookEntityDetailedConverter = mockk<CachedBookEntityDetailedConverter>(relaxed = true)
  private val cachedBookEntityRecentConverter = mockk<CachedBookEntityRecentConverter>(relaxed = true)
  private val mediaProgressEntityConverter = mockk<MediaProgressEntityConverter>(relaxed = true)
  private val cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true)
  private val preferences = mockk<LibraryPreferences>(relaxed = true)

  private lateinit var repository: CachedBookRepository

  @BeforeEach
  fun setup() {
    every { preferences.getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
    every { preferences.getHideCompleted() } returns false

    repository =
      CachedBookRepository(
        bookDao = bookDao,
        properties = properties,
        cachedBookEntityConverter = CachedBookEntityConverter(),
        cachedBookEntityDetailedConverter = cachedBookEntityDetailedConverter,
        cachedBookEntityRecentConverter = cachedBookEntityRecentConverter,
        mediaProgressEntityConverter = mediaProgressEntityConverter,
        cachedLibraryRepository = cachedLibraryRepository,
        preferences = preferences,
      )
  }

  private fun seriesJson(
    title: String,
    sequence: String,
    id: String,
  ) = """[{"title":"$title","sequence":"$sequence","id":"$id"}]"""

  private fun entity(
    id: String,
    author: String? = null,
    seriesId: String? = null,
    seriesJson: String? = null,
  ) = BookEntity(
    id = id,
    title = "Title $id",
    subtitle = null,
    author = author,
    narrator = null,
    year = null,
    abstract = null,
    publisher = null,
    duration = 0,
    libraryId = LIBRARY_ID,
    seriesJson = seriesJson,
    seriesNames = null,
    seriesId = seriesId,
    createdAt = 0L,
    updatedAt = 0L,
  )

  private fun stubGrouped(
    headers: List<GroupedEntry>,
    books: List<BookEntity>,
  ) {
    val byId = books.associateBy { it.id }
    val bySeries = books.filter { it.seriesId != null }.groupBy { it.seriesId }

    coEvery { bookDao.countRaw(any()) } returns headers.size
    coEvery { bookDao.fetchGroupedEntries(any()) } returns headers
    coEvery { bookDao.fetchBooksByIds(any()) } answers { firstArg<List<String>>().mapNotNull { byId[it] } }
    coEvery { bookDao.fetchBooksBySeriesIds(any()) } answers { firstArg<List<String>>().flatMap { bySeries[it].orEmpty() } }
  }

  @Test
  fun `empty library produces no entries`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 0

      assertTrue(repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null).items.isEmpty())
    }

  @Test
  fun `books of the same series collapse into a single series entry`() =
    runBlocking {
      stubGrouped(
        headers =
          listOf(
            GroupedEntry(groupKey = "ser-dune", seriesId = "ser-dune", bookCount = 4),
            GroupedEntry(groupKey = "s1", seriesId = null, bookCount = 1),
          ),
        books =
          listOf(
            entity("b1", author = "Frank Herbert", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "1", "ser-dune")),
            entity("b2", author = "Frank Herbert, Brian Herbert", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "2", "ser-dune")),
            entity("b3", author = "Frank Herbert", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "3", "ser-dune")),
            entity("b4", author = "Kevin Anderson", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "4", "ser-dune")),
            entity("s1", author = "Andy Weir"),
          ),
      )

      val entries = repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null).items

      assertEquals(2, entries.size)

      val series = entries[0] as LibraryEntry.SeriesEntry
      assertEquals("ser-dune", series.id)
      assertEquals("Dune", series.title)
      assertEquals("Frank Herbert, Brian Herbert, Kevin Anderson", series.author)
      assertEquals(4, series.bookCount)
      assertEquals(listOf("b1", "b2", "b3", "b4"), series.coverItemIds)

      val standalone = entries[1] as LibraryEntry.BookEntry
      assertEquals("s1", standalone.book.id)
    }

  @Test
  fun `series title falls back to series id when series json is missing`() =
    runBlocking {
      stubGrouped(
        headers = listOf(GroupedEntry(groupKey = "ser-x", seriesId = "ser-x", bookCount = 1)),
        books = listOf(entity("b1", seriesId = "ser-x", seriesJson = null)),
      )

      val series =
        repository
          .fetchLibraryGrouped(
            LIBRARY_ID,
            pageSize = 20,
            pageNumber = 0,
            libraryType = null,
          ).items
          .single() as LibraryEntry.SeriesEntry
      assertEquals("ser-x", series.title)
    }

  @Test
  fun `standalone books keep the page order`() =
    runBlocking {
      stubGrouped(
        headers =
          listOf(
            GroupedEntry(groupKey = "a", seriesId = null, bookCount = 1),
            GroupedEntry(groupKey = "b", seriesId = null, bookCount = 1),
            GroupedEntry(groupKey = "c", seriesId = null, bookCount = 1),
          ),
        books = listOf(entity("a"), entity("b"), entity("c")),
      )

      val entries = repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null).items
      assertEquals(
        listOf("a", "b", "c"),
        entries.map { (it as LibraryEntry.BookEntry).book.id },
      )
    }

  @Test
  fun `total reflects the number of groups, not books`() =
    runBlocking {
      stubGrouped(
        headers = listOf(GroupedEntry(groupKey = "ser", seriesId = "ser", bookCount = 5)),
        books = (1..5).map { entity("b$it", seriesId = "ser", seriesJson = seriesJson("Series", "$it", "ser")) },
      )

      val page = repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      assertEquals(1, page.totalItems)
      assertEquals(1, page.items.size)
    }

  @Test
  fun `fetchSeriesItems returns only books of the requested series`() =
    runBlocking {
      coEvery { bookDao.fetchCachedBooks(any()) } returns
        listOf(
          entity("b1", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "1", "ser-dune")),
          entity("b2", seriesId = "ser-dune", seriesJson = seriesJson("Dune", "2", "ser-dune")),
        )

      val books = repository.fetchSeriesItems(LIBRARY_ID, "ser-dune", libraryType = null)
      assertEquals(listOf("b1", "b2"), books.map { it.id })
    }

  @Test
  fun `fetchSeriesItems matches secondary series in seriesJson and post-filters substring false positives`() =
    runBlocking {
      // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — Night Fall (aaf3c755-4065-42ea-8538-32c7e97754c4)
      // belongs to Secret Histories (Eddie Drood) #12 (primary seriesId) and Nightside #13 (2nd entry in seriesJson).
      val nightFallJson =
        """[{"title":"Secret Histories (Eddie Drood)","sequence":"12","id":"ser-sh"},{"title":"Nightside","sequence":"13","id":"ser-ns"}]"""
      val falsePositiveJson =
        """[{"title":"Nightside Extended","sequence":"1","id":"ser-ns-extra"}]"""
      val querySlot = slot<SupportSQLiteQuery>()
      coEvery { bookDao.fetchCachedBooks(capture(querySlot)) } returns
        listOf(
          entity("nf", author = "Simon R. Green", seriesId = "ser-sh", seriesJson = nightFallJson),
          entity("other", author = "Simon R. Green", seriesId = "ser-ns-extra", seriesJson = falsePositiveJson),
        )

      val books = repository.fetchSeriesItems(LIBRARY_ID, "ser-ns", libraryType = LibraryType.LIBRARY)

      assertTrue(querySlot.captured.sql.contains("seriesJson LIKE ?"))
      assertEquals(listOf("nf"), books.map { it.id })
      assertEquals("Secret Histories (Eddie Drood) #12, Nightside #13", books.single().series)
    }

  @Test
  fun `series carries all cover ids and leaves capping to the view`() =
    runBlocking {
      stubGrouped(
        headers = listOf(GroupedEntry(groupKey = "ser", seriesId = "ser", bookCount = 5)),
        books = (1..5).map { entity("b$it", seriesId = "ser", seriesJson = seriesJson("Series", "$it", "ser")) },
      )

      val series = repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null).items.single()
      assertInstanceOf(LibraryEntry.SeriesEntry::class.java, series)
      assertEquals(listOf("b1", "b2", "b3", "b4", "b5"), (series as LibraryEntry.SeriesEntry).coverItemIds)
      assertEquals(5, series.bookCount)
    }

  @Test
  fun `maps author rows into paged author entries`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 2
      coEvery { bookDao.fetchNameGroupEntries(any()) } returns
        listOf(
          NameGroupEntry(name = "Andy Weir", bookCount = 1),
          NameGroupEntry(name = "Frank Herbert", bookCount = 2),
        )

      val page = repository.fetchAuthorsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      assertEquals(2, page.totalItems)
      assertEquals(2, page.items.size)

      val first = page.items[0] as LibraryEntry.AuthorEntry
      assertEquals("Andy Weir", first.id)
      assertEquals(1, first.bookCount)

      val second = page.items[1] as LibraryEntry.AuthorEntry
      assertEquals("Frank Herbert", second.id)
      assertEquals(2, second.bookCount)
    }

  @Test
  fun `maps genre and narrator rows into entries identified by name`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 1
      coEvery { bookDao.fetchNameGroupEntries(any()) } returns listOf(NameGroupEntry(name = "Fantasy", bookCount = 3))

      val genres = repository.fetchGenresGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      assertEquals(listOf(LibraryEntry.GenreEntry(id = "Fantasy", name = "Fantasy", bookCount = 3)), genres.items)

      val narrators = repository.fetchNarratorsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      assertEquals(listOf(LibraryEntry.NarratorEntry(id = "Fantasy", name = "Fantasy", bookCount = 3)), narrators.items)
    }

  @Test
  fun `author grouping hides completed books only for library type`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      val queries = mutableListOf<SupportSQLiteQuery>()
      coEvery { bookDao.countRaw(capture(queries)) } returns 0

      repository.fetchAuthorsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = LibraryType.LIBRARY)
      repository.fetchAuthorsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = LibraryType.PODCAST)

      assertTrue(queries[0].sql.contains("isFinished"))
      assertFalse(queries[1].sql.contains("isFinished"))
    }

  @Test
  fun `empty author grouping skips the page query`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 0

      val page = repository.fetchAuthorsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      assertEquals(0, page.totalItems)
      assertTrue(page.items.isEmpty())
      coVerify(exactly = 0) { bookDao.fetchNameGroupEntries(any()) }
    }

  @Test
  fun `fetchAuthorItems filters by author key in sql`() =
    runBlocking {
      val query = slot<SupportSQLiteQuery>()
      coEvery { bookDao.fetchCachedBooks(capture(query)) } returns
        listOf(
          entity("b1", author = "Frank Herbert"),
          entity("b3", author = "Frank Herbert, Brian Herbert"),
        )

      val books = repository.fetchAuthorItems(LIBRARY_ID, "Frank Herbert", libraryType = null)
      assertEquals(listOf("b1", "b3"), books.map { it.id })
      assertTrue(query.captured.sql.contains("WHERE libraryId = ?"))
      assertTrue(query.captured.sql.contains("instr(author, ',')"))
    }

  @Test
  fun `series items including finished skip the hide completed filter`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      val queries = mutableListOf<SupportSQLiteQuery>()
      coEvery { bookDao.fetchCachedBooks(capture(queries)) } returns emptyList()

      repository.fetchSeriesItems(LIBRARY_ID, "ser", libraryType = LibraryType.LIBRARY, includeFinished = true)
      repository.fetchSeriesItems(LIBRARY_ID, "ser", libraryType = LibraryType.LIBRARY)

      assertFalse(queries[0].sql.contains("isFinished"))
      assertTrue(queries[1].sql.contains("isFinished"))
    }

  @Test
  fun `series and author drill-down hide completed only for library type`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      val queries = mutableListOf<SupportSQLiteQuery>()
      coEvery { bookDao.fetchCachedBooks(capture(queries)) } returns emptyList()

      repository.fetchSeriesItems(LIBRARY_ID, "ser", libraryType = LibraryType.LIBRARY)
      repository.fetchSeriesItems(LIBRARY_ID, "ser", libraryType = LibraryType.PODCAST)
      repository.fetchAuthorItems(LIBRARY_ID, "author", libraryType = LibraryType.LIBRARY)
      repository.fetchAuthorItems(LIBRARY_ID, "author", libraryType = LibraryType.PODCAST)

      assertTrue(queries[0].sql.contains("isFinished"))
      assertFalse(queries[1].sql.contains("isFinished"))
      assertTrue(queries[2].sql.contains("isFinished"))
      assertFalse(queries[3].sql.contains("isFinished"))
    }

  @Test
  fun `provideBookCover delegates to properties`() {
    val file = java.io.File("cover.img")
    every { properties.provideBookCoverPath("book-1") } returns file

    assertEquals(file, repository.provideBookCover("book-1"))
  }

  @Test
  fun `provideAuthorCover delegates to properties`() {
    val file = java.io.File("author.img")
    every { properties.provideAuthorImagePath("Author") } returns file

    assertEquals(file, repository.provideAuthorCover("Author"))
  }

  @Test
  fun `removeBook deletes progress and the book when it exists`() =
    runBlocking {
      val book = entity("b1")
      coEvery { bookDao.fetchBook("b1") } returns book

      repository.removeBook("b1")

      coVerify { bookDao.deleteMediaProgress("b1") }
      coVerify { bookDao.deleteBook(book) }
    }

  @Test
  fun `removeBook does nothing when the book does not exist`() =
    runBlocking {
      coEvery { bookDao.fetchBook("missing") } returns null

      repository.removeBook("missing")

      coVerify(exactly = 0) { bookDao.deleteBook(any()) }
    }

  @Test
  fun `cacheBook delegates to the dao`() =
    runBlocking {
      val item =
        DetailedItem(
          id = "b1",
          title = "Title",
          subtitle = null,
          author = null,
          narrator = null,
          publisher = null,
          series = emptyList(),
          year = null,
          abstract = null,
          files = emptyList(),
          chapters = emptyList(),
          progress = null,
          libraryId = LIBRARY_ID,
          localProvided = false,
          createdAt = 0L,
          updatedAt = 0L,
        )

      repository.cacheBook(item, emptyList(), emptyList())

      coVerify { bookDao.upsertCachedBook(item, emptyList(), emptyList()) }
    }

  @Test
  fun `cacheBook stores the item in the canonical order with the progress translated`() =
    runBlocking {
      val playing =
        orderedItem(
          listOf(
            orderedChapter("c1", index = 1, publishedAt = 2L),
            orderedChapter("c0", index = 0, publishedAt = 1L),
          ),
          currentTime = 15.0,
        )
      val bookSlot = slot<DetailedItem>()
      coEvery { bookDao.upsertCachedBook(capture(bookSlot), any(), any()) } returns Unit

      repository.cacheBook(playing, emptyList(), emptyList())

      assertEquals(listOf("c0", "c1"), bookSlot.captured.chapters.map { it.id })
      assertEquals(listOf("f-c0", "f-c1"), bookSlot.captured.files.map { it.id })
      assertEquals(listOf(0.0, 10.0), bookSlot.captured.chapters.map { it.start })

      assertEquals(5.0, bookSlot.captured.progress?.currentTime)
    }

  @Test
  fun `syncProgress writes the canonical position and pins an overshoot to the end`() =
    runBlocking {
      val playing =
        orderedItem(
          listOf(
            orderedChapter("c1", index = 1, publishedAt = 2L),
            orderedChapter("c0", index = 0, publishedAt = 1L),
          ),
          currentTime = null,
        )
      val progressSlot = slot<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(progressSlot)) } returns Unit

      repository.syncProgress(playing, PlaybackProgress(currentChapterTime = 5.0, currentTotalTime = 5.0))
      assertEquals(15.0, progressSlot.captured.currentTime)
      assertFalse(progressSlot.captured.isFinished)

      repository.syncProgress(playing, PlaybackProgress(currentChapterTime = 10.3, currentTotalTime = 20.3))
      assertEquals(20.0, progressSlot.captured.currentTime)
      assertTrue(progressSlot.captured.isFinished)

      repository.syncProgress(playing, PlaybackProgress(currentChapterTime = 9.9, currentTotalTime = 9.9))
      assertEquals(19.9, progressSlot.captured.currentTime, 1e-9)
      assertFalse(progressSlot.captured.isFinished)

      repository.syncProgress(playing, PlaybackProgress(currentChapterTime = 5.0, currentTotalTime = 5.0), markedFinished = true)
      assertTrue(progressSlot.captured.isFinished)
    }

  private fun orderedChapter(
    id: String,
    index: Int,
    publishedAt: Long?,
  ) = PlayingChapter(
    id = id,
    title = id,
    start = 0.0,
    end = 10.0,
    duration = 10.0,
    available = true,
    podcastEpisodeState = null,
    index = index,
    publishedAt = publishedAt,
  )

  private fun orderedItem(
    chapters: List<PlayingChapter>,
    currentTime: Double?,
  ): DetailedItem {
    var accumulated = 0.0
    val bounded =
      chapters.map {
        val start = accumulated
        accumulated += it.duration
        it.copy(start = start, end = accumulated)
      }

    return DetailedItem(
      id = "b1",
      title = "Title",
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = bounded.map { BookFile(id = "f-${it.id}", name = it.id, duration = it.duration, size = 0, mimeType = "audio/mpeg") },
      chapters = bounded,
      progress = currentTime?.let { MediaProgress(currentTime = it, isFinished = false, lastUpdate = 1L) },
      libraryId = LIBRARY_ID,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
      libraryType = LibraryType.PODCAST,
    )
  }

  @Test
  fun `provideCacheState by book id delegates to the dao`() {
    val flow = kotlinx.coroutines.flow.flowOf(true)
    every { bookDao.isBookCached("b1") } returns flow

    assertEquals(flow, repository.provideCacheState("b1"))
  }

  @Test
  fun `provideCacheState by book and chapter id delegates to the dao`() {
    val flow = kotlinx.coroutines.flow.flowOf(false)
    every { bookDao.isBookChapterCached("b1", "ch-1") } returns flow

    assertEquals(flow, repository.provideCacheState("b1", "ch-1"))
  }

  @Test
  fun `fetchCachedItems maps cached entries through the detailed converter`() =
    runBlocking {
      val cached = mockk<CachedBookEntity>(relaxed = true)
      val detailed = mockk<DetailedItem>()
      coEvery { bookDao.fetchCachedItems() } returns listOf(cached)
      every { cached.detailedBook.libraryId } returns LIBRARY_ID
      coEvery { cachedLibraryRepository.fetchLibraryTypes() } returns mapOf(LIBRARY_ID to LibraryType.LIBRARY)
      every {
        cachedBookEntityDetailedConverter.apply(
          entity = cached,
          libraryType = LibraryType.LIBRARY,
        )
      } returns detailed

      assertEquals(listOf(detailed), repository.fetchCachedItems())
    }

  @Test
  fun `fetchCachedItems with paging maps cached entries through the detailed converter`() =
    runBlocking {
      val cached = mockk<CachedBookEntity>(relaxed = true)
      val detailed = mockk<DetailedItem>()
      coEvery { bookDao.fetchCachedItems(pageSize = 20, pageNumber = 0) } returns listOf(cached)
      every { cached.detailedBook.libraryId } returns LIBRARY_ID
      coEvery { cachedLibraryRepository.fetchLibraryTypes() } returns mapOf(LIBRARY_ID to LibraryType.PODCAST)
      every {
        cachedBookEntityDetailedConverter.apply(
          entity = cached,
          libraryType = LibraryType.PODCAST,
        )
      } returns detailed

      assertEquals(listOf(detailed), repository.fetchCachedItems(pageSize = 20, pageNumber = 0))
    }

  @Test
  fun `fetchCachedItems falls back to the active library type when the library table misses the library`() =
    runBlocking {
      val cached = mockk<CachedBookEntity>(relaxed = true)
      val detailed = mockk<DetailedItem>()
      coEvery { bookDao.fetchCachedItems() } returns listOf(cached)
      every { cached.detailedBook.libraryId } returns LIBRARY_ID
      coEvery { cachedLibraryRepository.fetchLibraryTypes() } returns emptyMap()
      every { preferences.getPreferredLibrary() } returns Library(LIBRARY_ID, "Library", LibraryType.PODCAST)
      every {
        cachedBookEntityDetailedConverter.apply(
          entity = cached,
          libraryType = LibraryType.PODCAST,
        )
      } returns detailed

      assertEquals(listOf(detailed), repository.fetchCachedItems())
    }

  @Test
  fun `countCachedItems delegates to the dao`() =
    runBlocking {
      coEvery { bookDao.fetchCachedItemsCount() } returns 7

      assertEquals(7, repository.countCachedItems())
    }

  @Test
  fun `fetchLatestUpdate delegates to the dao`() =
    runBlocking {
      coEvery { bookDao.fetchLatestUpdate(LIBRARY_ID) } returns 12345L

      assertEquals(12345L, repository.fetchLatestUpdate(LIBRARY_ID))
    }

  @Test
  fun `countBooks delegates to the dao`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 3

      assertEquals(3, repository.countBooks(LIBRARY_ID, libraryType = null))
    }

  @Test
  fun `fetchBooks maps results through the converter respecting hideCompleted`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      coEvery { bookDao.fetchCachedBooks(any()) } returns listOf(entity("b1"), entity("b2"))

      val books = repository.fetchBooks(LIBRARY_ID, pageNumber = 0, pageSize = 20, libraryType = null)

      assertEquals(listOf("b1", "b2"), books.map { it.id })
    }

  @Test
  fun `searchBooks maps results through the converter`() =
    runBlocking {
      coEvery { bookDao.searchBooks(any()) } returns listOf(entity("b1"))

      val books = repository.searchBooks(LIBRARY_ID, "query", limit = 20)

      assertEquals(listOf("b1"), books.map { it.id })
    }

  @Test
  fun `fetchRecentBooks pairs each book with its own progress`() =
    runBlocking {
      val book1 = entity("b1")
      val book2 = entity("b2")
      coEvery { bookDao.fetchRecentlyListenedCachedBooks(libraryId = LIBRARY_ID) } returns listOf(book1, book2)
      coEvery { bookDao.fetchMediaProgress(listOf("b1", "b2")) } returns
        listOf(
          MediaProgressEntity(
            bookId = "b1",
            currentTime = 10.0,
            isFinished = false,
            lastUpdate = 100L,
          ),
        )
      val recent1 = mockk<RecentBook>()
      val recent2 = mockk<RecentBook>()
      every { cachedBookEntityRecentConverter.apply(book1, 100L to 10.0) } returns recent1
      every { cachedBookEntityRecentConverter.apply(book2, null) } returns recent2

      val result = repository.fetchRecentBooks(LIBRARY_ID)

      assertEquals(listOf(recent1, recent2), result)
    }

  @Test
  fun `fetchBook maps the cached entity through the detailed converter`() =
    runBlocking {
      val cached = mockk<CachedBookEntity>(relaxed = true)
      val detailed = mockk<DetailedItem>()
      coEvery { bookDao.fetchCachedBook("b1") } returns cached
      every { cached.detailedBook.libraryId } returns LIBRARY_ID
      coEvery { cachedLibraryRepository.fetchLibraryType(LIBRARY_ID) } returns LibraryType.LIBRARY
      every {
        cachedBookEntityDetailedConverter.apply(
          entity = cached,
          libraryType = LibraryType.LIBRARY,
        )
      } returns detailed

      assertEquals(detailed, repository.fetchBook("b1"))
    }

  @Test
  fun `fetchBook falls back to the active library type when the library table misses the library`() =
    runBlocking {
      val cached = mockk<CachedBookEntity>(relaxed = true)
      val detailed = mockk<DetailedItem>()
      coEvery { bookDao.fetchCachedBook("b1") } returns cached
      every { cached.detailedBook.libraryId } returns LIBRARY_ID
      coEvery { cachedLibraryRepository.fetchLibraryType(LIBRARY_ID) } returns null
      every { preferences.getPreferredLibrary() } returns Library(LIBRARY_ID, "Library", LibraryType.PODCAST)
      every {
        cachedBookEntityDetailedConverter.apply(
          entity = cached,
          libraryType = LibraryType.PODCAST,
        )
      } returns detailed

      assertEquals(detailed, repository.fetchBook("b1"))
    }

  @Test
  fun `fetchBook returns null when there is no cached entity`() =
    runBlocking {
      coEvery { bookDao.fetchCachedBook("missing") } returns null

      assertEquals(null, repository.fetchBook("missing"))
    }

  @Test
  fun `fetchMediaProgress maps the entity through the converter when present`() =
    runBlocking {
      val entity =
        MediaProgressEntity(
          bookId = "b1",
          currentTime = 5.0,
          isFinished = false,
          lastUpdate = 1L,
        )
      val progress = mockk<MediaProgress>()
      coEvery { bookDao.fetchMediaProgress("b1") } returns entity
      every { mediaProgressEntityConverter.apply(entity) } returns progress

      assertEquals(progress, repository.fetchMediaProgress("b1"))
    }

  @Test
  fun `fetchMediaProgress returns null when there is no stored progress`() =
    runBlocking {
      coEvery { bookDao.fetchMediaProgress("b1") } returns null

      assertEquals(null, repository.fetchMediaProgress("b1"))
    }

  @Test
  fun `syncProgress marks the item finished when total time matches the sum of chapter durations`() =
    runBlocking {
      val item =
        DetailedItem(
          id = "b1",
          title = "Title",
          subtitle = null,
          author = null,
          narrator = null,
          publisher = null,
          series = emptyList(),
          year = null,
          abstract = null,
          files = emptyList(),
          chapters =
            listOf(
              PlayingChapter(
                id = "c1",
                title = "Chapter 1",
                start = 0.0,
                end = 60.0,
                duration = 60.0,
                available = true,
                podcastEpisodeState = null,
              ),
            ),
          progress = null,
          libraryId = LIBRARY_ID,
          localProvided = false,
          createdAt = 0L,
          updatedAt = 0L,
        )
      val progressSlot = slot<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(progressSlot)) } returns Unit

      repository.syncProgress(
        item,
        PlaybackProgress(currentChapterTime = 60.0, currentTotalTime = 60.0),
      )

      assertTrue(progressSlot.captured.isFinished)
      assertEquals("b1", progressSlot.captured.bookId)
      assertEquals(60.0, progressSlot.captured.currentTime)
    }

  @Test
  fun `syncProgress marks the item unfinished when total time is below the chapter sum`() =
    runBlocking {
      val item =
        DetailedItem(
          id = "b1",
          title = "Title",
          subtitle = null,
          author = null,
          narrator = null,
          publisher = null,
          series = emptyList(),
          year = null,
          abstract = null,
          files = emptyList(),
          chapters =
            listOf(
              PlayingChapter(
                id = "c1",
                title = "Chapter 1",
                start = 0.0,
                end = 60.0,
                duration = 60.0,
                available = true,
                podcastEpisodeState = null,
              ),
            ),
          progress = null,
          libraryId = LIBRARY_ID,
          localProvided = false,
          createdAt = 0L,
          updatedAt = 0L,
        )
      val progressSlot = slot<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(progressSlot)) } returns Unit

      repository.syncProgress(
        item,
        PlaybackProgress(currentChapterTime = 30.0, currentTotalTime = 30.0),
      )

      assertFalse(progressSlot.captured.isFinished)
    }

  private fun member(
    playlistId: String,
    bookId: String,
    episodeId: String? = null,
    episodeTitle: String? = null,
    position: Int,
  ) = PlaylistMemberEntry(playlistId = playlistId, bookId = bookId, episodeId = episodeId, episodeTitle = episodeTitle, position = position)

  @Test
  fun `playlist grouping maps the cached rows into playlist entries`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 1
      coEvery { bookDao.fetchPlaylistGroupEntries(any()) } returns listOf(PlaylistGroupEntry(id = "pl-1", name = "Commute"))
      coEvery { bookDao.fetchPlaylistMemberEntries(any()) } returns
        listOf(
          member("pl-1", "p1", episodeId = "e1", episodeTitle = "Monday", position = 0),
          member("pl-1", "b2", position = 1),
          member("pl-1", "p1", episodeId = "e2", episodeTitle = "Tuesday", position = 2),
        )
      coEvery { bookDao.fetchBooksByIds(listOf("p1", "b2")) } returns listOf(entity("b2", author = "Andy Weir"), entity("p1"))

      val playlists = repository.fetchPlaylistsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)
      val commute = playlists.items.single() as LibraryEntry.PlaylistEntry

      assertEquals("Commute", commute.name)
      assertEquals(3, commute.itemCount)
      assertEquals(listOf("p1", "b2"), commute.coverItemIds)
      assertEquals(
        listOf(
          PlaylistItem.EpisodeItem(book = commute.items[0].book, episodeId = "e1", title = "Monday"),
          PlaylistItem.BookItem(commute.items[1].book),
          PlaylistItem.EpisodeItem(book = commute.items[2].book, episodeId = "e2", title = "Tuesday"),
        ),
        commute.items,
      )
      assertEquals(listOf("p1", "b2", "p1"), commute.items.map { it.book.id })
      assertEquals("Andy Weir", commute.items[1].book.author)
      assertEquals(1, playlists.totalItems)
    }

  @Test
  fun `empty playlist grouping skips the page query`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 0

      val playlists = repository.fetchPlaylistsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null)

      assertTrue(playlists.items.isEmpty())
      coVerify(exactly = 0) { bookDao.fetchPlaylistGroupEntries(any()) }
    }

  @Test
  fun `playlist grouping hides completed books only for library type`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      val queries = mutableListOf<SupportSQLiteQuery>()
      coEvery { bookDao.countRaw(capture(queries)) } returns 0

      repository.fetchPlaylistsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = LibraryType.LIBRARY)
      repository.fetchPlaylistsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = LibraryType.PODCAST)

      assertTrue(queries[0].sql.contains("isFinished"))
      assertFalse(queries[1].sql.contains("isFinished"))
    }

  @Test
  fun `playlist grouping without cached members yields a playlist without rows`() =
    runBlocking {
      coEvery { bookDao.countRaw(any()) } returns 1
      coEvery { bookDao.fetchPlaylistGroupEntries(any()) } returns listOf(PlaylistGroupEntry(id = "pl-1", name = "Commute"))
      coEvery { bookDao.fetchPlaylistMemberEntries(any()) } returns emptyList()

      val commute = repository.fetchPlaylistsGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = null).items.single()

      assertTrue((commute as LibraryEntry.PlaylistEntry).items.isEmpty())
    }

  @Test
  fun `fetchDownloadedIds chunks the request and returns the ids found`() =
    runBlocking {
      val ids = (1..1005).map { "b$it" }
      coEvery { bookDao.fetchBookIds(any()) } answers { firstArg<List<String>>().take(1) }

      val found = repository.fetchDownloadedIds(ids)

      assertEquals(setOf("b1", "b1000"), found)
      coVerify(exactly = 2) { bookDao.fetchBookIds(any()) }
    }

  @Test
  fun `fetchBookProgressMap maps local media progress including progressId to BookProgress`() =
    runBlocking {
      coEvery { bookDao.fetchMediaProgress(listOf("b1", "b2")) } returns
        listOf(
          MediaProgressEntity("b1", 30.0, false, 500L, progressId = "mp-b1"),
          MediaProgressEntity("b2", 0.0, true, 900L, progressId = null),
        )

      assertEquals(
        mapOf(
          "b1" to BookProgress("b1", 30.0, 0.0, false, 500L, progressId = "mp-b1"),
          "b2" to BookProgress("b2", 0.0, 0.0, true, 900L, progressId = null),
        ),
        repository.fetchBookProgressMap(listOf("b1", "b2")),
      )
    }

  @Test
  fun `applyMediaProgress preserves existing progressId when marking finished and clears on mark new`() =
    runBlocking {
      coEvery { bookDao.fetchMediaProgress(listOf("b1")) } returns
        listOf(MediaProgressEntity("b1", 25.0, false, 100L, progressId = "mp-b1"))
      val chunks = mutableListOf<List<MediaProgressEntity>>()
      coEvery { bookDao.upsertMediaProgress(capture(chunks)) } returns Unit

      repository.applyMediaProgress(listOf("b1"), currentTime = 0.0, isFinished = true, lastUpdate = 200L)
      assertEquals(MediaProgressEntity("b1", 0.0, true, 200L, progressId = "mp-b1"), chunks[0].single())

      repository.applyMediaProgress(listOf("b1"), currentTime = 0.0, isFinished = false, lastUpdate = 300L)
      assertEquals(MediaProgressEntity("b1", 0.0, false, 300L, progressId = null), chunks[1].single())
    }

  @Test
  fun `syncProgress preserves existing progressId when writing playback progress`() =
    runBlocking {
      val item = orderedItem(listOf(orderedChapter("c0", index = 0, publishedAt = 1L)), currentTime = null)
      coEvery { bookDao.fetchMediaProgress("b1") } returns
        MediaProgressEntity("b1", 2.0, false, 10L, progressId = "mp-b1")
      val slot = slot<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(slot)) } returns Unit

      repository.syncProgress(item, PlaybackProgress(currentChapterTime = 5.0, currentTotalTime = 5.0))

      assertEquals("mp-b1", slot.captured.progressId)
    }

  @Test
  fun `syncProgress retains existing progressId when markedFinished is true and ignores blank progressId`() =
    runBlocking {
      val item = orderedItem(listOf(orderedChapter("c0", index = 0, publishedAt = 1L)), currentTime = null)
      coEvery { bookDao.fetchMediaProgress("b1") } returns
        MediaProgressEntity("b1", 2.0, false, 10L, progressId = "mp-b1")
      val slot = slot<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(slot)) } returns Unit

      val finished =
        repository.syncProgress(
          item,
          PlaybackProgress(currentChapterTime = 5.0, currentTotalTime = 5.0),
          markedFinished = true,
        )

      assertTrue(finished)
      assertTrue(slot.captured.isFinished)
      assertEquals("mp-b1", slot.captured.progressId)

      coEvery { bookDao.fetchMediaProgress("b1") } returns
        MediaProgressEntity("b1", 2.0, false, 10L, progressId = "   ")
      repository.syncProgress(
        item,
        PlaybackProgress(currentChapterTime = 5.0, currentTotalTime = 5.0),
        markedFinished = true,
      )
      assertEquals(null, slot.captured.progressId)
    }

  @Test
  fun `applyMediaProgress upserts progress in chunks of 500`() =
    runBlocking {
      val ids = (1..505).map { "b$it" }
      val chunks = mutableListOf<List<MediaProgressEntity>>()
      coEvery { bookDao.upsertMediaProgress(capture(chunks)) } returns Unit

      repository.applyMediaProgress(ids, currentTime = 0.0, isFinished = true, lastUpdate = 1234L)

      assertEquals(2, chunks.size)
      assertEquals(500, chunks[0].size)
      assertEquals(5, chunks[1].size)
      assertEquals(MediaProgressEntity("b1", 0.0, true, 1234L), chunks[0].first())
    }

  @Test
  fun `observeMediaProgress maps dao updates through converter`() =
    runBlocking {
      val progressEntity = MediaProgressEntity("b1", 45.0, false, 900L)
      val expected = MediaProgress(currentTime = 45.0, isFinished = false, lastUpdate = 900L)
      every { bookDao.observeMediaProgress("b1") } returns flowOf(progressEntity)
      every { mediaProgressEntityConverter.apply(progressEntity) } returns expected

      assertEquals(expected, repository.observeMediaProgress("b1").first())
    }

  @Test
  fun `dropAllMediaProgress delegates to deleteAllMediaProgress`() =
    runBlocking {
      repository.dropAllMediaProgress()

      coVerify { bookDao.deleteAllMediaProgress() }
    }

  @Test
  fun `removeBook keeps progress when book is in catalog`() =
    runBlocking {
      val book = entity("b1")
      coEvery { bookDao.fetchBook("b1") } returns book
      coEvery { bookDao.isInCatalog("b1") } returns true

      repository.removeBook("b1")

      coVerify(exactly = 0) { bookDao.deleteMediaProgress("b1") }
      coVerify { bookDao.deleteBook(book) }
    }

  @Test
  fun `fetchRecentBooks populates seriesName from seriesJson`() =
    runBlocking {
      val book1 = entity("b1", seriesId = "ser-1", seriesJson = seriesJson("Dune", "2", "ser-1"))
      coEvery { bookDao.fetchRecentlyListenedCachedBooks(libraryId = LIBRARY_ID) } returns listOf(book1)
      coEvery { bookDao.fetchMediaProgress(listOf("b1")) } returns
        listOf(MediaProgressEntity("b1", 30.0, false, 200L))
      every { cachedBookEntityRecentConverter.apply(book1, 200L to 30.0) } returns
        RecentBook("b1", "Title b1", null, null, 30, 200L)

      val result = repository.fetchRecentBooks(LIBRARY_ID)

      assertEquals("Dune #2", result.single().seriesName)
    }

  @Test
  fun `fetchDownloadedSeriesProgress selects current and next ordered by lastUpdate`() =
    runBlocking {
      val books =
        listOf(
          entity("b1", seriesId = "s1", seriesJson = seriesJson("Saga One", "1", "s1")).copy(duration = 100),
          entity("b2", seriesId = "s1", seriesJson = seriesJson("Saga One", "2", "s1")).copy(duration = 100),
          entity("b3", seriesId = "s2", seriesJson = seriesJson("Saga Two", "1", "s2")).copy(duration = 100),
          entity("b4", seriesId = "s2", seriesJson = seriesJson("Saga Two", "2", "s2")).copy(duration = 100),
          entity("b5", seriesId = "s3", seriesJson = seriesJson("Finished Saga", "1", "s3")).copy(duration = 100),
          entity("b6", seriesId = "s4", seriesJson = seriesJson("Untouched Saga", "1", "s4")).copy(duration = 100),
        )
      coEvery { bookDao.fetchSeriesBooksOfLibrary(LIBRARY_ID) } returns books
      coEvery { bookDao.fetchMediaProgress(any<List<String>>()) } returns
        listOf(
          MediaProgressEntity("b1", 100.0, true, 1000L),
          MediaProgressEntity("b2", 40.0, false, 2000L),
          MediaProgressEntity("b3", 100.0, true, 500L),
          MediaProgressEntity("b5", 100.0, true, 3000L),
        )

      val result = repository.fetchDownloadedSeriesProgress(LIBRARY_ID)

      assertEquals(2, result.size)
      assertEquals("s1", result[0].seriesId)
      assertEquals(SeriesInProgressKind.CURRENT, result[0].kind)
      assertEquals("b2", result[0].book.id)
      assertEquals(40, result[0].book.listenedPercentage)
      assertEquals("2", result[0].sequence)

      assertEquals("s2", result[1].seriesId)
      assertEquals(SeriesInProgressKind.NEXT, result[1].kind)
      assertEquals("b4", result[1].book.id)
      assertEquals(null, result[1].book.listenedPercentage)
      assertEquals("2", result[1].sequence)
    }

  @Test
  fun `syncProgress uses file duration fallback for chapterless books and keeps zero-duration books unfinished`() =
    runBlocking {
      val entities = mutableListOf<MediaProgressEntity>()
      coEvery { bookDao.upsertMediaProgress(capture(entities)) } returns Unit

      val chapterless =
        DetailedItem(
          id = "b-files",
          title = "Chapterless",
          subtitle = null,
          author = null,
          narrator = null,
          publisher = null,
          series = emptyList(),
          year = null,
          abstract = null,
          files =
            listOf(
              BookFile("f1", "part1.mp3", 120.0, 0L, "audio/mpeg"),
              BookFile("f2", "part2.mp3", 80.0, 0L, "audio/mpeg"),
            ),
          chapters = emptyList(),
          progress = null,
          libraryId = LIBRARY_ID,
          localProvided = false,
          createdAt = 0L,
          updatedAt = 0L,
        )

      assertFalse(repository.syncProgress(chapterless, PlaybackProgress(currentTotalTime = 50.0, currentChapterTime = 50.0)))
      assertFalse(entities.last().isFinished)

      assertTrue(repository.syncProgress(chapterless, PlaybackProgress(currentTotalTime = 199.5, currentChapterTime = 79.5)))
      assertTrue(entities.last().isFinished)

      val zeroDuration = chapterless.copy(id = "b-zero", files = emptyList())
      assertFalse(repository.syncProgress(zeroDuration, PlaybackProgress(currentTotalTime = 0.0, currentChapterTime = 0.0)))
      assertFalse(entities.last().isFinished)
      assertFalse(repository.syncProgress(zeroDuration, PlaybackProgress(currentTotalTime = 25.0, currentChapterTime = 25.0)))
      assertFalse(entities.last().isFinished)
      assertTrue(
        repository.syncProgress(
          zeroDuration,
          PlaybackProgress(currentTotalTime = 0.0, currentChapterTime = 0.0),
          markedFinished = true,
        ),
      )
      assertTrue(entities.last().isFinished)
    }

  @Test
  fun `fetchLibraryGrouped uses SERIES ordering and guards year aggregate with NULLS LAST`() =
    runBlocking {
      every { preferences.getLibraryOrdering(LibraryGrouping.SERIES) } returns
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      coEvery { bookDao.countRaw(any()) } returns 1
      val querySlot = slot<SupportSQLiteQuery>()
      coEvery { bookDao.fetchGroupedEntries(capture(querySlot)) } returns emptyList()

      repository.fetchLibraryGrouped(LIBRARY_ID, pageSize = 20, pageNumber = 0, libraryType = LibraryType.LIBRARY)

      val sql = querySlot.captured.sql
      assertTrue(sql.contains("CASE WHEN MIN("), "Expected MIN(validYearSqlExpr) nulls-last guard, got: $sql")
      assertTrue(sql.contains("IS NULL THEN 1 ELSE 0 END ASC"), "Expected NULLS LAST in DESC, got: $sql")
      assertTrue(sql.contains("DESC"), "Expected DESC on year aggregate, got: $sql")
    }

  @Test
  fun `fetchGenreItems and fetchNarratorItems use default TITLE ASC ordering without reading preferences`() =
    runBlocking {
      val queries = mutableListOf<SupportSQLiteQuery>()
      coEvery { bookDao.fetchCachedBooks(capture(queries)) } returns emptyList()

      repository.fetchGenreItems(LIBRARY_ID, "Fantasy", LibraryType.LIBRARY)
      repository.fetchNarratorItems(LIBRARY_ID, "Stephen Fry", LibraryType.LIBRARY)

      verify(exactly = 0) { preferences.getLibraryOrdering(any()) }
      assertTrue(queries.all { it.sql.contains("ORDER BY title COLLATE NOCASE ASC") })
    }

  @Test
  fun `markChaptersCached skips dao call when chapterIds is empty`() =
    runBlocking {
      repository.markChaptersCached("book-1", emptyList())

      coVerify(exactly = 0) { bookDao.markChaptersCached(any(), any()) }
    }

  @Test
  fun `markChaptersCached deduplicates and chunks chapter ids before updating dao`() =
    runBlocking {
      val ids = (1..1005).map { "ch-$it" } + listOf("ch-1", "ch-500", "ch-1005")
      val capturedChunks = mutableListOf<List<String>>()
      coEvery { bookDao.markChaptersCached("book-1", capture(capturedChunks)) } returns Unit

      repository.markChaptersCached("book-1", ids)

      assertEquals(2, capturedChunks.size)
      assertEquals(998, capturedChunks[0].size)
      assertEquals(7, capturedChunks[1].size)
      assertEquals((1..1005).map { "ch-$it" }, capturedChunks.flatten())
    }

  companion object {
    private const val LIBRARY_ID = "lib-1"
  }
}
