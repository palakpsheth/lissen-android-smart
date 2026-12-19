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
}
