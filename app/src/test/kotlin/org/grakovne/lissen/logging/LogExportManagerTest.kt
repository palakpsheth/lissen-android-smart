package org.grakovne.lissen.logging

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class LogExportManagerTest {
  @TempDir
  lateinit var tempDir: File

  private val preferences = mockk<DiagnosticsPreferences>(relaxed = true)
  private val bundleBuilder = mockk<DiagnosticsBundleBuilder>()
  private val configProvider = mockk<LissenConfigProvider>()
  private val sink = mockk<ExportFileSink>()

  private fun bundleFile(): File = File(tempDir, "lissen_diagnostics_20261219_061500_000.zip").apply { writeText("zip") }

  private fun configFile(): File = File(tempDir, "lissen_config_tmp.json").apply { writeText("""{"schemaVersion":1}""") }

  @BeforeEach
  fun setUp() {
    every { configProvider.exportConfigToTempFile() } answers { configFile() }
  }

  private fun manager(nowMs: Long = NOW_MS) =
    LogExportManager(
      bundleBuilder = bundleBuilder,
      configProvider = configProvider,
      preferences = preferences,
      sink = sink,
      nowMsProvider = { nowMs },
    )

  @Test
  fun `no destination returns NoDestination without building or writing`() =
    runBlocking {
      every { preferences.getExportFolder() } returns null

      assertEquals(ExportResult.NoDestination, manager().export())
      verify(exactly = 0) { configProvider.exportConfigToTempFile() }
      verify(exactly = 0) { bundleBuilder.build() }
      verify(exactly = 0) { sink.write(any(), any(), any(), any(), any(), any()) }
    }

  @Test
  fun `an empty diagnostics bundle still syncs lissen-settings json and records timestamps`() =
    runBlocking {
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns null
      every {
        sink.write(
          folderUri = "content://tree/x",
          name = LissenConfigProvider.FILE_CONFIG_NAME,
          source = cfg,
          mimeType = MIME_TYPE_JSON,
          replaceExisting = true,
          pruneDiagnostics = false,
        )
      } returns true

      assertEquals(ExportResult.Success(LissenConfigProvider.FILE_CONFIG_NAME), manager().export())

      verify { preferences.recordSuccessfulExportIfUriMatches("content://tree/x", NOW_MS) }
      assertFalse(cfg.exists())
    }

  @Test
  fun `a written bundle and config return Success, record identical timestamps, and delete temp files`() =
    runBlocking {
      val bundle = bundleFile()
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every {
        sink.write(
          folderUri = "content://tree/x",
          name = bundle.name,
          source = bundle,
          mimeType = MIME_TYPE_ZIP,
          replaceExisting = false,
          pruneDiagnostics = true,
        )
      } returns true
      every {
        sink.write(
          folderUri = "content://tree/x",
          name = LissenConfigProvider.FILE_CONFIG_NAME,
          source = cfg,
          mimeType = MIME_TYPE_JSON,
          replaceExisting = true,
          pruneDiagnostics = false,
        )
      } returns true

      assertEquals(ExportResult.Success(bundle.name), manager().export())

      verify { preferences.recordSuccessfulExportIfUriMatches("content://tree/x", NOW_MS) }
      assertFalse(bundle.exists())
      assertFalse(cfg.exists())
    }

  @Test
  fun `partial failure when bundle writes but config write fails does not stamp lastSuccessfulExportAt`() =
    runBlocking {
      val bundle = bundleFile()
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every {
        sink.write("content://tree/x", bundle.name, bundle, MIME_TYPE_ZIP, false, true)
      } returns true
      every {
        sink.write("content://tree/x", LissenConfigProvider.FILE_CONFIG_NAME, cfg, MIME_TYPE_JSON, true, false)
      } returns false

      val result = manager().export()

      assertTrue(result is ExportResult.Failure)
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
      assertFalse(bundle.exists())
      assertFalse(cfg.exists())
    }

  @Test
  fun `a config build failure aborts before mutating the remote folder`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { configProvider.exportConfigToTempFile() } throws IOException("no space in no_backup")

      val result = manager().export()

      assertEquals(ExportResult.Failure("no space in no_backup"), result)
      verify(exactly = 0) { bundleBuilder.build() }
      verify(exactly = 0) { sink.write(any(), any(), any(), any(), any(), any()) }
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
    }

  @Test
  fun `switching export folder mid-upload skips stamping timestamps for the superseded folder`() =
    runBlocking {
      val fakePrefs =
        org.grakovne.lissen.persistence.preferences
          .FakeSharedPreferences()
      val ctx =
        mockk<android.content.Context> {
          every { getSharedPreferences(any(), any()) } returns fakePrefs
        }
      val realPrefs =
        DiagnosticsPreferences(
          org.grakovne.lissen.persistence.preferences
            .SecurePreferenceStore(ctx),
        )
      realPrefs.saveExportFolder(ExportFolder(uri = "content://tree/old", name = "Old"))

      val bundle = bundleFile()
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write(any(), any(), any(), any(), any(), any()) } answers {
        realPrefs.saveExportFolder(ExportFolder(uri = "content://tree/new", name = "New"))
        true
      }

      val realManager =
        LogExportManager(
          bundleBuilder = bundleBuilder,
          configProvider = configProvider,
          preferences = realPrefs,
          sink = sink,
          nowMsProvider = { NOW_MS },
        )

      assertEquals(ExportResult.Success(bundle.name), realManager.export())

      assertEquals(ExportFolder(uri = "content://tree/new", name = "New"), realPrefs.getExportFolder())
      assertEquals(0L, realPrefs.getLastExportAt())
      assertEquals(0L, realPrefs.getLastSuccessfulExportAt())
    }

  @Test
  fun `a sink that refuses the bundle write returns Failure without writing config and deletes both temp files`() =
    runBlocking {
      val bundle = bundleFile()
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write("content://tree/x", bundle.name, bundle, MIME_TYPE_ZIP, false, true) } returns false

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) {
        sink.write("content://tree/x", LissenConfigProvider.FILE_CONFIG_NAME, any(), any(), any(), any())
      }
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
      assertFalse(bundle.exists())
      assertFalse(cfg.exists())
    }

  @Test
  fun `a revoked permission clears the folder and returns Failure`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write(any(), any(), any(), any(), any(), any()) } throws SecurityException("denied")

      assertTrue(manager().export() is ExportResult.Failure)

      verify { preferences.clearExportFolderIfUriMatches("content://tree/x") }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a per-child SecurityException after tree access succeeded keeps the export folder intact`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every {
        sink.write(any(), any(), any(), any(), any(), any())
      } throws ChildDocumentSecurityException(SecurityException("owned by another user"))

      val result = manager().export()

      assertTrue(result is ExportResult.Failure)
      verify(exactly = 0) { preferences.clearExportFolderIfUriMatches(any()) }
      verify(exactly = 0) { preferences.saveExportFolder(any()) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a missing document keeps the folder and returns Failure`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write(any(), any(), any(), any(), any(), any()) } throws FileNotFoundException("gone")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(any()) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `an invalid destination returns Failure without clearing the folder`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "not a uri", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundleFile())
      every { sink.write(any(), any(), any(), any(), any(), any()) } throws IllegalArgumentException("bad uri")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(any()) }
    }

  @Test
  fun `an io error returns Failure`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundleFile())
      every { sink.write(any(), any(), any(), any(), any(), any()) } throws IOException("disk full")

      assertTrue(manager().export() is ExportResult.Failure)
    }

  @Test
  fun `a packaging failure cleans up config temp file and returns Failure`() =
    runBlocking {
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } throws IOException("disk full")

      val result = manager().export()

      assertTrue(result is ExportResult.Failure)
      assertEquals("disk full", (result as ExportResult.Failure).message)
      assertFalse(cfg.exists())
    }

  @Test
  fun `a revoked folder is not cleared when the user already selected another one`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returnsMany
        listOf(
          ExportFolder(uri = "content://tree/a", name = "Old"),
          ExportFolder(uri = "content://tree/b", name = "New"),
        )
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write(any(), any(), any(), any(), any(), any()) } throws SecurityException("denied")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(null) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `isExporting stays true while mutex is held, is unaffected by concurrent Busy, and resets on completion`() =
    runBlocking {
      val bundle = bundleFile()
      val sinkStarted = CompletableDeferred<Unit>()
      val releaseSink = CompletableDeferred<Unit>()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every { sink.write(any(), any(), any(), any(), any(), any()) } answers {
        sinkStarted.complete(Unit)
        runBlocking { releaseSink.await() }
        true
      }
      val exportManager = manager()
      assertFalse(exportManager.isExporting.value)

      val first = async(Dispatchers.Default) { exportManager.export() }
      sinkStarted.await()
      assertTrue(exportManager.isExporting.value)

      assertEquals(ExportResult.Busy, exportManager.export())
      assertEquals(ExportResult.Busy, exportManager.exportConfig())
      assertTrue(exportManager.isExporting.value)

      releaseSink.complete(Unit)
      assertEquals(ExportResult.Success(bundle.name), first.await())
      assertFalse(exportManager.isExporting.value)
      assertFalse(bundle.exists())
    }

  @Test
  fun `exportConfig writes config JSON without modifying export timestamps and cleans temp file`() =
    runBlocking {
      val cfg = configFile()
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every {
        sink.write(
          folderUri = "content://tree/x",
          name = LissenConfigProvider.FILE_CONFIG_NAME,
          source = cfg,
          mimeType = MIME_TYPE_JSON,
          replaceExisting = true,
          pruneDiagnostics = false,
        )
      } returns true

      assertEquals(ExportResult.Success(LissenConfigProvider.FILE_CONFIG_NAME), manager().exportConfig())

      verify(exactly = 0) { bundleBuilder.build() }
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
      assertFalse(cfg.exists())
    }

  @Test
  fun `exportConfig guards revoked permission URI, keeps folder on child SecurityException, and maps IO error`() =
    runBlocking {
      every { preferences.getExportFolder() } returnsMany
        listOf(
          ExportFolder(uri = "content://tree/a", name = "Old"),
          ExportFolder(uri = "content://tree/b", name = "New"),
          ExportFolder(uri = "content://tree/c", name = "Shared"),
        )
      every { sink.write(any(), any(), any(), any(), any(), any()) } throwsMany
        listOf(
          SecurityException("revoked"),
          IOException(),
          ChildDocumentSecurityException(SecurityException("foreign file")),
        )

      val revokedResult = manager().exportConfig()
      assertTrue(revokedResult is ExportResult.Failure)
      verify { preferences.clearExportFolderIfUriMatches("content://tree/a") }

      val ioResult = manager().exportConfig()
      assertEquals(ExportResult.Failure("Unable to write the configuration backup"), ioResult)

      val childDenied = manager().exportConfig()
      assertEquals(ExportResult.Failure("foreign file"), childDenied)
      verify(exactly = 0) { preferences.clearExportFolderIfUriMatches("content://tree/c") }
    }

  @Test
  fun `documentPickerOpen flag toggles cleanly and notifies listener only on open`() {
    val exportManager = manager()
    var openNotifications = 0
    exportManager.setOnDocumentPickerOpenedListener { openNotifications++ }

    assertFalse(exportManager.isDocumentPickerOpen())
    exportManager.setDocumentPickerOpen(true)
    assertTrue(exportManager.isDocumentPickerOpen())
    assertEquals(1, openNotifications)

    exportManager.setDocumentPickerOpen(false)
    assertFalse(exportManager.isDocumentPickerOpen())
    assertEquals(1, openNotifications)
  }

  @Test
  fun `validateBeforeSnapshot returning false aborts before snapshotting config or building bundle`() =
    runBlocking {
      val target = ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.getExportFolder() } returns target

      val result = manager().export { folder -> folder.uri != target.uri }

      assertEquals(ExportResult.NoDestination, result)
      verify(exactly = 0) { configProvider.exportConfigToTempFile() }
      verify(exactly = 0) { bundleBuilder.build() }
      verify(exactly = 0) { sink.write(any(), any(), any(), any(), any(), any()) }
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
    }

  @Test
  fun `validateBeforeSnapshot turning false during bundle write skips overwriting config json`() =
    runBlocking {
      val bundle = bundleFile()
      val cfg = configFile()
      var stillValid = true
      every { configProvider.exportConfigToTempFile() } returns cfg
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle)
      every {
        sink.write("content://tree/x", bundle.name, bundle, MIME_TYPE_ZIP, false, true)
      } answers {
        stillValid = false
        true
      }

      val result = manager().export { stillValid }

      assertEquals(ExportResult.NoDestination, result)
      verify(exactly = 0) {
        sink.write("content://tree/x", LissenConfigProvider.FILE_CONFIG_NAME, any(), any(), any(), any())
      }
      verify(exactly = 0) { preferences.recordSuccessfulExportIfUriMatches(any(), any()) }
      assertFalse(bundle.exists())
      assertFalse(cfg.exists())
    }

  private companion object {
    const val NOW_MS = 1_765_500_000_000L
  }
}
