package org.grakovne.lissen.logging

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TelemetryFrame1Hz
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
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.persistence.preferences.SettingsBackupManager
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LogExportIntegrationTest {
  @TempDir
  lateinit var tempDir: File

  @Test
  fun `end-to-end export keeps diagnostics zip strictly redacted and syncs full lossless lissen-settings json`() =
    runBlocking {
      val fakePrefs = FakeSharedPreferences()
      val cacheDir = File(tempDir, "cache").apply { mkdirs() }
      val noBackupDir = File(tempDir, "no_backup").apply { mkdirs() }
      val diagnosticsCacheDir = File(cacheDir, "diagnostics").apply { mkdirs() }
      val telemetryDir = File(noBackupDir, "smart_sleep_telemetry").apply { mkdirs() }
      val safDestinationDir = File(tempDir, "saf_export_folder").apply { mkdirs() }

      val context =
        mockk<Context> {
          every { getSharedPreferences(any(), any()) } returns fakePrefs
          every { this@mockk.cacheDir } returns cacheDir
          every { noBackupFilesDir } returns noBackupDir
        }

      val store = SecurePreferenceStore(context)
      val appearance = AppearancePreferences(store)
      val library = LibraryPreferences(store)
      val playback = PlaybackPreferences(store, library)
      val download = DownloadPreferences(store)
      val connection = ConnectionPreferences(store)
      val diagnostics = DiagnosticsPreferences(store)
      val backupManager =
        SettingsBackupManager(
          appearance = appearance,
          playback = playback,
          library = library,
          download = download,
          connection = connection,
          diagnostics = diagnostics,
        )
      val configProvider = LissenConfigProvider(context, backupManager)

      val customHeaders =
        listOf(
          ServerRequestHeader(name = "CF-Access-Client-Id", value = "cf-client-id-123"),
          ServerRequestHeader(name = "CF-Access-Client-Secret", value = "cf-super-secret-value-999"),
        )
      val localUrls =
        listOf(
          LocalUrl(route = "http://192.168.50.10:13378"),
          LocalUrl(route = "https://abs.internal.lan:8443"),
        )

      val seededLearnedState =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 27,
          darkLuxBoost = 1.35f,
          localGroundPressureHpa = 835.0f,
          trainedSessionsCount = 6,
          lastOptimizedAtEpochMs = 1_765_800_000_000L,
          lastReplayLoss = 41.25f,
          lastUnrescuedExpiry =
            LastUnrescuedExpiry(
              bookId = "book-int",
              expiryEpochMs = 1_765_800_100_000L,
              rewoundToBookSeconds = 300.0,
              appliedExtraRewindMinutes = 2,
              surface = SmartSleepSurface.MATTRESS,
            ),
        )

      appearance.saveColorScheme(ColorScheme.BLACK)
      appearance.saveMaterialYouColors(true)
      playback.savePlaybackSpeed(1.4f)
      playback.savePlaybackVolumeBoost(5)
      playback.saveSeekTime(SeekTime(rewind = 10, forward = 30))
      playback.saveRewindOnPause(RewindOnPauseSettings(enabled = true, seconds = 15))
      playback.saveEqualizer(EqualizerSettings(gains = listOf(1, 0, -1, 2, 4)))
      playback.saveAudioFocusLossPolicy(AudioFocusLossPolicy.PAUSE)
      playback.saveDefaultTimerOption(SmartTimerOption)
      playback.saveSleepTimerSettings(SleepTimerSettings.Default.copy(fadeSeconds = 40))
      playback.saveSmartSleepLearnedState(seededLearnedState)
      connection.saveSslBypass(true)
      connection.saveUserAgent("LissenIntegrationTest/1.0")
      connection.saveCustomHeaders(customHeaders)
      connection.saveLocalUrls(localUrls)
      diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/integration", name = "Lissen Sync"))

      val tree = FileLoggingTree(File(cacheDir, "lissen_log.txt"))
      val logProvider =
        mockk<LissenLogProvider> {
          every { provideLoggingTree() } returns tree
        }
      val telemetryStore = SmartSleepTelemetryStore(telemetryDir) { Long.MAX_VALUE }
      val bundleBuilder =
        DiagnosticsBundleBuilder(
          logProvider = logProvider,
          telemetryStore = telemetryStore,
          preferences = diagnostics,
          cacheDir = diagnosticsCacheDir,
        )

      val fileSystemSink =
        object : ExportFileSink {
          override fun write(
            folderUri: String,
            name: String,
            source: File,
            mimeType: String,
            replaceExisting: Boolean,
            pruneDiagnostics: Boolean,
          ): Boolean {
            val target = File(safDestinationDir, name)
            if (target.exists() && !replaceExisting) return false
            val part = File(safDestinationDir, "$name.part")
            source.copyTo(part, overwrite = true)
            check(part.renameTo(target)) { "Atomic rename failed for $name" }
            if (pruneDiagnostics) {
              val allNames = safDestinationDir.listFiles()?.map { it.name }.orEmpty()
              documentsToPrune(allNames, keepName = name).forEach { File(safDestinationDir, it).delete() }
            }
            return true
          }
        }

      var clockMs = 1_765_900_000_000L
      val exportManager =
        LogExportManager(
          bundleBuilder = bundleBuilder,
          configProvider = configProvider,
          preferences = diagnostics,
          sink = fileSystemSink,
          nowMsProvider = { clockMs },
        )

      try {
        tree.i("Connecting to http://192.168.50.10:13378/api/items?token=abs-query-secret")
        tree.d("Authorization: Bearer raw-jwt-bearer-secret")
        tree.d("secret=cf-super-secret-value-999")

        val startedAt = 1_765_800_000_000L
        val sessionId = telemetryStore.openSession("s-int", startedAt, "book-int", smartTimerActive = true)
        telemetryStore.appendFrames1Hz(sessionId, listOf(sampleFrame(0L)))
        telemetryStore.closeSession(sessionId, startedAt + 300_000L, SmartSleepSurface.MATTRESS, 200)

        val result = exportManager.export()
        assertTrue(result is ExportResult.Success)
        assertEquals(clockMs, diagnostics.getLastExportAt())
        assertEquals(clockMs, diagnostics.getLastSuccessfulExportAt())
        assertEquals(
          emptyList<File>(),
          File(noBackupDir, "export_tmp").listFiles()?.toList().orEmpty(),
        )

        val exportedFiles = safDestinationDir.listFiles()!!.sortedBy { it.name }
        assertEquals(2, exportedFiles.size)
        val exportedConfigFile = exportedFiles.first { it.name == LissenConfigProvider.FILE_CONFIG_NAME }
        val exportedZipFile = exportedFiles.first { it.name.endsWith(".zip") }

        // Privacy invariant: diagnostics zip contains strictly logs/ + telemetry/ and ZERO config/headers/URLs
        ZipFile(exportedZipFile).use { zip ->
          val entries = zip.fileHeaders.map { it.fileName }
          assertTrue(entries.contains("logs/lissen_log.txt"), "Expected logs/lissen_log.txt in $entries")
          assertTrue(entries.any { it.startsWith("telemetry/") }, "Expected telemetry/ entry in $entries")
          assertTrue(entries.all { it.startsWith("logs/") || it.startsWith("telemetry/") })
          assertTrue(entries.none { it.contains("lissen-settings.json") || it.contains("local_salt") })

          val forbiddenMarkers =
            listOf(
              "cf-super-secret-value-999",
              "CF-Access-Client-Secret",
              "CF-Access-Client-Id",
              "cf-client-id-123",
              "abs.internal.lan",
              "abs-query-secret",
              "raw-jwt-bearer-secret",
              "customHeaders",
              "localUrls",
              "lissen-settings.json",
            )

          entries.forEach { entryName ->
            val rawBytes = zip.getInputStream(zip.getFileHeader(entryName)).use { it.readBytes() }
            val decoded = rawBytes.toString(Charsets.ISO_8859_1)
            forbiddenMarkers.forEach { marker ->
              assertFalse(decoded.contains(marker), "Forbidden marker '$marker' leaked into ZIP entry '$entryName'")
            }
          }
        }

        // Config sync invariant: standalone lissen-settings.json preserves full settings & round-trips losslessly
        val exportedJson = exportedConfigFile.readText()
        assertTrue(exportedJson.contains("cf-super-secret-value-999"))
        assertTrue(exportedJson.contains("http://192.168.50.10:13378"))

        fakePrefs.edit().clear().commit()
        assertEquals(ColorScheme.FOLLOW_SYSTEM, appearance.getColorScheme())
        assertEquals(emptyList<ServerRequestHeader>(), connection.getCustomHeaders())
        assertEquals(emptyList<LocalUrl>(), connection.getLocalUrls())

        assertTrue(configProvider.importConfig(exportedJson))
        assertEquals(ColorScheme.BLACK, appearance.getColorScheme())
        assertTrue(appearance.getMaterialYouColors())
        assertEquals(1.4f, playback.getPlaybackSpeed())
        assertEquals(5, playback.getPlaybackVolumeBoost())
        assertEquals(SeekTime(rewind = 10, forward = 30), playback.getSeekTime())
        assertEquals(RewindOnPauseSettings(enabled = true, seconds = 15), playback.getRewindOnPause())
        assertEquals(EqualizerSettings(gains = listOf(1, 0, -1, 2, 4)), playback.getEqualizer())
        assertEquals(AudioFocusLossPolicy.PAUSE, playback.getAudioFocusLossPolicy())
        assertEquals(SmartTimerOption, playback.getDefaultTimerOption())
        assertEquals(40, playback.getSleepTimerSettings().fadeSeconds)
        assertEquals(seededLearnedState.copy(lastUnrescuedExpiry = null), playback.getSmartSleepLearnedState())
        assertNull(playback.getSmartSleepLearnedState().lastUnrescuedExpiry)
        assertTrue(connection.getSslBypass())
        assertEquals("LissenIntegrationTest/1.0", connection.getUserAgent())
        assertEquals(customHeaders, connection.getCustomHeaders())
        assertEquals(localUrls, connection.getLocalUrls())

        // Subsequent exportConfig() overwrites lissen-settings.json in place without mutating sync timestamps
        diagnostics.saveExportFolder(ExportFolder(uri = "content://tree/integration", name = "Lissen Sync"))
        diagnostics.saveLastExportAt(clockMs)
        diagnostics.saveLastSuccessfulExportAt(clockMs)
        clockMs += 60_000L
        playback.savePlaybackSpeed(1.85f)
        connection.saveCustomHeaders(emptyList())

        assertEquals(ExportResult.Success(LissenConfigProvider.FILE_CONFIG_NAME), exportManager.exportConfig())
        assertEquals(1_765_900_000_000L, diagnostics.getLastExportAt())
        assertEquals(1_765_900_000_000L, diagnostics.getLastSuccessfulExportAt())
        val updatedJson = File(safDestinationDir, LissenConfigProvider.FILE_CONFIG_NAME).readText()
        assertTrue(updatedJson.length < exportedJson.length)
        assertFalse(updatedJson.contains("cf-super-secret-value-999"))

        // Full Moshi re-import of updatedJson proves lossless second-write state
        fakePrefs.edit().clear().commit()
        assertTrue(configProvider.importConfig(updatedJson))
        assertEquals(1.85f, playback.getPlaybackSpeed())
        assertEquals(emptyList<ServerRequestHeader>(), connection.getCustomHeaders())
        assertEquals(localUrls, connection.getLocalUrls())
        assertEquals(seededLearnedState.copy(lastUnrescuedExpiry = null), playback.getSmartSleepLearnedState())
      } finally {
        tree.close()
      }
    }

  private fun sampleFrame(elapsedMs: Long): TelemetryFrame1Hz =
    TelemetryFrame1Hz(
      elapsedMs = elapsedMs,
      lux = 1.0f,
      linearAccelRms1s = 0.03f,
      linearAccelRms3s = 0.03f,
      linearAccelP9560s = 0.08f,
      linearAccelPeak = 0.15f,
      gyroRms1s = 0.01f,
      gyroRms3s = 0.01f,
      gravityZ = -9.81f,
      isFaceDown = true,
      chargingTypeOrdinal = 1,
      batteryPercent = 85,
      batteryTempDeciC = 275,
      dndActive = true,
      minutesToNextAlarm = 420,
      localMinuteOfDay = 1390,
      dayOfWeek = 5,
      utcOffsetMinutes = -420,
      volumeFraction = 0.25f,
      audioRoute = AudioOutputRoute.BUILTIN_SPEAKER,
      screenInteractive = false,
      deviceLocked = true,
      screenBrightness = 0.04f,
      secondsSinceUnlock = 600,
      networkTransport = NetworkTransport.WIFI,
      airplaneMode = false,
      pressureHpa = 1013.0f,
      inCarMode = false,
      speedKmh = 0.0f,
      playbackSpeed = 1.0f,
      stepCountDelta = 0,
      readiness = 0.60f,
      phase = SmartSleepPhase.ARMED_MATTRESS,
      surface = SmartSleepSurface.MATTRESS,
    )
}
