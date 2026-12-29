package org.grakovne.lissen.channel.audiobookshelf.library

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepository
import org.grakovne.lissen.channel.audiobookshelf.common.api.encodeLibraryFilter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryListResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryPageResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.MediaProgressResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.UserResponse
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryFilteringRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryOrderingRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibrarySearchItemsConverter
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.channel.common.LibraryFilters
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

class LibraryAudiobookshelfChannelTest {
  private val repository = mockk<AudioBookshelfRepository>()
  private val preferences =
    mockk<LibraryPreferences>(relaxed = true) {
      every { getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
    }

  private val channel =
    LibraryAudiobookshelfChannel(
      hostProvider = mockk(relaxed = true),
      repository = repository,
      recentListeningResponseConverter = mockk(relaxed = true),
      preferences = preferences,
      syncService = mockk(relaxed = true),
      sessionResponseConverter = mockk(relaxed = true),
      libraryResponseConverter = mockk(relaxed = true),
      bookmarksResponseConverter = mockk(relaxed = true),
      bookmarkItemResponseConverter = mockk(relaxed = true),
      offlineSessionRequestConverter = mockk(relaxed = true),
      localSessionSyncResponseConverter = mockk(relaxed = true),
      libraryOrderingRequestConverter = LibraryOrderingRequestConverter(),
      libraryFilteringRequestConverter = LibraryFilteringRequestConverter(),
      libraryPageResponseConverter = LibraryPageResponseConverter(),
      libraryAuthorsResponseConverter = mockk(relaxed = true),
      libraryStatsResponseConverter = mockk(relaxed = true),
      libraryNarratorsResponseConverter = mockk(relaxed = true),
      bookResponseConverter = mockk(relaxed = true),
      librarySearchItemsConverter = LibrarySearchItemsConverter(),
      libraryListResponseConverter = LibraryListResponseConverter(),
      libraryPlaylistsResponseConverter = mockk(relaxed = true),
      progressResponseConverter = MediaProgressResponseConverter(),
    )

  @Test
  fun `fetchMediaProgress maps book rows and skips podcast episodes`() =
    runBlocking {
      coEvery { repository.fetchUserInfoResponse() } returns
        OperationResult.Success(
          UserResponse(
            listOf(
              MediaProgressResponse("book-1", null, 10.0, false, 1000L, 0.5, id = "mp-1"),
              MediaProgressResponse("pod-1", "ep-1", 20.0, false, 2000L, 0.3, id = "mp-2"),
            ),
          ),
        )

      val result = channel.fetchMediaProgress() as OperationResult.Success

      assertEquals(listOf(BookProgress("book-1", 10.0, 0.5, false, 1000L, progressId = "mp-1")), result.data)
    }

  @Test
  fun `fetchAllLibraryItems requests every item in one page with no filter`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, false) } returns page(listOf("b1", "b2"), total = 2)

      val result = channel.fetchAllLibraryItems(LIBRARY) as OperationResult.Success

      assertEquals(listOf("b1", "b2"), result.data.items.map { it.id })
    }

  @Test
  fun `fetchAllLibrarySeriesCollapsed requests collapsed series in one page`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, true) } returns page(emptyList(), total = 0)

      channel.fetchAllLibrarySeriesCollapsed(LIBRARY)

      coVerify(exactly = 1) { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, true) }
    }

  @Test
  fun `progress mutation methods and refreshAccessToken delegate to repository`() =
    runBlocking {
      val req = UpdateMediaProgressRequest(libraryItemId = "b1", isFinished = true)
      coEvery { repository.updateMediaProgress("b1", req) } returns OperationResult.Success(Unit)
      coEvery { repository.batchUpdateMediaProgress(listOf(req)) } returns OperationResult.Success(Unit)
      coEvery { repository.deleteMediaProgress("mp-1") } returns OperationResult.Success(Unit)
      coEvery { repository.refreshAccessToken() } returns OperationResult.Success(true)

      assertEquals(OperationResult.Success(Unit), channel.updateMediaProgress("b1", req))
      assertEquals(OperationResult.Success(Unit), channel.batchUpdateMediaProgress(listOf(req)))
      assertEquals(OperationResult.Success(Unit), channel.deleteMediaProgress("mp-1"))
      assertEquals(OperationResult.Success(true), channel.refreshAccessToken())
    }

  @Test
  fun `fetchSeriesItems requests the whole series in one page`() =
    runBlocking {
      coEvery { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) } returns page((1..45).map { "b$it" }, total = 45)

      val result = channel.fetchSeriesItems(LIBRARY, SERIES) as OperationResult.Success

      assertEquals((1..45).map { "b$it" }, result.data.map { it.id })
      coVerify(exactly = 1) { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) }
    }

  @Test
  fun `fetchSeriesItems propagates an error`() =
    runBlocking {
      coEvery { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) } returns OperationResult.Error(OperationError.NetworkError)

      val result = channel.fetchSeriesItems(LIBRARY, SERIES)

      assertInstanceOf(OperationResult.Error::class.java, result)
      assertEquals(OperationError.NetworkError, (result as OperationResult.Error).code)
    }

  @Test
  fun `fetchGenreBooks filters by the base64 genre and collects every page`() =
    runBlocking {
      val filter = "genres.0JTQtdGC0LXQutGC0LjQsg=="
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), filter) } returns page((1..20).map { "b$it" }, total = 24)
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 1, any(), any(), filter) } returns page((21..24).map { "b$it" }, total = 24)

      val result = channel.fetchGenreBooks(LIBRARY, "Детектив") as OperationResult.Success

      assertEquals((1..24).map { "b$it" }, result.data.map { it.id })
      coVerify(exactly = 0) { repository.fetchLibraryItems(LIBRARY, any(), 2, any(), any(), any()) }
    }

  @Test
  fun `fetchNarratorBooks filters by the base64 narrator`() =
    runBlocking {
      val filter = "narrators.U3RlcGhlbiBGcnk="
      coEvery { repository.fetchLibraryItems(LIBRARY, any(), 0, any(), any(), filter) } returns page(listOf("b1"), total = 1)

      val result = channel.fetchNarratorBooks(LIBRARY, "Stephen Fry") as OperationResult.Success

      assertEquals(listOf("b1"), result.data.map { it.id })
      verify(exactly = 0) { preferences.getLibraryOrdering(any()) }
    }

  @Test
  fun `fetchLibrary without grouping and hide completed on asks the server for unfinished books`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchLibrary(LIBRARY, 20, 0, LibraryGrouping.NONE)

      coVerify(exactly = 1) {
        repository.fetchLibraryItems(
          LIBRARY,
          20,
          0,
          any(),
          any(),
          encodeLibraryFilter(LibraryFilters.PROGRESS, LibraryFilters.NOT_FINISHED),
          false,
        )
      }
    }

  @Test
  fun `fetchLibrary grouped by series with hide completed on collapses series and sends no progress filter`() =
    runBlocking {
      every { preferences.getHideCompleted() } returns true
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchLibrary(LIBRARY, 20, 0, LibraryGrouping.SERIES)

      coVerify(exactly = 1) { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), null, true) }
    }

  @Test
  fun `fetchLibrary grouped by series passes SERIES ordering to server`() =
    runBlocking {
      every { preferences.getLibraryOrdering(LibraryGrouping.SERIES) } returns
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchLibrary(LIBRARY, 20, 0, LibraryGrouping.SERIES)

      coVerify(exactly = 1) {
        repository.fetchLibraryItems(LIBRARY, 20, 0, "media.metadata.publishedYear", "1", null, true)
      }
    }

  @Test
  fun `fetchBooks with ordering override asks the server for addedAt descending`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchBooks(
        libraryId = LIBRARY,
        pageSize = 20,
        pageNumber = 0,
        extraFilter = null,
        ordering = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING),
      )

      coVerify(exactly = 1) {
        repository.fetchLibraryItems(LIBRARY, 20, 0, "addedAt", "1", null, false)
      }
    }

  @Test
  fun `fetchBooks without ordering keeps the configured ordering`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchBooks(libraryId = LIBRARY, pageSize = 20, pageNumber = 0, extraFilter = null, ordering = null)

      coVerify(exactly = 1) {
        repository.fetchLibraryItems(LIBRARY, 20, 0, "media.metadata.title", "0", null, false)
      }
    }

  @Test
  fun `fetchBooks for a series keeps sequence sorting even with an ordering override`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 20, 0, any(), any(), any(), any()) } returns page(listOf("b1"), total = 1)

      channel.fetchBooks(
        libraryId = LIBRARY,
        pageSize = 20,
        pageNumber = 0,
        extraFilter = LibraryFilters.SERIES to "series-1",
        ordering = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING),
      )

      coVerify(exactly = 1) {
        repository.fetchLibraryItems(
          LIBRARY,
          20,
          0,
          "sequence",
          "0",
          encodeLibraryFilter(LibraryFilters.SERIES, "series-1"),
          false,
        )
      }
    }

  @Test
  fun `searchBooks refetches series books not matched by title to get their metadata`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(item("b1")),
              ),
            authors =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchAuthorResponse("a1", "Frank Herbert"),
              ),
            series =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchSeriesResponse(
                  books = listOf(item("b1"), bareItem("b3")),
                ),
              ),
          ),
        )
      coEvery { repository.fetchLibraryItemsBatch(listOf("b3")) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsBatchResponse(
            libraryItems = listOf(item("b3")),
          ),
        )

      val result = channel.searchBooks(LIBRARY, "dune", 20) as OperationResult.Success

      assertEquals(setOf("b1", "b3"), result.data.map { it.id }.toSet())
      val seriesBook = result.data.single { it.id == "b3" }
      assertEquals("Frank Herbert", seriesBook.author)
      assertEquals("Dune", seriesBook.series)
      coVerify(exactly = 1) { repository.fetchLibraryItemsBatch(listOf("b3")) }
      coVerify(exactly = 0) { repository.fetchAuthorItems(any()) }
    }

  @Test
  fun `searchBooks skips the batch request when every series book is matched by title`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(item("b1")),
              ),
            authors = emptyList(),
            series =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchSeriesResponse(
                  books = listOf(bareItem("b1")),
                ),
              ),
          ),
        )

      val result = channel.searchBooks(LIBRARY, "dune", 20) as OperationResult.Success

      assertEquals(listOf("b1"), result.data.map { it.id })
      assertEquals("Frank Herbert", result.data.single().author)
      coVerify(exactly = 0) { repository.fetchLibraryItemsBatch(any()) }
    }

  @Test
  fun `searchBooks keeps embedded series books when the batch request fails`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book = emptyList(),
            authors = emptyList(),
            series =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchSeriesResponse(
                  books = listOf(bareItem("b3")),
                ),
              ),
          ),
        )
      coEvery { repository.fetchLibraryItemsBatch(listOf("b3")) } returns
        OperationResult.Error(OperationError.NetworkError)

      val result = channel.searchBooks(LIBRARY, "dune", 20) as OperationResult.Success

      assertEquals(listOf("b3"), result.data.map { it.id })
    }

  @Test
  fun `searchBooksByAuthors fetches author items and excludes known ids`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book = emptyList(),
            authors =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchAuthorResponse("a1", "Frank Herbert"),
              ),
            series = emptyList(),
          ),
        )
      coEvery { repository.fetchAuthorItems("a1") } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.AuthorItemsResponse(
            libraryItems = listOf(item("b1"), item("b2")),
          ),
        )

      val result =
        channel.searchBooksByAuthors(LIBRARY, "dune", 20, excludeIds = setOf("b1")) as OperationResult.Success

      assertEquals(listOf("b2"), result.data.map { it.id })
    }

  @Test
  fun `searchBooksByAuthors tolerates a failing author`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book = emptyList(),
            authors =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchAuthorResponse("a1", "Frank Herbert"),
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchAuthorResponse("a2", "Other Author"),
              ),
            series = emptyList(),
          ),
        )
      coEvery { repository.fetchAuthorItems("a1") } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { repository.fetchAuthorItems("a2") } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.AuthorItemsResponse(
            libraryItems = listOf(item("b9")),
          ),
        )

      val result =
        channel.searchBooksByAuthors(LIBRARY, "dune", 20, excludeIds = emptySet()) as OperationResult.Success

      assertEquals(listOf("b9"), result.data.map { it.id })
    }

  @Test
  fun `searchBooksByAuthors reuses the response from searchBooks`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "dune", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book = emptyList(),
            authors =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchAuthorResponse("a1", "Frank Herbert"),
              ),
            series = emptyList(),
          ),
        )
      coEvery { repository.fetchAuthorItems("a1") } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.AuthorItemsResponse(
            libraryItems = listOf(item("b2")),
          ),
        )

      channel.searchBooks(LIBRARY, "dune", 20)
      val result =
        channel.searchBooksByAuthors(LIBRARY, "dune", 20, excludeIds = emptySet()) as OperationResult.Success

      assertEquals(listOf("b2"), result.data.map { it.id })
      coVerify(exactly = 1) { repository.searchBooks(LIBRARY, "dune", 20) }
    }

  @Test
  fun `fetchBook does not fetch library playlists`() =
    runBlocking {
      coEvery { repository.fetchBook("b1") } returns
        OperationResult.Success(mockk<org.grakovne.lissen.channel.audiobookshelf.library.model.BookResponse>(relaxed = true))
      coEvery { repository.fetchLibraryItemProgress("b1") } returns
        OperationResult.Error(OperationError.NetworkError)

      val result = channel.fetchBook("b1")

      assertInstanceOf(OperationResult.Success::class.java, result)
      coVerify(exactly = 0) { repository.fetchLibraryPlaylists(any()) }
    }

  @Test
  fun `searchBooks orders series books by numeric and fractional sequence values`() =
    runBlocking {
      coEvery { repository.searchBooks(LIBRARY, "saga", 20) } returns
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySearchResponse(
            book =
              listOf(
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(itemWithSeries("b10", "Saga #10")),
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(itemWithSeries("b1-3", "Saga #1-3")),
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(itemWithSeries("b1.5", "Saga #1.5")),
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(itemWithSeries("b1", "Saga #01")),
                org.grakovne.lissen.channel.audiobookshelf.library.model
                  .LibrarySearchItemResponse(itemWithSeries("b2", "Saga #2")),
              ),
            authors = emptyList(),
            series = emptyList(),
          ),
        )

      val result = channel.searchBooks(LIBRARY, "saga", 20) as OperationResult.Success

      assertEquals(listOf("b1", "b1-3", "b1.5", "b2", "b10"), result.data.map { it.id })
    }

  @Test
  fun `the mark is sent with its own finish date`() =
    runBlocking {
      coEvery { repository.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)

      channel.createFinishedMark("b1", markedAt = 7L)

      coVerify(exactly = 1) { repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = true, finishedAt = 7L)) }
    }

  @Test
  fun `dropping the mark restores the position the server resets with it`() =
    runBlocking {
      coEvery { repository.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)

      assertInstanceOf(OperationResult.Success::class.java, channel.dropFinishedMark("b1", currentTime = 25.0, duration = 100.0))

      coVerifyOrder {
        repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = false))
        repository.updateMediaProgress("b1", UpdateMediaProgressRequest(currentTime = 25.0, progress = 0.25))
      }
    }

  @Test
  fun `a position at the start or the end of the book is not restored`() =
    runBlocking {
      coEvery { repository.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)

      channel.dropFinishedMark("b1", currentTime = 0.0, duration = 100.0)
      channel.dropFinishedMark("b1", currentTime = 95.0, duration = 100.0)

      coVerify(exactly = 2) { repository.updateMediaProgress("b1", any()) }
      coVerify(exactly = 2) { repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = false)) }
    }

  @Test
  fun `dropFinishedMark skips restore on non-finite or non-positive inputs and restores clamped progress at boundary`() =
    runBlocking {
      coEvery { repository.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)

      val invalidCases =
        listOf(
          Double.NaN to 100.0,
          Double.POSITIVE_INFINITY to 100.0,
          Double.NEGATIVE_INFINITY to 100.0,
          25.0 to Double.NaN,
          25.0 to Double.POSITIVE_INFINITY,
          25.0 to 0.0,
          25.0 to -10.0,
          -5.0 to 100.0,
        )
      invalidCases.forEach { (currentTime, duration) ->
        assertInstanceOf(OperationResult.Success::class.java, channel.dropFinishedMark("b1", currentTime, duration))
      }

      coVerify(exactly = invalidCases.size) { repository.updateMediaProgress("b1", any()) }
      coVerify(exactly = invalidCases.size) { repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = false)) }

      assertInstanceOf(OperationResult.Success::class.java, channel.dropFinishedMark("b1", currentTime = 90.0, duration = 100.0))
      coVerify(exactly = 1) { repository.updateMediaProgress("b1", UpdateMediaProgressRequest(currentTime = 90.0, progress = 0.9)) }
    }

  @Test
  fun `a failed drop does not touch the position`() =
    runBlocking {
      coEvery { repository.updateMediaProgress("b1", any()) } returns OperationResult.Error(OperationError.NetworkError)

      assertInstanceOf(OperationResult.Error::class.java, channel.dropFinishedMark("b1", currentTime = 25.0, duration = 100.0))

      coVerify(exactly = 1) { repository.updateMediaProgress("b1", any()) }
    }

  @Test
  fun `fetchProgress uses uncached endpoint and treats 404 as null progress`() =
    runBlocking {
      coEvery { repository.fetchLibraryItemProgressUncached("b1") } returns OperationResult.Error(OperationError.NotFoundError)
      coEvery { repository.fetchLibraryItemProgressUncached("b2") } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { repository.fetchLibraryItemProgressUncached("b3") } returns
        OperationResult.Success(
          MediaProgressResponse("b3", null, 42.0, true, 9_000L, 0.5, id = "mp-3"),
        )

      assertEquals(OperationResult.Success(null), channel.fetchProgress("b1"))
      assertInstanceOf(OperationResult.Error::class.java, channel.fetchProgress("b2"))
      assertEquals(
        OperationResult.Success(MediaProgress(currentTime = 42.0, isFinished = true, lastUpdate = 9_000L)),
        channel.fetchProgress("b3"),
      )
      coVerify(exactly = 0) { repository.fetchLibraryItemProgress(any()) }
    }

  private fun page(
    ids: List<String>,
    total: Int,
  ): OperationResult<LibraryItemsResponse> =
    OperationResult.Success(
      LibraryItemsResponse(
        results = ids.map { item(it) },
        page = 0,
        total = total,
      ),
    )

  // A series book as the ABS search response embeds it: no author or series metadata.
  private fun bareItem(id: String): LibraryItem =
    LibraryItem(
      id = id,
      media =
        Media(
          numChapters = null,
          metadata =
            LibraryMetadata(
              title = "Title $id",
              subtitle = null,
              seriesName = null,
              authorName = null,
            ),
        ),
    )

  private fun item(id: String): LibraryItem = itemWithSeries(id, "Dune")

  private fun itemWithSeries(
    id: String,
    seriesName: String?,
  ): LibraryItem =
    LibraryItem(
      id = id,
      media =
        Media(
          numChapters = null,
          metadata =
            LibraryMetadata(
              title = "Title $id",
              subtitle = null,
              seriesName = seriesName,
              authorName = "Frank Herbert",
            ),
        ),
    )

  companion object {
    private const val LIBRARY = "lib-1"
    private const val SERIES = "ser-1"
  }
}
