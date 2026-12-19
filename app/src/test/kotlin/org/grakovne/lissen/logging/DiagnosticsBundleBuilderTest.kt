package org.grakovne.lissen.logging

import io.mockk.every
import io.mockk.mockk
import net.lingala.zip4j.ZipFile
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.time.LocalDateTime

class DiagnosticsBundleBuilderTest {
  @TempDir
  lateinit var tempDir: File

  private val preferences =
    mockk<DiagnosticsPreferences> {
      every { isActivityLoggingEnabled() } returns true
    }

  @Test
  fun `the file name is unique to the millisecond`() {
    assertEquals(
      "lissen_diagnostics_20261219_061500_000.zip",
      diagnosticsBundleFileName(LocalDateTime.of(2026, 12, 19, 6, 15)),
    )
    assertEquals(
      "lissen_diagnostics_20261219_061500_987.zip",
      diagnosticsBundleFileName(LocalDateTime.of(2026, 12, 19, 6, 15, 0, 987_000_000)),
    )
  }

  @Test
  fun `redaction masks tokens and collapses urls`() {
    val redacted =
      redactLog(
        "Authorization: Bearer abc.def\nhost https://abs.example.org/api/items?x=1\ntoken=zzz",
      )

    assertFalse(redacted.contains("abc.def"))
    assertFalse(redacted.contains("zzz"))
    assertTrue(redacted.contains("https://abs.example.org"))

    // a path-less URL must still lose its query and fragment
    assertEquals("https://host", redactLog("https://host?key=SECRETVALUE"))
    // credentials and the path/query must not survive in the authority
    assertEquals("https://host", redactLog("https://user:pass@host/path?token=x"))
    // content URIs share the scheme://authority shape, so they collapse to their authority
    assertEquals("content://media", redactLog("content://media/external/audio/media/12"))
  }

  @Test
  fun `selection keeps whole sessions newest first and stops at the cap`() {
    val files =
      listOf(
        "sessions/200_b/manifest.json" to 10L,
        "sessions/200_b/frames_1hz.bin" to 40L,
        "sessions/100_a/manifest.json" to 5L,
      )

    assertEquals(
      listOf("sessions/200_b/manifest.json", "sessions/200_b/frames_1hz.bin"),
      selectTelemetryFiles(files, maxBytes = 50),
    )
  }

  @Test
  fun `selection stops at the first session that does not fit even if a later one would`() {
    val files =
      listOf(
        "sessions/300_new/manifest.json" to 60L,
        "sessions/200_old/manifest.json" to 5L,
      )

    assertEquals(emptyList<String>(), selectTelemetryFiles(files, maxBytes = 50))
  }

  @Test
  fun `the bundle contains the redacted log and no salt`() {
    val cacheDir = File(tempDir, "cache")
    val telemetryDir = File(tempDir, "telemetry")
    val tree = FileLoggingTree(File(tempDir, "logs/lissen_log.txt"))
    val logProvider = mockk<LissenLogProvider>()
    every { logProvider.provideLoggingTree() } returns tree
    val store = SmartSleepTelemetryStore(telemetryDir) { Long.MAX_VALUE }

    try {
      tree.d("Authorization: Bearer super.secret.token")
      tree.i("playback started")

      val startedAt = 1_700_000_000_000L
      val sessionId = store.openSession("s-bundle", startedAt, "book-bundle", smartTimerActive = true)
      store.appendFrames1Hz(sessionId, listOf(sampleFrame(0L), sampleFrame(1000L)))
      store.closeSession(sessionId, startedAt + 600_000L, SmartSleepSurface.MATTRESS, 250)
      assertTrue(File(telemetryDir, ".local_salt").isFile)

      val bundle = DiagnosticsBundleBuilder(logProvider, store, preferences, cacheDir).build()

      assertNotNull(bundle)
      val built = bundle!!
      assertEquals(listOf(built.file), cacheDir.listFiles()!!.toList())

      ZipFile(built.file).use { zip ->
        val entryNames = zip.fileHeaders.map { it.fileName }
        assertTrue(entryNames.contains("logs/lissen_log.txt"))
        assertTrue(entryNames.none { it.contains("local_salt") })
        assertTrue(entryNames.filter { it.startsWith("telemetry/sessions/") }.isNotEmpty())

        val logEntry =
          zip.getInputStream(zip.getFileHeader("logs/lissen_log.txt")).use {
            it.readBytes().toString(Charsets.UTF_8)
          }
        assertFalse(logEntry.contains("super.secret.token"))
        assertTrue(logEntry.contains("playback started"))
      }
    } finally {
      tree.close()
    }
  }

