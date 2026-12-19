package org.grakovne.lissen.playback.smart.telemetry

import net.lingala.zip4j.ZipFile
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random

class SmartSleepTelemetryStoreTest {
  @TempDir
  lateinit var tempDir: File

  @Test
  fun `hashBookId is deterministic 16 hex chars and zero plaintext bookId is written to disk`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val secretBookId = "secret-plaintext-book-id-987654"

    val hash1 = store.hashBookId(secretBookId)
    val hash2 = store.hashBookId(secretBookId)
    val otherHash = store.hashBookId("another-book")

    assertEquals(16, hash1.length)
    assertTrue(hash1.all { it in '0'..'9' || it in 'a'..'f' })
    assertEquals(hash1, hash2)
    assertNotEquals(hash1, otherHash)

    // Re-instantiating store reuses persisted .local_salt
    val reopened = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    assertEquals(hash1, reopened.hashBookId(secretBookId))

    val sessionId =
      store.openSession(
        sessionId = "sess-pii-check",
        startedAtEpochMs = 1_700_000_000_000L,
        bookId = secretBookId,
        smartTimerActive = true,
        activationSource = TimerActivationSource.SCHEDULED,
      )
    store.appendFrames1Hz(sessionId, listOf(sampleFrame(1000L)))
    store.appendEvent(sessionId, TelemetryDiscreteEvent(1000L, 1_700_000_001_000L, SmartSleepEventType.SESSION_START))
    store.closeSession(sessionId, 1_700_001_800_000L, SmartSleepSurface.NIGHTSTAND, 250)

