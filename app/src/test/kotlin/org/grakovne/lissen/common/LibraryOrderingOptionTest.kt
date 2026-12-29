package org.grakovne.lissen.common

import androidx.compose.runtime.saveable.SaverScope
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryAuthorItem
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LibraryOrderingOptionTest {
  private val configAdapter = moshi.adapter(LibraryOrderingConfiguration::class.java)

  @Test
  fun `defaultOrdering matches per-grouping specification`() {
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      LibraryGrouping.NONE.defaultOrdering(),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
      LibraryGrouping.SERIES.defaultOrdering(),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      LibraryGrouping.AUTHOR.defaultOrdering(),
    )
    listOf(LibraryGrouping.GENRE, LibraryGrouping.NARRATOR, LibraryGrouping.PLAYLIST).forEach { grouping ->
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
        grouping.defaultOrdering(),
      )
    }
  }

  @Test
  fun `supportsOrdering is enabled only for NONE SERIES and AUTHOR`() {
    assertEquals(
      listOf(LibraryGrouping.NONE, LibraryGrouping.SERIES, LibraryGrouping.AUTHOR),
      LibraryGrouping.entries.filter { it.supportsOrdering() },
    )
  }

  @Test
  fun `isAvailableIn matches availability matrix across audiobook and podcast libraries`() {
    assertEquals(
      listOf(
        LibraryOrderingOption.TITLE,
        LibraryOrderingOption.AUTHOR,
        LibraryOrderingOption.PUBLISHED_YEAR,
        LibraryOrderingOption.CREATED_AT,
        LibraryOrderingOption.UPDATED_AT,
      ),
      LibraryOrderingOption.entries.filter { it.isAvailableIn(LibraryGrouping.NONE, LibraryType.LIBRARY) },
    )

    listOf(LibraryType.PODCAST, null).forEach { type ->
      assertEquals(
        listOf(
          LibraryOrderingOption.TITLE,
          LibraryOrderingOption.AUTHOR,
          LibraryOrderingOption.CREATED_AT,
          LibraryOrderingOption.UPDATED_AT,
        ),
        LibraryOrderingOption.entries.filter { it.isAvailableIn(LibraryGrouping.NONE, type) },
      )
    }

    assertEquals(
      LibraryOrderingOption.entries,
      LibraryOrderingOption.entries.filter { it.isAvailableIn(LibraryGrouping.SERIES, LibraryType.LIBRARY) },
    )

    assertEquals(
      listOf(
        LibraryOrderingOption.TITLE,
        LibraryOrderingOption.PUBLISHED_YEAR,
        LibraryOrderingOption.SERIES,
        LibraryOrderingOption.CREATED_AT,
        LibraryOrderingOption.UPDATED_AT,
      ),
      LibraryOrderingOption.entries.filter { it.isAvailableIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY) },
    )
    assertFalse(LibraryOrderingOption.AUTHOR.isAvailableIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY))

    listOf(LibraryGrouping.GENRE, LibraryGrouping.NARRATOR, LibraryGrouping.PLAYLIST).forEach { grouping ->
      assertTrue(LibraryOrderingOption.entries.none { it.isAvailableIn(grouping, LibraryType.LIBRARY) })
    }
  }

  @Test
  fun `effectiveIn preserves valid configuration and falls back to effective grouping default`() {
    val yearDesc = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
    assertEquals(yearDesc, yearDesc.effectiveIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY))
    assertEquals(yearDesc, yearDesc.effectiveIn(LibraryGrouping.NONE, LibraryType.LIBRARY))
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      yearDesc.effectiveIn(LibraryGrouping.NONE, LibraryType.PODCAST),
    )

    val authorDesc = LibraryOrderingConfiguration(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.DESCENDING)
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      authorDesc.effectiveIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY),
    )

    val seriesAsc = LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING)
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      seriesAsc.effectiveIn(LibraryGrouping.NONE, LibraryType.LIBRARY),
    )
  }

  @Test
  fun `moshi falls back cleanly for unknown LibraryOrderingOption and LibraryOrderingDirection`() {
    val parsedUnknownOption =
      configAdapter.fromJson("""{"option":"FUTURE_SORT","direction":"DESCENDING"}""")
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
      parsedUnknownOption,
    )

    val parsedUnknownDirection =
      configAdapter.fromJson("""{"option":"PUBLISHED_YEAR","direction":"SIDEWAYS"}""")
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      parsedUnknownDirection,
    )

    val parsedBothUnknown =
      configAdapter.fromJson("""{"option":"FUTURE_SORT","direction":"SIDEWAYS"}""")
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      parsedBothUnknown,
    )
  }

  @Test
  fun `saver round-trips valid configuration and falls back on unknown option or direction`() {
    val scope = SaverScope { true }
    val original = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
    val saved = with(LibraryOrderingConfiguration.saver) { scope.save(original) }!!

    assertEquals(original, LibraryOrderingConfiguration.saver.restore(saved))
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING),
      LibraryOrderingConfiguration.saver.restore(listOf("UNKNOWN_OPT", "DESCENDING")),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
      LibraryOrderingConfiguration.saver.restore(listOf("SERIES", "UNKNOWN_DIR")),
    )
    assertEquals(
      LibraryOrderingConfiguration.default,
      LibraryOrderingConfiguration.saver.restore(emptyList()),
    )
  }

  @Test
  fun `domain models expose defaulted year and timestamp fields`() {
    val defaultBook = Book(id = "b1", subtitle = null, series = null, title = "Dune", author = "Frank Herbert")
    assertNull(defaultBook.publishedYear)
    assertNull(defaultBook.createdAt)
    assertNull(defaultBook.updatedAt)

    val fullBook =
      defaultBook.copy(
        publishedYear = "1965",
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_500_000L,
      )
    assertEquals("1965", fullBook.publishedYear)
    assertEquals(1_700_000_000_000L, fullBook.createdAt)
    assertEquals(1_700_000_500_000L, fullBook.updatedAt)

    val authorEntry = LibraryEntry.AuthorEntry(id = "a1", name = "Frank Herbert", bookCount = 6, updatedAt = 42L)
    assertEquals(42L, authorEntry.updatedAt)

    val authorItem =
      moshi
        .adapter(LibraryAuthorItem::class.java)
        .fromJson("""{"id":"a1","name":"Frank Herbert","numBooks":6,"updatedAt":123456}""")!!
    assertEquals(123456L, authorItem.updatedAt)
  }
}