  @Test
  fun `an empty log and empty telemetry produce no bundle`() {
    val cacheDir = File(tempDir, "cache")
    val tree = FileLoggingTree(File(tempDir, "logs/lissen_log.txt"))
    val logProvider = mockk<LissenLogProvider>()
    every { logProvider.provideLoggingTree() } returns tree
    val store = SmartSleepTelemetryStore(File(tempDir, "telemetry")) { Long.MAX_VALUE }

    try {
      assertNull(DiagnosticsBundleBuilder(logProvider, store, preferences, cacheDir).build())
    } finally {
      tree.close()
    }
  }

  @Test
  fun `activity logging off keeps the old log out of the bundle`() {
    val cacheDir = File(tempDir, "cache")
    val tree = FileLoggingTree(File(tempDir, "logs/lissen_log.txt"))
    val logProvider = mockk<LissenLogProvider>()
    every { logProvider.provideLoggingTree() } returns tree
    val store = SmartSleepTelemetryStore(File(tempDir, "telemetry")) { Long.MAX_VALUE }
    val loggingOff =
      mockk<DiagnosticsPreferences> {
        every { isActivityLoggingEnabled() } returns false
      }

    try {
      tree.d("a line from before logging was turned off")
      val startedAt = 1_700_000_000_000L
      val sessionId = store.openSession("s-off", startedAt, "book-off", smartTimerActive = true)
      store.appendFrames1Hz(sessionId, listOf(sampleFrame(0L)))
      store.closeSession(sessionId, startedAt + 600_000L, SmartSleepSurface.MATTRESS, 250)

      val bundle = DiagnosticsBundleBuilder(logProvider, store, loggingOff, cacheDir).build()

      assertNotNull(bundle)
      ZipFile(bundle!!.file).use { zip ->
        val entryNames = zip.fileHeaders.map { it.fileName }
        assertFalse(entryNames.contains("logs/lissen_log.txt"))
        assertTrue(entryNames.any { it.startsWith("telemetry/sessions/") })
      }
    } finally {
      tree.close()
    }
  }

  @Test
  fun `a packaging failure is rethrown instead of reported as an empty bundle`() {
    val cacheDir = File(tempDir, "cache")
    val tree = FileLoggingTree(File(tempDir, "logs/lissen_log.txt"))
    val logProvider = mockk<LissenLogProvider>()
    every { logProvider.provideLoggingTree() } returns tree
    val store = mockk<SmartSleepTelemetryStore>()
    every { store.snapshotTelemetryFiles(any(), any()) } throws IOException("disk full")

    try {
      tree.d("a line")

      assertThrows(IOException::class.java) { DiagnosticsBundleBuilder(logProvider, store, preferences, cacheDir).build() }
      assertEquals(emptyList<File>(), cacheDir.listFiles()!!.toList())
    } finally {
      tree.close()
    }
  }

  @Test
  fun `logging off with no telemetry produces no bundle`() {
    val cacheDir = File(tempDir, "cache")
    val tree = FileLoggingTree(File(tempDir, "logs/lissen_log.txt"))
    val logProvider = mockk<LissenLogProvider>()
    every { logProvider.provideLoggingTree() } returns tree
    val store = SmartSleepTelemetryStore(File(tempDir, "telemetry")) { Long.MAX_VALUE }
    val loggingOff =
      mockk<DiagnosticsPreferences> {
        every { isActivityLoggingEnabled() } returns false
      }

    try {
      tree.d("a line")

      assertNull(DiagnosticsBundleBuilder(logProvider, store, loggingOff, cacheDir).build())
    } finally {
      tree.close()
    }
  }

  private fun sampleFrame(elapsedMs: Long): TelemetryFrame1Hz =
    TelemetryFrame1Hz(
      elapsedMs = elapsedMs,
      lux = 1.5f,
      linearAccelRms1s = 0.05f,
      linearAccelRms3s = 0.04f,
      linearAccelP9560s = 0.10f,
      linearAccelPeak = 0.25f,
      gyroRms1s = 0.01f,
      gyroRms3s = 0.01f,
      gravityZ = -9.81f,
      isFaceDown = true,
      chargingTypeOrdinal = 1,
      batteryPercent = 90,
      batteryTempDeciC = 280,
      dndActive = true,
      minutesToNextAlarm = 400,
      localMinuteOfDay = 1380,
      dayOfWeek = 5,
      utcOffsetMinutes = -420,
      volumeFraction = 0.20f,
      audioRoute = AudioOutputRoute.BUILTIN_SPEAKER,
      screenInteractive = false,
      deviceLocked = true,
      screenBrightness = 0.05f,
      secondsSinceUnlock = 300,
      networkTransport = NetworkTransport.WIFI,
      airplaneMode = false,
      pressureHpa = 1012.0f,
      inCarMode = false,
      speedKmh = 0.0f,
      playbackSpeed = 1.0f,
      stepCountDelta = 0,
      readiness = 0.50f,
      phase = SmartSleepPhase.ARMED_MATTRESS,
      surface = SmartSleepSurface.MATTRESS,
    )
}
