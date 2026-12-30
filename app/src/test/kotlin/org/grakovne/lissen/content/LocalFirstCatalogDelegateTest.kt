package org.grakovne.lissen.content

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class LocalFirstCatalogDelegateTest {
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private lateinit var delegate: LocalFirstCatalogDelegate

  @BeforeEach
  fun setUp() {
    every { libraryPreferences.getLibraryOrdering(any()) } returns LibraryOrderingConfiguration.default
    every { libraryPreferences.getHideCompleted() } returns false
    delegate = LocalFirstCatalogDelegate(catalogRepository, libraryPreferences)
  }

  @Test
  fun `fetchLibraryPageLocalFirst allows NONE SERIES GENRE NARRATOR on audiobook catalog and gates hideCompleted`() =
    runBlocking {
      val ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      every { libraryPreferences.getLibraryOrdering(any()) } returns ordering
      every { libraryPreferences.getHideCompleted() } returns true
      every { libraryPreferences.isForceCache() } returns false
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-unsynced") } returns false

      val expectedPage =
        PagedItems<LibraryEntry>(
          items = listOf(LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))),
          currentPage = 0,
          totalItems = 1,
        )
      coEvery {
        catalogRepository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = any(),
          ordering = any(),
          hideCompleted = any(),
          page = any(),
          pageSize = any(),
        )
      } returns expectedPage

      // NONE supports online hideCompleted -> passes hideCompleted = true
      assertEquals(
        expectedPage,
        delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20),
      )
      coVerify(exactly = 1) {
        catalogRepository.fetchLibraryPage("lib-1", LibraryGrouping.NONE, any(), hideCompleted = true, page = 0, pageSize = 20)
      }

      // SERIES, GENRE, NARRATOR do NOT support online hideCompleted -> pass hideCompleted = false
      for (grouping in listOf(LibraryGrouping.SERIES, LibraryGrouping.GENRE, LibraryGrouping.NARRATOR)) {
        assertEquals(
          expectedPage,
          delegate.fetchLibraryPageLocalFirst("lib-1", grouping, pageNumber = 1, pageSize = 20),
        )
        coVerify(exactly = 1) {
          catalogRepository.fetchLibraryPage("lib-1", grouping, any(), hideCompleted = false, page = 1, pageSize = 20)
        }
      }

      // AUTHOR, PLAYLIST, podcast, non-audiobook, Force Cache, and unsynced return null
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.AUTHOR, pageNumber = 0, pageSize = 20))
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.PLAYLIST, pageNumber = 0, pageSize = 20))
      assertNull(
        delegate.fetchLibraryPageLocalFirst(
          "lib-1",
          LibraryGrouping.NONE,
          pageNumber = 0,
          pageSize = 20,
          libraryType = LibraryType.PODCAST,
        ),
      )
      assertNull(
        delegate.fetchLibraryPageLocalFirst(
          "lib-1",
          LibraryGrouping.NONE,
          pageNumber = 0,
          pageSize = 20,
          isAudiobookLibrary = false,
        ),
      )
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-unsynced", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20))

      every { libraryPreferences.isForceCache() } returns true
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20))
      every { libraryPreferences.isForceCache() } returns false

      // DB failure falls back gracefully to null
      coEvery { catalogRepository.fetchLibraryPage("lib-1", LibraryGrouping.NONE, any(), any(), any(), any()) } throws
        IllegalStateException("db locked")
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20))
    }

  @Test
  fun `searchBooksLocalFirst returns non-empty results and shouldSkipAuthorSearch matches only locally served query`() =
    runBlocking {
      val dune = Book("b1", null, "Dune #1", "Dune", "Frank Herbert")
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-unsynced") } returns false
      coEvery { catalogRepository.searchBooks("lib-1", "dune", 20) } returns listOf(dune)
      coEvery { catalogRepository.searchBooks("lib-1", "missing", 20) } returns emptyList()

      assertFalse(delegate.shouldSkipAuthorSearch("lib-1", "dune"))

      assertEquals(listOf(dune), delegate.searchBooksLocalFirst("lib-1", "dune", 20))
      assertTrue(delegate.shouldSkipAuthorSearch("lib-1", "dune"))
      assertFalse(delegate.shouldSkipAuthorSearch("lib-1", "other"))
      assertFalse(delegate.shouldSkipAuthorSearch("lib-2", "dune"))

      // Empty local result returns null and does NOT skip remote author search for that query
      assertNull(delegate.searchBooksLocalFirst("lib-1", "missing", 20))
      assertFalse(delegate.shouldSkipAuthorSearch("lib-1", "missing"))

      assertNull(delegate.searchBooksLocalFirst("lib-unsynced", "dune", 20))
      coVerify(exactly = 0) { catalogRepository.searchBooks("lib-unsynced", any(), any()) }
    }

  @Test
  fun `online local group seeds do not filter completed books where remote group endpoints return all items`() =
    runBlocking {
      val b1 = Book("b1", null, "Saga #1", "Done", "Author")
      val b2 = Book("b2", null, "Saga #2", "Open", "Author")
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchAuthorBooks("lib-1", "Author") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchGenreBooks("lib-1", "Sci-Fi") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchNarratorBooks("lib-1", "Ray Porter") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchFinishedBookIds("lib-1") } returns setOf("b1")

      every { libraryPreferences.getHideCompleted() } returns true
      assertEquals(listOf(b1, b2), delegate.fetchLocalSeriesItems("ser-1"))
      assertEquals(listOf(b1, b2), delegate.fetchLocalAuthorBooks("lib-1", "Author"))
      assertEquals(listOf(b1, b2), delegate.fetchLocalGenreBooks("lib-1", "Sci-Fi"))
      assertEquals(listOf(b1, b2), delegate.fetchLocalNarratorBooks("lib-1", "Ray Porter"))
      coVerify(exactly = 0) { catalogRepository.fetchFinishedBookIds(any()) }
    }
}
