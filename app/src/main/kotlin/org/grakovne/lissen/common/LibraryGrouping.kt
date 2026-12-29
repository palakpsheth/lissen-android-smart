package org.grakovne.lissen.common

import org.grakovne.lissen.domain.LibraryType

enum class LibraryGrouping {
  NONE,
  SERIES,
  AUTHOR,
  GENRE,
  NARRATOR,
  PLAYLIST,
}

val HIDE_COMPLETED_GROUPINGS: Set<LibraryGrouping> = setOf(LibraryGrouping.NONE)

val ORDERING_SUPPORTED_GROUPINGS: Set<LibraryGrouping> =
  setOf(LibraryGrouping.NONE, LibraryGrouping.SERIES, LibraryGrouping.AUTHOR)

fun LibraryGrouping.isAvailableIn(libraryType: LibraryType?): Boolean =
  libraryType == LibraryType.LIBRARY || this == LibraryGrouping.NONE || this == LibraryGrouping.PLAYLIST

fun LibraryGrouping.effectiveIn(libraryType: LibraryType?): LibraryGrouping =
  takeIf { it.isAvailableIn(libraryType) } ?: LibraryGrouping.NONE

fun LibraryGrouping.supportsHideCompleted(): Boolean = this in HIDE_COMPLETED_GROUPINGS

fun LibraryGrouping.supportsOrdering(): Boolean = this in ORDERING_SUPPORTED_GROUPINGS

fun LibraryGrouping.defaultOrdering(): LibraryOrderingConfiguration =
  when (this) {
    LibraryGrouping.SERIES -> {
      LibraryOrderingConfiguration(
        option = LibraryOrderingOption.SERIES,
        direction = LibraryOrderingDirection.ASCENDING,
      )
    }

    LibraryGrouping.AUTHOR -> {
      LibraryOrderingConfiguration(
        option = LibraryOrderingOption.PUBLISHED_YEAR,
        direction = LibraryOrderingDirection.ASCENDING,
      )
    }

    LibraryGrouping.NONE,
    LibraryGrouping.GENRE,
    LibraryGrouping.NARRATOR,
    LibraryGrouping.PLAYLIST,
    -> {
      LibraryOrderingConfiguration.default
    }
  }
