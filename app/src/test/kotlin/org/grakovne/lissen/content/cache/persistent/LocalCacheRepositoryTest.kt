package org.grakovne.lissen.content.cache.persistent

import android.net.Uri
import androidx.core.net.toFile
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedFinishedMarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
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
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LocalCacheRepositoryTest {
  private val cachedBookRepository = mockk<CachedBookRepository>(relaxed = true)
  private val cachedLibraryRepository = mockk<CachedLibraryRepository>(relaxed = true)
  private val cachedBookmarkRepository = mockk<CachedBookmarkRepository>(relaxed = true)
  private val cachedFinishedMarkRepository = mockk<CachedFinishedMarkRepository>(relaxed = true)
  private val offlineSessionRepository = mockk<OfflineSessionRepository>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val database = mockk<LocalCacheStorage>(relaxed = true)
  private val pendingActionDao = mockk<PendingActionDao>(relaxed = true)
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)
  private val outboxGate = OutboxGate()

  private lateinit var repository: LocalCacheRepository

  @BeforeEach
  fun setUp() {
    coEvery { cachedFinishedMarkRepository.fetchMark(any()) } returns null
    coEvery { pendingActionDao.fetchById(any()) } returns null
    mockkStatic("androidx.room.RoomDatabaseKt")
    coEvery { database.withTransaction(captureCoroutine<suspend () -> Any?>()) } coAnswers
      { coroutine<suspend () -> Any?>().captured.invoke() }

    repository =
      LocalCacheRepository(
        cachedBookRepository = cachedBookRepository,
        cachedLibraryRepository = cachedLibraryRepository,
        cachedBookmarkRepository = cachedBookmarkRepository,
        cachedFinishedMarkRepository = cachedFinishedMarkRepository,
        offlineSessionRepository = offlineSessionRepository,
        catalogRepository = catalogRepository,
        database = database,
        pendingActionDao = pendingActionDao,
        pendingActionRepository = pendingActionRepository,
        outboxGate = outboxGate,
      )
  }

  @AfterEach
  fun tearDown() {
    unmockkAll()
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

  private fun cachedItem(
    chapters: List<PlayingChapter>,
    currentTime: Double? = null,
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
    files = emptyList(),
    chapters = chapters,
    progress = currentTime?.let { MediaProgress(currentTime = it, isFinished = false, lastUpdate = 0L) },
    libraryId = "lib",
    libraryType = LibraryType.LIBRARY,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )

  @Nested
  inner class ProvideFileUri {
    @Test
    fun `returns uri when the cached file exists`() {
      mockkStatic("androidx.core.net.UriKt")
      val uri = mockk<Uri>()
      val file = File.createTempFile("media", ".mp3")

      try {
        every { cachedBookRepository.provideFileUri("book", "file") } returns uri
        every { uri.toFile() } returns file

        assertSame(uri, repository.provideFileUri("book", "file"))
      } finally {
        file.delete()
      }
    }

    @Test
    fun `returns null when the cached file is gone`() {
      mockkStatic("androidx.core.net.UriKt")
      val uri = mockk<Uri>()

      every { cachedBookRepository.provideFileUri("book", "file") } returns uri
      every { uri.toFile() } returns File("/definitely/not/here")

      assertNull(repository.provideFileUri("book", "file"))
    }
  }

  @Nested
  inner class FetchBook {
    @Test
    fun `returns null when the book is not cached`() =
      runBlocking {
        coEvery { cachedBookRepository.fetchBook("book") } returns null

        assertNull(repository.fetchBook("book"))
      }

    @Test
    fun `returns the book as is when the current chapter is available`() =
      runBlocking {
        val book =
          cachedItem(
            chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0)),
            currentTime = 15.0,
          )

        coEvery { cachedBookRepository.fetchBook("book") } returns book

        assertSame(book, repository.fetchBook("book"))
      }

    @Test
    fun `treats a book without progress as positioned at the start`() =
      runBlocking {
        val book =
          cachedItem(
            chapters = listOf(chapter("c0", 0.0, 10.0), chapter("c1", 10.0, 20.0)),
            currentTime = null,
          )

        coEvery { cachedBookRepository.fetchBook("book") } returns book

        assertSame(book, repository.fetchBook("book"))
      }
  }

  @Nested
  inner class Covers {
    @Test
    fun `succeeds when the book cover exists`(
      @TempDir dir: File,
    ) {
      val cover = File(dir, "cover.img").apply { writeText("x") }
      every { cachedBookRepository.provideBookCover("book") } returns cover

      val result = repository.fetchBookCover("book")

      assertInstanceOfSuccess(result)
      assertSame(cover, (result as OperationResult.Success).data)
    }

    @Test
    fun `fails when the book cover is missing`() {
      every { cachedBookRepository.provideBookCover("book") } returns File("/definitely/not/here")

      val result = repository.fetchBookCover("book")

      assertInstanceOfError(result)
    }

    @Test
    fun `succeeds when the author cover exists`(
      @TempDir dir: File,
    ) {
      val cover = File(dir, "author.img").apply { writeText("x") }
      every { cachedBookRepository.provideAuthorCover("Author") } returns cover

      assertInstanceOfSuccess(repository.fetchAuthorCover("Author"))
    }

    @Test
    fun `fails when the author cover is missing`() {
      every { cachedBookRepository.provideAuthorCover("Author") } returns File("/definitely/not/here")

      assertInstanceOfError(repository.fetchAuthorCover("Author"))
    }
  }

  @Nested
  inner class Paging {
    @Test
    fun `fetchDetailedItems wraps items with the total count`() =
      runBlocking {
        val items = listOf(cachedItem(emptyList()))
        coEvery { cachedBookRepository.fetchCachedItems(pageNumber = 2, pageSize = 10) } returns items
        coEvery { cachedBookRepository.countCachedItems() } returns 42

        val result = repository.fetchDetailedItems(pageSize = 10, pageNumber = 2) as OperationResult.Success

        assertEquals(items, result.data.items)
        assertEquals(2, result.data.currentPage)
        assertEquals(42, result.data.totalItems)
      }

    @Test
    fun `fetchBooks resolves the library type and the total count`() =
      runBlocking {
        val books = listOf(book("b1"))
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.PODCAST
        coEvery {
          cachedBookRepository.fetchBooks(
            pageNumber = 1,
            pageSize = 5,
            libraryId = "lib",
            libraryType = LibraryType.PODCAST,
          )
        } returns
          books
        coEvery { cachedBookRepository.countBooks("lib", LibraryType.PODCAST) } returns 7

        val result = repository.fetchBooks(libraryId = "lib", pageSize = 5, pageNumber = 1) as OperationResult.Success

        assertEquals(books, result.data.items)
        assertEquals(7, result.data.totalItems)
      }
  }

  @Nested
  inner class GroupingFlows {
    @Test
    fun `none grouping maps books to library entries`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchBooks(
            pageNumber = 0,
            pageSize = 10,
            libraryId = "lib",
            libraryType = LibraryType.LIBRARY,
          )
        } returns
          listOf(book("b1"))
        coEvery { cachedBookRepository.countBooks("lib", LibraryType.LIBRARY) } returns 1

        val result =
          repository.fetchLibrary(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryGrouping = LibraryGrouping.NONE,
          ) as OperationResult.Success

        assertEquals(listOf(LibraryEntry.BookEntry(book("b1"))), result.data.items)
      }

    @Test
    fun `series grouping delegates to the grouped query`() =
      runBlocking {
        val entries = listOf<LibraryEntry>(LibraryEntry.SeriesEntry("s1", "Series", null, 2, listOf("b1")))
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchLibraryGrouped(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryType = LibraryType.LIBRARY,
          )
        } returns
          org.grakovne.lissen.domain
            .PagedItems(entries, currentPage = 0, totalItems = 1)

        val result =
          repository.fetchLibrary(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryGrouping = LibraryGrouping.SERIES,
          ) as OperationResult.Success

        assertEquals(entries, result.data.items)
      }

    @Test
    fun `author grouping delegates to the authors query`() =
      runBlocking {
        val entries = listOf<LibraryEntry>(LibraryEntry.AuthorEntry("a1", "Author", 3))
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchAuthorsGrouped(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryType = LibraryType.LIBRARY,
          )
        } returns
          org.grakovne.lissen.domain
            .PagedItems(entries, currentPage = 0, totalItems = 1)

        val result =
          repository.fetchLibrary(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryGrouping = LibraryGrouping.AUTHOR,
          ) as OperationResult.Success

        assertEquals(entries, result.data.items)
      }

    @Test
    fun `genre grouping delegates to the genres query`() =
      runBlocking {
        val entries = listOf<LibraryEntry>(LibraryEntry.GenreEntry("Fantasy", "Fantasy", 3))
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchGenresGrouped(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryType = LibraryType.LIBRARY,
          )
        } returns
          org.grakovne.lissen.domain
            .PagedItems(entries, currentPage = 0, totalItems = 1)

        val result =
          repository.fetchLibrary(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryGrouping = LibraryGrouping.GENRE,
          ) as OperationResult.Success

        assertEquals(entries, result.data.items)
      }

    @Test
    fun `narrator grouping delegates to the narrators query`() =
      runBlocking {
        val entries = listOf<LibraryEntry>(LibraryEntry.NarratorEntry("Jim Dale", "Jim Dale", 3))
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchNarratorsGrouped(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryType = LibraryType.LIBRARY,
          )
        } returns
          org.grakovne.lissen.domain
            .PagedItems(entries, currentPage = 0, totalItems = 1)

        val result =
          repository.fetchLibrary(
            libraryId = "lib",
            pageSize = 10,
            pageNumber = 0,
            libraryGrouping = LibraryGrouping.NARRATOR,
          ) as OperationResult.Success

        assertEquals(entries, result.data.items)
      }

    @Test
    fun `genre and narrator groupings list a podcast library ungrouped`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.PODCAST
        coEvery {
          cachedBookRepository.fetchBooks(
            pageNumber = 0,
            pageSize = 10,
            libraryId = "lib",
            libraryType = LibraryType.PODCAST,
          )
        } returns
          listOf(book("p1"))
        coEvery { cachedBookRepository.countBooks("lib", LibraryType.PODCAST) } returns 1

        listOf(LibraryGrouping.GENRE, LibraryGrouping.NARRATOR).forEach { grouping ->
          val result =
            repository.fetchLibrary(
              libraryId = "lib",
              pageSize = 10,
              pageNumber = 0,
              libraryGrouping = grouping,
            ) as OperationResult.Success

          assertEquals(listOf(LibraryEntry.BookEntry(book("p1"))), result.data.items)
        }
      }

    @Test
    fun `series items receive the resolved library type`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.PODCAST
        coEvery { cachedBookRepository.fetchSeriesItems(libraryId = "lib", seriesId = "s1", libraryType = LibraryType.PODCAST) } returns
          listOf(book("b1"))

        val result = repository.fetchSeriesItems("lib", "s1") as OperationResult.Success

        assertEquals(listOf(book("b1")), result.data)
      }

    @Test
    fun `series items pass includeFinished through`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery {
          cachedBookRepository.fetchSeriesItems(
            libraryId = "lib",
            seriesId = "s1",
            libraryType = LibraryType.LIBRARY,
            includeFinished = true,
          )
        } returns listOf(book("b1"))

        val result = repository.fetchSeriesItems("lib", "s1", includeFinished = true) as OperationResult.Success

        assertEquals(listOf(book("b1")), result.data)
      }

    @Test
    fun `author items receive the resolved library type`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.PODCAST
        coEvery { cachedBookRepository.fetchAuthorItems(libraryId = "lib", authorId = "a1", libraryType = LibraryType.PODCAST) } returns
          listOf(book("b1"))

        val result = repository.fetchAuthorItems("lib", "a1") as OperationResult.Success

        assertEquals(listOf(book("b1")), result.data)
      }

    @Test
    fun `genre and narrator items receive the resolved library type`() =
      runBlocking {
        coEvery { cachedLibraryRepository.fetchLibraryType("lib") } returns LibraryType.LIBRARY
        coEvery { cachedBookRepository.fetchGenreItems(libraryId = "lib", genre = "Fantasy", libraryType = LibraryType.LIBRARY) } returns
          listOf(book("b1"))
        coEvery {
          cachedBookRepository.fetchNarratorItems(libraryId = "lib", narrator = "Jim Dale", libraryType = LibraryType.LIBRARY)
        } returns
          listOf(book("b2"))

        assertEquals(listOf(book("b1")), (repository.fetchGenreItems("lib", "Fantasy") as OperationResult.Success).data)
        assertEquals(listOf(book("b2")), (repository.fetchNarratorItems("lib", "Jim Dale") as OperationResult.Success).data)
      }
  }

  @Nested
  inner class Delegation {
    @Test
    fun `syncProgress delegates and reports success`() =
      runBlocking {
        val item = cachedItem(emptyList())
        val progress = PlaybackProgress(currentTotalTime = 5.0, currentChapterTime = 5.0)

        val result = repository.syncProgress(item, progress)

        assertInstanceOfSuccess(result)
        coVerify { cachedBookRepository.syncProgress(item, progress, markedFinished = false) }
      }

    @Test
    fun `searchBooks delegates to the cached repository`() =
      runBlocking {
        coEvery { cachedBookRepository.searchBooks(libraryId = "lib", query = "q", limit = 5) } returns listOf(book("b1"))

        val result = repository.searchBooks("lib", "q", 5) as OperationResult.Success

        assertEquals(listOf(book("b1")), result.data)
      }

    @Test
    fun `libraries are read and written through the library repository`() =
      runBlocking {
        val libraries = listOf(Library("lib", "Library", LibraryType.LIBRARY))
        coEvery { cachedLibraryRepository.fetchLibraries() } returns libraries

        assertEquals(libraries, (repository.fetchLibraries() as OperationResult.Success).data)

        repository.updateLibraries(libraries)
        coVerify { cachedLibraryRepository.cacheLibraries(libraries) }
      }

    @Test
    fun `playing item progress is read from the book repository`() =
      runBlocking {
        val progress = MediaProgress(currentTime = 3.0, isFinished = false, lastUpdate = 1L)
        coEvery { cachedBookRepository.fetchMediaProgress("book") } returns progress

        assertSame(progress, repository.fetchPlayingItemProgress("book"))
      }

    @Test
    fun `recent books are delegated`() =
      runBlocking {
        val recent = RecentBook("b1", "Book", null, null, 10, 0L)
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns listOf(recent)

        assertEquals(listOf(recent), (repository.fetchRecentListenedBooks("lib") as OperationResult.Success).data)
      }

    @Test
    fun `latest update is delegated`() =
      runBlocking {
        coEvery { cachedBookRepository.fetchLatestUpdate("lib") } returns 123L

        assertEquals(123L, repository.fetchLatestUpdate("lib"))
      }

    @Test
    fun `bookmarks are delegated to the bookmark repository`() =
      runBlocking {
        val bookmark = Bookmark("book", "Note", 10.0, 1L, BookmarkSyncState.SYNCED)
        coEvery { cachedBookmarkRepository.fetchBookmarks("book") } returns listOf(bookmark)

        assertEquals(listOf(bookmark), repository.fetchBookmarks("book"))

        repository.upsertBookmark(bookmark)
        coVerify { cachedBookmarkRepository.upsertBookmark(bookmark) }

        repository.deleteBookmark("book", 10.0)
        coVerify { cachedBookmarkRepository.deleteBookmark("book", 10.0) }
      }

    @Test
    fun `bulk progress and download helpers delegate to cachedBookRepository`() =
      runBlocking {
        coEvery { cachedBookRepository.fetchDownloadedIds(listOf("b1", "b2")) } returns setOf("b1")
        val progressMap = mapOf("b1" to BookProgress("b1", 12.0, 0.0, false, 100L))
        coEvery { cachedBookRepository.fetchBookProgressMap(listOf("b1")) } returns progressMap
        val observed = MediaProgress(currentTime = 12.0, isFinished = false, lastUpdate = 100L)
        every { cachedBookRepository.observeMediaProgress("b1") } returns flowOf(observed)

        assertEquals(setOf("b1"), repository.fetchDownloadedIds(listOf("b1", "b2")))
        assertEquals(progressMap, repository.fetchBookProgressMap(listOf("b1")))
        assertEquals(observed, repository.observeMediaProgress("b1").first())

        repository.applyMediaProgress(listOf("b1"), currentTime = 0.0, isFinished = true, lastUpdate = 200L)
        coVerify { cachedBookRepository.applyMediaProgress(listOf("b1"), 0.0, true, 200L) }

        repository.dropAllMediaProgress()
        coVerify { cachedBookRepository.dropAllMediaProgress() }
      }
  }

  @Nested
  inner class ContinueListeningLocal {
    @Test
    fun `forceCache uses only downloaded books and downloaded series progress`() =
      runBlocking {
        val recent = RecentBook("b1", "Book 1", null, null, 40, 100L)
        val catalogOnly = RecentBook("b2", "Book 2", null, null, 70, 500L)
        val downloadedSeries = SeriesInProgress("s1", "Saga", "1", recent, SeriesInProgressKind.CURRENT)
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns listOf(recent)
        coEvery { catalogRepository.fetchRecentBooks("lib") } returns listOf(catalogOnly)
        coEvery { cachedBookRepository.fetchDownloadedSeriesProgress("lib") } returns listOf(downloadedSeries)

        val result = repository.fetchContinueListening("lib", forceCache = true) as OperationResult.Success

        assertEquals(ContinueListening(books = listOf(recent), series = listOf(downloadedSeries)), result.data)
        coVerify(exactly = 0) { catalogRepository.fetchRecentBooks(any(), any()) }
        coVerify(exactly = 0) { catalogRepository.fetchSeriesInProgress(any(), any()) }
      }

    @Test
    fun `offline mode merges downloaded and catalog recent books deduped by newest timestamp and capped at 10`() =
      runBlocking {
        val downloadedBooks =
          listOf(
            RecentBook("shared-cat-newer", "Downloaded Old", null, null, 20, 100L),
            RecentBook("shared-dl-newer", "Downloaded New", null, null, 80, 900L),
            RecentBook("shared-null-vs-ts", "Downloaded Null", null, null, 10, null),
            RecentBook("dl-1", "DL 1", null, null, 30, 850L),
            RecentBook("dl-2", "DL 2", null, null, 30, 650L),
            RecentBook("dl-3", "DL 3", null, null, 30, 450L),
            RecentBook("dl-4", "DL 4", null, null, 30, 250L),
            RecentBook("dl-oldest", "DL Oldest", null, null, 30, 50L),
          )
        val catalogBooks =
          listOf(
            RecentBook("shared-cat-newer", "Catalog New", null, null, 60, 1000L),
            RecentBook("shared-dl-newer", "Catalog Old", null, null, 40, 300L),
            RecentBook("shared-null-vs-ts", "Catalog Timestamped", null, null, 55, 750L),
            RecentBook("cat-1", "Cat 1", null, null, 50, 950L),
            RecentBook("cat-2", "Cat 2", null, null, 50, 800L),
            RecentBook("cat-3", "Cat 3", null, null, 50, 600L),
            RecentBook("cat-4", "Cat 4", null, null, 50, 400L),
            RecentBook("cat-null", "Cat Null", null, null, 50, null),
          )
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns downloadedBooks
        coEvery { catalogRepository.fetchRecentBooks("lib") } returns catalogBooks
        coEvery { catalogRepository.fetchSeriesInProgress("lib") } returns emptyList()
        coEvery { cachedBookRepository.fetchDownloadedSeriesProgress("lib") } returns emptyList()

        val result = repository.fetchContinueListening("lib", forceCache = false) as OperationResult.Success

        assertEquals(10, result.data.books.size)
        assertEquals(
          listOf(
            "shared-cat-newer",
            "cat-1",
            "shared-dl-newer",
            "dl-1",
            "cat-2",
            "shared-null-vs-ts",
            "dl-2",
            "cat-3",
            "dl-3",
            "cat-4",
          ),
          result.data.books.map { it.id },
        )
        assertEquals(
          "Catalog New",
          result.data.books
            .first { it.id == "shared-cat-newer" }
            .title,
        )
        assertEquals(
          "Downloaded New",
          result.data.books
            .first { it.id == "shared-dl-newer" }
            .title,
        )
        assertEquals(
          "Catalog Timestamped",
          result.data.books
            .first { it.id == "shared-null-vs-ts" }
            .title,
        )
      }

    @Test
    fun `offline mode prefers catalog series progress when present`() =
      runBlocking {
        val recent = RecentBook("b1", "Book 1", null, null, 40, 100L)
        val catalogSeries = SeriesInProgress("s1", "Saga", "2", recent, SeriesInProgressKind.NEXT)
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns listOf(recent)
        coEvery { catalogRepository.fetchSeriesInProgress("lib") } returns listOf(catalogSeries)

        val result = repository.fetchContinueListening("lib", forceCache = false) as OperationResult.Success

        assertEquals(ContinueListening(books = listOf(recent), series = listOf(catalogSeries)), result.data)
        coVerify(exactly = 0) { cachedBookRepository.fetchDownloadedSeriesProgress(any(), any()) }
      }

    @Test
    fun `offline mode falls back to downloaded series progress when catalog is empty`() =
      runBlocking {
        val recent = RecentBook("b1", "Book 1", null, null, 40, 100L)
        val downloadedSeries = SeriesInProgress("s1", "Saga", "1", recent, SeriesInProgressKind.CURRENT)
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns listOf(recent)
        coEvery { catalogRepository.fetchSeriesInProgress("lib") } returns emptyList()
        coEvery { cachedBookRepository.fetchDownloadedSeriesProgress("lib") } returns listOf(downloadedSeries)

        val result = repository.fetchContinueListening("lib") as OperationResult.Success

        assertEquals(ContinueListening(books = listOf(recent), series = listOf(downloadedSeries)), result.data)
      }
  }

  @Nested
  inner class ApplyProgressMark {
    @Test
    fun `upserts progress, enqueues outbox row, drops cached marks and removes stale offline sessions in one transaction`() =
      runBlocking {
        val offlineSession =
          OfflineSession(
            id = "sess-1",
            libraryItemId = "b1",
            episodeId = null,
            libraryType = LibraryType.LIBRARY,
            displayTitle = "Book 1",
            displayAuthor = null,
            duration = 100.0,
            startTime = 0.0,
            currentTime = 40.0,
            timeListening = 40.0,
            startedAt = 10L,
            updatedAt = 20L,
          )
        val otherSession = offlineSession.copy(id = "sess-2", libraryItemId = "b2")
        val sessionAdapter = moshi.adapter(OfflineSession::class.java)
        coEvery { pendingActionDao.fetchById("progress:b1") } returns null
        coEvery { pendingActionDao.fetchByType(PendingActionType.OFFLINE_SESSION.name) } returns
          listOf(
            PendingActionEntity(
              "offline_session:sess-1",
              PendingActionType.OFFLINE_SESSION.name,
              sessionAdapter.toJson(offlineSession),
              10L,
              20L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
            PendingActionEntity(
              "offline_session:sess-2",
              PendingActionType.OFFLINE_SESSION.name,
              sessionAdapter.toJson(otherSession),
              10L,
              20L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
          )

        repository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = true,
          outboxPayload = ProgressUpdatePayload("b1", isFinished = true),
          now = 500L,
        )

        coVerify { cachedBookRepository.applyMediaProgress(listOf("b1"), 0.0, true, 500L) }
        coVerify {
          pendingActionDao
            .upsert(match { it.id == "progress:b1" && it.type == PendingActionType.PROGRESS_UPDATE.name && it.updatedAt == 500L })
        }
        coVerify { cachedFinishedMarkRepository.deleteByIds(listOf("b1")) }
        coVerify { pendingActionDao.deleteByIds(listOf("offline_session:sess-1")) }
      }

    @Test
    fun `chunk-deletes cached_finished_mark rows in batches of 500`() =
      runBlocking {
        val ids = (1..505).map { "b$it" }
        val deletedChunks = mutableListOf<List<String>>()
        coEvery { pendingActionDao.fetchByType(PendingActionType.OFFLINE_SESSION.name) } returns emptyList()
        coEvery { cachedFinishedMarkRepository.deleteByIds(capture(deletedChunks)) } answers {
          firstArg<List<String>>().size
        }

        repository.applyProgressMark(
          bookIds = ids,
          isFinished = true,
          outboxPayloads = emptyList(),
          now = 500L,
        )

        assertEquals(listOf(500, 5), deletedChunks.map { it.size })
        assertEquals(ids.toSet(), deletedChunks.flatten().toSet())
      }

    @Test
    fun `same-millisecond replacement applyProgressMark advances outbox updatedAt monotonically and updates createdAt`() =
      runBlocking {
        val rows = linkedMapOf<String, PendingActionEntity>()
        coEvery { pendingActionDao.fetchById(any()) } answers { rows[firstArg()] }
        coEvery { pendingActionDao.upsert(any()) } answers {
          val entity = firstArg<PendingActionEntity>()
          rows[entity.id] = entity
        }
        coEvery { pendingActionDao.fetchByType(PendingActionType.OFFLINE_SESSION.name) } returns emptyList()

        repository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = true,
          outboxPayload = ProgressUpdatePayload("b1", isFinished = true),
          now = 500L,
        )
        val firstToken = rows["progress:b1"]!!.updatedAt
        assertEquals(500L, rows["progress:b1"]!!.createdAt)

        repository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = false,
          outboxPayload = ProgressUpdatePayload("b1", isFinished = false),
          now = 900L,
        )
        val secondToken = rows["progress:b1"]!!.updatedAt

        assertEquals(900L, rows["progress:b1"]!!.createdAt)
        assertTrue(secondToken > firstToken)
        coVerify(atLeast = 2) { catalogRepository.invalidateHideCompletedGroupingCache(any()) }
      }

    @Test
    fun `progress mutations invalidate catalog hideCompleted grouping cache and guard generation`() =
      runBlocking {
        val item = cachedItem(listOf(chapter("c0", 0.0, 100.0)))

        // 1. syncProgress with unchanged finish state (false -> false) does NOT invalidate grouping cache
        coEvery { cachedBookRepository.fetchMediaProgress("book") } returns MediaProgress(10.0, isFinished = false, lastUpdate = 1L)
        coEvery { cachedBookRepository.syncProgress(item, any(), any()) } returns false
        repository.syncProgress(item, PlaybackProgress(currentTotalTime = 20.0, currentChapterTime = 20.0))
        coVerify(exactly = 0) { catalogRepository.invalidateHideCompletedGroupingCache(any()) }

        // 2. syncProgress changing finish state (false -> true) invalidates grouping cache
        coEvery { cachedBookRepository.syncProgress(item, any(), any()) } returns true
        repository.syncProgress(item, PlaybackProgress(currentTotalTime = 100.0, currentChapterTime = 100.0))
        coVerify(exactly = 1) { catalogRepository.invalidateHideCompletedGroupingCache("lib") }

        // 3. Stale generation skips syncProgress and enqueuePositionSync without touching DB
        val staleGen = outboxGate.generation()
        outboxGate.nextGeneration()
        repository.syncProgress(item, PlaybackProgress(currentTotalTime = 30.0, currentChapterTime = 30.0), expectedGeneration = staleGen)
        repository.enqueuePositionSync(
          detailedItem = item,
          progress = PlaybackProgress(currentTotalTime = 30.0, currentChapterTime = 30.0),
          now = 777L,
          notifyEnqueued = true,
          expectedGeneration = staleGen,
        )
        coVerify(exactly = 2) { cachedBookRepository.syncProgress(any(), any(), any()) }
        coVerify(exactly = 0) { pendingActionRepository.enqueuePositionUpdate(any(), any(), any()) }

        // 4. Current generation enqueuePositionSync delegates to PendingActionRepository.enqueuePositionUpdate
        repository.enqueuePositionSync(item, PlaybackProgress(currentTotalTime = 25.0, currentChapterTime = 25.0), now = 777L)
        coVerify(exactly = 1) {
          pendingActionRepository.enqueuePositionUpdate(
            ProgressUpdatePayload(libraryItemId = "book", currentTime = 25.0, progress = 0.25, duration = 100.0),
            now = 777L,
            notifyEnqueued = false,
          )
        }
        io.mockk.verify(exactly = 1) { pendingActionRepository.notifyEnqueued() }

        // 5. setFinished, dropFinishedMark (when dropped), adoptProgress, and dropAllMediaProgress invalidate hideCompleted cache
        repository.setFinished(item, finished = true, totalPosition = 100.0)
        coVerify(exactly = 2) { catalogRepository.invalidateHideCompletedGroupingCache("lib") }

        coEvery { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE, null) } returns true
        repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE)
        coVerify(atLeast = 1) { catalogRepository.invalidateHideCompletedGroupingCache(null) }

        repository.adoptProgress("book", MediaProgress(currentTime = 50.0, isFinished = true, lastUpdate = 50L))
        repository.dropAllMediaProgress()
        coVerify(atLeast = 3) { catalogRepository.invalidateHideCompletedGroupingCache(null) }
      }
  }

  private fun book(id: String) = Book(id = id, subtitle = null, series = null, title = "Book $id", author = null)

  private fun assertInstanceOfSuccess(result: OperationResult<*>) {
    assertTrue(result is OperationResult.Success, "expected success, got $result")
  }

  private fun assertInstanceOfError(result: OperationResult<*>) {
    assertTrue(result is OperationResult.Error, "expected error, got $result")
    assertEquals(OperationError.InternalError, (result as OperationResult.Error).code)
  }

  @Nested
  inner class Finished {
    private val item = cachedItem(listOf(chapter("c0", 0.0, 60.0), chapter("c1", 60.0, 100.0)))
    private val progress = PlaybackProgress(currentTotalTime = 5.0, currentChapterTime = 5.0)

    @Test
    fun `setting the mark stores it as pending and writes the position`() =
      runBlocking {
        val before = System.currentTimeMillis()

        repository.setFinished(item, finished = true, totalPosition = 5.0)

        coVerify {
          cachedFinishedMarkRepository.upsertMark(
            match {
              it == FinishedMark("book", 5.0, 100.0, it.markedAt, FinishedMarkSyncState.PENDING_CREATE) &&
                it.markedAt in before..System.currentTimeMillis()
            },
          )
        }
        coVerify { cachedBookRepository.syncProgress(item, match { it.currentTotalTime == 5.0 }, markedFinished = true) }
      }

    @Test
    fun `dropping the mark is stored as pending too`() =
      runBlocking {
        coEvery { cachedBookRepository.syncProgress(item, any(), any()) } returns true

        repository.setFinished(item, finished = false, totalPosition = 5.0)

        coVerify {
          cachedFinishedMarkRepository.upsertMark(
            match { it == FinishedMark("book", 5.0, 100.0, it.markedAt, FinishedMarkSyncState.PENDING_DELETE) },
          )
        }
        coVerify { cachedBookRepository.syncProgress(item, match { it.currentTotalTime == 5.0 }, markedFinished = false) }
        coVerify(exactly = 0) { cachedFinishedMarkRepository.deleteMark(any(), any()) }
      }

    @Test
    fun `only listening to the end again cancels a mark drop that has not reached the server`() =
      runBlocking {
        val dropped =
          FinishedMark("book", currentTime = 99.5, duration = 100.0, markedAt = 7L, syncState = FinishedMarkSyncState.PENDING_DELETE)
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns dropped
        coEvery { cachedBookRepository.syncProgress(item, any(), any()) } answers { secondArg<PlaybackProgress>().currentTotalTime >= 99.0 }

        repository.syncProgress(item, progress.copy(currentTotalTime = 99.5))
        repository.syncProgress(item, progress.copy(currentTotalTime = 99.9))
        coVerify(exactly = 0) { cachedFinishedMarkRepository.deleteMark(any(), any()) }
        coVerify(exactly = 2) { cachedBookRepository.clearFinished("book") }

        repository.syncProgress(item, progress.copy(currentTotalTime = 40.0))
        coVerify(exactly = 1) { cachedFinishedMarkRepository.upsertMark(dropped.copy(currentTime = 40.0)) }
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns dropped.copy(currentTime = 40.0)

        repository.syncProgress(item, progress.copy(currentTotalTime = 100.0))
        coVerify(exactly = 1) { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE) }
      }

    @Test
    fun `a mark dropped while a sync is being stored is kept`() =
      runBlocking {
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns
          FinishedMark("book", currentTime = 5.0, duration = 100.0, markedAt = 7L, syncState = FinishedMarkSyncState.SYNCED)
        coEvery { cachedBookRepository.syncProgress(item, progress, any()) } returns true

        repository.syncProgress(item, progress)

        coVerify(exactly = 0) { cachedFinishedMarkRepository.deleteMark(any(), any()) }
      }

    @Test
    fun `a server answer older than the user's tap is not adopted`() =
      runBlocking {
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns
          FinishedMark("book", currentTime = 5.0, duration = 100.0, markedAt = 7L, syncState = FinishedMarkSyncState.PENDING_CREATE)

        repository.adoptProgress("book", MediaProgress(currentTime = 5.0, isFinished = false, lastUpdate = 1L))
        repository.adoptProgress("book", null)

        coVerify(exactly = 0) { cachedBookRepository.adoptProgress(any(), any()) }
        coVerify(exactly = 0) { cachedBookRepository.clearFinished(any()) }
      }

    @Test
    fun `a book without progress on the server is not finished`() =
      runBlocking {
        repository.adoptProgress("book", null)

        coVerify(exactly = 1) { cachedBookRepository.clearFinished("book") }
      }

    @Test
    fun `a regular sync keeps a marked book finished`() =
      runBlocking {
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns
          FinishedMark("book", currentTime = 5.0, duration = 100.0, markedAt = 7L, syncState = FinishedMarkSyncState.SYNCED)

        repository.syncProgress(item, progress)

        coVerify { cachedBookRepository.syncProgress(item, progress, markedFinished = true) }
      }

    @Test
    fun `the stored progress is unfinished only together with its mark`() =
      runBlocking {
        coEvery { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE) } returnsMany listOf(false, true)

        repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE)
        coVerify(exactly = 0) { cachedBookRepository.clearFinished(any()) }

        repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE)
        coVerify(exactly = 1) { cachedBookRepository.clearFinished("book") }
      }

    @Test
    fun `setFinished uses file duration fallback, guards non-finite position and deletes pending progress`() =
      runBlocking {
        val chapterless =
          cachedItem(emptyList()).copy(
            files =
              listOf(
                BookFile("f1", "part1.mp3", 120.0, 0L, "audio/mpeg"),
                BookFile("f2", "part2.mp3", 80.0, 0L, "audio/mpeg"),
              ),
          )
        val capturedMarks = mutableListOf<FinishedMark>()
        coEvery { cachedFinishedMarkRepository.upsertMark(capture(capturedMarks)) } returns Unit

        repository.setFinished(chapterless, finished = true, totalPosition = Double.NaN)
        repository.setFinished(chapterless, finished = true, totalPosition = Double.POSITIVE_INFINITY)
        repository.setFinished(chapterless, finished = true, totalPosition = -15.0)
        repository.setFinished(cachedItem(emptyList()), finished = true, totalPosition = 12.0)

        assertEquals(listOf(200.0, 200.0, 200.0, 0.0), capturedMarks.map { it.duration })
        assertEquals(listOf(0.0, 0.0, 0.0, 12.0), capturedMarks.map { it.currentTime })
        coVerify(exactly = 4) { pendingActionDao.delete("progress:book") }
        coVerify(exactly = 3) {
          cachedBookRepository.syncProgress(chapterless, PlaybackProgress(currentTotalTime = 0.0, currentChapterTime = 0.0), true)
        }
      }

    @Test
    fun `adoptProgress bails out when a pending progress action exists in outbox`() =
      runBlocking {
        coEvery { pendingActionDao.fetchById("progress:book") } returns
          PendingActionEntity(
            id = "progress:book",
            type = PendingActionType.PROGRESS_UPDATE.name,
            payload = "{}",
            createdAt = 1L,
            updatedAt = 1L,
            attempts = 0,
            lastError = null,
            state = PendingActionState.PENDING.name,
          )

        assertTrue(repository.hasPendingProgressAction("book"))
        repository.adoptProgress("book", MediaProgress(currentTime = 50.0, isFinished = false, lastUpdate = 999L))
        repository.adoptProgress("book", null)

        coVerify(exactly = 0) { cachedBookRepository.adoptProgress(any(), any()) }
        coVerify(exactly = 0) { cachedBookRepository.clearFinished(any()) }

        coEvery { pendingActionDao.fetchById("progress:book") } returns null
        assertFalse(repository.hasPendingProgressAction("book"))
      }

    @Test
    fun `fetchUnsentFinishedIds unions pending finished marks with outbox finished progress updates`() =
      runBlocking {
        val adapter = moshi.adapter(ProgressUpdatePayload::class.java)
        coEvery { cachedFinishedMarkRepository.fetchUnsentIds() } returns setOf("mark-1", "shared")
        coEvery { pendingActionDao.fetchByType(PendingActionType.PROGRESS_UPDATE.name) } returns
          listOf(
            PendingActionEntity(
              "progress:outbox-done",
              PendingActionType.PROGRESS_UPDATE.name,
              adapter.toJson(ProgressUpdatePayload("outbox-done", isFinished = true)),
              1L,
              1L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
            PendingActionEntity(
              "progress:shared",
              PendingActionType.PROGRESS_UPDATE.name,
              adapter.toJson(ProgressUpdatePayload("shared", isFinished = true)),
              1L,
              1L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
            PendingActionEntity(
              "progress:outbox-reset",
              PendingActionType.PROGRESS_UPDATE.name,
              adapter.toJson(ProgressUpdatePayload("outbox-reset", isFinished = false)),
              1L,
              1L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
            PendingActionEntity(
              "progress:outbox-delete",
              PendingActionType.PROGRESS_UPDATE.name,
              adapter.toJson(ProgressUpdatePayload("outbox-delete", deleteProgressId = "mp-1")),
              1L,
              1L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
            PendingActionEntity(
              "progress:bad",
              PendingActionType.PROGRESS_UPDATE.name,
              "not-json",
              1L,
              1L,
              0,
              null,
              PendingActionState.PENDING.name,
            ),
          )

        assertEquals(setOf("mark-1", "shared", "outbox-done"), repository.fetchUnsentFinishedIds())
      }

    @Test
    fun `fetchPendingSyncBookIds unions outbox pending books with non-synced finished marks`() =
      runBlocking {
        coEvery { pendingActionRepository.pendingBookIds() } returns setOf("b1", "b2")
        coEvery { cachedFinishedMarkRepository.fetchNonSyncedIds() } returns setOf("b2", "b3")

        assertEquals(setOf("b1", "b2", "b3"), repository.fetchPendingSyncBookIds())
      }

    @Test
    fun `fetchPendingFinishedMarks excludes books with pending offline sessions`() =
      runBlocking {
        coEvery { cachedFinishedMarkRepository.fetchNonSyncedIds() } returns setOf("b1", "b2", "b3")
        coEvery { offlineSessionRepository.pendingLibraryItemIds() } returns setOf("b2")

        assertEquals(listOf("b1", "b3"), repository.fetchPendingFinishedMarks())
      }

    @Test
    fun `online unmark at the end suppresses re-finishing on subsequent syncProgress at the end until position moves back`() =
      runBlocking {
        var storedMark: FinishedMark? =
          FinishedMark("book", currentTime = 99.8, duration = 100.0, markedAt = 7L, syncState = FinishedMarkSyncState.PENDING_DELETE)
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } answers { storedMark }
        coEvery { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE, 7L) } answers {
          val matched = storedMark?.syncState == FinishedMarkSyncState.PENDING_DELETE && storedMark?.markedAt == 7L
          if (matched) storedMark = null
          matched
        }
        coEvery { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE, 99L) } returns false
        coEvery { cachedBookRepository.syncProgress(item, any(), any()) } answers {
          secondArg<PlaybackProgress>().currentTotalTime >= 99.0
        }

        // Mismatched markedAt neither drops the mark nor clears finished
        assertFalse(repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE, markedAt = 99L))
        coVerify(exactly = 0) { cachedBookRepository.clearFinished(any()) }

        assertTrue(repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE, markedAt = 7L))
        coVerify(exactly = 1) { cachedBookRepository.clearFinished("book") }

        // Playback stays at the end after online unmark acknowledgement: must NOT re-finish
        repository.syncProgress(item, progress.copy(currentTotalTime = 99.9))
        repository.syncProgress(item, progress.copy(currentTotalTime = 100.0))
        coVerify(exactly = 3) { cachedBookRepository.clearFinished("book") }

        // Moving away from the end clears the unmarked-at-end guard
        repository.syncProgress(item, progress.copy(currentTotalTime = 40.0))
        coVerify(exactly = 3) { cachedBookRepository.clearFinished("book") }

        // Listening to the end again now finishes normally
        repository.syncProgress(item, progress.copy(currentTotalTime = 100.0))
        coVerify(exactly = 3) { cachedBookRepository.clearFinished("book") }

        // dropAllFinishedMarks also clears the unmarked-at-end guard
        storedMark =
          FinishedMark("book", currentTime = 99.8, duration = 100.0, markedAt = 8L, syncState = FinishedMarkSyncState.PENDING_DELETE)
        coEvery { cachedFinishedMarkRepository.deleteMark("book", FinishedMarkSyncState.PENDING_DELETE, 8L) } answers {
          storedMark = null
          true
        }
        assertTrue(repository.dropFinishedMark("book", FinishedMarkSyncState.PENDING_DELETE, markedAt = 8L))
        coVerify(exactly = 4) { cachedBookRepository.clearFinished("book") }
        repository.dropAllFinishedMarks()
        repository.syncProgress(item, progress.copy(currentTotalTime = 100.0))
        coVerify(exactly = 4) { cachedBookRepository.clearFinished("book") }
      }

    @Test
    fun `setFinished assigns strictly monotonic markedAt when existing mark timestamp is at or ahead of wall clock`() =
      runBlocking {
        val futureMarkedAt = System.currentTimeMillis() + 60_000L
        coEvery { cachedFinishedMarkRepository.fetchMark("book") } returns
          FinishedMark("book", currentTime = 10.0, duration = 100.0, markedAt = futureMarkedAt, syncState = FinishedMarkSyncState.SYNCED)
        val captured = mutableListOf<FinishedMark>()
        coEvery { cachedFinishedMarkRepository.upsertMark(capture(captured)) } returns Unit

        repository.setFinished(item, finished = false, totalPosition = 10.0)

        assertEquals(futureMarkedAt + 1L, captured.single().markedAt)
      }
  }
}
