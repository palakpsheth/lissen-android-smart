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
  fun `shouldServeLibraryLocalFirst allows only NONE, SERIES, GENRE, NARRATOR when online audiobook catalog exists`() =
    runBlocking {
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-unsynced") } returns false

      val allowed = setOf(LibraryGrouping.NONE, LibraryGrouping.SERIES, LibraryGrouping.GENRE, LibraryGrouping.NARRATOR)
      for (grouping in LibraryGrouping.entries) {
        val eligible =
          delegate.shouldServeLibraryLocalFirst(
            libraryId = "lib-1",
            libraryType = LibraryType.LIBRARY,
            grouping = grouping,
            isAudiobookLibrary = true,
            forceCache = false,
          )
        assertEquals(grouping in allowed, eligible, "Expected eligibility=${grouping in allowed} for $grouping")
      }

      assertFalse(
        delegate
          .shouldServeLibraryLocalFirst("lib-1", LibraryType.LIBRARY, LibraryGrouping.NONE, isAudiobookLibrary = true, forceCache = true),
      )
      assertFalse(
        delegate
          .shouldServeLibraryLocalFirst("lib-1", LibraryType.LIBRARY, LibraryGrouping.NONE, isAudiobookLibrary = false, forceCache = false),
      )
      assertFalse(
        delegate
          .shouldServeLibraryLocalFirst("lib-1", LibraryType.PODCAST, LibraryGrouping.NONE, isAudiobookLibrary = true, forceCache = false),
      )
      assertFalse(
        delegate.shouldServeLibraryLocalFirst(
          "lib-unsynced",
          LibraryType.LIBRARY,
          LibraryGrouping.NONE,
          isAudiobookLibrary = true,
          forceCache = false,
        ),
      )
      assertTrue(
        delegate.shouldServeLibraryLocalFirst("lib-1", null, LibraryGrouping.SERIES, isAudiobookLibrary = true, forceCache = false),
      )
    }

  @Test
  fun `fetchLibraryPageLocalFirst delegates with effective ordering and hideCompleted when synced, returns null otherwise`() =
    runBlocking {
      val ordering = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      every { libraryPreferences.getLibraryOrdering(LibraryGrouping.SERIES) } returns ordering
      every { libraryPreferences.getHideCompleted() } returns true
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-unsynced") } returns false

      val expectedPage =
        PagedItems<LibraryEntry>(
          items = listOf(LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))),
          currentPage = 1,
          totalItems = 10,
        )
      coEvery {
        catalogRepository.fetchLibraryPage(
          libraryId = "lib-1",
          grouping = LibraryGrouping.SERIES,
          ordering = ordering,
          hideCompleted = true,
          page = 1,
          pageSize = 20,
        )
      } returns expectedPage

      assertEquals(expectedPage, delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.SERIES, pageNumber = 1, pageSize = 20))
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.AUTHOR, pageNumber = 0, pageSize = 20))
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.PLAYLIST, pageNumber = 0, pageSize = 20))
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-unsynced", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20))

      // DB failure falls back gracefully to null
      coEvery { catalogRepository.fetchLibraryPage("lib-1", LibraryGrouping.NONE, any(), any(), any(), any()) } throws
        IllegalStateException("db locked")
      assertNull(delegate.fetchLibraryPageLocalFirst("lib-1", LibraryGrouping.NONE, pageNumber = 0, pageSize = 20))
    }

  @Test
  fun `searchBooksLocalFirst returns non-empty results when synced and null when empty or unsynced`() =
    runBlocking {
      val dune = Book("b1", null, "Dune #1", "Dune", "Frank Herbert")
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-unsynced") } returns false
      coEvery { catalogRepository.searchBooks("lib-1", "dune", 20) } returns listOf(dune)
      coEvery { catalogRepository.searchBooks("lib-1", "missing", 20) } returns emptyList()

      assertEquals(listOf(dune), delegate.searchBooksLocalFirst("lib-1", "dune", 20))
      assertNull(delegate.searchBooksLocalFirst("lib-1", "missing", 20))
      assertNull(delegate.searchBooksLocalFirst("lib-unsynced", "dune", 20))
      coVerify(exactly = 0) { catalogRepository.searchBooks("lib-unsynced", any(), any()) }
    }

  @Test
  fun `shouldSkipAuthorSearch mirrors hasCatalog`() =
    runBlocking {
      coEvery { catalogRepository.hasCatalog("lib-1") } returns true
      coEvery { catalogRepository.hasCatalog("lib-2") } returns false

      assertTrue(delegate.shouldSkipAuthorSearch("lib-1"))
      assertFalse(delegate.shouldSkipAuthorSearch("lib-2"))
    }

  @Test
  fun `fetchLocalSeriesItems honors includeFinished and hideCompleted`() =
    runBlocking {
      val b1 = Book("b1", null, "Saga #1", "Book 1", "Author")
      val b2 = Book("b2", null, "Saga #2", "Book 2", "Author")
      coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchFinishedBookIds("lib-1") } returns setOf("b1")

      every { libraryPreferences.getHideCompleted() } returns false
      assertEquals(listOf(b1, b2), delegate.fetchLocalSeriesItems("lib-1", "ser-1", includeFinished = false))

      every { libraryPreferences.getHideCompleted() } returns true
      assertEquals(listOf(b2), delegate.fetchLocalSeriesItems("lib-1", "ser-1", includeFinished = false))
      assertEquals(listOf(b1, b2), delegate.fetchLocalSeriesItems("lib-1", "ser-1", includeFinished = true))
    }

  @Test
  fun `fetchLocalAuthorBooks, fetchLocalGenreBooks, and fetchLocalNarratorBooks delegate and honor hideCompleted`() =
    runBlocking {
      val b1 = Book("b1", null, null, "Done", "Author")
      val b2 = Book("b2", null, null, "Open", "Author")
      coEvery { catalogRepository.fetchAuthorBooks("lib-1", "Author") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchGenreBooks("lib-1", "Sci-Fi") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchNarratorBooks("lib-1", "Ray Porter") } returns listOf(b1, b2)
      coEvery { catalogRepository.fetchFinishedBookIds("lib-1") } returns setOf("b1")

      every { libraryPreferences.getHideCompleted() } returns false
      assertEquals(listOf(b1, b2), delegate.fetchLocalAuthorBooks("lib-1", "Author"))
      assertEquals(listOf(b1, b2), delegate.fetchLocalGenreBooks("lib-1", "Sci-Fi"))
      assertEquals(listOf(b1, b2), delegate.fetchLocalNarratorBooks("lib-1", "Ray Porter"))

      every { libraryPreferences.getHideCompleted() } returns true
      assertEquals(listOf(b2), delegate.fetchLocalAuthorBooks("lib-1", "Author"))
      assertEquals(listOf(b2), delegate.fetchLocalGenreBooks("lib-1", "Sci-Fi"))
      assertEquals(listOf(b2), delegate.fetchLocalNarratorBooks("lib-1", "Ray Porter"))
    }
}
