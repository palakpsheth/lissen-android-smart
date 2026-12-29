package org.grakovne.lissen.content

import kotlinx.coroutines.CancellationException
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalFirstCatalogDelegate
  @Inject
  constructor(
    private val catalogRepository: CatalogRepository,
    private val libraryPreferences: LibraryPreferences,
  ) {
    suspend fun shouldServeLibraryLocalFirst(
      libraryId: String,
      libraryType: LibraryType?,
      grouping: LibraryGrouping,
      isAudiobookLibrary: Boolean,
      forceCache: Boolean,
    ): Boolean {
      if (forceCache || !isAudiobookLibrary) return false
      if (libraryType != null && libraryType != LibraryType.LIBRARY) return false
      if (grouping !in ONLINE_LOCAL_FIRST_GROUPINGS) return false
      return runLocalCatalogRead("hasCatalog") { catalogRepository.hasCatalog(libraryId) } == true
    }

    suspend fun fetchLibraryPageLocalFirst(
      libraryId: String,
      grouping: LibraryGrouping,
      pageNumber: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry>? {
      if (grouping !in ONLINE_LOCAL_FIRST_GROUPINGS) return null
      if (runLocalCatalogRead("hasCatalog") { catalogRepository.hasCatalog(libraryId) } != true) return null
      val ordering = libraryPreferences.getLibraryOrdering(grouping).effectiveIn(grouping, LibraryType.LIBRARY)
      val hideCompleted = libraryPreferences.getHideCompleted()
      return runLocalCatalogRead("fetchLibraryPage") {
        catalogRepository.fetchLibraryPage(
          libraryId = libraryId,
          grouping = grouping,
          ordering = ordering,
          hideCompleted = hideCompleted,
          page = pageNumber,
          pageSize = pageSize,
        )
      }
    }

    suspend fun searchBooksLocalFirst(
      libraryId: String,
      query: String,
      limit: Int,
    ): List<Book>? {
      if (runLocalCatalogRead("hasCatalog") { catalogRepository.hasCatalog(libraryId) } != true) return null
      return runLocalCatalogRead("searchBooks") {
        catalogRepository.searchBooks(libraryId = libraryId, query = query, limit = limit)
      }?.takeIf { it.isNotEmpty() }
    }

    suspend fun shouldSkipAuthorSearch(libraryId: String): Boolean =
      runLocalCatalogRead("shouldSkipAuthorSearch") { catalogRepository.hasCatalog(libraryId) } == true

    suspend fun fetchLocalSeriesItems(
      libraryId: String,
      seriesId: String,
      includeFinished: Boolean = false,
    ): List<Book> {
      val books = catalogRepository.fetchSeriesBooks(seriesId)
      return if (includeFinished) books else filterCompletedIfEnabled(libraryId, books)
    }

    suspend fun fetchLocalAuthorBooks(
      libraryId: String,
      authorName: String,
    ): List<Book> = filterCompletedIfEnabled(libraryId, catalogRepository.fetchAuthorBooks(libraryId, authorName))

    suspend fun fetchLocalGenreBooks(
      libraryId: String,
      genre: String,
    ): List<Book> = filterCompletedIfEnabled(libraryId, catalogRepository.fetchGenreBooks(libraryId, genre))

    suspend fun fetchLocalNarratorBooks(
      libraryId: String,
      narrator: String,
    ): List<Book> = filterCompletedIfEnabled(libraryId, catalogRepository.fetchNarratorBooks(libraryId, narrator))

    private suspend fun filterCompletedIfEnabled(
      libraryId: String,
      books: List<Book>,
    ): List<Book> {
      if (books.isEmpty() || !libraryPreferences.getHideCompleted()) return books
      val finishedIds = catalogRepository.fetchFinishedBookIds(libraryId)
      if (finishedIds.isEmpty()) return books
      return books.filterNot { it.id in finishedIds }
    }

    private suspend inline fun <T> runLocalCatalogRead(
      operation: String,
      crossinline block: suspend () -> T,
    ): T? =
      try {
        block()
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (ex: Exception) {
        Timber.w(ex, "Local-first catalog read failed: $operation")
        null
      }

    companion object {
      val ONLINE_LOCAL_FIRST_GROUPINGS: Set<LibraryGrouping> =
        setOf(
          LibraryGrouping.NONE,
          LibraryGrouping.SERIES,
          LibraryGrouping.GENRE,
          LibraryGrouping.NARRATOR,
        )
    }
  }
