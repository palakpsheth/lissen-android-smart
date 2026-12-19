package org.grakovne.lissen.playback.smart.telemetry

import androidx.annotation.VisibleForTesting
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.RecordedSleepSessionManifest
import org.grakovne.lissen.domain.ReplayableSessionRecord
import org.grakovne.lissen.domain.SessionOutcomeLabel
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.domain.TimerActivationSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToLong

@Singleton
class SmartSleepTelemetryStore
  @Inject
  constructor(
    @param:Named("smartSleepTelemetryDir") private val rootDir: File,
    @param:Named("telemetryFreeBytesProvider") private val freeBytesProvider: () -> Long,
  ) {
    private val lock = Any()
    private val sessionDirs = mutableMapOf<String, File>()
    private val openSessionDirs = mutableMapOf<String, File>()
    private var bytesWrittenSinceLastPrune: Long = 0L
    private var cachedSalt: ByteArray? = null
    private var lastExportedZipFile: File? = null

    private val manifestAdapter = moshi.adapter(RecordedSleepSessionManifest::class.java)
    private val eventAdapter = moshi.adapter(TelemetryDiscreteEvent::class.java)
    private val settingsAdapter = moshi.adapter(SleepTimerSettings::class.java).indent("  ")
    private val learnedStateAdapter = moshi.adapter(SmartSleepLearnedState::class.java).indent("  ")

    private val sessionsDir: File
      get() = File(rootDir, SESSIONS_DIR_NAME)

    private val saltFile: File
      get() = File(rootDir, LOCAL_SALT_FILE_NAME)

    fun hashBookId(bookId: String): String =
      synchronized(lock) {
        val salt = loadOrCreateSalt()
        val digest =
          MessageDigest
            .getInstance("SHA-256")
            .apply {
              update(salt)
              update(bookId.toByteArray(Charsets.UTF_8))
            }.digest()
        buildString(BOOK_HASH_HEX_LEN) {
          for (i in 0 until BOOK_HASH_BYTES) {
            val b = digest[i].toInt() and 0xFF
            append(HEX_CHARS[b ushr 4])
            append(HEX_CHARS[b and 0x0F])
          }
        }
      }

    fun openSession(
      sessionId: String,
      startedAtEpochMs: Long,
      bookId: String,
      smartTimerActive: Boolean,
      activationSource: TimerActivationSource? = null,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ): String =
      synchronized(lock) {
        if (!ensureFreeDiskFloorLocked(maxStorageMb)) {
          return@synchronized ""
        }
        val safeId = sanitizeSessionId(sessionId)
        val dir = File(sessionsDir, "${startedAtEpochMs}_$safeId")
        dir.mkdirs()

        val manifest =
          RecordedSleepSessionManifest(
            sessionId = sessionId,
            schemaVersion = SmartSleepBinaryCodec.SCHEMA_VERSION,
            startedAtEpochMs = startedAtEpochMs,
            endedAtEpochMs = null,
            bookFingerprint = hashBookId(bookId),
            smartTimerActive = smartTimerActive,
            activationSource = activationSource,
            smartTimerActivatedElapsedMs = if (smartTimerActive) 0L else null,
            finalSurface = SmartSleepSurface.UNKNOWN,
            outcomeLabel = null,
          )
        writeManifestAtomic(dir, manifest)
        sessionDirs[sessionId] = dir
        openSessionDirs[sessionId] = dir
        sessionId
      }

    fun updateSessionActivation(
      sessionId: String,
      smartTimerActive: Boolean,
      activationSource: TimerActivationSource?,
      activatedElapsedMs: Long? = null,
    ): Boolean =
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return false
        val existing = readManifest(dir) ?: return false
        val nextActive = existing.smartTimerActive || smartTimerActive
        val nextSource = existing.activationSource ?: activationSource
        val nextActivatedElapsedMs =
          existing.smartTimerActivatedElapsedMs
            ?: if (smartTimerActive) activatedElapsedMs?.coerceAtLeast(0L) else null
        if (
          nextActive == existing.smartTimerActive &&
          nextSource == existing.activationSource &&
          nextActivatedElapsedMs == existing.smartTimerActivatedElapsedMs
        ) {
          return false
        }
        writeManifestAtomic(
          dir,
          existing.copy(
            smartTimerActive = nextActive,
            activationSource = nextSource,
            smartTimerActivatedElapsedMs = nextActivatedElapsedMs,
          ),
        )
        true
      }

    fun markUnrescuedExpiry(
      sessionId: String,
      appliedExtraRewindMinutes: Int = 0,
    ): Boolean =
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return false
        val existing = readManifest(dir) ?: return false
        val clampedExtraRewind =
          appliedExtraRewindMinutes.coerceIn(
            SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
            SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
          )
        writeManifestAtomic(
          dir,
          existing.copy(
            hadUnrescuedExpiry = true,
            appliedExtraRewindMinutes = clampedExtraRewind,
          ),
        )
        true
      }

    fun appendFrames1Hz(
      sessionId: String,
      frames: List<TelemetryFrame1Hz>,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ) {
      if (frames.isEmpty()) return
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return
        if (!ensureFreeDiskFloorLocked(maxStorageMb) || !dir.isDirectory) return
        val file = File(dir, FRAMES_1HZ_FILE_NAME)
        val sizeBefore = if (file.isFile) file.length() else 0L
        SmartSleepBinaryCodec.appendFrames1HzChunk(file, frames)
        val written = (file.length() - sizeBefore).coerceAtLeast(0L)
        recordBytesWrittenAndMaybePruneLocked(written, maxStorageMb, protectedImuDir = dir)
      }
    }

    fun appendImu20Hz(
      sessionId: String,
      samples: List<ImuSample20Hz>,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ): Boolean {
      if (samples.isEmpty()) return false
      return synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return false
        if (!ensureFreeDiskFloorLocked(maxStorageMb) || !dir.isDirectory) {
          return false
        }
        val budgetBytes = resolveBudgetBytes(maxStorageMb)
        val tierBBudgetBytes = budgetBytes - (budgetBytes * TIER_A_BUDGET_PERCENT) / 100L
        val imuFile = File(dir, IMU_20HZ_FILE_NAME)
        val sizeBefore = if (imuFile.isFile) imuFile.length() else 0L
        if (sizeBefore >= tierBBudgetBytes) {
          return false
        }
        SmartSleepBinaryCodec.appendImu20HzChunk(imuFile, samples)
        val written = (imuFile.length() - sizeBefore).coerceAtLeast(0L)
        recordBytesWrittenAndMaybePruneLocked(written, maxStorageMb, protectedImuDir = dir)
        true
      }
    }

    fun appendBurst20Hz(
      sessionId: String,
      burst: ImuBurstWindow,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ) {
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return
        if (!ensureFreeDiskFloorLocked(maxStorageMb) || !dir.isDirectory) return
        val file = File(dir, BURSTS_20HZ_FILE_NAME)
        val sizeBefore = if (file.isFile) file.length() else 0L
        SmartSleepBinaryCodec.appendBurstWindow(file, burst)
        val written = (file.length() - sizeBefore).coerceAtLeast(0L)
        recordBytesWrittenAndMaybePruneLocked(written, maxStorageMb, protectedImuDir = dir)
      }
    }

    fun appendEvent(
      sessionId: String,
      event: TelemetryDiscreteEvent,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ) {
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return
        if (!ensureFreeDiskFloorLocked(maxStorageMb) || !dir.isDirectory) return
        val bytes = "${eventAdapter.toJson(event)}\n".toByteArray(Charsets.UTF_8)
        FileOutputStream(File(dir, EVENTS_JSONL_FILE_NAME), true).use { fos ->
          fos.write(bytes)
          fos.flush()
        }
        recordBytesWrittenAndMaybePruneLocked(bytes.size.toLong(), maxStorageMb, protectedImuDir = dir)
      }
    }

    fun closeSession(
      sessionId: String,
      endedAtEpochMs: Long,
      finalSurface: SmartSleepSurface,
      maxStorageMb: Int = SleepTimerSettings.DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    ) {
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return
        val existing = readManifest(dir) ?: return
        val updatedLabel =
          existing.outcomeLabel?.let { label ->
            if (label.closedAtEpochMs == 0L) label.copy(closedAtEpochMs = endedAtEpochMs) else label
          }
        writeManifestAtomic(
          dir,
          existing.copy(
            endedAtEpochMs = endedAtEpochMs,
            finalSurface = finalSurface,
            outcomeLabel = updatedLabel,
          ),
        )
        openSessionDirs.remove(sessionId)
        openSessionDirs.entries.removeIf { it.value == dir }
        pruneToBudgetLocked(maxStorageMb)
      }
    }

    fun recordMorningUnlock(unlockEpochMs: Long): Boolean =
      synchronized(lock) {
        val candidate =
          listSessionsNewestFirst()
            .firstOrNull { (_, manifest) ->
              val endedAt = manifest.endedAtEpochMs ?: return@firstOrNull false
              manifest.hadUnrescuedExpiry &&
                (unlockEpochMs - endedAt) in MORNING_UNLOCK_MIN_DELAY_MS..OUTCOME_WINDOW_MS
            } ?: return false

        val (dir, manifest) = candidate
        if (manifest.outcomeLabel?.morningUnlockEpochMs != null) return false
        val endedAt = manifest.endedAtEpochMs ?: return false
        val updatedLabel =
          (
            manifest.outcomeLabel ?: SessionOutcomeLabel(
              outcomeType = SmartSleepOutcomeType.UNLABELED,
              closedAtEpochMs = endedAt,
            )
          ).copy(
            morningUnlockEpochMs = unlockEpochMs,
            closedAtEpochMs = endedAt,
          )
        writeManifestAtomic(dir, manifest.copy(outcomeLabel = updatedLabel))
        true
      }

    fun recordPostResumeManualSeek(
      bookId: String,
      resumeEpochMs: Long,
      netSeekSecondsWithin3Min: Double,
      alreadyRewoundSeconds: Double,
    ): Boolean {
      if (!netSeekSecondsWithin3Min.isFinite()) return false
      return synchronized(lock) {
        val targetFingerprint = hashBookId(bookId)
        val candidate =
          listSessionsNewestFirst()
            .firstOrNull { (_, manifest) ->
              val endedAt = manifest.endedAtEpochMs ?: return@firstOrNull false
              manifest.hadUnrescuedExpiry &&
                manifest.bookFingerprint == targetFingerprint &&
                (resumeEpochMs - endedAt) in 0L..OUTCOME_WINDOW_MS
            } ?: return false

        val (dir, manifest) = candidate
        if (manifest.outcomeLabel?.netMorningSeekSeconds != null) return false
        val endedAt = manifest.endedAtEpochMs ?: return false
        val sessionDurationMs = (endedAt - manifest.startedAtEpochMs).coerceAtLeast(0L)
        val safeAlreadyRewound =
          if (alreadyRewoundSeconds.isFinite()) alreadyRewoundSeconds.coerceAtLeast(0.0) else 0.0
        val frames = SmartSleepBinaryCodec.readFrames1Hz(File(dir, FRAMES_1HZ_FILE_NAME))
        val alreadyRewoundWallMs = (safeAlreadyRewound * 1000.0).roundToLong()
        val signedSeekWallMs = mediaSeekSecondsToWallClockMs(frames, sessionDurationMs, netSeekSecondsWithin3Min)
        val netRewindWallMs = (alreadyRewoundWallMs - signedSeekWallMs).coerceAtLeast(0L)
        val inferredSleepMs = maxOf(0L, sessionDurationMs - netRewindWallMs)

        val outcomeType =
          when {
            netSeekSecondsWithin3Min < OVERRUN_SEEK_THRESHOLD_SEC -> SmartSleepOutcomeType.OVERRUN_MORNING_REWIND
            netSeekSecondsWithin3Min > OVER_REWIND_SEEK_THRESHOLD_SEC -> SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP
            else -> SmartSleepOutcomeType.EXACT_HIT
          }

        val existingLabel = manifest.outcomeLabel
        val updatedLabel =
          SessionOutcomeLabel(
            outcomeType = outcomeType,
            inferredTrueSleepElapsedMs = inferredSleepMs,
            morningUnlockEpochMs = existingLabel?.morningUnlockEpochMs,
            netMorningSeekSeconds = netSeekSecondsWithin3Min,
            awakeRescueElapsedMsList = existingLabel?.awakeRescueElapsedMsList ?: emptyList(),
            closedAtEpochMs = endedAt,
          )
        writeManifestAtomic(dir, manifest.copy(outcomeLabel = updatedLabel))
        true
      }
    }

    fun recordAwakeRescue(
      sessionId: String,
      rescueElapsedMs: Long,
    ): Boolean =
      synchronized(lock) {
        val dir = resolveSessionDir(sessionId) ?: return false
        val manifest = readManifest(dir) ?: return false
        val existing = manifest.outcomeLabel
        val nextOutcomeType =
          when (existing?.outcomeType) {
            null, SmartSleepOutcomeType.UNLABELED -> SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE
            else -> existing.outcomeType
          }
        val updatedLabel =
          SessionOutcomeLabel(
            outcomeType = nextOutcomeType,
            inferredTrueSleepElapsedMs = existing?.inferredTrueSleepElapsedMs,
            morningUnlockEpochMs = existing?.morningUnlockEpochMs,
            netMorningSeekSeconds = existing?.netMorningSeekSeconds,
            awakeRescueElapsedMsList = (existing?.awakeRescueElapsedMsList ?: emptyList()) + rescueElapsedMs,
            closedAtEpochMs = existing?.closedAtEpochMs ?: (manifest.endedAtEpochMs ?: 0L),
          )
        writeManifestAtomic(
          dir,
          manifest.copy(
            hadUnrescuedExpiry = false,
            appliedExtraRewindMinutes = 0,
            outcomeLabel = updatedLabel,
          ),
        )
        true
      }

    fun pruneToBudget(maxStorageMb: Int) {
      synchronized(lock) {
        pruneToBudgetLocked(maxStorageMb)
      }
    }

    fun loadReplayableSessions(maxSessions: Int = DEFAULT_REPLAY_MAX_SESSIONS): List<ReplayableSessionRecord> =
      synchronized(lock) {
        if (maxSessions <= 0) return emptyList()
        listSessionsNewestFirst()
          .take(maxSessions)
          .map { (dir, manifest) ->
            ReplayableSessionRecord(
              manifest = manifest,
              frames1Hz = SmartSleepBinaryCodec.readFrames1Hz(File(dir, FRAMES_1HZ_FILE_NAME)),
              bursts20Hz = SmartSleepBinaryCodec.readBurstWindows(File(dir, BURSTS_20HZ_FILE_NAME)),
              events = readEvents(File(dir, EVENTS_JSONL_FILE_NAME)),
            )
          }
      }

    fun getStorageStats(
      maxStorageMb: Int,
      lastOptimizedAtEpochMs: Long? = null,
      lastReplayLoss: Float? = null,
    ): TelemetryStorageStats =
      synchronized(lock) {
        val budgetBytes = resolveBudgetBytes(maxStorageMb)
        val sessions = listSessionsNewestFirst()
        var labeledCount = 0
        var totalImuSamples = 0L
        var usedBytes = 0L

        sessions.forEach { (dir, manifest) ->
          val outcome = manifest.outcomeLabel?.outcomeType
          if (outcome != null && outcome != SmartSleepOutcomeType.UNLABELED) {
            labeledCount += 1
          }
          val imuFile = File(dir, IMU_20HZ_FILE_NAME)
          if (imuFile.exists()) {
            totalImuSamples += SmartSleepBinaryCodec.countImu20HzSamples(imuFile)
          }
          usedBytes += computeDirectoryBytes(dir)
        }

        TelemetryStorageStats(
          sessionCount = sessions.size,
          labeledSessionCount = labeledCount,
          rawWaveformHours = totalImuSamples / SAMPLES_PER_HOUR_20HZ,
          usedBytes = usedBytes,
          budgetBytes = budgetBytes,
          lastOptimizedAtEpochMs = lastOptimizedAtEpochMs,
          lastReplayLoss = lastReplayLoss,
        )
      }

    fun listTelemetryFiles(): List<Pair<String, Long>> = synchronized(lock) { listTelemetryFilesLocked() }

    private fun listTelemetryFilesLocked(): List<Pair<String, Long>> {
      val sessionFolders =
        sessionsDir
          .listFiles()
          ?.filter { it.isDirectory }
          ?.sortedBy { it.name }
          ?: emptyList()

      return sessionFolders.flatMap { sessionDir ->
        sessionDir
          .listFiles()
          ?.filter { file ->
            file.isFile && file.name != LOCAL_SALT_FILE_NAME && !file.name.endsWith(".tmp")
          }?.sortedBy { it.name }
          ?.map { file -> "$SESSIONS_DIR_NAME/${sessionDir.name}/${file.name}" to file.length() }
          ?: emptyList()
      }
    }

    /** Resolves a path returned by [listTelemetryFiles], refusing anything outside the sessions dir. */
    @VisibleForTesting
    fun telemetryFile(relativePath: String): File? = synchronized(lock) { telemetryFileLocked(relativePath) }

    private fun telemetryFileLocked(relativePath: String): File? {
      val sessionsRoot = runCatching { sessionsDir.canonicalFile }.getOrNull() ?: return null
      val file = runCatching { File(rootDir, relativePath).canonicalFile }.getOrNull() ?: return null
      return file.takeIf { it.isFile && it.path.startsWith(sessionsRoot.path + File.separator) }
    }

    /**
     * Selects from a fresh listing and copies the selected files into [targetDir] while the store
     * lock is held, so a bundle never zips a file the recorder is still appending to or pruning.
     * [selector] runs under that lock and must be pure and fast - it must never wait on another
     * thread that could need the store. A file that disappears or cannot be copied is skipped.
     * The copy holds the lock for at most the bundle cap (48 MB), trading a possible dropped
     * telemetry frame on a slow device for a consistent bundle.
     */
    fun snapshotTelemetryFiles(
      targetDir: File,
      selector: (List<Pair<String, Long>>) -> List<String>,
    ): List<Pair<String, File>> =
      synchronized(lock) {
        val available = listTelemetryFilesLocked()
        val known = available.mapTo(HashSet()) { it.first }
        selector(available).mapNotNull { path ->
          if (path !in known) return@mapNotNull null
          val source = telemetryFileLocked(path) ?: return@mapNotNull null
          val target = File(targetDir, path).canonicalFile
          if (!target.path.startsWith(targetDir.canonicalFile.path + File.separator)) return@mapNotNull null
          runCatching {
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = true)
            path to target
          }.onFailure {
            target.delete()
          }.getOrNull()
        }
      }

    fun exportDatasetZip(
      targetZipFile: File,
      settings: SleepTimerSettings,
      learnedState: SmartSleepLearnedState,
    ): File? =
      synchronized(lock) {
        runCatching {
          targetZipFile.parentFile?.mkdirs()
          if (targetZipFile.exists()) {
            targetZipFile.delete()
          }

          val sanitizedLearnedState =
            learnedState.clamped().let { clean ->
              clean.lastUnrescuedExpiry?.let { expiry ->
                clean.copy(lastUnrescuedExpiry = expiry.copy(bookId = hashBookId(expiry.bookId)))
              } ?: clean
            }

          ZipFile(targetZipFile).use { zip ->
            addJsonEntry(zip, "settings_snapshot.json", settingsAdapter.toJson(settings.clamped()))
            addJsonEntry(zip, "learned_state.json", learnedStateAdapter.toJson(sanitizedLearnedState))
            addJsonEntry(zip, "schema_readme.json", SCHEMA_README_JSON)

            val sessionFolders =
              sessionsDir
                .listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { it.name }
                ?: emptyList()

            sessionFolders.forEach { sessionDir ->
              sessionDir
                .listFiles()
                ?.filter { file ->
                  file.isFile && file.name != LOCAL_SALT_FILE_NAME && !file.name.endsWith(".tmp")
                }?.sortedBy { it.name }
                ?.forEach { file ->
                  val params =
                    ZipParameters().apply {
                      fileNameInZip = "$SESSIONS_DIR_NAME/${sessionDir.name}/${file.name}"
                      compressionMethod =
                        if (file.name.endsWith(".bin")) {
                          CompressionMethod.STORE
                        } else {
                          CompressionMethod.DEFLATE
                        }
                      compressionLevel = CompressionLevel.NORMAL
                    }
                  zip.addFile(file, params)
                }
            }
          }

          lastExportedZipFile = targetZipFile
          targetZipFile
        }.getOrElse {
          targetZipFile.delete()
          if (lastExportedZipFile == targetZipFile) {
            lastExportedZipFile = null
          }
          null
        }
      }

    fun wipeAll() {
      synchronized(lock) {
        sessionDirs.clear()
        openSessionDirs.clear()
        bytesWrittenSinceLastPrune = 0L
        lastExportedZipFile?.delete()
        lastExportedZipFile = null
        saltFile.delete()
        cachedSalt = null
        val currentSessions = sessionsDir
        if (!currentSessions.exists()) return
        val stagingDelete = File(rootDir, ".sessions_wipe_${System.nanoTime()}")
        val target = if (currentSessions.renameTo(stagingDelete)) stagingDelete else currentSessions
        target.deleteRecursively()
      }
    }

    private fun recordBytesWrittenAndMaybePruneLocked(
      bytesWritten: Long,
      maxStorageMb: Int,
      protectedImuDir: File? = null,
    ) {
      if (bytesWritten <= 0L) return
      bytesWrittenSinceLastPrune += bytesWritten
      if (bytesWrittenSinceLastPrune >= PRUNE_WRITE_THRESHOLD_BYTES) {
        pruneToBudgetLocked(maxStorageMb, protectedImuDir = protectedImuDir)
      }
    }

    private fun sanitizePlaybackSpeed(speed: Float?): Double =
      speed?.takeIf { it.isFinite() && it >= MIN_VALID_PLAYBACK_SPEED }?.toDouble() ?: DEFAULT_PLAYBACK_SPEED

    private fun mediaSeekSecondsToWallClockMs(
      frames: List<TelemetryFrame1Hz>,
      sessionDurationMs: Long,
      netSeekSeconds: Double,
    ): Long {
      if (!netSeekSeconds.isFinite() || netSeekSeconds == 0.0) return 0L
      if (netSeekSeconds > 0.0) {
        val trailingSpeed = sanitizePlaybackSpeed(frames.lastOrNull()?.playbackSpeed)
        return ((netSeekSeconds / trailingSpeed) * 1000.0).roundToLong()
      }
      return -rewindMediaSecondsToWallClockMs(frames, sessionDurationMs, abs(netSeekSeconds))
    }

    private fun rewindMediaSecondsToWallClockMs(
      frames: List<TelemetryFrame1Hz>,
      sessionDurationMs: Long,
      mediaSecondsToWalk: Double,
    ): Long {
      if (mediaSecondsToWalk <= 0.0) return 0L
      if (frames.isEmpty()) {
        return (mediaSecondsToWalk * 1000.0).roundToLong()
      }
      var remainingMediaSec = mediaSecondsToWalk
      var wallMs = 0.0

      val lastFrame = frames.last()
      val trailingGapMs = (sessionDurationMs - lastFrame.elapsedMs).coerceAtLeast(0L)
      if (trailingGapMs > 0L) {
        val trailingSpeed = sanitizePlaybackSpeed(lastFrame.playbackSpeed)
        val trailingMediaSec = (trailingGapMs / 1000.0) * trailingSpeed
        if (trailingMediaSec >= remainingMediaSec) {
          return ((remainingMediaSec / trailingSpeed) * 1000.0).roundToLong()
        }
        wallMs += trailingGapMs.toDouble()
        remainingMediaSec -= trailingMediaSec
      }

      for (i in frames.lastIndex downTo 1) {
        val dtMs = (frames[i].elapsedMs - frames[i - 1].elapsedMs).coerceAtLeast(0L)
        if (dtMs == 0L) continue
        val speed = sanitizePlaybackSpeed(frames[i - 1].playbackSpeed)
        val segmentMediaSec = (dtMs / 1000.0) * speed
        if (segmentMediaSec >= remainingMediaSec) {
          wallMs += (remainingMediaSec / speed) * 1000.0
          remainingMediaSec = 0.0
          break
        }
        wallMs += dtMs.toDouble()
        remainingMediaSec -= segmentMediaSec
      }

      if (remainingMediaSec > 0.0) {
        val firstSpeed = sanitizePlaybackSpeed(frames.first().playbackSpeed)
        wallMs += (remainingMediaSec / firstSpeed) * 1000.0
      }

      return wallMs.roundToLong()
    }

    private fun ensureFreeDiskFloorLocked(maxStorageMb: Int): Boolean {
      if (freeBytesProvider() < MIN_FREE_DISK_BYTES) {
        pruneToBudgetLocked(maxStorageMb)
        if (freeBytesProvider() < MIN_FREE_DISK_BYTES) {
          return false
        }
      }
      return true
    }

    private fun pruneToBudgetLocked(
      maxStorageMb: Int,
      protectedImuDir: File? = null,
    ) {
      bytesWrittenSinceLastPrune = 0L
      val budgetBytes = resolveBudgetBytes(maxStorageMb)
      val tierABudgetBytes = (budgetBytes * TIER_A_BUDGET_PERCENT) / 100L
      val tierBBudgetBytes = budgetBytes - tierABudgetBytes

      val entries =
        listSessionDirsOldestFirst()
          .map { dir ->
            val imuFile = File(dir, IMU_20HZ_FILE_NAME)
            val tierB = if (imuFile.isFile) imuFile.length() else 0L
            val tierA = computeDirectoryBytes(dir) - tierB
            SessionDiskEntry(dir = dir, imuFile = imuFile, tierABytes = tierA, tierBBytes = tierB)
          }.toMutableList()

      var totalTierA = entries.sumOf { it.tierABytes }
      var totalTierB = entries.sumOf { it.tierBBytes }

      // Phase 1: Evict oldest Tier B (imu_20hz.bin) files FIRST before touching Tier A sessions
      for (entry in entries) {
        val hardPressure =
          totalTierA + totalTierB > budgetBytes ||
            freeBytesProvider() < MIN_FREE_DISK_BYTES
        val needsEviction = totalTierB > tierBBudgetBytes || hardPressure
        if (!needsEviction) break
        if (entry.dir == protectedImuDir && !hardPressure) continue
        if (entry.tierBBytes > 0L && entry.imuFile.exists()) {
          if (entry.imuFile.delete()) {
            totalTierB -= entry.tierBBytes
            entry.tierBBytes = 0L
          }
        }
      }

      // Phase 2: Enforce Tier A <= 30% budget, <= 730 sessions FIFO, and >= 1 GB free disk
      // (protecting ONLY live open sessions tracked by this store instance)
      var remainingCount = entries.size
      val iter = entries.iterator()
      while (iter.hasNext()) {
        val needsTierAEviction =
          remainingCount > MAX_TIER_A_SESSIONS ||
            totalTierA > tierABudgetBytes ||
            totalTierA + totalTierB > budgetBytes ||
            freeBytesProvider() < MIN_FREE_DISK_BYTES
        if (!needsTierAEviction) break

        val oldest = iter.next()
        if (oldest.dir in openSessionDirs.values) continue

        val manifest = readManifest(oldest.dir)
        oldest.dir.deleteRecursively()
        val manifestSessionId = manifest?.sessionId
        if (manifestSessionId != null) {
          sessionDirs.remove(manifestSessionId)
          openSessionDirs.remove(manifestSessionId)
        }
        sessionDirs.entries.removeIf { it.value == oldest.dir }
        openSessionDirs.entries.removeIf { it.value == oldest.dir }
        totalTierA -= oldest.tierABytes
        totalTierB -= oldest.tierBBytes
        remainingCount -= 1
      }
    }

    private fun loadOrCreateSalt(): ByteArray {
      cachedSalt?.let { return it }
      val file = saltFile
      if (file.isFile && file.length() == SALT_BYTES.toLong()) {
        val loaded = runCatching { file.readBytes() }.getOrNull()
        if (loaded != null && loaded.size == SALT_BYTES && loaded.any { it != 0.toByte() }) {
          cachedSalt = loaded
          return loaded
        }
      }
      val fresh = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
      rootDir.mkdirs()
      writeBytesAtomic(file, fresh)
      cachedSalt = fresh
      return fresh
    }

    private fun resolveSessionDir(sessionId: String): File? {
      if (sessionId.isEmpty()) return null
      sessionDirs[sessionId]?.takeIf { it.isDirectory }?.let { return it }
      val safeId = sanitizeSessionId(sessionId)
      val suffix = "_$safeId"
      val found =
        sessionsDir
          .listFiles()
          ?.filter { it.isDirectory && it.name.endsWith(suffix) }
          ?.sortedByDescending { parseDirStartEpoch(it) }
          ?.firstOrNull { dir -> readManifest(dir)?.sessionId == sessionId }
          ?: return null
      sessionDirs[sessionId] = found
      return found
    }

    private fun listSessionsNewestFirst(): List<Pair<File, RecordedSleepSessionManifest>> {
      val dirs = sessionsDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
      return dirs
        .mapNotNull { dir -> readManifest(dir)?.let { manifest -> dir to manifest } }
        .sortedWith(
          compareByDescending<Pair<File, RecordedSleepSessionManifest>> { it.second.startedAtEpochMs }
            .thenByDescending { it.first.name },
        )
    }

    private fun listSessionDirsOldestFirst(): List<File> {
      val dirs = sessionsDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
      return dirs.sortedWith(compareBy<File> { parseDirStartEpoch(it) }.thenBy { it.name })
    }

    private fun parseDirStartEpoch(dir: File): Long {
      val prefix = dir.name.substringBefore('_', "")
      return prefix.toLongOrNull() ?: readManifest(dir)?.startedAtEpochMs ?: dir.lastModified()
    }

    private fun readManifest(dir: File): RecordedSleepSessionManifest? {
      val file = File(dir, MANIFEST_FILE_NAME)
      if (!file.isFile) return null
      return runCatching { manifestAdapter.fromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeManifestAtomic(
      dir: File,
      manifest: RecordedSleepSessionManifest,
    ) {
      val json = manifestAdapter.toJson(manifest)
      writeBytesAtomic(File(dir, MANIFEST_FILE_NAME), json.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomic(
      target: File,
      bytes: ByteArray,
    ) {
      target.parentFile?.mkdirs()
      val tmp = File(target.parentFile, "${target.name}.tmp")
      FileOutputStream(tmp).use { fos ->
        fos.write(bytes)
        fos.flush()
      }
      if (!tmp.renameTo(target)) {
        target.writeBytes(bytes)
        tmp.delete()
      }
    }

    private fun readEvents(file: File): List<TelemetryDiscreteEvent> {
      if (!file.isFile) return emptyList()
      return runCatching {
        file.useLines(Charsets.UTF_8) { lines ->
          lines
            .filter { it.isNotBlank() }
            .mapNotNull { line -> runCatching { eventAdapter.fromJson(line) }.getOrNull() }
            .toList()
        }
      }.getOrDefault(emptyList())
    }

    private fun addJsonEntry(
      zip: ZipFile,
      fileName: String,
      jsonContent: String,
    ) {
      val params =
        ZipParameters().apply {
          fileNameInZip = fileName
          compressionMethod = CompressionMethod.DEFLATE
          compressionLevel = CompressionLevel.NORMAL
        }
      ByteArrayInputStream(jsonContent.toByteArray(Charsets.UTF_8)).use { stream ->
        zip.addStream(stream, params)
      }
    }

    private fun computeDirectoryBytes(dir: File): Long =
      dir
        .listFiles()
        ?.filter { it.isFile }
        ?.sumOf { it.length() }
        ?: 0L

    private fun resolveBudgetBytes(maxStorageMb: Int): Long =
      maxStorageMb
        .coerceIn(
          SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB,
          SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB,
        ).toLong() * 1024L * 1024L

    private fun sanitizeSessionId(sessionId: String): String = sessionId.replace('/', '_').replace('\\', '_').replace("..", "_")

    private class SessionDiskEntry(
      val dir: File,
      val imuFile: File,
      val tierABytes: Long,
      var tierBBytes: Long,
    )

    companion object {
      const val MIN_FREE_DISK_BYTES = 1L * 1024L * 1024L * 1024L
      const val PRUNE_WRITE_THRESHOLD_BYTES = 512L * 1024L
      const val MAX_TIER_A_SESSIONS = 730
      const val TIER_A_BUDGET_PERCENT = 30L
      const val DEFAULT_REPLAY_MAX_SESSIONS = 90

      private const val MIN_VALID_PLAYBACK_SPEED = 0.1f
      private const val DEFAULT_PLAYBACK_SPEED = 1.0

      private const val SESSIONS_DIR_NAME = "sessions"
      private const val LOCAL_SALT_FILE_NAME = ".local_salt"
      private const val MANIFEST_FILE_NAME = "manifest.json"
      private const val FRAMES_1HZ_FILE_NAME = "frames_1hz.bin"
      private const val EVENTS_JSONL_FILE_NAME = "events.jsonl"
      private const val BURSTS_20HZ_FILE_NAME = "bursts_20hz.bin"
      private const val IMU_20HZ_FILE_NAME = "imu_20hz.bin"

      private const val SALT_BYTES = 16
      private const val BOOK_HASH_BYTES = 8
      private const val BOOK_HASH_HEX_LEN = 16
      private const val SAMPLES_PER_HOUR_20HZ = 20f * 3600f

      private const val MORNING_UNLOCK_MIN_DELAY_MS = 4L * 3_600_000L
      private const val OUTCOME_WINDOW_MS = 18L * 3_600_000L
      private const val OVERRUN_SEEK_THRESHOLD_SEC = -30.0
      private const val OVER_REWIND_SEEK_THRESHOLD_SEC = 45.0

      private const val HEX_CHARS = "0123456789abcdef"

      private val SCHEMA_README_JSON =
        """
        {
          "schemaVersion": 1,
          "format": "LSTS chunk-framed CRC32 Deflate (big-endian)",
          "fileHeaderBytes": 9,
          "chunkEnvelopeBytes": 10,
          "streams": {
            "frames_1hz.bin": { "streamType": 1, "recordSizeBytes": 64 },
            "imu_20hz.bin": { "streamType": 2, "recordSizeBytes": 20 },
            "bursts_20hz.bin": { "streamType": 3, "burstHeaderBytes": 10, "sampleRecordSizeBytes": 20 }
          },
          "privacy": {
            "bookFingerprint": "Local salted SHA-256 truncated to 16 hex chars (.local_salt excluded from export)"
          }
        }
        """.trimIndent()
    }
  }
