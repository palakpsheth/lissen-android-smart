package org.grakovne.lissen.logging

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.domain.connection.LocalUrl
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.AppearancePreferences
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.FakeSharedPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.persistence.preferences.SettingsBackupManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class LogExportSchedulerTest {
  private val manager = mockk<LogExportManager>(relaxed = true)
  private val preferences = mockk<DiagnosticsPreferences>(relaxed = true)
  private val sessionPreferences =
    mockk<SessionPreferences>(relaxed = true) {
      every { hasCredentials() } returns true
    }
  private val configProvider = mockk<LissenConfigProvider>(relaxed = true)
  private val connectivity = mockk<NetworkMetering>(relaxed = true)

  private fun scheduler(
    scope: kotlinx.coroutines.CoroutineScope,
    prefs: DiagnosticsPreferences = preferences,
    session: SessionPreferences = sessionPreferences,
    nowMs: Long = NOW,
  ) = LogExportScheduler(
    manager = manager,
    preferences = prefs,
    sessionPreferences = session,
    configProvider = configProvider,
    nowMsProvider = { nowMs },
    connectivity = connectivity,
    scope = scope,
  )

  private fun shouldSync(
    nowMs: Long = NOW,
    lastExportAt: Long = NOW - ACTIVE_SYNC_MIN_INTERVAL_MS,
    hasDestination: Boolean = true,
    activeSyncEnabled: Boolean = true,
    isMetered: Boolean = false,
    isRunning: Boolean = false,
    hasCredentials: Boolean = true,
    isDocumentPickerOpen: Boolean = false,
  ) = shouldSyncActive(
    nowMs = nowMs,
    lastExportAt = lastExportAt,
    hasDestination = hasDestination,
    activeSyncEnabled = activeSyncEnabled,
    isMetered = isMetered,
    isRunning = isRunning,
    hasCredentials = hasCredentials,
    isDocumentPickerOpen = isDocumentPickerOpen,
  )

  @Test
  fun `sync only runs when enabled, due, addressed, authenticated, picker-closed, online and idle`() {
    assertTrue(shouldSync())

    assertFalse(shouldSync(activeSyncEnabled = false))
    assertFalse(shouldSync(hasDestination = false))
    assertFalse(shouldSync(isMetered = true))
    assertFalse(shouldSync(isRunning = true))
    assertFalse(shouldSync(hasCredentials = false))
    assertFalse(shouldSync(isDocumentPickerOpen = true))
    assertFalse(shouldSync(lastExportAt = NOW - 1))
  }

  @Test
  fun `a first run and a clock rollback both count as due`() {
    assertTrue(shouldSync(lastExportAt = 0))
    assertTrue(shouldSync(lastExportAt = NOW + 1))
  }

  @Test
  fun `the interval boundary counts as due`() {
    assertTrue(shouldSync(lastExportAt = NOW - ACTIVE_SYNC_MIN_INTERVAL_MS))
    assertFalse(shouldSync(lastExportAt = NOW - ACTIVE_SYNC_MIN_INTERVAL_MS + 1))
  }

  @Test
  fun `two quick background events launch a single export`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Success("bundle.zip")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export(any()) }
    }

  @Test
  fun `a successful export does not overwrite the manager's timestamp`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Success("bundle.zip")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      verify(exactly = 0) { preferences.recordAttemptIfUriMatches(any(), any()) }
      verify(exactly = 0) { preferences.saveLastExportAt(any()) }
    }

  @Test
  fun `a failed attempt still records the time for the matching folder so the next try backs off`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Failure("boom")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      verify { preferences.recordAttemptIfUriMatches("content://tree/x", NOW) }
    }

  @Test
  fun `a busy export does not start the 6 h backoff`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Busy
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export(any()) }
      verify(exactly = 0) { preferences.recordAttemptIfUriMatches(any(), any()) }
    }

  @Test
  fun `a failing backoff write is contained`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Failure("boom")
      every { preferences.recordAttemptIfUriMatches(any(), any()) } throws IllegalStateException("preferences broken")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export(any()) }
    }

  @Test
  fun `an unexpected export exception is contained and the attempt still backs off`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } throws IllegalStateException("provider exploded")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export(any()) }
      verify(exactly = 1) { preferences.recordAttemptIfUriMatches("content://tree/x", NOW) }
    }

  @Test
  fun `a background event that is not due does not export`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns NOW
      every { connectivity.isActiveNetworkMetered() } returns false
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 0) { manager.export(any()) }
      verify(exactly = 0) { preferences.recordAttemptIfUriMatches(any(), any()) }
    }

  @Test
  fun `backgrounding after logout skips active sync so existing lissen-settings json is never clobbered`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      every { sessionPreferences.hasCredentials() } returns false
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 0) { manager.export(any()) }
    }

  @Test
  fun `backgrounding while SAF document picker is open skips active sync until foregrounded`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      every { manager.isDocumentPickerOpen() } returns true
      coEvery { manager.export(any()) } returns ExportResult.Success("lissen-settings.json")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()
      coVerify(exactly = 0) { manager.export(any()) }

      scheduler.onAppForegrounded()
      verify { manager.setDocumentPickerOpen(false) }

      every { manager.isDocumentPickerOpen() } returns false
      scheduler.onAppBackgrounded()
      advanceUntilIdle()
      coVerify(exactly = 1) { manager.export(any()) }
    }

  @Test
  fun `onCreate sweeps stale config temp files on startup`() =
    runTest {
      scheduler(this).onCreate()

      verify(exactly = 1) { configProvider.clearTempFiles() }
    }

  @Test
  fun `a failed scheduled sync records 6h backoff without mutating lastSuccessfulExportAtFlow`() =
    runTest {
      val fakeSharedPreferences = FakeSharedPreferences()
      val context =
        mockk<Context> {
          every { getSharedPreferences(any(), any()) } returns fakeSharedPreferences
        }
      val realPreferences = DiagnosticsPreferences(SecurePreferenceStore(context))
      realPreferences.saveExportFolder(ExportFolder(uri = "content://tree/x", name = "Logs"))
      realPreferences.saveActiveSyncEnabled(true)
      realPreferences.saveLastSuccessfulExportAt(50_000_000L)

      val successfulEmissions = mutableListOf<Long>()
      val collector =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          realPreferences.lastSuccessfulExportAtFlow().toList(successfulEmissions)
        }

      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } returns ExportResult.Failure("network error")
      val scheduler = scheduler(this, prefs = realPreferences)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      collector.cancel()
      assertEquals(NOW, realPreferences.getLastExportAt())
      assertEquals(50_000_000L, realPreferences.getLastSuccessfulExportAt())
      assertEquals(listOf(50_000_000L), successfulEmissions)
    }

  @Test
  fun `a failed scheduled sync does not stamp 6h backoff onto a newly selected folder`() =
    runTest {
      val fakeSharedPreferences = FakeSharedPreferences()
      val context =
        mockk<Context> {
          every { getSharedPreferences(any(), any()) } returns fakeSharedPreferences
        }
      val realPreferences = DiagnosticsPreferences(SecurePreferenceStore(context))
      realPreferences.saveExportFolder(ExportFolder(uri = "content://tree/old", name = "Old"))
      realPreferences.saveActiveSyncEnabled(true)

      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export(any()) } answers {
        realPreferences.saveExportFolder(ExportFolder(uri = "content://tree/new", name = "New"))
        ExportResult.Failure("old folder failed")
      }
      val scheduler = scheduler(this, prefs = realPreferences)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      assertEquals(ExportFolder(uri = "content://tree/new", name = "New"), realPreferences.getExportFolder())
      assertEquals(0L, realPreferences.getLastExportAt())
    }

  @Test
  fun `onAppForegrounded cancels a queued active sync before coroutine execution`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      scheduler.onAppForegrounded()
      advanceUntilIdle()

      coVerify(exactly = 0) { manager.export(any()) }
      verify(exactly = 0) { preferences.recordAttemptIfUriMatches(any(), any()) }
    }

  @Test
  fun `logout or picker entry between onAppBackgrounded and coroutine execution skips active sync`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      val scheduler = scheduler(this)

      // Queued while authenticated, then user logs out before IO job runs
      every { sessionPreferences.hasCredentials() } returns true
      scheduler.onAppBackgrounded()
      every { sessionPreferences.hasCredentials() } returns false
      advanceUntilIdle()
      coVerify(exactly = 0) { manager.export(any()) }

      // Queued while picker closed, then picker opens before IO job runs
      every { sessionPreferences.hasCredentials() } returns true
      every { manager.isDocumentPickerOpen() } returns false
      scheduler.onAppBackgrounded()
      every { manager.isDocumentPickerOpen() } returns true
      advanceUntilIdle()
      coVerify(exactly = 0) { manager.export(any()) }
    }

  @Test
  fun `queued active sync never overwrites stored lissen-settings json when logout or picker entry races snapshot`(
    @TempDir tempDir: File,
  ) = runTest {
    val fakeSharedPreferences = FakeSharedPreferences()
    val noBackupDir = File(tempDir, "no_backup").apply { mkdirs() }
    val context =
      mockk<Context> {
        every { getSharedPreferences(any(), any()) } returns fakeSharedPreferences
        every { noBackupFilesDir } returns noBackupDir
      }
    val store = SecurePreferenceStore(context)
    var authenticated = true
    val realSession =
      mockk<SessionPreferences>(relaxed = true) {
        every { hasCredentials() } answers { authenticated }
        every { clear() } answers { authenticated = false }
        every { clearCredentials() } answers { authenticated = false }
      }
    val realConnection = ConnectionPreferences(store)
    val realLibrary = LibraryPreferences(store)
    val realPlayback = PlaybackPreferences(store, realLibrary)
    val realDiagnostics = DiagnosticsPreferences(store)
    val preferencesReset = PreferencesReset(realSession, realConnection, realLibrary, realPlayback)
    val backupManager =
      SettingsBackupManager(
        appearance = AppearancePreferences(store),
        playback = realPlayback,
        library = realLibrary,
        download = DownloadPreferences(store),
        connection = realConnection,
        diagnostics = realDiagnostics,
      )
    val realConfigProvider = LissenConfigProvider(context, backupManager)

    realConnection.saveCustomHeaders(listOf(ServerRequestHeader(name = "Authorization", value = "Bearer proxy-secret")))
    realConnection.saveLocalUrls(listOf(LocalUrl(route = "http://192.168.1.25:13378")))
    realDiagnostics.saveExportFolder(ExportFolder(uri = "content://tree/backup", name = "Backups"))
    realDiagnostics.saveActiveSyncEnabled(true)

    val savedFiles = mutableMapOf<String, String>()
    val fakeSink =
      object : ExportFileSink {
        override fun write(
          folderUri: String,
          name: String,
          source: File,
          mimeType: String,
          replaceExisting: Boolean,
          pruneDiagnostics: Boolean,
        ): Boolean {
          savedFiles[name] = source.readText()
          return true
        }
      }
    val bundleBuilder =
      mockk<DiagnosticsBundleBuilder> {
        every { build() } returns null
      }
    val realManager =
      LogExportManager(
        bundleBuilder = bundleBuilder,
        configProvider = realConfigProvider,
        preferences = realDiagnostics,
        sink = fakeSink,
        nowMsProvider = { NOW },
      )
    val realScheduler =
      LogExportScheduler(
        manager = realManager,
        preferences = realDiagnostics,
        sessionPreferences = realSession,
        configProvider = realConfigProvider,
        nowMsProvider = { NOW },
        connectivity = connectivity,
        scope = this,
      )
    every { connectivity.isActiveNetworkMetered() } returns false

    // Seed initial authenticated backup into fakeSink
    assertEquals(ExportResult.Success(LissenConfigProvider.FILE_CONFIG_NAME), realManager.exportConfig())
    val initialBackupJson = savedFiles.getValue(LissenConfigProvider.FILE_CONFIG_NAME)
    assertTrue(initialBackupJson.contains("Bearer proxy-secret"))
    assertTrue(initialBackupJson.contains("http://192.168.1.25:13378"))

    // 1. Queued active sync followed by picker open cancels pending job via listener
    realScheduler.onAppBackgrounded()
    realManager.setDocumentPickerOpen(true)
    advanceUntilIdle()
    realManager.setDocumentPickerOpen(false)
    assertEquals(initialBackupJson, savedFiles.getValue(LissenConfigProvider.FILE_CONFIG_NAME))
    assertEquals(0L, realDiagnostics.getLastExportAt())

    // 2. Queued active sync followed by logout (clearing session + connection while exportFolder remains set)
    realScheduler.onAppBackgrounded()
    realScheduler.cancelPendingSync()
    preferencesReset.clearAll()
    advanceUntilIdle()
    assertEquals(initialBackupJson, savedFiles.getValue(LissenConfigProvider.FILE_CONFIG_NAME))
    assertEquals(0L, realDiagnostics.getLastExportAt())

    // 3. Even if credentials expire asynchronously without cancelPendingSync(), snapshot revalidation aborts
    authenticated = true
    realScheduler.onAppBackgrounded()
    preferencesReset.clearAll()
    advanceUntilIdle()
    assertEquals(initialBackupJson, savedFiles.getValue(LissenConfigProvider.FILE_CONFIG_NAME))
    assertEquals(0L, realDiagnostics.getLastExportAt())
  }

  private companion object {
    const val NOW = 100_000_000L
  }
}
