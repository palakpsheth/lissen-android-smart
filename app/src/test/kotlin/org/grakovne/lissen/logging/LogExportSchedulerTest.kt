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
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.FakeSharedPreferences
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
      coEvery { manager.export() } returns ExportResult.Success("bundle.zip")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
    }

  @Test
  fun `a successful export does not overwrite the manager's timestamp`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } returns ExportResult.Success("bundle.zip")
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
      coEvery { manager.export() } returns ExportResult.Failure("boom")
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
      coEvery { manager.export() } returns ExportResult.Busy
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
      verify(exactly = 0) { preferences.recordAttemptIfUriMatches(any(), any()) }
    }

  @Test
  fun `a failing backoff write is contained`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } returns ExportResult.Failure("boom")
      every { preferences.recordAttemptIfUriMatches(any(), any()) } throws IllegalStateException("preferences broken")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
    }

  @Test
  fun `an unexpected export exception is contained and the attempt still backs off`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } throws IllegalStateException("provider exploded")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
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

      coVerify(exactly = 0) { manager.export() }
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

      coVerify(exactly = 0) { manager.export() }
    }

  @Test
  fun `backgrounding while SAF document picker is open skips active sync until foregrounded`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      every { manager.isDocumentPickerOpen() } returns true
      coEvery { manager.export() } returns ExportResult.Success("lissen-settings.json")
      val scheduler = scheduler(this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()
      coVerify(exactly = 0) { manager.export() }

      scheduler.onAppForegrounded()
      verify { manager.setDocumentPickerOpen(false) }

      every { manager.isDocumentPickerOpen() } returns false
      scheduler.onAppBackgrounded()
      advanceUntilIdle()
      coVerify(exactly = 1) { manager.export() }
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
      coEvery { manager.export() } returns ExportResult.Failure("network error")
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
      coEvery { manager.export() } answers {
        realPreferences.saveExportFolder(ExportFolder(uri = "content://tree/new", name = "New"))
        ExportResult.Failure("old folder failed")
      }
      val scheduler = scheduler(this, prefs = realPreferences)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      assertEquals(ExportFolder(uri = "content://tree/new", name = "New"), realPreferences.getExportFolder())
      assertEquals(0L, realPreferences.getLastExportAt())
    }

  private companion object {
    const val NOW = 100_000_000L
  }
}
