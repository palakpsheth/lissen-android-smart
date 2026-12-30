package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.defaultOrdering
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class LibrarySettingsViewModel
  @Inject
  constructor(
    private val mediaChannel: LissenMediaProvider,
    private val library: LibraryPreferences,
  ) : ViewModel() {
    private val _libraries = MutableStateFlow<List<Library>>(emptyList())
    val libraries: StateFlow<List<Library>> = _libraries.asStateFlow()

    private val _preferredLibrary = MutableStateFlow<Library?>(library.getPreferredLibrary())
    val preferredLibrary: StateFlow<Library?> = _preferredLibrary.asStateFlow()

    val preferredLibraryOrdering: StateFlow<LibraryOrderingConfiguration> =
      combine(
        library.libraryOrderingsFlow,
        library.libraryGroupingFlow,
        library.preferredLibraryTypeFlow,
      ) { orderings, rawGrouping, type ->
        val effectiveGrouping = rawGrouping.effectiveIn(type)
        val stored = orderings[effectiveGrouping] ?: effectiveGrouping.defaultOrdering()
        stored.effectiveIn(effectiveGrouping, type)
      }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = fetchLibraryOrdering(),
      )

    val preferredLibraryType: StateFlow<LibraryType> =
      library.preferredLibraryTypeFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), library.getPreferredLibraryType())

    val hideCompleted = library.hideCompletedFlow

    val libraryViewSettings: StateFlow<LibraryViewSettings> =
      library.libraryViewSettingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, library.getLibraryViewSettings())

    val libraryGrouping: Flow<LibraryGrouping> =
      combine(library.libraryGroupingFlow, library.preferredLibraryTypeFlow) { grouping, type -> grouping.effectiveIn(type) }

    suspend fun fetchLibraries() {
      val cached = mediaChannel.fetchCachedLibraries()
      if (cached.isNotEmpty()) {
        _libraries.value = cached

        val preferredLibrary = library.getPreferredLibrary()
        _preferredLibrary.value =
          when (preferredLibrary) {
            null -> _preferredLibrary.value ?: cached.firstOrNull()
            else -> cached.find { it.id == preferredLibrary.id } ?: preferredLibrary
          }
      }

      when (val response = mediaChannel.fetchLibraries()) {
        is OperationResult.Success -> {
          val libraries = response.data
          _libraries.value = libraries

          val preferredLibrary = library.getPreferredLibrary()

          _preferredLibrary.value =
            when (preferredLibrary) {
              null -> libraries.firstOrNull() ?: _preferredLibrary.value
              else -> libraries.find { it.id == preferredLibrary.id } ?: preferredLibrary
            }
        }

        is OperationResult.Error -> {
          if (_libraries.value.isEmpty()) {
            _libraries.value = library.getPreferredLibrary()?.let { listOf(it) } ?: emptyList()
          }
        }
      }
    }

    fun fetchPreferredLibraryId(): String = library.getPreferredLibrary()?.id ?: ""

    fun fetchLibraryGrouping(): LibraryGrouping {
      val type = library.getPreferredLibraryType()
      return library.getLibraryGrouping(library.activeLibraryId()).effectiveIn(type)
    }

    fun fetchLibraryOrdering(): LibraryOrderingConfiguration {
      val type = library.getPreferredLibraryType()
      val effectiveGrouping = library.getLibraryGrouping(library.activeLibraryId()).effectiveIn(type)
      return library.getLibraryOrdering(effectiveGrouping).effectiveIn(effectiveGrouping, type)
    }

    fun preferLibrary(library: Library) {
      Timber.d("User action: preferLibrary ${library.id} '${library.title}'")
      _preferredLibrary.value = library
      this.library.savePreferredLibrary(library)
    }

    fun preferLibraryOrdering(configuration: LibraryOrderingConfiguration) {
      val type = library.getPreferredLibraryType()
      val effectiveGrouping = library.getLibraryGrouping(library.activeLibraryId()).effectiveIn(type)
      val sanitized = configuration.effectiveIn(effectiveGrouping, type)
      Timber.d("User action: preferLibraryOrdering $sanitized for grouping=$effectiveGrouping")
      library.saveLibraryOrdering(effectiveGrouping, sanitized)
    }

    fun toggleHideCompleted() {
      Timber.d("User action: toggleHideCompleted (current=${library.getHideCompleted()})")
      library.saveHideCompleted(library.getHideCompleted().not())
    }

    fun preferLibraryViewSettings(settings: LibraryViewSettings) {
      Timber.d("User action: preferLibraryViewSettings $settings")
      library.saveLibraryViewSettings(settings)
    }

    fun preferLibraryGrouping(grouping: LibraryGrouping) {
      val libraryId = library.activeLibraryId() ?: return
      Timber.d("User action: preferLibraryGrouping $grouping for $libraryId")
      library.saveLibraryGrouping(libraryId, grouping)
    }
  }
