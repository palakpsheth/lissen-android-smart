package org.grakovne.lissen.logging

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import timber.log.Timber
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Named

private const val MAX_TELEMETRY_BYTES_IN_BUNDLE = 48L * 1024 * 1024

data class DiagnosticsBundle(
  val file: File,
)

class DiagnosticsBundleBuilder
  @Inject
  constructor(
    private val logProvider: LissenLogProvider,
    private val telemetryStore: SmartSleepTelemetryStore,
    private val preferences: DiagnosticsPreferences,
    @param:Named("diagnosticsCacheDir") private val cacheDir: File,
  ) {
    fun build(): DiagnosticsBundle? {
      cacheDir.mkdirs()
      val snapshot = File.createTempFile("lissen_log_snapshot_", ".txt", cacheDir)
      val redactedLog =
        try {
          File.createTempFile("lissen_log_redacted_", ".txt", cacheDir)
        } catch (ex: Exception) {
          // the snapshot holds the unredacted log: never leave it behind
          snapshot.delete()
          throw ex
        }
      val telemetrySnapshotDir = File(cacheDir, TELEMETRY_SNAPSHOT_DIR_NAME)
      val bundleFile = File(cacheDir, diagnosticsBundleFileName(LocalDateTime.now()))
      telemetrySnapshotDir.deleteRecursively()
      try {
        // a user who turned activity logging off must not have the old log uploaded anyway
        val hasLog =
          preferences.isActivityLoggingEnabled() &&
            logProvider.provideLoggingTree().snapshotTo(snapshot) &&
            snapshot.length() > 0L
        val logBytes = if (hasLog) snapshot.length() else 0L
        val halfSpace = cacheDir.usableSpace / 2

        val telemetryCap = minOf(MAX_TELEMETRY_BYTES_IN_BUNDLE, halfSpace - logBytes)
        // selection and copying happen under the store lock: the zip only reads immutable copies
        val selected =
          telemetryStore.snapshotTelemetryFiles(telemetrySnapshotDir) { files ->
            selectTelemetryFiles(files, telemetryCap)
          }

        if (!hasLog && selected.isEmpty()) return null
        if (hasLog && logBytes > halfSpace) return null

        if (hasLog) {
          redactedLog.writeText(redactLog(snapshot.readText()))
        }

        ZipFile(bundleFile).use { zip ->
          if (hasLog) {
            zip.addFile(redactedLog, zipParameters(LOG_ENTRY_NAME, CompressionMethod.DEFLATE))
          }
          selected.forEach { (path, file) ->
            val method = if (file.name.endsWith(".bin")) CompressionMethod.STORE else CompressionMethod.DEFLATE
            zip.addFile(file, zipParameters("$TELEMETRY_ENTRY_PREFIX$path", method))
          }
        }

        return DiagnosticsBundle(file = bundleFile)
      } catch (ex: Exception) {
        Timber.w(ex, "Unable to build the diagnostics bundle")
        bundleFile.delete()
        throw ex
      } finally {
        snapshot.delete()
        redactedLog.delete()
        telemetrySnapshotDir.deleteRecursively()
      }
    }
  }

fun diagnosticsBundleFileName(now: LocalDateTime): String = "lissen_diagnostics_${BUNDLE_TIMESTAMP_FORMATTER.format(now)}.zip"

fun selectTelemetryFiles(
  files: List<Pair<String, Long>>,
  maxBytes: Long,
): List<String> {
  val sessionsNewestFirst =
    files
      .groupBy { (path, _) -> path.substringBeforeLast('/') }
      .entries
      .sortedByDescending { (sessionDir, _) ->
        sessionDir.substringAfterLast('/').substringBefore('_').toLongOrNull() ?: Long.MIN_VALUE
      }

  val selected = mutableListOf<String>()
  var usedBytes = 0L
  for ((_, sessionFiles) in sessionsNewestFirst) {
    val sessionBytes = sessionFiles.sumOf { (_, size) -> size }
    if (usedBytes + sessionBytes > maxBytes) break
    usedBytes += sessionBytes
    selected += sessionFiles.map { (path, _) -> path }
  }
  return selected
}

fun redactLog(text: String): String =
  text
    .replace(BEARER_TOKEN_PATTERN, "$1[REDACTED]")
    .replace(SECRET_ASSIGNMENT_PATTERN) { match -> match.groupValues[1] + "[REDACTED]" }
    .replace(URL_PATTERN) { match ->
      val authority = match.groupValues[2].substringAfter('@')
      match.groupValues[1] + authority
    }

private fun zipParameters(
  entryName: String,
  method: CompressionMethod,
): ZipParameters =
  ZipParameters().apply {
    fileNameInZip = entryName
    compressionMethod = method
    compressionLevel = CompressionLevel.NORMAL
  }

private val BUNDLE_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")

private val BEARER_TOKEN_PATTERN = Regex("(?i)(bearer\\s+)[^\\s,;]+")

private val SECRET_ASSIGNMENT_PATTERN =
  Regex(
    "(?i)((?:token|password|passwd|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret|secret)\"?" +
      "\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;&]+)",
  )

private val URL_PATTERN = Regex("([A-Za-z][A-Za-z0-9+.-]*://)([^/?\\s#]+)(\\S*)")

private const val TELEMETRY_SNAPSHOT_DIR_NAME = "telemetry_snapshot"
private const val LOG_ENTRY_NAME = "logs/lissen_log.txt"
private const val TELEMETRY_ENTRY_PREFIX = "telemetry/"
