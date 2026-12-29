package org.grakovne.lissen.common

import androidx.annotation.Keep
import org.grakovne.lissen.domain.LibraryType

@Keep
enum class LibraryOrderingOption {
  TITLE,
  AUTHOR,
  PUBLISHED_YEAR,
  SERIES,
  CREATED_AT,
  UPDATED_AT,
}

fun LibraryOrderingOption.isAvailableIn(
  grouping: LibraryGrouping,
  libraryType: LibraryType?,
): Boolean =
  when (grouping.effectiveIn(libraryType)) {
    LibraryGrouping.NONE -> {
      when (this) {
        LibraryOrderingOption.TITLE,
        LibraryOrderingOption.AUTHOR,
        LibraryOrderingOption.CREATED_AT,
        LibraryOrderingOption.UPDATED_AT,
        -> true

        LibraryOrderingOption.PUBLISHED_YEAR -> libraryType == LibraryType.LIBRARY

        LibraryOrderingOption.SERIES -> false
      }
    }

    LibraryGrouping.SERIES -> {
      true
    }

    LibraryGrouping.AUTHOR -> {
      this != LibraryOrderingOption.AUTHOR
    }

    LibraryGrouping.GENRE,
    LibraryGrouping.NARRATOR,
    LibraryGrouping.PLAYLIST,
    -> {
      false
    }
  }
