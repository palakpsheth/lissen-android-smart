package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.sortedForAuthorGroup
import org.grakovne.lissen.common.sortedForSeriesGroup
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.CatalogSyncService
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.groupId
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.ui.screens.library.paging.LibraryDefaultPagingSource
import org.grakovne.lissen.ui.screens.library.paging.LibrarySearchPagingSource
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class LibraryViewModel
  @Inject
  constructor(
    private val mediaChannel: LissenMediaProvider,
    private val preferences: LibraryPreferences,
    private val session: SessionPreferences,
    private val progressChangeNotifier: ProgressChangeNotifier,
    private val catalogSyncService: CatalogSyncService,
  ) : ViewModel() {
    private val _continueListening = MutableStateFlow(ContinueListening())
    val continueListening: StateFlow<ContinueListening> = _continueListening.asStateFlow()

    private val _recentBookUpdating = MutableStateFlow(false)
    val recentBookUpdating: StateFlow<Boolean> = _recentBookUpdating.asStateFlow()

    private val _finishedChanges = MutableStateFlow(mediaChannel.finishedChanges.value)
    val finishedChanges: StateFlow<Long> = _finishedChanges.asStateFlow()
    private var handledFinishedChanges = _finishedChanges.value

    init {
      viewModelScope.launch {
        mediaChannel.finishedChanges.drop(1).collect {
          _finishedChanges.update { it + 1 }
        }
      }

      viewModelScope.launch {
        progressChangeNotifier.nonMarkChanges.collect {
          _finishedChanges.update { it + 1 }
        }
      }

      viewModelScope.launch {
        _finishedChanges.drop(1).collectLatest {
          refreshContinueListening()
        }
      }
    }

    private val _searchRequested = MutableStateFlow(false)
    val searchRequested: StateFlow<Boolean> = _searchRequested.asStateFlow()

    private val _searchToken = MutableStateFlow(EMPTY_SEARCH)
    val searchToken: StateFlow<String> = _searchToken.asStateFlow()

    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount.asStateFlow()

    private val _groups = MutableStateFlow(LibraryGroupsState())
    val groups: StateFlow<LibraryGroupsState> = _groups.asStateFlow()
    private val groupEpoch = AtomicLong(0L)

    private val prefetchSemaphore = Semaphore(MAX_CONCURRENT_PREFETCH)

    private val pageConfig =
      PagingConfig(
        pageSize = PAGE_SIZE,
        initialLoadSize = PAGE_SIZE,
        prefetchDistance = PAGE_SIZE,
      )

    private val searchPageConfig = searchPagingConfig()

    fun getPager(isSearchRequested: Boolean) =
      when (isSearchRequested) {
        true -> searchPager
        false -> libraryPager
      }

    private val searchPager: Flow<PagingData<LibraryEntry>> =
      combine(
        _searchToken.debounce(SEARCH_DEBOUNCE_MILLIS),
        _searchRequested,
      ) { token, requested ->
        Pair(token, requested)
      }.flatMapLatest { (token, _) ->
        Pager(
          config = searchPageConfig,
          pagingSourceFactory = {
            val source =
              LibrarySearchPagingSource(
                preferences = preferences,
                mediaChannel = mediaChannel,
                searchToken = token,
                limit = PAGE_SEARCH_SIZE,
              ) { _totalCount.value = it }

            source
          },
        ).flow
      }.cachedIn(viewModelScope)

    private val libraryPager: Flow<PagingData<LibraryEntry>> by lazy {
      Pager(
        config = pageConfig,
        pagingSourceFactory = {
          val source = LibraryDefaultPagingSource(preferences, mediaChannel) { _totalCount.value = it }
          source
        },
      ).flow.cachedIn(viewModelScope)
    }

    fun requestSearch() {
      Timber.d("User action: requestSearch")
      _searchRequested.value = true
    }

    fun dismissSearch() {
      Timber.d("User action: dismissSearch")
      _searchRequested.value = false
      _searchToken.value = EMPTY_SEARCH
    }

    fun updateSearch(token: String) {
      _searchToken.value = token
    }

    fun toggleGroup(
      entry: LibraryEntry,
      exclusive: Boolean = false,
    ) {
      val groupId = entry.groupId() ?: return
      Timber.d("User action: toggleGroup $groupId")

      when (groupId in _groups.value.expanded) {
        true -> {
          _groups.update { it.copy(expanded = it.expanded - groupId) }
        }

        false -> {
          _groups.update { it.copy(expanded = if (exclusive) setOf(groupId) else it.expanded + groupId) }
          viewModelScope.launch { fetchGroupBooks(entry) }
        }
      }
    }

    fun prefetchGroup(entry: LibraryEntry) {
      val groupId = entry.groupId() ?: return
      if (alreadyResolved(groupId)) {
        return
      }

      viewModelScope.launch {
        prefetchSemaphore.withPermit {
          fetchGroupBooks(entry)
        }
      }
    }

    fun collapseGroups() {
      _groups.update { it.copy(expanded = emptySet()) }
    }

    fun resetGroupExpansion() {
      groupEpoch.incrementAndGet()
      _groups.value = LibraryGroupsState()
    }

    fun reorderLoadedGroups() {
      _groups.update { state ->
        if (state.books.isEmpty()) {
          state
        } else {
          val reordered =
            state.books.mapValues { (groupId, books) ->
              val meta = state.groupMeta[groupId] ?: LibraryGroupMeta.Other
              sortGroupBooks(books, meta)
            }
          state.copy(books = reordered)
        }
      }
    }

    private fun sortGroupBooks(
      books: List<Book>,
      meta: LibraryGroupMeta,
    ): List<Book> =
      when (meta) {
        is LibraryGroupMeta.Series -> {
          val ordering =
            preferences
              .getLibraryOrdering(LibraryGrouping.SERIES)
              .effectiveIn(LibraryGrouping.SERIES, LibraryType.LIBRARY)
          books.sortedForSeriesGroup(meta.title, ordering)
        }

        LibraryGroupMeta.Author -> {
          val ordering =
            preferences
              .getLibraryOrdering(LibraryGrouping.AUTHOR)
              .effectiveIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY)
          books.sortedForAuthorGroup(ordering)
        }

        LibraryGroupMeta.Other -> {
          books
        }
      }

    private fun alreadyResolved(groupId: String): Boolean = groupId in _groups.value.books || groupId in _groups.value.loading

    private suspend fun fetchGroupBooks(entry: LibraryEntry) {
      val groupId = entry.groupId() ?: return
      if (entry is LibraryEntry.PlaylistEntry || alreadyResolved(groupId)) {
        return
      }

      val preferredLibrary = preferences.getPreferredLibrary() ?: return
      val libraryId = preferredLibrary.id
      val libraryType = preferredLibrary.type
      val meta =
        when (entry) {
          is LibraryEntry.SeriesEntry -> LibraryGroupMeta.Series(entry.title)
          is LibraryEntry.AuthorEntry -> LibraryGroupMeta.Author
          else -> LibraryGroupMeta.Other
        }

      val startEpoch = groupEpoch.get()
      _groups.update { state ->
        if (groupEpoch.get() != startEpoch) state else state.copy(loading = state.loading + groupId)
      }

      try {
        val result =
          when (entry) {
            is LibraryEntry.SeriesEntry -> {
              mediaChannel.fetchSeriesItems(libraryId = libraryId, seriesId = entry.id)
            }

            is LibraryEntry.AuthorEntry -> {
              mediaChannel.fetchAuthorBooks(
                libraryId = libraryId,
                authorId = entry.id,
                authorName = entry.name,
                libraryType = libraryType,
              )
            }

            is LibraryEntry.GenreEntry -> {
              mediaChannel.fetchGenreBooks(libraryId = libraryId, genre = entry.name)
            }

            is LibraryEntry.NarratorEntry -> {
              mediaChannel.fetchNarratorBooks(libraryId = libraryId, narrator = entry.name)
            }

            is LibraryEntry.PlaylistEntry -> {
              null
            }

            is LibraryEntry.BookEntry -> {
              null
            }
          }

        result?.fold(
          onSuccess = { books ->
            _groups.update { state ->
              if (groupEpoch.get() != startEpoch) {
                state
              } else {
                val ordered = sortGroupBooks(books, meta)
                state.copy(
                  books = state.books + (groupId to ordered),
                  loading = state.loading - groupId,
                  groupMeta = state.groupMeta + (groupId to meta),
                )
              }
            }
          },
          onFailure = {
            _groups.update { state ->
              if (groupEpoch.get() != startEpoch) state else state.copy(loading = state.loading - groupId)
            }
          },
        )
      } catch (cancelled: CancellationException) {
        _groups.update { state ->
          if (groupEpoch.get() != startEpoch) state else state.copy(loading = state.loading - groupId)
        }
        throw cancelled
      }
    }

    fun applyLinkedSearch(token: String) {
      Timber.d("User action: applyLinkedSearch")
      _searchToken.value = token
      _searchRequested.value = true
    }

    fun fetchPreferredLibraryTitle(): String? =
      preferences
        .getPreferredLibrary()
        ?.title

    fun fetchPreferredLibraryType() = preferences.getPreferredLibraryType()

    fun hasCredentials() = session.hasCredentials()

    suspend fun <T> revalidating(block: suspend () -> T): T = mediaChannel.revalidating(block)

    fun requestCatalogSync() {
      catalogSyncService.requestSync(force = true)
    }

    /** Refreshes the content once per change of [finishedChanges]; the pager outlives the screen, and so does what it has seen. */
    fun refreshOnFinishedChange(refreshPaging: () -> Unit) {
      val changes = finishedChanges.value
      if (changes == handledFinishedChanges) return

      handledFinishedChanges = changes
      refreshPaging()
    }

    suspend fun fetchRecentListening() {
      _recentBookUpdating.value = true

      try {
        refreshContinueListening()
      } finally {
        _recentBookUpdating.value = false
      }
    }

    private suspend fun refreshContinueListening() {
      val preferredLibrary = preferences.getPreferredLibrary()?.id ?: return

      mediaChannel
        .fetchContinueListening(preferredLibrary)
        .fold(
          onSuccess = { _continueListening.value = it },
          onFailure = { },
        )
    }

    companion object {
      private const val EMPTY_SEARCH = ""
      private const val PAGE_SIZE = 20
      private const val PAGE_SEARCH_SIZE = 20
      private const val SEARCH_DEBOUNCE_MILLIS = 600L
      private const val MAX_CONCURRENT_PREFETCH = 3

      // The author-expansion page fans out to one request per author, so it loads only once the
      // last result is on screen. prefetchDistance must stay at least 1: Paging skips an append
      // while presentedItemsBeyondAnchor >= prefetchDistance, so 0 would never load it.
      internal fun searchPagingConfig() =
        PagingConfig(
          pageSize = PAGE_SEARCH_SIZE,
          initialLoadSize = PAGE_SEARCH_SIZE,
          prefetchDistance = 1,
        )
    }
  }

sealed interface LibraryGroupMeta {
  data class Series(
    val title: String,
  ) : LibraryGroupMeta

  data object Author : LibraryGroupMeta

  data object Other : LibraryGroupMeta
}

data class LibraryGroupsState(
  val expanded: Set<String> = emptySet(),
  val books: Map<String, List<Book>> = emptyMap(),
  val loading: Set<String> = emptySet(),
  val groupMeta: Map<String, LibraryGroupMeta> = emptyMap(),
)
