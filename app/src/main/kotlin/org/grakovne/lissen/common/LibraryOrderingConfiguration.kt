package org.grakovne.lissen.common

import androidx.annotation.Keep
import androidx.compose.runtime.saveable.Saver
import com.squareup.moshi.JsonClass
import org.grakovne.lissen.domain.LibraryType

@Keep
@JsonClass(generateAdapter = true)
data class LibraryOrderingConfiguration(
  val option: LibraryOrderingOption,
  val direction: LibraryOrderingDirection,
) {
  companion object {
    val default =
      LibraryOrderingConfiguration(
        option = LibraryOrderingOption.TITLE,
        direction = LibraryOrderingDirection.ASCENDING,
      )

    val saver: Saver<LibraryOrderingConfiguration, List<String>> =
      Saver(
        save = {
          listOf(it.option.name, it.direction.name)
        },
        restore = {
          LibraryOrderingConfiguration(
            option =
              it
                .getOrNull(0)
                ?.let { raw -> runCatching { LibraryOrderingOption.valueOf(raw) }.getOrNull() }
                ?: LibraryOrderingOption.TITLE,
            direction =
              it
                .getOrNull(1)
                ?.let { raw -> runCatching { LibraryOrderingDirection.valueOf(raw) }.getOrNull() }
                ?: LibraryOrderingDirection.ASCENDING,
          )
        },
      )
  }
}

fun LibraryOrderingConfiguration.effectiveIn(
  grouping: LibraryGrouping,
  libraryType: LibraryType?,
): LibraryOrderingConfiguration {
  val effectiveGrouping = grouping.effectiveIn(libraryType)
  return if (option.isAvailableIn(effectiveGrouping, libraryType)) {
    this
  } else {
    effectiveGrouping.defaultOrdering()
  }
}
