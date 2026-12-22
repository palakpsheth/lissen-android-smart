package org.grakovne.lissen.persistence.preferences

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsPreferencesTest {
  private val fakePreferences = FakeSharedPreferences()
  private val context =
    mockk<Context> {
      every { getSharedPreferences(any(), any()) } returns fakePreferences
    }
  private val preferences = DiagnosticsPreferences(SecurePreferenceStore(context))

  @Test
  fun `the export folder round-trips through moshi`() {
    val folder = ExportFolder(uri = "content://tree/x", name = "Drive logs")

    preferences.saveExportFolder(folder)

    assertEquals(folder, preferences.getExportFolder())
  }

  @Test
  fun `a corrupt stored folder reads as absent`() {
    fakePreferences.edit().putString("export_folder", "{not json").apply()

    assertNull(preferences.getExportFolder())
  }

  @Test
  fun `the export folder flow emits the stored folder and every change`() =
    runTest {
      val emissions = mutableListOf<ExportFolder?>()
      val collection = launch(UnconfinedTestDispatcher(testScheduler)) { preferences.exportFolderFlow().toList(emissions) }

      preferences.saveExportFolder(ExportFolder(uri = "content://tree/x", name = "X"))
      preferences.saveExportFolder(null)

      collection.cancel()
      assertEquals(listOf(null, ExportFolder(uri = "content://tree/x", name = "X"), null), emissions)
    }

  @Test
  fun `the last export time defaults to zero and round-trips`() {
    assertEquals(0L, preferences.getLastExportAt())

    preferences.saveLastExportAt(123L)

    assertEquals(123L, preferences.getLastExportAt())
  }

  @Test
  fun `the last successful export time defaults to zero, round-trips, and emits via flow`() =
    runTest {
      val emissions = mutableListOf<Long>()
      val collection =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          preferences.lastSuccessfulExportAtFlow().toList(emissions)
        }

      assertEquals(0L, preferences.getLastSuccessfulExportAt())
      preferences.saveLastSuccessfulExportAt(1_700_000_123_000L)
      assertEquals(1_700_000_123_000L, preferences.getLastSuccessfulExportAt())

      collection.cancel()
      assertEquals(listOf(0L, 1_700_000_123_000L), emissions)
    }

  @Test
  fun `switching export folder URI or clearing folder resets both export timestamps before folder emission`() =
    runTest {
      preferences.saveExportFolder(ExportFolder(uri = "content://tree/a", name = "Folder A"))
      preferences.saveLastExportAt(1_000L)
      preferences.saveLastSuccessfulExportAt(2_000L)

      val observedOnFolderChange = mutableListOf<Triple<String?, Long, Long>>()
      val collection =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          preferences.exportFolderFlow().collect { folder ->
            observedOnFolderChange +=
              Triple(
                folder?.uri,
                preferences.getLastExportAt(),
                preferences.getLastSuccessfulExportAt(),
              )
          }
        }

      // Switching to a different URI resets both timestamps before writing KEY_EXPORT_FOLDER
      preferences.saveExportFolder(ExportFolder(uri = "content://tree/b", name = "Folder B"))
      assertEquals(0L, preferences.getLastExportAt())
      assertEquals(0L, preferences.getLastSuccessfulExportAt())

      // Re-seed timestamps and clear folder -> resets both timestamps again
      preferences.saveLastExportAt(3_000L)
      preferences.saveLastSuccessfulExportAt(4_000L)
      preferences.saveExportFolder(null)
      assertEquals(0L, preferences.getLastExportAt())
      assertEquals(0L, preferences.getLastSuccessfulExportAt())

      collection.cancel()
      assertEquals(
        listOf(
          Triple("content://tree/a", 1_000L, 2_000L),
          Triple("content://tree/b", 0L, 0L),
          Triple(null, 0L, 0L),
        ),
        observedOnFolderChange,
      )
    }

  @Test
  fun `updating only display name for the same folder URI preserves both export timestamps`() {
    preferences.saveExportFolder(ExportFolder(uri = "content://tree/same", name = "raw:Logs"))
    preferences.saveLastExportAt(11_000L)
    preferences.saveLastSuccessfulExportAt(12_000L)

    preferences.saveExportFolder(ExportFolder(uri = "content://tree/same", name = "Logs"))

    assertEquals(ExportFolder(uri = "content://tree/same", name = "Logs"), preferences.getExportFolder())
    assertEquals(11_000L, preferences.getLastExportAt())
    assertEquals(12_000L, preferences.getLastSuccessfulExportAt())
  }

  @Test
  fun `saving or clearing folder over corrupt export_folder JSON still resets stale timestamps`() {
    fakePreferences
      .edit()
      .putString("export_folder", "{corrupt")
      .putString("last_export_at", "5000")
      .putString("last_successful_export_at", "6000")
      .apply()

    preferences.saveExportFolder(null)

    assertEquals(0L, preferences.getLastExportAt())
    assertEquals(0L, preferences.getLastSuccessfulExportAt())

    fakePreferences
      .edit()
      .putString("export_folder", "{corrupt")
      .putString("last_export_at", "7000")
      .putString("last_successful_export_at", "8000")
      .apply()

    preferences.saveExportFolder(ExportFolder(uri = "content://tree/fresh", name = "Fresh"))

    assertEquals(0L, preferences.getLastExportAt())
    assertEquals(0L, preferences.getLastSuccessfulExportAt())
  }

  @Test
  fun `atomic compare-and-update helpers mutate state only when current folder URI matches`() {
    preferences.saveExportFolder(ExportFolder(uri = "content://tree/a", name = "raw:A"))

    // Mismatched URI is rejected atomically for all four helpers
    assertEquals(false, preferences.recordSuccessfulExportIfUriMatches("content://tree/other", 1_000L))
    assertEquals(0L, preferences.getLastExportAt())
    assertEquals(0L, preferences.getLastSuccessfulExportAt())

    assertEquals(false, preferences.recordAttemptIfUriMatches("content://tree/other", 2_000L))
    assertEquals(0L, preferences.getLastExportAt())

    assertEquals(false, preferences.updateExportFolderNameIfUriMatches("content://tree/other", "Wrong"))
    assertEquals(ExportFolder(uri = "content://tree/a", name = "raw:A"), preferences.getExportFolder())

    assertEquals(false, preferences.clearExportFolderIfUriMatches("content://tree/other"))
    assertEquals(ExportFolder(uri = "content://tree/a", name = "raw:A"), preferences.getExportFolder())

    // Matching URI succeeds atomically
    assertEquals(true, preferences.recordSuccessfulExportIfUriMatches("content://tree/a", 3_000L))
    assertEquals(3_000L, preferences.getLastExportAt())
    assertEquals(3_000L, preferences.getLastSuccessfulExportAt())

    assertEquals(true, preferences.recordAttemptIfUriMatches("content://tree/a", 4_000L))
    assertEquals(4_000L, preferences.getLastExportAt())
    assertEquals(3_000L, preferences.getLastSuccessfulExportAt())

    assertEquals(true, preferences.updateExportFolderNameIfUriMatches("content://tree/a", "Resolved A"))
    assertEquals(ExportFolder(uri = "content://tree/a", name = "Resolved A"), preferences.getExportFolder())
    assertEquals(4_000L, preferences.getLastExportAt())
    assertEquals(3_000L, preferences.getLastSuccessfulExportAt())

    assertEquals(true, preferences.clearExportFolderIfUriMatches("content://tree/a"))
    assertNull(preferences.getExportFolder())
    assertEquals(0L, preferences.getLastExportAt())
    assertEquals(0L, preferences.getLastSuccessfulExportAt())

    // Once cleared, late name resolution cannot resurrect the revoked folder
    assertEquals(false, preferences.updateExportFolderNameIfUriMatches("content://tree/a", "Zombie A"))
    assertNull(preferences.getExportFolder())
  }
}
