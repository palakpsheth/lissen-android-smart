package org.grakovne.lissen.content.cache.persistent

import android.net.Uri
import androidx.core.net.toFile
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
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
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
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
  private val offlineSessionRepository = mockk<OfflineSessionRepository>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val database = mockk<LocalCacheStorage>(relaxed = true)
  private val pendingActionDao = mockk<PendingActionDao>(relaxed = true)
  private val outboxGate = OutboxGate()

  private lateinit var repository: LocalCacheRepository

  @BeforeEach
  fun setUp() {
    repository =
      LocalCacheRepository(
        cachedBookRepository = cachedBookRepository,
        cachedLibraryRepository = cachedLibraryRepository,
        cachedBookmarkRepository = cachedBookmarkRepository,
        offlineSessionRepository = offlineSessionRepository,
        catalogRepository = catalogRepository,
        database = database,
        pendingActionDao = pendingActionDao,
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
        coVerify { cachedBookRepository.syncProgress(item, progress) }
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
        val downloadedSeries = SeriesInProgress("s1", "Saga", "1", recent, SeriesInProgressKind.CURRENT)
        coEvery { cachedBookRepository.fetchRecentBooks("lib") } returns listOf(recent)
        coEvery { cachedBookRepository.fetchDownloadedSeriesProgress("lib") } returns listOf(downloadedSeries)

        val result = repository.fetchContinueListening("lib", forceCache = true) as OperationResult.Success

        assertEquals(ContinueListening(books = listOf(recent), series = listOf(downloadedSeries)), result.data)
        coVerify(exactly = 0) { catalogRepository.fetchSeriesInProgress(any(), any()) }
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
    fun `upserts progress, enqueues outbox row and removes stale offline sessions in one transaction`() =
      runBlocking {
        mockkStatic("androidx.room.RoomDatabaseKt")
        val blockSlot = slot<suspend () -> Unit>()
        coEvery { database.withTransaction(capture(blockSlot)) } coAnswers { blockSlot.captured.invoke() }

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
        coVerify { pendingActionDao.deleteByIds(listOf("offline_session:sess-1")) }
      }

    @Test
    fun `same-millisecond replacement applyProgressMark advances outbox updatedAt monotonically`() =
      runBlocking {
        mockkStatic("androidx.room.RoomDatabaseKt")
        val blockSlot = slot<suspend () -> Unit>()
        coEvery { database.withTransaction(capture(blockSlot)) } coAnswers { blockSlot.captured.invoke() }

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

        repository.applyProgressMark(
          bookIds = listOf("b1"),
          isFinished = false,
          outboxPayload = ProgressUpdatePayload("b1", isFinished = false),
          now = 500L,
        )
        val secondToken = rows["progress:b1"]!!.updatedAt

        assertTrue(secondToken > firstToken)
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
}
