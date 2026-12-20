package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.logging.LissenLogProvider
import org.grakovne.lissen.logging.LogExportManager
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsSettingsViewModelTest {
  private val diagnostics = mockk<DiagnosticsPreferences>(relaxed = true)
  private val logProvider = mockk<LissenLogProvider>(relaxed = true)
  private val configProvider = mockk<LissenConfigProvider>(relaxed = true)
  private val exportManager = mockk<LogExportManager>(relaxed = true)
  private lateinit var viewModel: DiagnosticsSettingsViewModel

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    every { diagnostics.getAcraEnabled() } returns true
    every { diagnostics.isActivityLoggingEnabled() } returns true
    every { diagnostics.getExportFolder() } returns null
    every { diagnostics.exportFolderFlow() } returns emptyFlow()
    every { diagnostics.isActiveSyncEnabled() } returns false

    viewModel = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)
  }

  @AfterEach
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Nested
  inner class CrashReporting {
    @Test
    fun `preferCrashReporting updates StateFlow`() {
      viewModel.preferCrashReporting(false)
      assertFalse(viewModel.crashReporting.value)
    }

    @Test
    fun `preferCrashReporting saves to preferences`() {
      viewModel.preferCrashReporting(true)
      verify { diagnostics.saveAcraEnabled(true) }
    }
  }

  @Nested
  inner class ActivityLogging {
    @Test
    fun `preferActivityLoggingEnabled true enables logging`() {
      viewModel.preferActivityLoggingEnabled(true)

      assertTrue(viewModel.activityLoggingEnabled.value)
      verify { logProvider.enableLogging() }
    }

    @Test
    fun `preferActivityLoggingEnabled false disables logging`() {
      viewModel.preferActivityLoggingEnabled(false)

      assertFalse(viewModel.activityLoggingEnabled.value)
      assertTrue(viewModel.activityLoggingEnabledOnStart)
      verify { logProvider.disableLogging() }
    }

    @Test
    fun `provideLogArchive delegates to the log provider`() {
      val file = File("archive.log")
      every { logProvider.archiveLogFile() } returns file

      assertEquals(file, viewModel.provideLogArchive())
    }
  }

  @Nested
  inner class ExportFolderSelection {
    @Test
    fun `selectExportFolder saves the folder and emits the name`() {
      viewModel.selectExportFolder("content://tree/x", "Lissen logs")

      assertEquals("Lissen logs", viewModel.exportFolderName.value)
      assertEquals("content://tree/x", viewModel.exportFolderUri.value)
      verify { diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/x", name = "Lissen logs")) }
    }

    @Test
    fun `clearExportFolder saves null and emits null`() {
      viewModel.selectExportFolder("content://tree/x", "Lissen logs")

      viewModel.clearExportFolder()

      assertNull(viewModel.exportFolderName.value)
      assertNull(viewModel.exportFolderUri.value)
      verify { diagnostics.saveExportFolder(null) }
    }

    @Test
    fun `init emits the stored folder name`() {
      every { diagnostics.getExportFolder() } returns ExportFolder(uri = "content://tree/y", name = "Stored logs")

      val restored = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)

      assertEquals("Stored logs", restored.exportFolderName.value)
      assertEquals("content://tree/y", restored.exportFolderUri.value)
    }

    @Test
    fun `a resolved name for the current folder is saved`() {
      every { diagnostics.getExportFolder() } returns ExportFolder(uri = "content://tree/a", name = "A")
      viewModel.selectExportFolder("content://tree/a", "A")

      viewModel.updateExportFolderName("content://tree/a", "Real name")

      verify { diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/a", name = "Real name")) }
    }

    @Test
    fun `a stale resolved name is ignored`() {
      viewModel.selectExportFolder("content://tree/a", "A")
      every { diagnostics.getExportFolder() } returns ExportFolder(uri = "content://tree/b", name = "B")
      viewModel.selectExportFolder("content://tree/b", "B")

      viewModel.updateExportFolderName("content://tree/a", "Old A")

      verify(exactly = 0) { diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/a", name = "Old A")) }
    }

    @Test
    fun `a name lookup that resumes after revocation does not re-save the folder`() {
      viewModel.selectExportFolder("content://tree/a", "A")
      every { diagnostics.getExportFolder() } returns null

      viewModel.updateExportFolderName("content://tree/a", "Late name")

      verify(exactly = 0) { diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/a", name = "Late name")) }
    }

    @Test
    fun `a folder invalidated outside the viewmodel updates the flows`() {
      val stored = MutableStateFlow<ExportFolder?>(ExportFolder(uri = "content://tree/z", name = "Drive logs"))
      every { diagnostics.exportFolderFlow() } returns stored

      val observed = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)
      assertEquals("Drive logs", observed.exportFolderName.value)

      stored.value = null

      assertNull(observed.exportFolderName.value)
      assertNull(observed.exportFolderUri.value)
    }
  }

  @Nested
  inner class ActiveSync {
    @Test
    fun `setActiveSyncEnabled persists and emits`() {
      viewModel.setActiveSyncEnabled(true)

      assertTrue(viewModel.activeSyncEnabled.value)
      verify { diagnostics.saveActiveSyncEnabled(true) }
    }

    @Test
    fun `init emits the stored value`() {
      every { diagnostics.isActiveSyncEnabled() } returns true

      val restored = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)

      assertTrue(restored.activeSyncEnabled.value)
    }
  }

  @Nested
  inner class UploadNow {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `uploadNow publishes the export result and clearUploadState drops it`() =
      runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
          coEvery { exportManager.export() } returns ExportResult.Success("bundle.zip")

          viewModel.uploadNow()
          advanceUntilIdle()

          assertEquals(ExportResult.Success("bundle.zip"), viewModel.uploadState.value)

          viewModel.clearUploadState()
          assertNull(viewModel.uploadState.value)
        } finally {
          Dispatchers.resetMain()
        }
      }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `uploadNow publishes a failure instead of crashing when the export throws`() =
      runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
          coEvery { exportManager.export() } throws IllegalStateException("provider exploded")

          viewModel.uploadNow()
          advanceUntilIdle()

          assertTrue(viewModel.uploadState.value is ExportResult.Failure)
        } finally {
          Dispatchers.resetMain()
        }
      }
  }

  @Nested
  inner class ConfigBackup {
    @Test
    fun `provideConfigArchive delegates to the config provider`() {
      val file = File("lissen-settings.json")
      every { configProvider.exportConfigFile() } returns file

      assertEquals(file, viewModel.provideConfigArchive())
    }

    @Test
    fun `importSettingsJson returns true when the config provider imports successfully`() {
      every { configProvider.importConfig(any()) } returns true

      assertTrue(viewModel.importSettingsJson("{}"))
    }

    @Test
    fun `importSettingsJson returns false when the config provider rejects the input`() {
      every { configProvider.importConfig(any()) } returns false

      assertFalse(viewModel.importSettingsJson("not valid json"))
    }
  }
}
