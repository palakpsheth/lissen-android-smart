package org.grakovne.lissen.viewmodel

import android.content.Context
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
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
import org.grakovne.lissen.persistence.preferences.FakeSharedPreferences
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsSettingsViewModelTest {
  private val diagnostics = mockk<DiagnosticsPreferences>(relaxed = true)
  private val logProvider = mockk<LissenLogProvider>(relaxed = true)
  private val configProvider = mockk<LissenConfigProvider>(relaxed = true)
  private val isExportingFlow = MutableStateFlow(false)
  private val exportManager =
    mockk<LogExportManager>(relaxed = true) {
      every { isExporting } returns isExportingFlow
    }
  private lateinit var viewModel: DiagnosticsSettingsViewModel

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    every { diagnostics.getAcraEnabled() } returns true
    every { diagnostics.isActivityLoggingEnabled() } returns true
    every { diagnostics.getExportFolder() } returns null
    every { diagnostics.exportFolderFlow() } returns emptyFlow()
    every { diagnostics.getLastSuccessfulExportAt() } returns 0L
    every { diagnostics.lastSuccessfulExportAtFlow() } returns emptyFlow()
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
    fun `clearExportFolder saves null, sweeps temp files, and emits null`() {
      viewModel.selectExportFolder("content://tree/x", "Lissen logs")

      viewModel.clearExportFolder()

      assertNull(viewModel.exportFolderName.value)
      assertNull(viewModel.exportFolderUri.value)
      verify { diagnostics.saveExportFolder(null) }
      verify { configProvider.clearTempFiles() }
    }

    @Test
    fun `init emits the stored folder name`() {
      every { diagnostics.getExportFolder() } returns ExportFolder(uri = "content://tree/y", name = "Stored logs")

      val restored = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)

      assertEquals("Stored logs", restored.exportFolderName.value)
      assertEquals("content://tree/y", restored.exportFolderUri.value)
    }

    @Test
    fun `a resolved name for the current folder is saved atomically`() {
      viewModel.selectExportFolder("content://tree/a", "A")

      viewModel.updateExportFolderName("content://tree/a", "Real name")

      verify { diagnostics.updateExportFolderNameIfUriMatches("content://tree/a", "Real name") }
    }

    @Test
    fun `releaseGrantWhenIdle defers grant release until in-flight export finishes`() =
      runTest {
        val cleanupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(testScheduler))
        isExportingFlow.value = true
        var released = false

        val hiltLikeVm =
          DiagnosticsSettingsViewModel(
            diagnostics = diagnostics,
            logProvider = logProvider,
            configProvider = configProvider,
            exportManager = exportManager,
            cleanupScope = cleanupScope,
          )

        hiltLikeVm.releaseGrantWhenIdle { released = true }
        advanceUntilIdle()
        assertFalse(released)

        isExportingFlow.value = false
        advanceUntilIdle()
        assertTrue(released)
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

    @Test
    fun `lastSuccessfulExportAt eagerly resets on clear or URI switch and preserves on same-URI reselect`() {
      every { diagnostics.getExportFolder() } returns ExportFolder(uri = "content://tree/a", name = "A")
      every { diagnostics.getLastSuccessfulExportAt() } returns 1_765_000_000_000L

      val observed = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)
      assertEquals(1_765_000_000_000L, observed.lastSuccessfulExportAt.value)

      // Re-selecting the same URI keeps the synced timestamp intact
      observed.selectExportFolder("content://tree/a", "Folder A")
      assertEquals(1_765_000_000_000L, observed.lastSuccessfulExportAt.value)

      // Switching to a different URI eagerly resets to 0L even before flow emissions arrive
      observed.selectExportFolder("content://tree/b", "Folder B")
      assertEquals(0L, observed.lastSuccessfulExportAt.value)

      val secondObserved = DiagnosticsSettingsViewModel(diagnostics, logProvider, configProvider, exportManager)
      assertEquals(1_765_000_000_000L, secondObserved.lastSuccessfulExportAt.value)
      secondObserved.clearExportFolder()
      assertEquals(0L, secondObserved.lastSuccessfulExportAt.value)
    }

    @Test
    fun `real FakeSharedPreferences updates both exportFolder and lastSuccessfulExportAt concurrently`() {
      val fakePrefs = FakeSharedPreferences()
      val context =
        mockk<Context> {
          every { getSharedPreferences(any(), any()) } returns fakePrefs
        }
      val realDiagnostics = DiagnosticsPreferences(SecurePreferenceStore(context))
      realDiagnostics.saveExportFolder(ExportFolder(uri = "content://tree/one", name = "One"))
      realDiagnostics.saveLastSuccessfulExportAt(111_000L)

      val realVm = DiagnosticsSettingsViewModel(realDiagnostics, logProvider, configProvider, exportManager)
      assertEquals("One", realVm.exportFolderName.value)
      assertEquals("content://tree/one", realVm.exportFolderUri.value)
      assertEquals(111_000L, realVm.lastSuccessfulExportAt.value)

      realDiagnostics.saveLastSuccessfulExportAt(222_000L)
      assertEquals(222_000L, realVm.lastSuccessfulExportAt.value)

      // Background revocation clears both folder and timestamp
      realDiagnostics.saveExportFolder(null)
      assertNull(realVm.exportFolderName.value)
      assertNull(realVm.exportFolderUri.value)
      assertEquals(0L, realVm.lastSuccessfulExportAt.value)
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
    @Test
    fun `isUploading delegates directly to exportManager isExporting`() {
      assertFalse(viewModel.isUploading.value)
      isExportingFlow.value = true
      assertTrue(viewModel.isUploading.value)
      isExportingFlow.value = false
      assertFalse(viewModel.isUploading.value)
    }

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

    @Test
    fun `exportConfigToFolder publishes Success, Failure, and Busy results and clearConfigExportState clears it`() =
      runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
          coEvery { exportManager.exportConfig() } returns ExportResult.Success("lissen-settings.json")
          viewModel.exportConfigToFolder()
          advanceUntilIdle()
          assertEquals(ExportResult.Success("lissen-settings.json"), viewModel.configExportState.value)

          viewModel.clearConfigExportState()
          assertNull(viewModel.configExportState.value)

          coEvery { exportManager.exportConfig() } returns ExportResult.Failure("refused")
          viewModel.exportConfigToFolder()
          advanceUntilIdle()
          assertEquals(ExportResult.Failure("refused"), viewModel.configExportState.value)

          viewModel.clearConfigExportState()
          coEvery { exportManager.exportConfig() } returns ExportResult.Busy
          viewModel.exportConfigToFolder()
          advanceUntilIdle()
          assertEquals(ExportResult.Busy, viewModel.configExportState.value)
        } finally {
          Dispatchers.resetMain()
        }
      }

    @Test
    fun `importConfigStream latches importSucceeded across subsequent failures and surfaces importFailed`() =
      runTest {
        every { configProvider.importConfig("""{"schemaVersion":1}""") } returns true
        every { configProvider.importConfig("bad") } returns false

        assertFalse(viewModel.importSucceeded.value)
        assertFalse(viewModel.importFailed.value)

        // Initial failed import sets importFailed while importSucceeded stays false
        val io = UnconfinedTestDispatcher(testScheduler)
        viewModel.importConfigStream(io) { ByteArrayInputStream("bad".toByteArray(Charsets.UTF_8)) }
        advanceUntilIdle()
        assertFalse(viewModel.importSucceeded.value)
        assertTrue(viewModel.importFailed.value)
        viewModel.clearImportFailed()
        assertFalse(viewModel.importFailed.value)

        // Successful import latches importSucceeded = true
        viewModel.importConfigStream(io) { ByteArrayInputStream("""{"schemaVersion":1}""".toByteArray(Charsets.UTF_8)) }
        advanceUntilIdle()
        assertTrue(viewModel.importSucceeded.value)
        assertFalse(viewModel.importFailed.value)

        // Subsequent failed import (null stream) triggers importFailed without wiping importSucceeded banner
        viewModel.importConfigStream(io) { null }
        advanceUntilIdle()
        assertTrue(viewModel.importSucceeded.value)
        assertTrue(viewModel.importFailed.value)
      }

    @Test
    fun `exportConfigToFolder catches unexpected exceptions into Failure and rethrows CancellationException`() =
      runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
          coEvery { exportManager.exportConfig() } throws IllegalStateException("saf crashed")

          viewModel.exportConfigToFolder()
          advanceUntilIdle()

          assertEquals(ExportResult.Failure("saf crashed"), viewModel.configExportState.value)

          viewModel.clearConfigExportState()
          coEvery { exportManager.exportConfig() } throws CancellationException("cancelled")
          viewModel.exportConfigToFolder()
          advanceUntilIdle()
          assertNull(viewModel.configExportState.value)
        } finally {
          Dispatchers.resetMain()
        }
      }
  }
}
