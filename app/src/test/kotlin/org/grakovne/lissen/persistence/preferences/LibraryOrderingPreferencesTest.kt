package org.grakovne.lissen.persistence.preferences

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryOrderingPreferencesTest {
  private val fakePreferences = FakeSharedPreferences()

  private val context =
    mockk<Context> {
      every { getSharedPreferences(any(), any()) } returns fakePreferences
    }

  private val store = SecurePreferenceStore(context)
  private val preferences = LibraryPreferences(store)

  @Test
  fun `returns per-grouping defaults when nothing is stored`() {
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.NONE),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.SERIES),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.AUTHOR),
    )
    assertEquals(emptyMap<LibraryGrouping, LibraryOrderingConfiguration>(), preferences.getLibraryOrderings())
  }

  @Test
  fun `saves and reads ordering independently per grouping`() {
    val authorOrder = LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING)
    val seriesOrder = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING)
    val noneOrder = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)

    preferences.saveLibraryOrdering(LibraryGrouping.AUTHOR, authorOrder)
    preferences.saveLibraryOrdering(LibraryGrouping.SERIES, seriesOrder)
    preferences.saveLibraryOrdering(LibraryGrouping.NONE, noneOrder)

    assertEquals(authorOrder, preferences.getLibraryOrdering(LibraryGrouping.AUTHOR))
    assertEquals(seriesOrder, preferences.getLibraryOrdering(LibraryGrouping.SERIES))
    assertEquals(noneOrder, preferences.getLibraryOrdering(LibraryGrouping.NONE))
    assertEquals(noneOrder, preferences.getLibraryOrdering())
  }

  @Test
  fun `legacy preferred_library_ordering applies to NONE without changing AUTHOR or SERIES defaults`() {
    store.putString(
      "preferred_library_ordering",
      """{"option":"UPDATED_AT","direction":"DESCENDING"}""",
    )

    val expectedNone = LibraryOrderingConfiguration(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.DESCENDING)
    assertEquals(expectedNone, preferences.getLibraryOrdering(LibraryGrouping.NONE))
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.AUTHOR),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.SERIES),
    )
  }

  @Test
  fun `saveLibraryOrderings without NONE removes stale preferred_library_ordering`() {
    val staleNone = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)
    val authorOrder = LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING)

    preferences.saveLibraryOrdering(LibraryGrouping.NONE, staleNone)
    assertEquals(staleNone, preferences.getLibraryOrdering(LibraryGrouping.NONE))

    preferences.saveLibraryOrderings(mapOf(LibraryGrouping.AUTHOR to authorOrder))

    assertNull(store.getString("preferred_library_ordering"))
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.NONE),
    )
    assertEquals(authorOrder, preferences.getLibraryOrdering(LibraryGrouping.AUTHOR))
  }

  @Test
  fun `corrupted json and unknown grouping keys fall back cleanly without throwing`() {
    store.putString("library_orderings", "{not-valid-json")
    store.putString("preferred_library_ordering", "{also-broken")

    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.AUTHOR),
    )
    assertEquals(
      LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
      preferences.getLibraryOrdering(LibraryGrouping.NONE),
    )

    store.putString(
      "library_orderings",
      """{"AUTHOR":{"option":"SERIES","direction":"ASCENDING"},"UNKNOWN_GROUP":{"option":"TITLE","direction":"DESCENDING"}}""",
    )
    assertEquals(
      mapOf(
        LibraryGrouping.AUTHOR to LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
      ),
      preferences.getLibraryOrderings(),
    )
  }

  @Test
  fun `libraryOrderingsFlow emits reactive updates across per-grouping saves`() =
    runTest {
      val emissions = mutableListOf<Map<LibraryGrouping, LibraryOrderingConfiguration>>()
      val collector =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          preferences.libraryOrderingsFlow.collect { emissions += it }
        }

      assertEquals(emptyMap<LibraryGrouping, LibraryOrderingConfiguration>(), emissions.last())

      val authorOrder = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      preferences.saveLibraryOrdering(LibraryGrouping.AUTHOR, authorOrder)
      assertEquals(mapOf(LibraryGrouping.AUTHOR to authorOrder), emissions.last())

      val noneOrder = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)
      preferences.saveLibraryOrdering(LibraryGrouping.NONE, noneOrder)
      assertEquals(
        mapOf(LibraryGrouping.AUTHOR to authorOrder, LibraryGrouping.NONE to noneOrder),
        emissions.last(),
      )

      preferences.saveLibraryOrderings(emptyMap())
      assertEquals(emptyMap<LibraryGrouping, LibraryOrderingConfiguration>(), emissions.last())

      collector.cancel()
    }
}
