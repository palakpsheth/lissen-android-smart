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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException

class LogExportManagerTest {
  @TempDir
  lateinit var tempDir: File

  private val preferences = mockk<DiagnosticsPreferences>(relaxed = true)
  private val bundleBuilder = mockk<DiagnosticsBundleBuilder>()
  private val sink = mockk<ExportFileSink>()

  private fun bundleFile(): File = File(tempDir, "lissen_diagnostics_20261219_061500_000.zip").apply { writeText("zip") }

  private fun manager() = LogExportManager(bundleBuilder, preferences, sink)

  @Test
  fun `no destination returns NoDestination without building or writing`() =
    runBlocking {
      every { preferences.getExportFolder() } returns null

      assertEquals(ExportResult.NoDestination, manager().export())
      verify(exactly = 0) { bundleBuilder.build() }
      verify(exactly = 0) { sink.write(any(), any(), any()) }
    }

  @Test
  fun `an empty bundle returns Empty`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns null

      assertEquals(ExportResult.Empty, manager().export())
      verify(exactly = 0) { sink.write(any(), any(), any()) }
    }

  @Test
  fun `a written bundle returns Success, records the time and deletes the bundle`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write("content://tree/x", bundle.name, bundle) } returns true

      assertEquals(ExportResult.Success(bundle.name), manager().export())

      verify { preferences.saveLastExportAt(any()) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a sink that refuses the write returns Failure and deletes the bundle`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write(any(), any(), any()) } returns false

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveLastExportAt(any()) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a revoked permission clears the folder and returns Failure`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write(any(), any(), any()) } throws SecurityException("denied")

      assertTrue(manager().export() is ExportResult.Failure)

      verify { preferences.saveExportFolder(null) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a missing document keeps the folder and returns Failure`() =
    runBlocking {
      val bundle = bundleFile()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write(any(), any(), any()) } throws FileNotFoundException("gone")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(any()) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `an invalid destination returns Failure without clearing the folder`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "not a uri", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundleFile(), 0, false)
      every { sink.write(any(), any(), any()) } throws IllegalArgumentException("bad uri")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(any()) }
    }

  @Test
  fun `an io error returns Failure`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundleFile(), 0, false)
      every { sink.write(any(), any(), any()) } throws java.io.IOException("disk full")

      assertTrue(manager().export() is ExportResult.Failure)
    }

  @Test
  fun `a packaging failure returns Failure instead of Empty`() =
    runBlocking {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } throws java.io.IOException("disk full")

      val result = manager().export()

      assertTrue(result is ExportResult.Failure)
      assertEquals("disk full", (result as ExportResult.Failure).message)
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
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write(any(), any(), any()) } throws SecurityException("denied")

      assertTrue(manager().export() is ExportResult.Failure)

      verify(exactly = 0) { preferences.saveExportFolder(null) }
      assertFalse(bundle.exists())
    }

  @Test
  fun `a second export while the first runs returns Busy`() =
    runBlocking {
      val bundle = bundleFile()
      val sinkStarted = CompletableDeferred<Unit>()
      val releaseSink = CompletableDeferred<Unit>()
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { bundleBuilder.build() } returns DiagnosticsBundle(bundle, 0, false)
      every { sink.write(any(), any(), any()) } answers {
        sinkStarted.complete(Unit)
        runBlocking { releaseSink.await() }
        true
      }
      val exportManager = manager()

      val first = async(Dispatchers.Default) { exportManager.export() }
      sinkStarted.await()

      assertEquals(ExportResult.Busy, exportManager.export())

      releaseSink.complete(Unit)
      assertEquals(ExportResult.Success(bundle.name), first.await())
      assertFalse(bundle.exists())
    }
}
