package org.grakovne.lissen.playback.smart

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class SmartSleepTelemetryRecorderTest {
  @TempDir
  lateinit var tempDir: File

  private val scheduler = TestCoroutineScheduler()
  private val testDispatcher = StandardTestDispatcher(scheduler)

  private val context = mockk<Context>(relaxed = true)
  private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val signalCollector = mockk<SmartSleepSignalCollector>(relaxed = true)
  private val replayOptimizer = mockk<SmartSleepReplayOptimizer>(relaxed = true)
  private val syncState = SyncStateStore()

  private val playerListeners = CopyOnWriteArrayList<Player.Listener>()
  private val signalListeners = CopyOnWriteArrayList<SmartSleepSignalCollector.SignalListener>()

  private lateinit var store: SmartSleepTelemetryStore
  private lateinit var recorder: SmartSleepTelemetryRecorder

  private var currentElapsedMs = 1_000L
  private var currentEpochMs = 1_765_600_000_000L
  private var currentSettings =
    SleepTimerSettings(
      localTelemetryEnabled = true,
      rawWaveformFlightRecorderEnabled = true,
      autoReplayOptimizationEnabled = true,
    )
  private var currentLearned = SmartSleepLearnedState.Empty
  private var isPowerSave = false
  private var batteryPct = 80
  private var chargingType = ChargingType.NONE

  private val mutableClock =
    object : Clock() {
      override fun getZone(): ZoneId = ZoneId.of("UTC")

      override fun withZone(zone: ZoneId): Clock = this

      override fun instant(): Instant = Instant.ofEpochMilli(currentEpochMs)
    }

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    store = SmartSleepTelemetryStore(tempDir) { 10L * 1024L * 1024L * 1024L }

    every { exoPlayer.addListener(any()) } answers { playerListeners.add(firstArg()) }
    every { exoPlayer.removeListener(any()) } answers { playerListeners.remove(firstArg()) }
    every { exoPlayer.playbackParameters } returns PlaybackParameters.DEFAULT
    every { exoPlayer.currentMediaItem } returns MediaItem.Builder().setMediaId("chapter:book-1:0").build()
    every { exoPlayer.isPlaying } returns true

    every { preferences.getSleepTimerSettings() } answers { currentSettings }
    every { preferences.getSmartSleepLearnedState() } answers { currentLearned }
    every { preferences.saveSmartSleepLearnedState(any()) } answers { currentLearned = firstArg() }
    every { preferences.updateSmartSleepLearnedState(any()) } answers {
      val transform = firstArg<(SmartSleepLearnedState) -> SmartSleepLearnedState>()
      currentLearned = transform(currentLearned).clamped()
      currentLearned
    }
    every { preferences.commitOptimizedLearnedState(any(), any(), any()) } answers {
      val optimized = secondArg<SmartSleepLearnedState>()
      currentLearned = optimized.copy(lastUnrescuedExpiry = currentLearned.lastUnrescuedExpiry).clamped()
      currentLearned
    }

    every { signalCollector.addListener(any()) } answers { signalListeners.add(firstArg()) }
    every { signalCollector.removeListener(any()) } answers { signalListeners.remove(firstArg()) }
    every { signalCollector.collectSignals(any(), any(), any(), any()) } answers {
      SmartSleepSignalCollector.CollectedSignals(
        snapshot =
          SmartSleepSignalSnapshot(
            elapsedRealtimeMs = firstArg(),
            localMinuteOfDay = 23 * 60,
            screenInteractive = false,
            linearAccelRms3s = 0.02f,
            linearAccelP9560s = 0.03f,
            linearAccelPeak = 0.05f,
            chargingType = chargingType,
          ),
        linearAccelRms1s = 0.02f,
        gyroRms1sRadS = 0.001f,
        gravityZ = 9.8f,
        batteryPercent = batteryPct,
        batteryTempDeciC = 290,
        deviceLocked = true,
        secondsSinceUnlock = 300,
        minutesToNextAlarm = 420,
        stepCountDelta = 0,
        isPowerSaveMode = isPowerSave,
      )
    }

    every { replayOptimizer.optimize(any(), any(), any(), any()) } answers {
      val state = secondArg<SmartSleepLearnedState>()
      ReplayOptimizationResult(
        updatedState = state.copy(trainedSessionsCount = state.trainedSessionsCount + 1, lastOptimizedAtEpochMs = currentEpochMs),
        initialLoss = 1.0f,
        finalLoss = 0.5f,
        sessionsEvaluated = 1,
        optimizedKnobsCount = 1,
      )
    }

    syncState.update { it.start(podcast(id = "book-1")) }

    recorder =
      SmartSleepTelemetryRecorder(
        context = context,
        exoPlayer = exoPlayer,
        preferences = preferences,
        syncState = syncState,
        signalCollector = signalCollector,
        telemetryStore = store,
        replayOptimizer = replayOptimizer,
        clock = mutableClock,
      ).apply {
        mainDispatcher = testDispatcher
        ioDispatcher = testDispatcher
        defaultDispatcher = testDispatcher
        elapsedRealtimeProvider = { currentElapsedMs }
      }
    recorder.onCreate()
    scheduler.runCurrent()
  }

  @AfterEach
  fun tearDown() {
    recorder.destroy()
    Dispatchers.resetMain()
  }

  @Test
  fun `opens session on unarmed playback, records 1Hz frames, 20Hz bursts and continuous IMU, and unregisters 100pct sensors on pause`() =
    runTest(scheduler) {
      playerListeners.forEach { it.onIsPlayingChanged(true) }
      runCurrent()

      verify(exactly = 1) { signalCollector.start(any()) }

      // Emit 12s of 1 Hz ticks and 20 Hz IMU samples + a shake burst event
      repeat(12) { sec ->
        repeat(20) { sub ->
          val sample = ImuSample20Hz(50, 100, 0, 0, 0, 0, 0, 9800, 0)
          signalListeners.forEach { it.onRawImuSample(currentElapsedMs + sub * 50L, sample, 0.1f) }
        }
        if (sec == 5) {
          recorder.recordDiscreteEvent(SmartSleepEventType.SHAKE_RESCUE, valueFloat = 7.2f, bookPositionSec = 120.0, captureBurst = true)
        }
        currentElapsedMs += 1_000L
        currentEpochMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
      }

      // Pause playback -> flushes final chunk, closes session, unregisters sensors
      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      verify(exactly = 1) { signalCollector.stop(any()) }
      verify(exactly = 1) { signalCollector.removeListener(any()) }

      val sessions = store.loadReplayableSessions()
      assertEquals(1, sessions.size)
      val session = sessions.single()
      assertFalse(session.manifest.smartTimerActive)
      assertNotNull(session.manifest.endedAtEpochMs)
      assertTrue(session.frames1Hz.size >= 10, "Expected >=10 1Hz frames, got ${session.frames1Hz.size}")
      assertEquals(1, session.bursts20Hz.size)
      assertEquals(SmartSleepEventType.SHAKE_RESCUE, session.bursts20Hz.single().triggerEvent)
      assertTrue(
        session.bursts20Hz
          .single()
          .samples.size >= 100,
      )
      assertTrue(session.events.any { it.type == SmartSleepEventType.SHAKE_RESCUE })

      // Continuous 20 Hz raw waveform samples were persisted
      val stats = store.getStorageStats(250)
      assertTrue(stats.rawWaveformHours > 0f, "Expected continuous 20Hz samples persisted")
    }

  @Test
  fun `auto-throttles continuous 20Hz raw capture ONLY when isPowerSaveMode and batteryPercent lte 15 and not charging`() {
    assertTrue(SmartSleepTelemetryRecorder.shouldThrottleContinuousImu(isPowerSaveMode = true, batteryPercent = 15, isCharging = false))
    assertTrue(SmartSleepTelemetryRecorder.shouldThrottleContinuousImu(isPowerSaveMode = true, batteryPercent = 5, isCharging = false))
    assertFalse(SmartSleepTelemetryRecorder.shouldThrottleContinuousImu(isPowerSaveMode = false, batteryPercent = 10, isCharging = false))
    assertFalse(SmartSleepTelemetryRecorder.shouldThrottleContinuousImu(isPowerSaveMode = true, batteryPercent = 16, isCharging = false))
    assertFalse(SmartSleepTelemetryRecorder.shouldThrottleContinuousImu(isPowerSaveMode = true, batteryPercent = 10, isCharging = true))
  }

  @Test
  fun `throttled power-save low-battery session skips continuous 20Hz IMU while keeping 1Hz frames and bursts`() =
    runTest(scheduler) {
      isPowerSave = true
      batteryPct = 12
      chargingType = ChargingType.NONE

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      runCurrent()

      repeat(3) {
        repeat(20) { sub ->
          val sample = ImuSample20Hz(50, 100, 0, 0, 0, 0, 0, 9800, 0)
          signalListeners.forEach { it.onRawImuSample(currentElapsedMs + sub * 50L, sample, 0.1f) }
        }
        currentElapsedMs += 1_000L
        currentEpochMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
      }

      recorder.recordDiscreteEvent(SmartSleepEventType.MATTRESS_TOSS_RESET, captureBurst = true)
      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val stats = store.getStorageStats(250)
      assertEquals(0f, stats.rawWaveformHours, 1e-6f)
      val session = store.loadReplayableSessions().single()
      assertTrue(session.frames1Hz.isNotEmpty())
      assertEquals(1, session.bursts20Hz.size)
    }

  @Test
  fun `morning unlock and post-resume manual seek within 3 min label outcome and trigger auto replay optimization`() =
    runTest(scheduler) {
      // Session 1: overnight playback expires unrescued via CANARY_EXPIRED and closes at currentEpochMs
      playerListeners.forEach { it.onIsPlayingChanged(true) }
      currentElapsedMs += 5_000L
      currentEpochMs += 5_000L
      advanceTimeBy(5_000L)
      runCurrent()

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      recorder.recordDiscreteEvent(SmartSleepEventType.CANARY_EXPIRED, valueFloat = 1f, bookPositionSec = 600.0)
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val expiryEpoch = currentEpochMs
      currentLearned =
        currentLearned.copy(
          lastUnrescuedExpiry =
            LastUnrescuedExpiry(
              bookId = "book-1",
              expiryEpochMs = expiryEpoch,
              rewoundToBookSeconds = 600.0,
              appliedExtraRewindMinutes = 1,
              surface = SmartSleepSurface.NIGHTSTAND,
            ),
        )

      // 6 hours later: morning unlock
      currentEpochMs += 6L * 3_600_000L
      currentElapsedMs += 6L * 3_600_000L
      recorder.onMorningUnlock(currentEpochMs)
      advanceUntilIdle()
      recorder.flushPendingWrites()

      // User resumes book and rewinds -120s within 3 min -> OVERRUN_MORNING_REWIND
      every { exoPlayer.isPlaying } returns true
      playerListeners.forEach { it.onIsPlayingChanged(true) }
      runCurrent()

      recorder.recordManualSeek(bookId = "book-1", fromSeconds = 600.0, toSeconds = 480.0)
      currentEpochMs += 185_000L
      currentElapsedMs += 185_000L
      advanceTimeBy(185_000L)
      runCurrent()

      // Pause morning session so 1 Hz tick loop stops cleanly before runTest exits
      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val sessions = store.loadReplayableSessions()
      val overnight = sessions.last()
      val outcome = requireNotNull(overnight.manifest.outcomeLabel)
      assertEquals(SmartSleepOutcomeType.OVERRUN_MORNING_REWIND, outcome.outcomeType)
      assertNotNull(outcome.morningUnlockEpochMs)

      // Replay optimizer ran on Default dispatcher and committed via commitOptimizedLearnedState
      verify(atLeast = 1) { replayOptimizer.optimize(any(), any(), any(), any()) }
      verify(atLeast = 1) { preferences.commitOptimizedLearnedState(any(), any(), any()) }
      assertNotNull(currentLearned.lastUnrescuedExpiry)
    }

  @Test
  fun `replay optimization commits via commitOptimizedLearnedState using baseline and latestSettings`() =
    runTest(scheduler) {
      val baselineLearned = SmartSleepLearnedState(nightstandBaseMinutes = 20)
      currentLearned = baselineLearned
      val updatedSettingsDuringOpt =
        currentSettings.copy(
          nightstandBaseMinutes = LearnableInt(manualValue = 25, learnEnabled = false),
        )
      val optimizedState = baselineLearned.copy(nightstandBaseMinutes = 32, trainedSessionsCount = 4)

      every { replayOptimizer.optimize(any(), any(), any(), any()) } answers {
        // Simulate user editing settings concurrently while replay optimization runs on defaultDispatcher
        currentSettings = updatedSettingsDuringOpt
        ReplayOptimizationResult(
          updatedState = optimizedState,
          initialLoss = 2.0f,
          finalLoss = 0.4f,
          sessionsEvaluated = 4,
          optimizedKnobsCount = 1,
        )
      }

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      advanceTimeBy(2_000L)
      currentElapsedMs += 2_000L
      currentEpochMs += 2_000L
      runCurrent()

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      verify(exactly = 1) {
        preferences.commitOptimizedLearnedState(
          baseline = baselineLearned,
          optimized = optimizedState,
          latestSettings = updatedSettingsDuringOpt,
        )
      }
      verify(exactly = 0) { preferences.updateSmartSleepLearnedState(any()) }
    }

  @Test
  fun `updateSmartTimerState mid-session persists activation metadata and first-arming elapsed ms`() =
    runTest(scheduler) {
      currentSettings = currentSettings.copy(autoReplayOptimizationEnabled = false)

      // Start playback unarmed
      playerListeners.forEach { it.onIsPlayingChanged(true) }
      runCurrent()

      // Advance 120s unarmed
      currentElapsedMs += 120_000L
      currentEpochMs += 120_000L

      // Arm smart timer mid-session
      recorder.updateSmartTimerState(
        active = true,
        source = TimerActivationSource.SCHEDULED,
        readiness = 0.0f,
        phase = SmartSleepPhase.CALIBRATING,
        surface = SmartSleepSurface.UNKNOWN,
      )

      // Subsequent ticks update readiness/phase without overwriting first-arming elapsed ms
      currentElapsedMs += 60_000L
      currentEpochMs += 60_000L
      recorder.updateSmartTimerState(
        active = true,
        source = TimerActivationSource.SCHEDULED,
        readiness = 0.5f,
        phase = SmartSleepPhase.ARMED_NIGHTSTAND,
        surface = SmartSleepSurface.NIGHTSTAND,
      )

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val manifest = store.loadReplayableSessions().single().manifest
      assertTrue(manifest.smartTimerActive)
      assertEquals(TimerActivationSource.SCHEDULED, manifest.activationSource)
      assertEquals(120_000L, manifest.smartTimerActivatedElapsedMs)
    }

  @Test
  fun `unarmed daytime pause without CANARY_EXPIRED never gets labeled as EXACT_HIT on resume`() =
    runTest(scheduler) {
      currentSettings = currentSettings.copy(autoReplayOptimizationEnabled = false)

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      currentElapsedMs += 5_000L
      currentEpochMs += 5_000L
      advanceTimeBy(5_000L)
      runCurrent()

      // Ordinary daytime pause (no CANARY_EXPIRED)
      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      // Unlock + resume 6h later without seeking
      currentEpochMs += 6L * 3_600_000L
      currentElapsedMs += 6L * 3_600_000L
      recorder.onMorningUnlock(currentEpochMs)

      every { exoPlayer.isPlaying } returns true
      playerListeners.forEach { it.onIsPlayingChanged(true) }
      currentEpochMs += 185_000L
      currentElapsedMs += 185_000L
      advanceTimeBy(185_000L)
      runCurrent()

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val firstSession = store.loadReplayableSessions().last()
      assertFalse(firstSession.manifest.hadUnrescuedExpiry)
      assertNull(firstSession.manifest.outcomeLabel)
    }

  @Test
  fun `CANARY_EXPIRED marks unrescued expiry and awake rescue clears it`() =
    runTest(scheduler) {
      currentSettings = currentSettings.copy(autoReplayOptimizationEnabled = false)

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      currentElapsedMs += 3_000L
      currentEpochMs += 3_000L
      runCurrent()

      recorder.recordDiscreteEvent(SmartSleepEventType.CANARY_EXPIRED, valueFloat = 4f, bookPositionSec = 300.0)
      recorder.flushPendingWrites()
      val marked = store.loadReplayableSessions().single().manifest
      assertTrue(marked.hadUnrescuedExpiry)
      assertEquals(4, marked.appliedExtraRewindMinutes)

      // Awake rescue clears unrescued expiry flag
      recorder.recordAwakeRescue(SmartSleepEventType.SHAKE_RESCUE, bookPositionSec = 300.0)
      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val afterRescue = store.loadReplayableSessions().single().manifest
      assertFalse(afterRescue.hadUnrescuedExpiry)
      assertEquals(0, afterRescue.appliedExtraRewindMinutes)
    }

  @Test
  fun `forwards localTelemetryMaxStorageMb into store appends during active session`() =
    runTest(scheduler) {
      currentSettings =
        currentSettings.copy(
          autoReplayOptimizationEnabled = false,
          localTelemetryMaxStorageMb = 42,
        )
      val spyStore = mockk<SmartSleepTelemetryStore>(relaxed = true)
      val spyRecorder =
        SmartSleepTelemetryRecorder(
          context = context,
          exoPlayer = exoPlayer,
          preferences = preferences,
          syncState = syncState,
          signalCollector = signalCollector,
          telemetryStore = spyStore,
          replayOptimizer = replayOptimizer,
          clock = mutableClock,
        ).apply {
          mainDispatcher = testDispatcher
          ioDispatcher = testDispatcher
          defaultDispatcher = testDispatcher
          elapsedRealtimeProvider = { currentElapsedMs }
        }
      spyRecorder.onCreate()
      runCurrent()

      playerListeners.last().onIsPlayingChanged(true)
      runCurrent()

      repeat(20) { sub ->
        val sample = ImuSample20Hz(50, 100, 0, 0, 0, 0, 0, 9800, 0)
        signalListeners.last().onRawImuSample(currentElapsedMs + sub * 50L, sample, 0.1f)
      }
      spyRecorder.recordDiscreteEvent(SmartSleepEventType.SHAKE_RESCUE, captureBurst = true)
      currentElapsedMs += 2_000L
      currentEpochMs += 2_000L
      advanceTimeBy(2_000L)
      runCurrent()

      every { exoPlayer.isPlaying } returns false
      playerListeners.last().onIsPlayingChanged(false)
      advanceUntilIdle()
      spyRecorder.flushPendingWrites()

      verify(atLeast = 1) { spyStore.openSession(any(), any(), any(), any(), any(), 42) }
      verify(atLeast = 1) { spyStore.appendFrames1Hz(any(), any(), 42) }
      verify(atLeast = 1) { spyStore.appendImu20Hz(any(), any(), 42) }
      verify(atLeast = 1) { spyStore.appendBurst20Hz(any(), any(), 42) }
      verify(atLeast = 1) { spyStore.appendEvent(any(), any(), 42) }
      verify(atLeast = 1) { spyStore.closeSession(any(), any(), any(), 42) }
      spyRecorder.destroy()
    }

  @Test
  fun `raw 20Hz IMU callback uses cached settings without reparsing preferences and never drops control ops`() =
    runTest(scheduler) {
      currentSettings = currentSettings.copy(autoReplayOptimizationEnabled = false)

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      runCurrent()

      // Flood 300+ IMU chunks (> DATA_CHANNEL_CAPACITY=256) before writer drains
      repeat(6_200) { idx ->
        val sample = ImuSample20Hz(50, 100, 0, 0, 0, 0, 0, 9800, 0)
        signalListeners.forEach { it.onRawImuSample(currentElapsedMs + idx * 50L, sample, 0.1f) }
      }
      recorder.recordDiscreteEvent(SmartSleepEventType.SHAKE_RESCUE, valueFloat = 7.0f)

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      // Settings should only be read at session start, 1 Hz ticks, and stop — NOT 6,200 times on sensor callback
      verify(atMost = 5) { preferences.getSleepTimerSettings() }
      val session = store.loadReplayableSessions().single()
      assertNotNull(session.manifest.endedAtEpochMs)
      assertTrue(session.events.any { it.type == SmartSleepEventType.SHAKE_RESCUE })
    }

  @Test
  fun `replay optimizer does NOT run while phase is CANARY_FADING`() =
    runTest(scheduler) {
      recorder.updateSmartTimerState(
        active = true,
        source = null,
        readiness = 1.0f,
        phase = SmartSleepPhase.CANARY_FADING,
        surface = SmartSleepSurface.NIGHTSTAND,
      )

      playerListeners.forEach { it.onIsPlayingChanged(true) }
      advanceTimeBy(2_000L)
      runCurrent()

      every { exoPlayer.isPlaying } returns false
      playerListeners.forEach { it.onIsPlayingChanged(false) }
      advanceUntilIdle()
      recorder.flushPendingWrites()

      verify(exactly = 0) { replayOptimizer.optimize(any(), any(), any(), any()) }
    }
}
