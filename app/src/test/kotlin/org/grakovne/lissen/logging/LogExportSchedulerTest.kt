package org.grakovne.lissen.logging

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LogExportSchedulerTest {
  private val manager = mockk<LogExportManager>(relaxed = true)
  private val preferences = mockk<DiagnosticsPreferences>(relaxed = true)
  private val connectivity = mockk<NetworkMetering>(relaxed = true)

  private fun shouldSync(
    nowMs: Long = NOW,
    lastExportAt: Long = NOW - ACTIVE_SYNC_MIN_INTERVAL_MS,
    hasDestination: Boolean = true,
    activeSyncEnabled: Boolean = true,
    isMetered: Boolean = false,
    isRunning: Boolean = false,
  ) = shouldSyncActive(
    nowMs = nowMs,
    lastExportAt = lastExportAt,
    hasDestination = hasDestination,
    activeSyncEnabled = activeSyncEnabled,
    isMetered = isMetered,
    isRunning = isRunning,
  )

  @Test
  fun `sync only runs when enabled, due, addressed, online and idle`() {
    assertTrue(shouldSync())

    assertFalse(shouldSync(activeSyncEnabled = false))
    assertFalse(shouldSync(hasDestination = false))
    assertFalse(shouldSync(isMetered = true))
    assertFalse(shouldSync(isRunning = true))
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
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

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
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      verify(exactly = 0) { preferences.saveLastExportAt(any()) }
    }

  @Test
  fun `a failed attempt still records the time so the next try backs off`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } returns ExportResult.Failure("boom")
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      verify { preferences.saveLastExportAt(NOW) }
    }

  @Test
  fun `a busy export does not start the 6 h backoff`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } returns ExportResult.Busy
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
      verify(exactly = 0) { preferences.saveLastExportAt(any()) }
    }

  @Test
  fun `a failing backoff write is contained`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns 0L
      every { connectivity.isActiveNetworkMetered() } returns false
      coEvery { manager.export() } returns ExportResult.Failure("boom")
      every { preferences.saveLastExportAt(any()) } throws IllegalStateException("preferences broken")
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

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
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 1) { manager.export() }
      verify(exactly = 1) { preferences.saveLastExportAt(NOW) }
    }

  @Test
  fun `a background event that is not due does not export`() =
    runTest {
      every { preferences.getExportFolder() } returns ExportFolder(uri = "content://tree/x", name = "Logs")
      every { preferences.isActiveSyncEnabled() } returns true
      every { preferences.getLastExportAt() } returns NOW
      every { connectivity.isActiveNetworkMetered() } returns false
      val scheduler = LogExportScheduler(manager, preferences, { NOW }, connectivity, this)

      scheduler.onAppBackgrounded()
      advanceUntilIdle()

      coVerify(exactly = 0) { manager.export() }
      verify(exactly = 0) { preferences.saveLastExportAt(any()) }
    }

  private companion object {
    const val NOW = 100_000_000L
  }
}