    val allFiles = tempDir.walkTopDown().filter { it.isFile }.toList()
    assertTrue(allFiles.isNotEmpty())
    allFiles.forEach { file ->
      val content = file.readBytes().toString(Charsets.ISO_8859_1)
      assertFalse(content.contains(secretBookId), "Plaintext bookId leaked into ${file.relativeTo(tempDir)}")
    }
  }

  @Test
  fun `open append close and loadReplayableSessions round-trip full session and stats`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L
    val endMs = startMs + 1_800_000L
    val sessionId =
      store.openSession(
        sessionId = "sess-1",
        startedAtEpochMs = startMs,
        bookId = "book-alpha",
        smartTimerActive = true,
        activationSource = TimerActivationSource.MANUAL,
      )

    val frames = listOf(sampleFrame(0L), sampleFrame(1000L), sampleFrame(2000L))
    val burst =
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.MATTRESS_TOSS_RESET,
        startElapsedMs = 1000L,
        samples = List(20) { ImuSample20Hz(50, 10, -10, 5, 1, 2, 3, -9810, 0) },
      )
    val event = TelemetryDiscreteEvent(1000L, startMs + 1000L, SmartSleepEventType.MATTRESS_TOSS_RESET, 0.4f, 120.5)
    val imuSamples = List(720) { ImuSample20Hz(50, (it % 50).toShort(), 0, 0, 0, 0, 0, -9810, 0) }

    store.appendFrames1Hz(sessionId, frames)
    store.appendBurst20Hz(sessionId, burst)
    store.appendEvent(sessionId, event)
    assertTrue(store.appendImu20Hz(sessionId, imuSamples, 250))
    store.closeSession(sessionId, endMs, SmartSleepSurface.MATTRESS, 250)

    val sessionDir = File(File(tempDir, "sessions"), "${startMs}_$sessionId")
    assertTrue(sessionDir.isDirectory)
    assertTrue(File(sessionDir, "manifest.json").exists())
    assertTrue(File(sessionDir, "frames_1hz.bin").exists())
    assertTrue(File(sessionDir, "bursts_20hz.bin").exists())
    assertTrue(File(sessionDir, "events.jsonl").exists())
    assertTrue(File(sessionDir, "imu_20hz.bin").exists())

    val records = store.loadReplayableSessions(maxSessions = 90)
    assertEquals(1, records.size)
    val record = records.single()
    assertEquals(sessionId, record.manifest.sessionId)
    assertEquals(store.hashBookId("book-alpha"), record.manifest.bookFingerprint)
    assertEquals(SmartSleepSurface.MATTRESS, record.manifest.finalSurface)
    assertEquals(endMs, record.manifest.endedAtEpochMs)
    assertEquals(frames, record.frames1Hz)
    assertEquals(listOf(burst), record.bursts20Hz)
    assertEquals(listOf(event), record.events)

    val stats = store.getStorageStats(maxStorageMb = 250, lastOptimizedAtEpochMs = endMs, lastReplayLoss = 0.12f)
    assertEquals(1, stats.sessionCount)
    assertEquals(0, stats.labeledSessionCount)
    assertEquals(720f / 72_000f, stats.rawWaveformHours, 1e-5f)
    assertTrue(stats.usedBytes > 0L)
    assertEquals(250L * 1024L * 1024L, stats.budgetBytes)
    assertEquals(endMs, stats.lastOptimizedAtEpochMs)
    assertEquals(0.12f, stats.lastReplayLoss)
  }

  @Test
  fun `two-tier 70-30 pruning evicts oldest imu_20hz bin while retaining Tier A files`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val rng = Random(42)

    // Create 6 sessions; each writes ~4 MB of incompressible 20 Hz IMU samples (~24 MB total > 17.5 MB Tier B cap for 25 MB budget)
    val sessionIds =
      (1..6).map { idx ->
        val startedMs = 1_700_000_000_000L + idx * 3_600_000L
        val sid = "sess-tier-$idx"
        store.openSession(sid, startedMs, "book-$idx", true, TimerActivationSource.SCHEDULED)
        store.appendFrames1Hz(sid, listOf(sampleFrame(0L), sampleFrame(1000L)))
        store.appendBurst20Hz(
          sid,
          ImuBurstWindow(
            triggerEvent = SmartSleepEventType.CANARY_FADE_START,
            startElapsedMs = 1000L,
            samples = List(10) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) },
          ),
        )
        store.appendEvent(sid, TelemetryDiscreteEvent(0L, startedMs, SmartSleepEventType.SESSION_START))

        // Write ~4 MB of random incompressible IMU data (200_000 samples * 20B ~= 4 MB)
        repeat(4) {
          val noisySamples =
            List(50_000) {
              ImuSample20Hz(
                dtMs = rng.nextInt(),
                axMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                ayMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                azMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                wxMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                wyMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                wzMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                gravZMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
                flags = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
              )
            }
          store.appendImu20Hz(sid, noisySamples, maxStorageMb = 1024)
        }
        store.closeSession(sid, startedMs + 1_800_000L, SmartSleepSurface.MATTRESS, maxStorageMb = 1024)
        sid to startedMs
      }

    store.pruneToBudget(maxStorageMb = 25)

    val sessionsDir = File(tempDir, "sessions")
    val oldestDir = File(sessionsDir, "${sessionIds.first().second}_${sessionIds.first().first}")
    val newestDir = File(sessionsDir, "${sessionIds.last().second}_${sessionIds.last().first}")

    // Oldest session lost Tier B imu_20hz.bin, but retained all Tier A files
    assertFalse(File(oldestDir, "imu_20hz.bin").exists())
    assertTrue(File(oldestDir, "manifest.json").exists())
    assertTrue(File(oldestDir, "frames_1hz.bin").exists())
    assertTrue(File(oldestDir, "bursts_20hz.bin").exists())
    assertTrue(File(oldestDir, "events.jsonl").exists())

    // Newest session retained Tier B imu_20hz.bin
    assertTrue(File(newestDir, "imu_20hz.bin").exists())

    // All 6 sessions remain replayable (Tier A untouched)
    assertEquals(6, store.loadReplayableSessions(maxSessions = 90).size)
    val stats = store.getStorageStats(maxStorageMb = 25, lastOptimizedAtEpochMs = null, lastReplayLoss = null)
    assertTrue(stats.usedBytes <= 25L * 1024L * 1024L)
  }

  @Test
  fun `Tier A FIFO pruning caps stored sessions at 730`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val baseEpoch = 1_700_000_000_000L
    val totalSessions = SmartSleepTelemetryStore.MAX_TIER_A_SESSIONS + 5

    for (i in 0 until totalSessions) {
      val startedMs = baseEpoch + i * 60_000L
      val sid = "s-$i"
      store.openSession(sid, startedMs, "book-$i", true, TimerActivationSource.SCHEDULED)
      store.closeSession(sid, startedMs + 30_000L, SmartSleepSurface.MATTRESS, maxStorageMb = 250)
    }

    store.pruneToBudget(maxStorageMb = 250)

    val stats = store.getStorageStats(maxStorageMb = 250, lastOptimizedAtEpochMs = null, lastReplayLoss = null)
    assertEquals(SmartSleepTelemetryStore.MAX_TIER_A_SESSIONS, stats.sessionCount)

    val sessionsDir = File(tempDir, "sessions")
    // Oldest 5 sessions evicted FIFO
    for (i in 0 until 5) {
      assertFalse(File(sessionsDir, "${baseEpoch + i * 60_000L}_s-$i").exists())
    }
    // Newest session retained
    val newestIdx = totalSessions - 1
    assertTrue(File(sessionsDir, "${baseEpoch + newestIdx * 60_000L}_s-$newestIdx").exists())
  }

  @Test
  fun `free disk floor below 1 GB fails closed on all Tier A and Tier B writers and resumes above 1 GB`() {
    var availableBytes = 512L * 1024L * 1024L // 512 MB (< 1 GB floor)
    val store = SmartSleepTelemetryStore(tempDir) { availableBytes }

    val startMs = 1_700_000_000_000L
    // openSession fails closed without creating files when < 1 GB
    val blockedSid = store.openSession("sess-blocked", startMs, "book-low-disk", true, TimerActivationSource.MANUAL)
    assertEquals("", blockedSid)
    assertFalse(File(tempDir, "sessions").exists())
    assertFalse(File(tempDir, ".local_salt").exists())

    // Raise free disk above 1 GB to open session, then drop back < 1 GB mid-session
    availableBytes = 2L * 1024L * 1024L * 1024L
    val sid = store.openSession("sess-low-disk", startMs, "book-low-disk", true, TimerActivationSource.MANUAL)
    assertEquals("sess-low-disk", sid)
    val dir = File(File(tempDir, "sessions"), "${startMs}_$sid")
    assertTrue(File(dir, "manifest.json").exists())

    availableBytes = 512L * 1024L * 1024L
    val burst =
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
        startElapsedMs = 1_000L,
        samples = List(10) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) },
      )
    val event = TelemetryDiscreteEvent(1_000L, startMs + 1_000L, SmartSleepEventType.SESSION_START)

    store.appendFrames1Hz(sid, listOf(sampleFrame(0L)))
    store.appendBurst20Hz(sid, burst)
    store.appendEvent(sid, event)
    val imuWritten = store.appendImu20Hz(sid, List(100) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) }, 250)

    assertFalse(imuWritten)
    assertFalse(File(dir, "frames_1hz.bin").exists())
    assertFalse(File(dir, "bursts_20hz.bin").exists())
    assertFalse(File(dir, "events.jsonl").exists())
    assertFalse(File(dir, "imu_20hz.bin").exists())

    // Once free disk rises above 1 GB, all Tier A and Tier B writers succeed
    availableBytes = 2L * 1024L * 1024L * 1024L
    store.appendFrames1Hz(sid, listOf(sampleFrame(0L)))
    store.appendBurst20Hz(sid, burst)
    store.appendEvent(sid, event)
    assertTrue(store.appendImu20Hz(sid, List(100) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) }, 250))

    assertTrue(File(dir, "frames_1hz.bin").exists())
    assertTrue(File(dir, "bursts_20hz.bin").exists())
    assertTrue(File(dir, "events.jsonl").exists())
    assertTrue(File(dir, "imu_20hz.bin").exists())
  }

  @Test
  fun `low disk openSession prunes closed sessions first and succeeds once above 1 GB`() {
    val sessionsDir = File(tempDir, "sessions")
    val oldStart = 1_700_000_000_000L
    val oldDir = File(sessionsDir, "${oldStart}_s-old-closed")
    var lowDiskArmed = false

    val store =
      SmartSleepTelemetryStore(tempDir) {
        if (lowDiskArmed && oldDir.exists()) 512L * 1024L * 1024L else 2L * 1024L * 1024L * 1024L
      }

    assertEquals("s-old-closed", store.openSession("s-old-closed", oldStart, "book-old", true, TimerActivationSource.SCHEDULED))
    store.appendFrames1Hz("s-old-closed", listOf(sampleFrame(0L)))
    store.closeSession("s-old-closed", oldStart + 600_000L, SmartSleepSurface.MATTRESS, 250)
    assertTrue(oldDir.exists())

    lowDiskArmed = true
    val newStart = oldStart + 3_600_000L
    val newSid = store.openSession("s-new", newStart, "book-new", true, TimerActivationSource.MANUAL)

    assertEquals("s-new", newSid)
    assertFalse(oldDir.exists())
    assertTrue(File(sessionsDir, "${newStart}_s-new").isDirectory)
  }

  @Test
  fun `pruneToBudget protects active open session directory while allowing Tier B stripping and closed eviction`() {
    var availableBytes = TEN_GB
    val store = SmartSleepTelemetryStore(tempDir) { availableBytes }
    val sessionsDir = File(tempDir, "sessions")

    // Open session has EARLIEST timestamp (so it is inspected first in Phase 1 and Phase 2)
    val openStart = 1_700_000_000_000L
    val openSid = store.openSession("s-open", openStart, "book-open", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz(openSid, listOf(sampleFrame(0L), sampleFrame(1_000L)))
    store.appendBurst20Hz(
      openSid,
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.CANARY_FADE_START,
        startElapsedMs = 1_000L,
        samples = List(10) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) },
      ),
    )
    store.appendEvent(openSid, TelemetryDiscreteEvent(0L, openStart, SmartSleepEventType.SESSION_START))
    assertTrue(store.appendImu20Hz(openSid, List(100) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) }, 250))

    // Closed session has LATER timestamp
    val closedStart = openStart + 3_600_000L
    val closedSid = store.openSession("s-closed", closedStart, "book-closed", true, TimerActivationSource.SCHEDULED)
    store.appendFrames1Hz(closedSid, listOf(sampleFrame(0L)))
    store.closeSession(closedSid, closedStart + 600_000L, SmartSleepSurface.NIGHTSTAND, 250)

    val openDir = File(sessionsDir, "${openStart}_$openSid")
    val closedDir = File(sessionsDir, "${closedStart}_$closedSid")
    assertTrue(File(openDir, "imu_20hz.bin").exists())
    assertTrue(closedDir.exists())

    // Drop free disk below 1 GB and prune mid-session
    availableBytes = 512L * 1024L * 1024L
    store.pruneToBudget(maxStorageMb = 25)

    // Closed session evicted; open session lost Tier B imu_20hz.bin but kept directory and all Tier A files
    assertFalse(closedDir.exists())
    assertFalse(File(openDir, "imu_20hz.bin").exists())
    assertTrue(openDir.isDirectory)
    assertTrue(File(openDir, "manifest.json").exists())
    assertTrue(File(openDir, "frames_1hz.bin").exists())
    assertTrue(File(openDir, "bursts_20hz.bin").exists())
    assertTrue(File(openDir, "events.jsonl").exists())

    // Fresh store instance (simulating process restart after crash/kill): orphaned endedAtEpochMs == null session IS evicted
    val reopenedStore = SmartSleepTelemetryStore(tempDir) { 512L * 1024L * 1024L }
    reopenedStore.pruneToBudget(maxStorageMb = 25)
    assertFalse(openDir.exists())
    assertFalse(File(openDir, "manifest.json").exists())
  }

  @Test
  fun `pruneToBudget Phase 2 evicts orphaned null-ended sessions under Tier A cap while protecting live open session`() {
    val sessionsDir = File(tempDir, "sessions")
    val baseEpoch = 1_700_000_000_000L

    // Previous process opened sessions and crashed before closeSession (endedAtEpochMs == null)
    val crashedStore = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val orphanDir = File(sessionsDir, "${baseEpoch}_s-orphan-0")
    for (i in 0 until SmartSleepTelemetryStore.MAX_TIER_A_SESSIONS) {
      val startedMs = baseEpoch + i * 60_000L
      val sid = if (i == 0) "s-orphan-0" else "s-hist-$i"
      crashedStore.openSession(sid, startedMs, "book-$i", true, TimerActivationSource.MANUAL)
      if (i > 0) {
        crashedStore.closeSession(sid, startedMs + 30_000L, SmartSleepSurface.NIGHTSTAND, maxStorageMb = 250)
      }
    }
    assertTrue(orphanDir.exists())

    // Fresh store instance opens a new live session (total = MAX_TIER_A_SESSIONS + 1)
    val liveStore = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val liveStart = baseEpoch + SmartSleepTelemetryStore.MAX_TIER_A_SESSIONS * 60_000L
    val liveSid = liveStore.openSession("s-live", liveStart, "book-live", true, TimerActivationSource.MANUAL)
    val liveDir = File(sessionsDir, "${liveStart}_$liveSid")

    liveStore.pruneToBudget(maxStorageMb = 250)

    assertFalse(orphanDir.exists(), "Orphaned endedAtEpochMs==null session from past process must be evicted")
    assertTrue(liveDir.isDirectory, "Live open session tracked by this store instance must stay protected")
    assertEquals(SmartSleepTelemetryStore.MAX_TIER_A_SESSIONS, liveStore.getStorageStats(250).sessionCount)
  }

  @Test
  fun `appendImu20Hz reclaims old Tier B when low disk triggers prune and succeeds once above 1 GB`() {
    val sessionsDir = File(tempDir, "sessions")
    val oldStart = 1_700_000_000_000L
    val oldImuFile = File(File(sessionsDir, "${oldStart}_s-old"), "imu_20hz.bin")

    // Dynamic free space: < 1 GB while old imu_20hz.bin exists, >= 1 GB once pruned
    val store =
      SmartSleepTelemetryStore(tempDir) {
        if (oldImuFile.exists()) 900L * 1024L * 1024L else 2L * 1024L * 1024L * 1024L
      }

    store.openSession("s-old", oldStart, "book-old", true, TimerActivationSource.SCHEDULED)
    val newStart = oldStart + 3_600_000L
    store.openSession("s-new", newStart, "book-new", true, TimerActivationSource.SCHEDULED)

    // Create old imu file so free space drops below 1 GB before appendImu20Hz
    SmartSleepBinaryCodec.appendImu20HzChunk(
      oldImuFile,
      List(100) { ImuSample20Hz(50, 1, 2, 3, 4, 5, 6, -9810, 0) },
    )
    assertTrue(oldImuFile.exists())

    val written = store.appendImu20Hz("s-new", List(50) { ImuSample20Hz(50, 9, 8, 7, 6, 5, 4, -9810, 0) }, 250)

    assertTrue(written)
    assertFalse(oldImuFile.exists())
    assertTrue(File(File(sessionsDir, "${newStart}_s-new"), "imu_20hz.bin").exists())
  }

  @Test
  fun `OutcomeLabeler classifies -480s overrun, +90s over-rewind, 0s exact hit, and ignores beyond 18h`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hourMs = 3_600_000L

    // 1. Overrun (-480s) -> OVERRUN_MORNING_REWIND with inferredTrueSleepElapsedMs
    val s1Start = 1_700_000_000_000L
    val s1End = s1Start + 1_800_000L // 30 min session
    store.openSession("s1", s1Start, "book-1", true, TimerActivationSource.SCHEDULED)
    assertTrue(store.markUnrescuedExpiry("s1", appliedExtraRewindMinutes = 0))
    store.closeSession("s1", s1End, SmartSleepSurface.MATTRESS, 250)
    assertTrue(
      store.recordPostResumeManualSeek(
        bookId = "book-1",
        resumeEpochMs = s1End + 8 * hourMs,
        netSeekSecondsWithin3Min = -480.0,
        alreadyRewoundSeconds = 60.0,
      ),
    )

    // 2. Over-rewind (+90s) -> OVER_REWIND_MORNING_SKIP
    val s2Start = s1End + 24 * hourMs
    val s2End = s2Start + 1_800_000L
    store.openSession("s2", s2Start, "book-2", true, TimerActivationSource.SCHEDULED)
    assertTrue(store.markUnrescuedExpiry("s2", appliedExtraRewindMinutes = 2))
    store.closeSession("s2", s2End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(
      store.recordPostResumeManualSeek(
        bookId = "book-2",
        resumeEpochMs = s2End + 7 * hourMs,
        netSeekSecondsWithin3Min = 90.0,
        alreadyRewoundSeconds = 120.0,
      ),
    )

    // 3. Exact hit (0s) -> EXACT_HIT
    val s3Start = s2End + 24 * hourMs
    val s3End = s3Start + 1_800_000L
    store.openSession("s3", s3Start, "book-3", true, TimerActivationSource.MANUAL)
    assertTrue(store.markUnrescuedExpiry("s3", appliedExtraRewindMinutes = 0))
    store.closeSession("s3", s3End, SmartSleepSurface.MATTRESS, 250)
    assertTrue(
      store.recordPostResumeManualSeek(
        bookId = "book-3",
        resumeEpochMs = s3End + 6 * hourMs,
        netSeekSecondsWithin3Min = 0.0,
        alreadyRewoundSeconds = 45.0,
      ),
    )

    // 4. Beyond 18h (19h) -> ignored
    val s4Start = s3End + 24 * hourMs
    val s4End = s4Start + 1_800_000L
    store.openSession("s4", s4Start, "book-4", true, TimerActivationSource.MANUAL)
    assertTrue(store.markUnrescuedExpiry("s4", appliedExtraRewindMinutes = 0))
    store.closeSession("s4", s4End, SmartSleepSurface.NIGHTSTAND, 250)
    assertFalse(
      store.recordPostResumeManualSeek(
        bookId = "book-4",
        resumeEpochMs = s4End + 19 * hourMs,
        netSeekSecondsWithin3Min = -480.0,
        alreadyRewoundSeconds = 45.0,
      ),
    )

    val byId = store.loadReplayableSessions(maxSessions = 90).associateBy { it.manifest.sessionId }

    val label1 = byId.getValue("s1").manifest.outcomeLabel
    assertNotNull(label1)
    assertEquals(SmartSleepOutcomeType.OVERRUN_MORNING_REWIND, label1!!.outcomeType)
    assertEquals(1_260_000L, label1.inferredTrueSleepElapsedMs)
    assertEquals(-480.0, label1.netMorningSeekSeconds)

    val label2 = byId.getValue("s2").manifest.outcomeLabel
    assertNotNull(label2)
    assertEquals(SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP, label2!!.outcomeType)
    assertEquals(90.0, label2.netMorningSeekSeconds)

    val label3 = byId.getValue("s3").manifest.outcomeLabel
    assertNotNull(label3)
    assertEquals(SmartSleepOutcomeType.EXACT_HIT, label3!!.outcomeType)
    assertEquals(0.0, label3.netMorningSeekSeconds)

    assertNull(byId.getValue("s4").manifest.outcomeLabel)

    val stats = store.getStorageStats(maxStorageMb = 250, lastOptimizedAtEpochMs = null, lastReplayLoss = null)
    assertEquals(4, stats.sessionCount)
    assertEquals(3, stats.labeledSessionCount)
  }

  @Test
  fun `OutcomeLabeler records morning unlock within 4-18h and awake rescues`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hourMs = 3_600_000L
    val startMs = 1_700_000_000_000L
    val endMs = startMs + 1_200_000L

    store.openSession("s-rescue", startMs, "book-r", true, TimerActivationSource.SCHEDULED)
    assertTrue(store.recordAwakeRescue("s-rescue", 300_000L))
    assertTrue(store.recordAwakeRescue("s-rescue", 650_000L))
    assertTrue(store.markUnrescuedExpiry("s-rescue", appliedExtraRewindMinutes = 0))
    store.closeSession("s-rescue", endMs, SmartSleepSurface.MATTRESS, 250)

    // Too early (2h) -> ignored
    assertFalse(store.recordMorningUnlock(endMs + 2 * hourMs))
    // Too late (19h) -> ignored
    assertFalse(store.recordMorningUnlock(endMs + 19 * hourMs))
    // Within 4..18h (7h) -> recorded
    val unlockMs = endMs + 7 * hourMs
    assertTrue(store.recordMorningUnlock(unlockMs))
    // Second morning unlock does not overwrite first morning unlock
    assertFalse(store.recordMorningUnlock(endMs + 8 * hourMs))

    val label =
      store
        .loadReplayableSessions()
        .single()
        .manifest.outcomeLabel
    assertNotNull(label)
    assertEquals(SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE, label!!.outcomeType)
    assertEquals(listOf(300_000L, 650_000L), label.awakeRescueElapsedMsList)
    assertEquals(unlockMs, label.morningUnlockEpochMs)

    // Subsequent morning resume seek transitions CENSORED_AWAKE_RESCUE -> OVERRUN_MORNING_REWIND preserving rescues & unlock
    assertTrue(store.recordPostResumeManualSeek("book-r", endMs + 8 * hourMs, -120.0, 30.0))
    // Repeat resume seek does not overwrite first morning seek label
    assertFalse(store.recordPostResumeManualSeek("book-r", endMs + 9 * hourMs, 0.0, 30.0))

    val updated =
      store
        .loadReplayableSessions()
        .single()
        .manifest.outcomeLabel!!
    assertEquals(SmartSleepOutcomeType.OVERRUN_MORNING_REWIND, updated.outcomeType)
    assertEquals(listOf(300_000L, 650_000L), updated.awakeRescueElapsedMsList)
    assertEquals(unlockMs, updated.morningUnlockEpochMs)
    assertEquals(-120.0, updated.netMorningSeekSeconds)
  }

  @Test
  fun `exportDatasetZip packages sessions and snapshots without local_salt or plaintext bookId`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val secretBook = "ultra-secret-book-identifier"
    val startMs = 1_700_000_000_000L
    store.openSession("s-export", startMs, secretBook, true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-export", listOf(sampleFrame(0L), sampleFrame(1000L)))
    store.appendEvent("s-export", TelemetryDiscreteEvent(0L, startMs, SmartSleepEventType.SESSION_START))
    store.closeSession("s-export", startMs + 600_000L, SmartSleepSurface.NIGHTSTAND, 250)

    val targetZip = File(tempDir, "exports/telemetry_export.zip")
    val learnedState =
      SmartSleepLearnedState(
        nightstandBaseMinutes = 18,
        trainedSessionsCount = 5,
        lastUnrescuedExpiry =
          LastUnrescuedExpiry(
            bookId = secretBook,
            expiryEpochMs = startMs + 600_000L,
            rewoundToBookSeconds = 420.0,
            appliedExtraRewindMinutes = 2,
          ),
      )

    val exported = store.exportDatasetZip(targetZip, SleepTimerSettings.Default, learnedState)
    assertNotNull(exported)
    assertTrue(exported!!.exists())
    assertTrue(exported.length() > 0L)

    ZipFile(exported).use { zip ->
      val names = zip.fileHeaders.map { it.fileName }.toSet()
      assertTrue("settings_snapshot.json" in names)
      assertTrue("learned_state.json" in names)
      assertTrue("schema_readme.json" in names)
      assertTrue(names.any { it.startsWith("sessions/${startMs}_s-export/") && it.endsWith("manifest.json") })
      assertTrue(names.any { it.startsWith("sessions/${startMs}_s-export/") && it.endsWith("frames_1hz.bin") })
      assertFalse(names.any { it.contains(".local_salt") })

      zip.fileHeaders.forEach { header ->
        val content = zip.getInputStream(header).use { it.readBytes() }.toString(Charsets.ISO_8859_1)
        assertFalse(content.contains(secretBook), "Plaintext bookId leaked into zip entry ${header.fileName}")
      }
    }
  }

  @Test
  fun `wipeAll removes all sessions, deletes exported zip, and rotates local_salt`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hashBefore = store.hashBookId("persistent-book")

    store.openSession("s-wipe-1", 1_700_000_000_000L, "persistent-book", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-wipe-1", listOf(sampleFrame(0L)))
    store.closeSession("s-wipe-1", 1_700_000_600_000L, SmartSleepSurface.MATTRESS, 250)

    val exportedZip = File(tempDir, "exports/cached_export.zip")
    val exported = store.exportDatasetZip(exportedZip, SleepTimerSettings.Default, SmartSleepLearnedState.Empty)
    assertNotNull(exported)
    assertTrue(exportedZip.exists())
    assertEquals(1, store.loadReplayableSessions().size)

    store.wipeAll()

    assertEquals(0, store.loadReplayableSessions().size)
    assertEquals(0, store.getStorageStats(250, null, null).sessionCount)
    assertFalse(exportedZip.exists())
    assertFalse(File(tempDir, ".local_salt").exists())

    val hashAfter = store.hashBookId("persistent-book")
    assertNotEquals(hashBefore, hashAfter)
    assertEquals(16L, File(tempDir, ".local_salt").length())

    // Calling wipeAll when no sessions directory exists still deletes exported zip and rotates salt
    val secondZip = File(tempDir, "exports/empty_sessions_export.zip")
    assertNotNull(store.exportDatasetZip(secondZip, SleepTimerSettings.Default, SmartSleepLearnedState.Empty))
    assertTrue(secondZip.exists())
    assertFalse(File(tempDir, "sessions").exists())

    store.wipeAll()

    assertFalse(secondZip.exists())
    assertFalse(File(tempDir, ".local_salt").exists())
    val hashAfterSecondWipe = store.hashBookId("persistent-book")
    assertNotEquals(hashAfter, hashAfterSecondWipe)
  }

  @Test
  fun `corrupt or truncated manifest json is skipped while valid sessions load cleanly`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L
    store.openSession("s-valid", startMs, "book-valid", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-valid", listOf(sampleFrame(0L)))
    store.closeSession("s-valid", startMs + 600_000L, SmartSleepSurface.MATTRESS, 250)

    val sessionsDir = File(tempDir, "sessions")
    val truncatedDir = File(sessionsDir, "${startMs + 1_000L}_s-truncated").apply { mkdirs() }
    File(truncatedDir, "manifest.json").writeText("{\"sessionId\":\"s-truncated\",\"schemaVersion\":1,")

    val garbageDir = File(sessionsDir, "${startMs + 2_000L}_s-garbage").apply { mkdirs() }
    File(garbageDir, "manifest.json").writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37))

    val sessions = store.loadReplayableSessions()
    assertEquals(1, sessions.size)
    assertEquals("s-valid", sessions.single().manifest.sessionId)

    val stats = store.getStorageStats(maxStorageMb = 250)
    assertEquals(1, stats.sessionCount)
  }

  @Test
  fun `malformed trailing events jsonl line is skipped while prior valid events are preserved`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L
    val sid = store.openSession("s-events", startMs, "book-events", true, TimerActivationSource.MANUAL)
    val event1 = TelemetryDiscreteEvent(1_000L, startMs + 1_000L, SmartSleepEventType.SESSION_START)
    val event2 = TelemetryDiscreteEvent(2_000L, startMs + 2_000L, SmartSleepEventType.SHAKE_RESCUE, 6.5f, 90.0)
    store.appendEvent(sid, event1)
    store.appendEvent(sid, event2)
    store.closeSession(sid, startMs + 600_000L, SmartSleepSurface.MATTRESS, 250)

    val eventsFile = File(File(File(tempDir, "sessions"), "${startMs}_$sid"), "events.jsonl")
    eventsFile.appendText("{\"elapsedMs\":3000,\"type\":\"CANARY_FADE")

    val loaded = store.loadReplayableSessions().single()
    assertEquals(listOf(event1, event2), loaded.events)
  }

  @Test
  fun `truncated oversized or all-zero local_salt is regenerated to 16 bytes`() {
    val saltFile = File(tempDir, ".local_salt")

    // Truncated 4-byte salt
    saltFile.writeBytes(byteArrayOf(1, 2, 3, 4))
    val storeAfterTrunc = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hash1 = storeAfterTrunc.hashBookId("book-salt")
    assertEquals(16, hash1.length)
    assertEquals(16L, saltFile.length())
    assertEquals(hash1, SmartSleepTelemetryStore(tempDir) { TEN_GB }.hashBookId("book-salt"))

    // Oversized 32-byte salt
    saltFile.writeBytes(ByteArray(32) { (it + 1).toByte() })
    val storeAfterOversized = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hash2 = storeAfterOversized.hashBookId("book-salt")
    assertEquals(16, hash2.length)
    assertEquals(16L, saltFile.length())
    assertNotEquals(hash1, hash2)

    // Corrupt all-zero 16-byte salt
    saltFile.writeBytes(ByteArray(16))
    val storeAfterZero = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hash3 = storeAfterZero.hashBookId("book-salt")
    assertEquals(16, hash3.length)
    assertEquals(16L, saltFile.length())
    assertTrue(saltFile.readBytes().any { it != 0.toByte() })
    assertNotEquals(hash2, hash3)
  }

  @Test
  fun `exportDatasetZip excludes tmp files inside session directories`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L
    val sid = store.openSession("s-tmp-filter", startMs, "book-tmp", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz(sid, listOf(sampleFrame(0L)))
    store.appendEvent(sid, TelemetryDiscreteEvent(0L, startMs, SmartSleepEventType.SESSION_START))
    store.closeSession(sid, startMs + 600_000L, SmartSleepSurface.NIGHTSTAND, 250)

    val sessionDir = File(File(tempDir, "sessions"), "${startMs}_$sid")
    File(sessionDir, "manifest.json.tmp").writeText("{\"partial\":true")
    File(sessionDir, "frames_1hz.bin.tmp").writeBytes(byteArrayOf(1, 2, 3))

    val targetZip = File(tempDir, "exports/tmp_filter.zip")
    val exported = store.exportDatasetZip(targetZip, SleepTimerSettings.Default, SmartSleepLearnedState.Empty)
    assertNotNull(exported)

    ZipFile(exported!!).use { zip ->
      val names = zip.fileHeaders.map { it.fileName }.toSet()
      assertFalse(names.any { it.endsWith(".tmp") }, "Unexpected .tmp entries in export: $names")
      assertTrue(names.any { it.endsWith("manifest.json") })
      assertTrue(names.any { it.endsWith("frames_1hz.bin") })
      assertTrue(names.any { it.endsWith("events.jsonl") })
    }
  }

  @Test
  fun `snapshotTelemetryFiles copies the selection and never leaves the store`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L
    val sid = store.openSession("s-snapshot", startMs, "book-snap", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz(sid, listOf(sampleFrame(0L)))
    store.closeSession(sid, startMs + 600_000L, SmartSleepSurface.NIGHTSTAND, 250)
    val sessionDir = File(File(tempDir, "sessions"), "${startMs}_$sid")
    File(sessionDir, "manifest.json.tmp").writeText("{}")
    File(tempDir, "outside.txt").writeText("secret")

    val seen = mutableListOf<List<Pair<String, Long>>>()
    val target = File(tempDir, "snapshot")
    val copied =
      store.snapshotTelemetryFiles(target) { files ->
        seen += files
        files.map { it.first } + listOf("../../outside.txt", "sessions/${startMs}_$sid/../../../outside.txt")
      }

    assertEquals(1, seen.size)
    assertTrue(seen.single().none { it.first.contains("local_salt") || it.first.endsWith(".tmp") })
    assertEquals(seen.single().map { it.first }, copied.map { it.first })
    assertTrue(copied.isNotEmpty())
    copied.forEach { (_, file) ->
      assertTrue(file.isFile)
      assertTrue(file.canonicalPath.startsWith(target.canonicalPath + File.separator))
    }
  }

  @Test
  fun `telemetryFile refuses paths outside the sessions directory`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    File(tempDir, "outside.txt").writeText("secret")

    assertNull(store.telemetryFile("../outside.txt"))
    assertNull(store.telemetryFile("sessions/../outside.txt"))
    assertNull(store.telemetryFile("outside.txt"))
  }

  @Test
  fun `updateSessionActivation persists mid-session arming and preserves first-arming elapsed ms`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val startMs = 1_700_000_000_000L

    // Unarmed session starts with smartTimerActive=false and smartTimerActivatedElapsedMs=null
    val sid = store.openSession("s-mid-arm", startMs, "book-arm", smartTimerActive = false, activationSource = null)
    val initialManifest = store.loadReplayableSessions().single().manifest
    assertFalse(initialManifest.smartTimerActive)
    assertNull(initialManifest.activationSource)
    assertNull(initialManifest.smartTimerActivatedElapsedMs)

    // Mid-session arming at 10 minutes
    assertTrue(
      store.updateSessionActivation(
        sessionId = sid,
        smartTimerActive = true,
        activationSource = TimerActivationSource.SCHEDULED,
        activatedElapsedMs = 600_000L,
      ),
    )

    // Subsequent update with later elapsedMs or deactivation MUST preserve first-arming timestamp and source
    assertFalse(
      store.updateSessionActivation(
        sessionId = sid,
        smartTimerActive = true,
        activationSource = TimerActivationSource.MANUAL,
        activatedElapsedMs = 900_000L,
      ),
    )
    assertFalse(
      store.updateSessionActivation(
        sessionId = sid,
        smartTimerActive = false,
        activationSource = null,
        activatedElapsedMs = null,
      ),
    )

    val updatedManifest = store.loadReplayableSessions().single().manifest
    assertTrue(updatedManifest.smartTimerActive)
    assertEquals(TimerActivationSource.SCHEDULED, updatedManifest.activationSource)
    assertEquals(600_000L, updatedManifest.smartTimerActivatedElapsedMs)

    // Session opened with smartTimerActive=true records smartTimerActivatedElapsedMs=0L
    val armedSid =
      store.openSession(
        "s-pre-arm",
        startMs + 10_000L,
        "book-arm2",
        smartTimerActive = true,
        activationSource = TimerActivationSource.MANUAL,
      )
    val armedManifest = store.loadReplayableSessions().first { it.manifest.sessionId == armedSid }.manifest
    assertTrue(armedManifest.smartTimerActive)
    assertEquals(TimerActivationSource.MANUAL, armedManifest.activationSource)
    assertEquals(0L, armedManifest.smartTimerActivatedElapsedMs)
  }

  @Test
  fun `ordinary unarmed daytime pauses never receive sleep labels and awake rescue clears unrescued expiry`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hourMs = 3_600_000L
    val startMs = 1_700_000_000_000L
    val endMs = startMs + 1_200_000L

    // Ordinary unarmed daytime pause (no markUnrescuedExpiry)
    store.openSession("s-daytime-pause", startMs, "book-day", smartTimerActive = false, activationSource = null)
    store.closeSession("s-daytime-pause", endMs, SmartSleepSurface.UNKNOWN, 250)

    assertFalse(store.recordMorningUnlock(endMs + 6 * hourMs))
    assertFalse(store.recordPostResumeManualSeek("book-day", endMs + 2 * hourMs, 0.0, 0.0))
    val daytimeSession = store.loadReplayableSessions().single()
    assertNull(daytimeSession.manifest.outcomeLabel)

    // Session marked expired then rescued while awake -> hadUnrescuedExpiry cleared
    val s2Start = endMs + hourMs
    val s2End = s2Start + 1_200_000L
    store.openSession("s-rescued-after-mark", s2Start, "book-day", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
    assertTrue(store.markUnrescuedExpiry("s-rescued-after-mark", appliedExtraRewindMinutes = 3))
    val marked = store.loadReplayableSessions().first { it.manifest.sessionId == "s-rescued-after-mark" }.manifest
    assertTrue(marked.hadUnrescuedExpiry)
    assertEquals(3, marked.appliedExtraRewindMinutes)

    assertTrue(store.recordAwakeRescue("s-rescued-after-mark", 900_000L))
    store.closeSession("s-rescued-after-mark", s2End, SmartSleepSurface.MATTRESS, 250)

    val rescuedManifest = store.loadReplayableSessions().first { it.manifest.sessionId == "s-rescued-after-mark" }.manifest
    assertFalse(rescuedManifest.hadUnrescuedExpiry)
    assertEquals(0, rescuedManifest.appliedExtraRewindMinutes)
    assertFalse(store.recordMorningUnlock(s2End + 6 * hourMs))
    assertFalse(store.recordPostResumeManualSeek("book-day", s2End + 6 * hourMs, -180.0, 45.0))
  }

  @Test
  fun `recordPostResumeManualSeek converts media seek seconds to wall-clock ms across all branches using playbackSpeed history`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val hourMs = 3_600_000L

    // 1. Overrun at constant 2.0x: -480s media rewind = 240s wall-clock elapsed time
    val s1Start = 1_700_000_000_000L
    val s1End = s1Start + 1_800_000L // 1800s
    store.openSession("s-2x-overrun", s1Start, "book-2x-1", true, TimerActivationSource.SCHEDULED)
    store.appendFrames1Hz("s-2x-overrun", List(1_800) { sec -> sampleFrame(sec * 1_000L, playbackSpeed = 2.0f) })
    store.markUnrescuedExpiry("s-2x-overrun", appliedExtraRewindMinutes = 0)
    store.closeSession("s-2x-overrun", s1End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-2x-1", s1End + 6 * hourMs, -480.0, 60.0))

    // 2. Variable speed (0..599s at 1.0x, 600..899s at 2.0x): -800s media rewind = 300s @ 2x (600s media) + 200s @ 1x (200s media) = 500s wall
    val s2Start = s1End + 24 * hourMs
    val s2End = s2Start + 900_000L // 900s
    store.openSession("s-var-speed", s2Start, "book-var", true, TimerActivationSource.MANUAL)
    val varFrames =
      List(900) { sec ->
        sampleFrame(sec * 1_000L, playbackSpeed = if (sec < 600) 1.0f else 2.0f)
      }
    store.appendFrames1Hz("s-var-speed", varFrames)
    store.markUnrescuedExpiry("s-var-speed", appliedExtraRewindMinutes = 0)
    store.closeSession("s-var-speed", s2End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-var", s2End + 6 * hourMs, -800.0, 0.0))

    // 3. Forward skip (+90s media at 2.0x = +45s wall) -> OVER_REWIND_MORNING_SKIP: netRewind = 120 - 45 = 75s
    val s3Start = s2End + 24 * hourMs
    val s3End = s3Start + 1_800_000L
    store.openSession("s-2x-skip", s3Start, "book-2x-3", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-2x-skip", List(1_800) { sec -> sampleFrame(sec * 1_000L, playbackSpeed = 2.0f) })
    store.markUnrescuedExpiry("s-2x-skip", appliedExtraRewindMinutes = 2)
    store.closeSession("s-2x-skip", s3End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-2x-3", s3End + 6 * hourMs, 90.0, 120.0))

    // 4. EXACT_HIT with small -20s media seek at 2.0x = -10s wall -> netRewind = 45 + 10 = 55s
    val s4Start = s3End + 24 * hourMs
    val s4End = s4Start + 1_800_000L
    store.openSession("s-2x-exact-neg", s4Start, "book-2x-4", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-2x-exact-neg", List(1_800) { sec -> sampleFrame(sec * 1_000L, playbackSpeed = 2.0f) })
    store.markUnrescuedExpiry("s-2x-exact-neg", appliedExtraRewindMinutes = 0)
    store.closeSession("s-2x-exact-neg", s4End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-2x-4", s4End + 6 * hourMs, -20.0, 45.0))

    // 5. EXACT_HIT with small +30s media skip at 2.0x = +15s wall -> netRewind = 45 - 15 = 30s
    val s5Start = s4End + 24 * hourMs
    val s5End = s5Start + 1_800_000L
    store.openSession("s-2x-exact-pos", s5Start, "book-2x-5", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-2x-exact-pos", List(1_800) { sec -> sampleFrame(sec * 1_000L, playbackSpeed = 2.0f) })
    store.markUnrescuedExpiry("s-2x-exact-pos", appliedExtraRewindMinutes = 0)
    store.closeSession("s-2x-exact-pos", s5End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-2x-5", s5End + 6 * hourMs, 30.0, 45.0))

    // 6. Invalid zero playbackSpeed falls back safely to 1.0x (-120s media = 120s wall)
    val s6Start = s5End + 24 * hourMs
    val s6End = s6Start + 1_800_000L
    store.openSession("s-zero-speed", s6Start, "book-zero", true, TimerActivationSource.MANUAL)
    store.appendFrames1Hz("s-zero-speed", List(10) { sec -> sampleFrame(sec * 1_000L, playbackSpeed = 0.0f) })
    store.markUnrescuedExpiry("s-zero-speed", appliedExtraRewindMinutes = 0)
    store.closeSession("s-zero-speed", s6End, SmartSleepSurface.NIGHTSTAND, 250)
    assertTrue(store.recordPostResumeManualSeek("book-zero", s6End + 6 * hourMs, -120.0, 60.0))

    val byId = store.loadReplayableSessions().associateBy { it.manifest.sessionId }
    val overrunLabel = requireNotNull(byId.getValue("s-2x-overrun").manifest.outcomeLabel)
    val varLabel = requireNotNull(byId.getValue("s-var-speed").manifest.outcomeLabel)
    val skipLabel = requireNotNull(byId.getValue("s-2x-skip").manifest.outcomeLabel)
    val exactNegLabel = requireNotNull(byId.getValue("s-2x-exact-neg").manifest.outcomeLabel)
    val exactPosLabel = requireNotNull(byId.getValue("s-2x-exact-pos").manifest.outcomeLabel)
    val zeroSpeedLabel = requireNotNull(byId.getValue("s-zero-speed").manifest.outcomeLabel)
    // 1800s - (60s + 240s) = 1500s
    assertEquals(1_500_000L, overrunLabel.inferredTrueSleepElapsedMs)
    // 900s - 500s = 400s
    assertEquals(400_000L, varLabel.inferredTrueSleepElapsedMs)
    // 1800s - (120s - 45s) = 1725s
    assertEquals(1_725_000L, skipLabel.inferredTrueSleepElapsedMs)
    // 1800s - (45s + 10s) = 1745s
    assertEquals(SmartSleepOutcomeType.EXACT_HIT, exactNegLabel.outcomeType)
    assertEquals(1_745_000L, exactNegLabel.inferredTrueSleepElapsedMs)
    // 1800s - (45s - 15s) = 1770s
    assertEquals(SmartSleepOutcomeType.EXACT_HIT, exactPosLabel.outcomeType)
    assertEquals(1_770_000L, exactPosLabel.inferredTrueSleepElapsedMs)
    // 1800s - (60s + 120s) = 1620s
    assertEquals(1_620_000L, zeroSpeedLabel.inferredTrueSleepElapsedMs)
  }

  @Test
  fun `active appends enforce maxStorageMb every 512KB and cap active session imu_20hz at Tier B budget while keeping 1Hz`() {
    val store = SmartSleepTelemetryStore(tempDir) { TEN_GB }
    val rng = Random(123)
    val sessionsDir = File(tempDir, "sessions")

    fun noisyImuChunk(count: Int): List<ImuSample20Hz> =
      List(count) {
        ImuSample20Hz(
          dtMs = rng.nextInt(),
          axMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          ayMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          azMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          wxMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          wyMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          wzMradS = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          gravZMmS2 = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
          flags = rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort(),
        )
      }

    // 1. Seed 5 closed sessions with ~4 MB Tier B each (~20 MB total) under high budget
    val oldStart = 1_700_000_000_000L
    for (idx in 0 until 5) {
      val sStart = oldStart + idx * 3_600_000L
      val sid = "s-seed-$idx"
      store.openSession(sid, sStart, "book-$idx", true, TimerActivationSource.MANUAL, maxStorageMb = 1024)
      store.appendFrames1Hz(sid, listOf(sampleFrame(0L)), maxStorageMb = 1024)
      repeat(4) {
        assertTrue(store.appendImu20Hz(sid, noisyImuChunk(50_000), maxStorageMb = 1024))
      }
      store.closeSession(sid, sStart + 1_800_000L, SmartSleepSurface.MATTRESS, maxStorageMb = 1024)
    }

    val oldestImuFile = File(File(sessionsDir, "${oldStart}_s-seed-0"), "imu_20hz.bin")
    assertTrue(oldestImuFile.exists())

    // 2. Open an active session with tight maxStorageMb = 25 (Tier B = 17.5 MB) and write >= 512 KB WITHOUT closing
    val activeStart = oldStart + 10 * 3_600_000L
    val activeSid = store.openSession("s-active", activeStart, "book-active", true, TimerActivationSource.MANUAL, maxStorageMb = 25)
    assertTrue(store.appendImu20Hz(activeSid, noisyImuChunk(50_000), maxStorageMb = 25))

    // Periodic mid-session pruning evicted oldest closed session's imu_20hz.bin even with 10 GB free disk
    assertFalse(oldestImuFile.exists(), "Periodic >=512KB prune must evict oldest Tier B during active appends")

    // 3. Keep appending noisy IMU chunks to the SAME active session until its own imu_20hz.bin hits Tier B cap (17.5 MB)
    var capped = false
    repeat(25) {
      if (!store.appendImu20Hz(activeSid, noisyImuChunk(50_000), maxStorageMb = 25)) {
        capped = true
      }
    }
    assertTrue(capped, "Active session imu_20hz.bin must cap/skip once exceeding Tier B budget")

    // Lightweight Tier A 1 Hz frames MUST still succeed on the capped active session
    store.appendFrames1Hz(activeSid, listOf(sampleFrame(1_000L), sampleFrame(2_000L)), maxStorageMb = 25)
    val activeRecord = store.loadReplayableSessions().first { it.manifest.sessionId == activeSid }
    assertEquals(2, activeRecord.frames1Hz.size)
  }

  private fun sampleFrame(
    elapsedMs: Long,
    playbackSpeed: Float = 1.0f,
  ): TelemetryFrame1Hz =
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
      playbackSpeed = playbackSpeed,
      stepCountDelta = 0,
      readiness = 0.50f,
      phase = SmartSleepPhase.ARMED_MATTRESS,
      surface = SmartSleepSurface.MATTRESS,
    )

  companion object {
    private const val TEN_GB = 10L * 1024L * 1024L * 1024L
  }
}
