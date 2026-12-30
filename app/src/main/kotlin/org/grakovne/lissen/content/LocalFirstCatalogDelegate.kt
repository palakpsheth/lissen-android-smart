package org.grakovne.lissen.content

import kotlinx.coroutines.CancellationException
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.supportsHideCompleted
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalFirstCatalogDelegate
  @Inject
  constructor(
    private val catalogRepository: CatalogRepository,
    private val libraryPreferences: LibraryPreferences,
  ) {
    private data class LocalSearchKey(
      val libraryId: String,
      val query: String,
    )

    private val lastLocalServedSearch = AtomicReference<LocalSearchKey?>(null)

    suspend fun fetchLibraryPageLocalFirst(
      libraryId: String,
      grouping: LibraryGrouping,
      pageNumber: Int,
      pageSize: Int,
      libraryType: LibraryType? = LibraryType.LIBRARY,
      isAudiobookLibrary: Boolean = true,
    ): PagedItems<LibraryEntry>? {
      if (!isAudiobookLibrary || libraryPreferences.isForceCache()) return null
      if (libraryType != null && libraryType != LibraryType.LIBRARY) return null
      if (grouping !in ONLINE_LOCAL_FIRST_GROUPINGS) return null
      if (runLocalCatalogRead("hasCatalog") { catalogRepository.hasCatalog(libraryId) } != true) return null
      val ordering = libraryPreferences.getLibraryOrdering(grouping).effectiveIn(grouping, LibraryType.LIBRARY)
      val hideCompleted = grouping.supportsHideCompleted() && libraryPreferences.getHideCompleted()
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
      val key = LocalSearchKey(libraryId = libraryId, query = query)
      if (runLocalCatalogRead("hasCatalog") { catalogRepository.hasCatalog(libraryId) } != true) {
        lastLocalServedSearch.compareAndSet(key, null)
        return null
      }
      val results =
        runLocalCatalogRead("searchBooks") {
          catalogRepository.searchBooks(libraryId = libraryId, query = query, limit = limit)
        }?.takeIf { it.isNotEmpty() }
      if (results != null) {
        lastLocalServedSearch.set(key)
      } else {
        lastLocalServedSearch.compareAndSet(key, null)
      }
      return results
    }

    fun recordLocalSearchServed(
      libraryId: String,
      query: String,
    ) {
      lastLocalServedSearch.set(LocalSearchKey(libraryId = libraryId, query = query))
    }

    fun clearLastLocalSearch() {
      lastLocalServedSearch.set(null)
    }

    fun shouldSkipAuthorSearch(
      libraryId: String,
      query: String,
    ): Boolean = lastLocalServedSearch.get() == LocalSearchKey(libraryId = libraryId, query = query)

    suspend fun fetchLocalSeriesItems(seriesId: String): List<Book> = catalogRepository.fetchSeriesBooks(seriesId)

    suspend fun fetchLocalAuthorBooks(
      libraryId: String,
      authorName: String,
    ): List<Book> = catalogRepository.fetchAuthorBooks(libraryId, authorName)

    suspend fun fetchLocalGenreBooks(
      libraryId: String,
      genre: String,
    ): List<Book> = catalogRepository.fetchGenreBooks(libraryId, genre)

    suspend fun fetchLocalNarratorBooks(
      libraryId: String,
      narrator: String,
    ): List<Book> = catalogRepository.fetchNarratorBooks(libraryId, narrator)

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
