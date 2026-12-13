package org.grakovne.lissen.playback.smart

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.FakeSharedPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.sin

class SmartSleepLearningSimulationTest {
  @TempDir
  lateinit var tempDir: File

  private val optimizer = SmartSleepReplayOptimizer()
  private val baseMidnightUtc = 1_748_736_000_000L // 2025-06-01T00:00:00Z

  @Test
  fun `closed-loop 30-night nightstand simulation converges trigger time and reduces loss monotonically`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-30n")) { TEN_GB }
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default
    val trueSleepSec = 34 * 60 // 34 min biological sleep onset
    val sessionLenSec = 48 * 60

    var learnedState = SmartSleepLearnedState.Empty
    val earlyRescueDays = mutableListOf<Int>()
    val lateTriggerMinutes = mutableListOf<Double>()

    for (day in 1..30) {
      val dayStartEpoch = baseMidnightUtc + day * DAY_MS + (23 * 60 + 15) * 60_000L
      val sessionId = "sim-night-$day"
      val resolved = settings.resolve(learnedState)
      val engine = SmartSleepScoreEngine(settings, learnedState, TimerActivationSource.MANUAL)

      store.openSession(
        sessionId = sessionId,
        startedAtEpochMs = dayStartEpoch,
        bookId = "book-sim-nightstand",
        smartTimerActive = true,
        activationSource = TimerActivationSource.MANUAL,
      )

      val frames = ArrayList<TelemetryFrame1Hz>(sessionLenSec)
      var triggerMs: Long? = null
      for (sec in 0 until sessionLenSec) {
        val elapsedMs = sec * 1_000L
        val localMinute = ((23 * 60 + 15) + sec / 60) % 1_440
        val actions =
          engine.onSignal(
            SmartSleepSignalSnapshot(
              elapsedRealtimeMs = elapsedMs,
              localMinuteOfDay = localMinute,
              screenInteractive = false,
              linearAccelRms3s = 0.01f,
              linearAccelP9560s = 0.02f,
              linearAccelPeak = 0.02f,
              lux = 0.8f,
              chargingType = ChargingType.AC,
              networkTransport = NetworkTransport.WIFI,
              pressureHpa = 1013.0f,
              hasLocationPermission = true,
              speedKmh = 0.0f,
              audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
            ),
          )
        frames.add(
          baseFrame(
            elapsedMs = elapsedMs,
            localMinuteOfDay = localMinute,
            lux = 0.8f,
            chargingType = ChargingType.AC,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 1013.0f,
            speedKmh = 0.0f,
            audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
          ),
        )
        if (triggerMs == null && actions.any { it is SmartSleepAction.StartCanaryFade }) {
          triggerMs = elapsedMs
        }
      }
      store.appendFrames1Hz(sessionId, frames)

      val trigSec = (triggerMs ?: (sessionLenSec * 1_000L)) / 1_000.0
      if (day >= 21) {
        lateTriggerMinutes.add(trigSec / 60.0)
      }

      if (triggerMs != null && triggerMs < trueSleepSec * 1_000L) {
        // User is still awake at premature canary fade -> gentle shake rescue!
        earlyRescueDays.add(day)
        val rescueMs = triggerMs + 25_000L
        store.appendEvent(
          sessionId,
          TelemetryDiscreteEvent(triggerMs, dayStartEpoch + triggerMs, SmartSleepEventType.CANARY_FADE_START),
        )
        store.appendEvent(
          sessionId,
          TelemetryDiscreteEvent(rescueMs, dayStartEpoch + rescueMs, SmartSleepEventType.SHAKE_RESCUE),
        )
        store.appendBurst20Hz(sessionId, gravityShakeBurst(peakMs2 = 4.9f, startElapsedMs = triggerMs))
        store.recordAwakeRescue(sessionId, rescueMs)
        store.closeSession(sessionId, dayStartEpoch + sessionLenSec * 1_000L, SmartSleepSurface.NIGHTSTAND)

        learnedState =
          learner.learnFromSession(
            settings = settings,
            currentLearned = learnedState,
            observation =
              SmartSleepSessionObservation(
                sessionId = "$sessionId-rescue",
                sessionStartMinuteOfDay = 23 * 60 + 15,
                surface = SmartSleepSurface.NIGHTSTAND,
                outcomeType = SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE,
                observedCanaryFadeSeconds = 40f,
                shakeSamplesAxisMs2 = listOf(0f, 4.8f, -4.7f, 4.9f, -4.5f, 0.2f),
                pressureHpa = 1013.0f,
                networkTransport = NetworkTransport.WIFI,
                gpsSpeedKmh = 0.0f,
              ),
          )
      } else {
        // User fell asleep at 34 min; timer expired after onset -> morning unlock & seek back to 34m.
        val stopMs = (triggerMs ?: (sessionLenSec * 1_000L)) + resolved.canaryFadeSeconds * 1_000L
        val endEpoch = dayStartEpoch + stopMs
        val appliedExtraMin = resolved.extraPreFadeRewindMinutes
        val alreadyRewoundSec = appliedExtraMin * 60.0 + resolved.canaryFadeSeconds.toDouble()
        store.markUnrescuedExpiry(sessionId, appliedExtraRewindMinutes = appliedExtraMin)
        store.closeSession(sessionId, endEpoch, SmartSleepSurface.NIGHTSTAND)

        // Morning unlock around 07:15 UTC (~7.5h after bedtime)
        val morningUnlockEpoch = baseMidnightUtc + (day + 1) * DAY_MS + (7 * 60 + 15) * 60_000L
        store.recordMorningUnlock(morningUnlockEpoch)

        val stoppedAfterRewindSec = (stopMs / 1_000.0) - alreadyRewoundSec
        val netMorningSeekSec = trueSleepSec.toDouble() - stoppedAfterRewindSec
        store.recordPostResumeManualSeek(
          bookId = "book-sim-nightstand",
          resumeEpochMs = morningUnlockEpoch + 300_000L,
          netSeekSecondsWithin3Min = netMorningSeekSec,
          alreadyRewoundSeconds = alreadyRewoundSec,
        )

        learnedState =
          learner.learnFromSession(
            settings = settings,
            currentLearned = learnedState,
            observation =
              SmartSleepSessionObservation(
                sessionId = "$sessionId-expiry",
                sessionStartMinuteOfDay = 23 * 60 + 15,
                surface = SmartSleepSurface.NIGHTSTAND,
                outcomeType = SmartSleepOutcomeType.UNLABELED,
                pressureHpa = 1013.0f,
                networkTransport = NetworkTransport.WIFI,
                gpsSpeedKmh = 0.0f,
              ),
          )
      }

      val opt =
        optimizer.optimize(
          settings = settings,
          currentLearned = learnedState,
          sessions = store.loadReplayableSessions(),
          nowEpochMs = dayStartEpoch + 10L * 3_600_000L,
        )
      if (opt.sessionsEvaluated >= SmartSleepReplayOptimizer.MIN_SESSIONS_FOR_THRESHOLDS) {
        assertTrue(
          opt.finalLoss <= opt.initialLoss + 1e-4f,
          "Day $day loss regressed: ${opt.initialLoss} -> ${opt.finalLoss}",
        )
      }
      learnedState = opt.updatedState
    }

    assertTrue(earlyRescueDays.any { it <= 2 }, "Cold-start default should trigger early rescues on days 1-2, got $earlyRescueDays")
    assertTrue(
      earlyRescueDays.none { it >= 21 },
      "Final 10 nights should have zero premature awake rescues after learning, got rescues on $earlyRescueDays",
    )
    val avgFinalTriggerMin = lateTriggerMinutes.average()
    assertTrue(
      avgFinalTriggerMin in 32.0..42.0,
      "Expected converged trigger time in [32, 42] min (with 3x premature asymmetry), got $avgFinalTriggerMin min",
    )
    assertNotNull(learnedState.scheduleStartMinutes)
    assertNotNull(learnedState.scheduleEndMinutes)
    assertEquals(1013.0f, learnedState.localGroundPressureHpa!!, 0.5f)
    assertTrue(learnedState.trainedSessionsCount >= 30)
  }

  @Test
  fun `mattress persona 14-night simulation learns toss sensitivity, stillness window, and contextual multipliers`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-mattress")) { TEN_GB }
    val settings = SleepTimerSettings.Default
    val trueSleepSec = 25 * 60
    val durationSec = 36 * 60

    for (day in 1..14) {
      val startEpoch = baseMidnightUtc + day * DAY_MS + 23 * 3_600_000L
      val sid = "mattress-$day"
      store.openSession(sid, startEpoch, "book-mattress", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)

      val frames = ArrayList<TelemetryFrame1Hz>(durationSec)
      for (sec in 0 until durationSec) {
        val isToss = sec in 180..182 || sec in 420..422
        frames.add(
          baseFrame(
            elapsedMs = sec * 1_000L,
            localMinuteOfDay = (23 * 60 + sec / 60) % 1_440,
            lux = 1.0f,
            linearAccelRms1s = if (isToss) 0.18f else 0.01f,
            linearAccelRms3s = if (isToss) 0.16f else 0.01f,
            linearAccelP9560s = if (isToss) 0.25f else 0.02f,
            linearAccelPeak = if (isToss) 0.55f else 0.02f,
            isFaceDown = true,
            dndActive = true,
            minutesToNextAlarm = 420,
            volumeFraction = 0.15f,
            screenBrightness = 0.04f,
            secondsSinceUnlock = sec,
          ),
        )
      }
      store.appendFrames1Hz(sid, frames)
      store.appendBurst20Hz(sid, gravityTossBurst(peakMs2 = 0.55f, startElapsedMs = 180_000L))
      store.markUnrescuedExpiry(sid, appliedExtraRewindMinutes = 0)
      val endEpoch = startEpoch + durationSec * 1_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.MATTRESS)
      store.recordPostResumeManualSeek(
        bookId = "book-mattress",
        resumeEpochMs = endEpoch + 7 * 3_600_000L,
        netSeekSecondsWithin3Min = (trueSleepSec - durationSec).toDouble(),
        alreadyRewoundSeconds = 0.0,
      )
    }

    val result =
      optimizer.optimize(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        sessions = store.loadReplayableSessions(),
        nowEpochMs = baseMidnightUtc + 16 * DAY_MS,
      )

    assertEquals(14, result.sessionsEvaluated)
    assertTrue(result.finalLoss < result.initialLoss, "Expected loss drop (${result.initialLoss} -> ${result.finalLoss})")
    assertTrue(result.optimizedKnobsCount >= 2)
    assertNotNull(result.updatedState.mattressTossThresholdMs2)

    // Replay night 15 with default vs learned thresholds
    val defaultTrigger = simulateMattressTriggerSec(settings.resolve(SmartSleepLearnedState.Empty), durationSec)
    val learnedEngine = SmartSleepScoreEngine(settings, result.updatedState)
    val learnedTrigger = simulateMattressTriggerSec(settings.resolve(result.updatedState), durationSec, learnedEngine)

    assertEquals(SmartSleepSurface.MATTRESS, learnedEngine.surface)
    assertNotNull(defaultTrigger)
    assertNotNull(learnedTrigger)
    assertTrue(
      abs(learnedTrigger!! - trueSleepSec) < abs(defaultTrigger!! - trueSleepSec),
      "Learned mattress trigger ($learnedTrigger s) should be closer to $trueSleepSec s than default ($defaultTrigger s)",
    )
  }

  @Test
  fun `habit-shift recency decay simulation adapts from fast 14-min sleeper to slow 35-min bedtime reader`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-habit-shift")) { TEN_GB }
    val settings = SleepTimerSettings.Default
    val evalNowEpoch = baseMidnightUtc + 31 * DAY_MS

    // Days 1..12 (older: 28..17 days ago): fast sleeper (14 min)
    for (day in 1..12) {
      val startEpoch = evalNowEpoch - (30 - day) * DAY_MS
      val sid = "fast-$day"
      seedSimpleNightstandSession(store, sid, startEpoch, durationSec = 2_400, trueSleepSec = 14 * 60)
    }

    val fastOpt = optimizer.optimize(settings, SmartSleepLearnedState.Empty, store.loadReplayableSessions(), evalNowEpoch)
    val fastTriggerSec = simulateNightstandTriggerSec(settings.resolve(fastOpt.updatedState), 3_000)
    assertNotNull(fastTriggerSec)
    assertTrue(fastTriggerSec!! <= 18 * 60, "Fast sleeper learned state should trigger <= 18m, got ${fastTriggerSec / 60.0}m")

    // Days 13..24 (recent: 12..1 days ago): listener now reads in bed until 35 min and rescues premature fades!
    for (day in 1..12) {
      val startEpoch = evalNowEpoch - (13 - day) * DAY_MS
      val sid = "slow-$day"
      seedSimpleNightstandSession(
        store = store,
        sessionId = sid,
        startEpoch = startEpoch,
        durationSec = 3_000,
        trueSleepSec = 35 * 60,
        rescueSec = 20 * 60,
      )
    }

    val shiftedOpt = optimizer.optimize(settings, fastOpt.updatedState, store.loadReplayableSessions(), evalNowEpoch)
    val shiftedTriggerSec = simulateNightstandTriggerSec(settings.resolve(shiftedOpt.updatedState), 3_000)
    assertNotNull(shiftedTriggerSec)
    assertTrue(
      shiftedTriggerSec!! >= fastTriggerSec + 10 * 60,
      "Habit shift must raise trigger by >= 10m ($fastTriggerSec s -> $shiftedTriggerSec s)",
    )
    assertTrue(shiftedTriggerSec >= 24 * 60, "Shifted trigger must stay past early 20m rescues, got ${shiftedTriggerSec / 60.0}m")
  }

  @Test
  fun `variable playback speed piecewise seek accurately reconstructs wall-clock sleep and converges extraPreFadeRewindMinutes`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-varspeed")) { TEN_GB }
    val onlyRewindSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        extraPreFadeRewindMinutes = LearnableInt(manualValue = 1, learnEnabled = true),
      )

    // 30m wall-clock session: 0..10m @ 1.0x, 10..20m @ 1.5x, 20..30m @ 2.0x.
    // True sleep at 22m wall-clock (1_320_000 ms). Applied extra rewind = 1m (60s wall).
    // Remaining 7m wall-clock overrun in 2.0x segment = 7 * 60 * 2.0 = 840s media rewind!
    for (day in 1..5) {
      val startEpoch = baseMidnightUtc + day * DAY_MS
      val sid = "varspeed-$day"
      store.openSession(sid, startEpoch, "book-speed", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)

      val frames =
        (0 until 1_800).map { sec ->
          val speed =
            when {
              sec < 600 -> 1.0f
              sec < 1_200 -> 1.5f
              else -> 2.0f
            }
          baseFrame(elapsedMs = sec * 1_000L, playbackSpeed = speed)
        }
      store.appendFrames1Hz(sid, frames)
      store.markUnrescuedExpiry(sid, appliedExtraRewindMinutes = 1)
      val endEpoch = startEpoch + 1_800_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.NIGHTSTAND)

      val labeled =
        store.recordPostResumeManualSeek(
          bookId = "book-speed",
          resumeEpochMs = endEpoch + 6 * 3_600_000L,
          netSeekSecondsWithin3Min = -840.0,
          alreadyRewoundSeconds = 60.0,
        )
      assertTrue(labeled)
    }

    val loaded = store.loadReplayableSessions()
    assertEquals(5, loaded.size)
    loaded.forEach { record ->
      val label = requireNotNull(record.manifest.outcomeLabel)
      assertEquals(SmartSleepOutcomeType.OVERRUN_MORNING_REWIND, label.outcomeType)
      val inferredMs = requireNotNull(label.inferredTrueSleepElapsedMs)
      assertTrue(
        abs(inferredMs - 22L * 60_000L) <= 2_000L,
        "Expected piecewise speed-corrected sleep ~22m (1320000ms), got ${inferredMs}ms",
      )
    }

    val opt = optimizer.optimize(onlyRewindSettings, SmartSleepLearnedState.Empty, loaded, baseMidnightUtc + 8 * DAY_MS)
    assertEquals(5, opt.sessionsEvaluated)
    assertNotNull(opt.updatedState.extraPreFadeRewindMinutes)
    assertTrue(
      opt.updatedState.extraPreFadeRewindMinutes!! > 1,
      "Expected learned extraPreFadeRewindMinutes > 1, got ${opt.updatedState.extraPreFadeRewindMinutes}",
    )
  }

  @Test
  fun `all 32 learnable knobs can be learned and every individual knob respects learnEnabled false`() {
    assertEquals(32, SmartSleepThresholdKey.entries.size)

    val allBoostKeys =
      setOf(
        SmartSleepThresholdKey.DARK_LUX_BOOST,
        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
        SmartSleepThresholdKey.CHARGING_BOOST,
        SmartSleepThresholdKey.DND_BOOST,
        SmartSleepThresholdKey.NEXT_ALARM_BOOST,
        SmartSleepThresholdKey.FACE_DOWN_BOOST,
        SmartSleepThresholdKey.QUIET_DIM_BOOST,
        SmartSleepThresholdKey.LOCK_DURATION_BOOST,
        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST,
        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
      )
    val allSlowdownKeys =
      setOf(
        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
        SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
        SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
      )

    val richObservation =
      SmartSleepSessionObservation(
        sessionId = "all-32-knobs-1",
        sessionStartMinuteOfDay = 23 * 60 + 20,
        sessionEndMinuteOfDay = 7 * 60 + 10,
        surface = SmartSleepSurface.MATTRESS,
        outcomeType = SmartSleepOutcomeType.OVERRUN_MORNING_REWIND,
        observedNightstandMinutes = 32f,
        observedMattressStillnessMinutes = 22f,
        observedMattressTossPeakMs2 = 0.35f,
        observedHandheldTremorRmsMs2 = 0.55f,
        observedGyroHandheldRadS = 0.10f,
        observedDarkLux = 6.0f,
        observedBrightLux = 48.0f,
        observedCanaryFadeSeconds = 60f,
        shakeSamplesAxisMs2 = listOf(0f, 4.7f, -4.5f, 4.8f, -4.6f),
        observedExtraRewindMinutes = 4f,
        observedQuietVolume = 0.25f,
        observedDimBrightness = 0.08f,
        observedAlarmProximityHours = 9f,
        observedLockDurationRampMinutes = 18f,
        observedDrivingSpeedKmh = 32f,
        observedCabinPressureHpa = 810f,
        airplaneMode = false,
        networkTransport = NetworkTransport.WIFI,
        activeBoostSignals = allBoostKeys,
        activeSlowdownSignals = allSlowdownKeys,
        multiplierDirection = 1.0f,
      )

    // Part A: Online learner populates all 32/32 knobs from SmartSleepLearnedState.Empty
    val learnerAll = SmartSleepOnlineLearner()
    val learnedAll = learnerAll.learnFromSession(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, richObservation)
    SmartSleepThresholdKey.entries.forEach { key ->
      val value = readKnob(learnedAll, key)
      assertNotNull(value, "Online learner failed to populate knob $key")
      assertTrue(value!!.isFinite(), "Online learner produced non-finite value for $key: $value")
    }

    // Part B: Build a rich 6-night replay dataset covering all signal masks + bursts + unlocks + rewinds
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-32-locks")) { TEN_GB }
    for (day in 1..6) {
      val startEpoch = baseMidnightUtc + day * DAY_MS + 23 * 3_600_000L
      val sid = "lock-dataset-$day"
      store.openSession(sid, startEpoch, "book-32", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      val frames =
        (0 until 2_400).map { sec ->
          baseFrame(
            elapsedMs = sec * 1_000L,
            localMinuteOfDay = if (day % 2 == 0) 14 * 60 else 23 * 60 + 30,
            lux = if (day % 2 == 0) 60.0f else 1.5f,
            linearAccelRms1s = if (sec in 60..62) 0.20f else 0.01f,
            linearAccelRms3s = if (sec in 60..62) 0.20f else 0.01f,
            linearAccelP9560s = if (sec in 60..62) 0.30f else 0.02f,
            linearAccelPeak = if (sec in 60..62) 0.50f else 0.02f,
            gyroRms3s = 0.01f,
            isFaceDown = true,
            chargingType = ChargingType.AC,
            dndActive = true,
            minutesToNextAlarm = 420,
            volumeFraction = if (day % 2 == 0) 0.85f else 0.15f,
            screenBrightness = 0.05f,
            secondsSinceUnlock = sec + 60,
            networkTransport = if (day % 2 == 0) NetworkTransport.CELLULAR else NetworkTransport.WIFI,
            pressureHpa = 815.0f,
            speedKmh = if (day % 2 == 0) 18.0f else 0.0f,
            audioRoute = if (day % 2 == 0) AudioOutputRoute.BUILTIN_SPEAKER else AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
          )
        }
      store.appendFrames1Hz(sid, frames)
      store.appendEvent(sid, TelemetryDiscreteEvent(900_000L, startEpoch + 900_000L, SmartSleepEventType.CANARY_FADE_START))
      store.appendEvent(sid, TelemetryDiscreteEvent(955_000L, startEpoch + 955_000L, SmartSleepEventType.SHAKE_RESCUE))
      store.appendBurst20Hz(sid, gravityShakeBurst(peakMs2 = 4.5f, startElapsedMs = 900_000L))
      store.appendBurst20Hz(sid, gravityTossBurst(peakMs2 = 0.65f, startElapsedMs = 60_000L))
      store.appendBurst20Hz(sid, gravityMotionBurst(accelMs2 = 0.55f, gyroRadS = 0.12f, startElapsedMs = 120_000L))
      store.markUnrescuedExpiry(sid, appliedExtraRewindMinutes = 0)
      val endEpoch = startEpoch + 2_400_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.MATTRESS)
      store.recordMorningUnlock(baseMidnightUtc + (day + 1) * DAY_MS + 7 * 3_600_000L)
      store.recordPostResumeManualSeek("book-32", endEpoch + 7 * 3_600_000L, -300.0, 0.0)
    }
    val replaySessions = store.loadReplayableSessions()

    // Part C: Every single one of the 32 knobs, when individually locked, stays 100% immutable in BOTH learners
    val sentinelState = learnedAll
    for (lockedKey in SmartSleepThresholdKey.entries) {
      val lockedSettings = withOnlyKnobLocked(SleepTimerSettings.Default, lockedKey)
      val expectedSentinel = readKnob(sentinelState, lockedKey)

      val afterOnline =
        SmartSleepOnlineLearner().learnFromSession(
          settings = lockedSettings,
          currentLearned = sentinelState,
          observation = richObservation.copy(sessionId = "lock-online-$lockedKey"),
        )
      assertEquals(
        expectedSentinel,
        readKnob(afterOnline, lockedKey),
        "Online learner mutated locked knob $lockedKey",
      )

      val afterReplay =
        optimizer.optimize(
          settings = lockedSettings,
          currentLearned = sentinelState,
          sessions = replaySessions,
          nowEpochMs = baseMidnightUtc + 10 * DAY_MS,
        )
      assertEquals(
        expectedSentinel,
        readKnob(afterReplay.updatedState, lockedKey),
        "Replay optimizer mutated locked knob $lockedKey",
      )
    }
  }

  @Test
  fun `raw gravity-inclusive 20Hz IMU bursts filter Earth gravity and adapt gentle shake, toss, handheld, and canary fade`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-gravity-dsp")) { TEN_GB }
    val settings = SleepTimerSettings.Default

    for (day in 1..4) {
      val startEpoch = baseMidnightUtc + day * DAY_MS
      val sid = "dsp-$day"
      store.openSession(sid, startEpoch, "book-dsp", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      val frames = (0 until 1_800).map { sec -> baseFrame(elapsedMs = sec * 1_000L) }
      store.appendFrames1Hz(sid, frames)
      store.appendEvent(sid, TelemetryDiscreteEvent(1_000_000L, startEpoch + 1_000_000L, SmartSleepEventType.CANARY_FADE_START))
      store.appendEvent(sid, TelemetryDiscreteEvent(1_052_000L, startEpoch + 1_052_000L, SmartSleepEventType.SHAKE_RESCUE))
      store.appendBurst20Hz(sid, gravityShakeBurst(peakMs2 = 4.6f, startElapsedMs = 1_000_000L))
      store.appendBurst20Hz(sid, gravityTossBurst(peakMs2 = 0.65f, startElapsedMs = 300_000L))
      store.appendBurst20Hz(sid, gravityMotionBurst(accelMs2 = 0.60f, gyroRadS = 0.11f, startElapsedMs = 600_000L))
      store.markUnrescuedExpiry(sid, appliedExtraRewindMinutes = 0)
      val endEpoch = startEpoch + 1_800_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.MATTRESS)
      store.recordPostResumeManualSeek("book-dsp", endEpoch + 7 * 3_600_000L, -60.0, 0.0)
    }

    val opt = optimizer.optimize(settings, SmartSleepLearnedState.Empty, store.loadReplayableSessions(), baseMidnightUtc + 7 * DAY_MS)
    val state = opt.updatedState

    assertNotNull(state.shakeThresholdMs2)
    assertTrue(
      state.shakeThresholdMs2!! < SleepTimerSettings.DEFAULT_SHAKE_THRESHOLD_MS2,
      "Expected gravity-filtered gentle shake threshold < default, got ${state.shakeThresholdMs2}",
    )
    assertNotNull(state.canaryFadeSeconds)
    assertTrue(
      state.canaryFadeSeconds!! > SleepTimerSettings.DEFAULT_CANARY_FADE_SECONDS,
      "Expected slow 52s reaction to expand canary fade > 45s, got ${state.canaryFadeSeconds}",
    )
    assertNotNull(state.mattressTossThresholdMs2)
    assertNotNull(state.handheldTremorRmsMs2)
    assertNotNull(state.gyroHandheldThresholdRadS)
  }

  @Test
  fun `high-altitude resident, commuter, and flyer simulation isolates ground pressure from flight cabin and daytime driving`() {
    val store = SmartSleepTelemetryStore(File(tempDir, "sim-travel-altitude")) { TEN_GB }
    val settings =
      SleepTimerSettings.Default.copy(
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = false),
      )

    // 3 stationary high-altitude home nights (745 hPa on Wi-Fi, 0 km/h, true sleep 15m -> faster than 20m base)
    for (day in 1..3) {
      val startEpoch = baseMidnightUtc + day * DAY_MS
      val sid = "home-alt-$day"
      store.openSession(sid, startEpoch, "book-travel", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      val frames =
        (0 until 1_200).map { sec ->
          baseFrame(
            elapsedMs = sec * 1_000L,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 745.0f,
            speedKmh = 0.0f,
          )
        }
      store.appendFrames1Hz(sid, frames)
      store.markUnrescuedExpiry(sid, 0)
      val endEpoch = startEpoch + 1_200_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.NIGHTSTAND)
      store.recordPostResumeManualSeek("book-travel", endEpoch + 7 * 3_600_000L, -300.0, 0.0)
    }

    // 3 cruise flights (780 hPa, airplane mode ON, 820 km/h, fast sleep at 12m)
    for (day in 4..6) {
      val startEpoch = baseMidnightUtc + day * DAY_MS
      val sid = "flight-$day"
      store.openSession(sid, startEpoch, "book-travel", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      val frames =
        (0 until 1_800).map { sec ->
          baseFrame(
            elapsedMs = sec * 1_000L,
            networkTransport = NetworkTransport.NONE,
            airplaneMode = true,
            pressureHpa = 780.0f,
            speedKmh = 820.0f,
          )
        }
      store.appendFrames1Hz(sid, frames)
      store.markUnrescuedExpiry(sid, 0)
      val endEpoch = startEpoch + 1_800_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.NIGHTSTAND)
      store.recordPostResumeManualSeek("book-travel", endEpoch + 5 * 3_600_000L, -1_080.0, 0.0)
    }

    // 3 daytime cellular commuter sessions (awake rescues at 27m -> drives cellular/daytime slowdown lower)
    for (day in 7..9) {
      val startEpoch = baseMidnightUtc + day * DAY_MS + 14 * 3_600_000L
      val sid = "commute-$day"
      store.openSession(sid, startEpoch, "book-travel", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      val frames =
        (0 until 2_400).map { sec ->
          baseFrame(
            elapsedMs = sec * 1_000L,
            localMinuteOfDay = 14 * 60 + sec / 60,
            networkTransport = NetworkTransport.CELLULAR,
            pressureHpa = 1005.0f,
            speedKmh = 18.0f,
          )
        }
      store.appendFrames1Hz(sid, frames)
      store.recordAwakeRescue(sid, 27 * 60_000L)
      store.closeSession(sid, startEpoch + 2_400_000L, SmartSleepSurface.NIGHTSTAND)
    }

    val opt = optimizer.optimize(settings, SmartSleepLearnedState.Empty, store.loadReplayableSessions(), baseMidnightUtc + 12 * DAY_MS)
    assertEquals(745.0f, opt.updatedState.localGroundPressureHpa!!, 0.5f)
    assertTrue(opt.finalLoss < opt.initialLoss)
    assertNotNull(opt.updatedState.wifiFlightBoost)
    assertTrue(opt.updatedState.wifiFlightBoost!! > SleepTimerSettings.DEFAULT_WIFI_FLIGHT_BOOST)
    assertTrue(
      (opt.updatedState.cellularSlowdown ?: SleepTimerSettings.DEFAULT_CELLULAR_SLOWDOWN) <
        SleepTimerSettings.DEFAULT_CELLULAR_SLOWDOWN ||
        (opt.updatedState.daytimeSlowdown ?: SleepTimerSettings.DEFAULT_DAYTIME_SLOWDOWN) <
        SleepTimerSettings.DEFAULT_DAYTIME_SLOWDOWN,
      "Expected daytime cellular commuter rescues to reduce cellular or daytime slowdown",
    )
  }

  @Test
  fun `corrupt telemetry, storage budget pruning, zip anonymization, and optimistic CAS concurrency stay safe`() {
    val storeDir = File(tempDir, "sim-resilience")
    val store = SmartSleepTelemetryStore(storeDir) { TEN_GB }
    val secretTitle = "secret-book-title-never-exported"

    for (day in 1..6) {
      val startEpoch = baseMidnightUtc + day * DAY_MS
      val sid = "resil-$day"
      store.openSession(sid, startEpoch, secretTitle, smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
      store.appendFrames1Hz(sid, (0 until 1_800).map { sec -> baseFrame(elapsedMs = sec * 1_000L) }, maxStorageMb = 25)
      store.appendImu20Hz(sid, List(200) { ImuSample20Hz(50, 10, 0, 0, 0, 0, 0, 9807, 0) }, maxStorageMb = 25)
      store.appendEvent(sid, TelemetryDiscreteEvent(100_000L, startEpoch + 100_000L, SmartSleepEventType.SESSION_START), maxStorageMb = 25)
      store.markUnrescuedExpiry(sid, 0)
      val endEpoch = startEpoch + 1_800_000L
      store.closeSession(sid, endEpoch, SmartSleepSurface.NIGHTSTAND, maxStorageMb = 25)
      store.recordPostResumeManualSeek(secretTitle, endEpoch + 7 * 3_600_000L, -180.0, 0.0)
    }

    // Corrupt trailing bytes of one session's frames_1hz.bin and inject malformed JSON line in events.jsonl
    val sessionsRoot = File(storeDir, "sessions")
    val firstSessionDir = sessionsRoot.listFiles()!!.first { it.isDirectory }
    File(firstSessionDir, "frames_1hz.bin").appendBytes(byteArrayOf(0x7F, 0x00, 0x55))
    File(firstSessionDir, "events.jsonl").appendText("{broken-json-line\n")

    store.pruneToBudget(SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB)
    val loaded = store.loadReplayableSessions()
    assertEquals(6, loaded.size)

    val opt = optimizer.optimize(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, loaded, baseMidnightUtc + 9 * DAY_MS)
    assertTrue(opt.finalLoss.isFinite() && opt.finalLoss >= 0f)

    // Export zip dataset and verify schema + zero raw book ID leak
    val zipFile = File(tempDir, "dataset-export.zip")
    val exported = store.exportDatasetZip(zipFile, SleepTimerSettings.Default, opt.updatedState)
    assertNotNull(exported)
    assertTrue(exported!!.length() > 512L)
    ZipFile(exported).use { zip ->
      val names = zip.entries().toList().map { it.name }
      assertTrue("settings_snapshot.json" in names)
      assertTrue("learned_state.json" in names)
      assertTrue("schema_readme.json" in names)
      assertTrue(names.any { it.startsWith("sessions/") && it.endsWith("manifest.json") })
      names
        .filter { it.endsWith(".json") || it.endsWith(".jsonl") }
        .forEach { entryName ->
          val text = zip.getInputStream(zip.getEntry(entryName)).bufferedReader().readText()
          assertFalse(text.contains(secretTitle), "Raw book ID leaked in $entryName")
        }
    }

    // Optimistic CAS concurrency check via real PlaybackPreferences + FakeSharedPreferences
    val fakePrefs = FakeSharedPreferences()
    val context = mockk<Context>(relaxed = true)
    every { context.getSharedPreferences(any(), any()) } returns fakePrefs
    val prefStore = SecurePreferenceStore(context)
    val playbackPrefs = PlaybackPreferences(prefStore, LibraryPreferences(prefStore))

    val baseline = SmartSleepLearnedState(nightstandBaseMinutes = 22, darkLuxBoost = 1.20f)
    playbackPrefs.saveSmartSleepLearnedState(baseline)

    // Simulate concurrent online update to nightstandBaseMinutes (22 -> 26) AND user locking darkLuxBoost while replay runs
    playbackPrefs.updateSmartSleepLearnedState { it.copy(nightstandBaseMinutes = 26) }
    val latestSettings =
      SleepTimerSettings.Default.copy(
        darkLuxBoost = LearnableFloat(manualValue = 1.15f, learnEnabled = false),
      )
    val asyncOptimized =
      baseline.copy(
        nightstandBaseMinutes = 34,
        darkLuxBoost = 1.45f,
        chargingBoost = 1.35f,
      )
    val committed = playbackPrefs.commitOptimizedLearnedState(baseline, asyncOptimized, latestSettings)

    assertEquals(26, committed.nightstandBaseMinutes, "Concurrent online update must not be clobbered by stale replay")
    assertEquals(1.20f, committed.darkLuxBoost, "Newly locked knob must not be overwritten by replay")
    assertEquals(1.35f, committed.chargingBoost, "Non-conflicting unlocked knob must commit cleanly")
  }

  private fun seedSimpleNightstandSession(
    store: SmartSleepTelemetryStore,
    sessionId: String,
    startEpoch: Long,
    durationSec: Int,
    trueSleepSec: Int,
    rescueSec: Int? = null,
  ) {
    store.openSession(sessionId, startEpoch, "book-habit", smartTimerActive = true, activationSource = TimerActivationSource.MANUAL)
    store.appendFrames1Hz(sessionId, (0 until durationSec).map { sec -> baseFrame(elapsedMs = sec * 1_000L) })
    if (rescueSec != null) {
      store.recordAwakeRescue(sessionId, rescueSec * 1_000L)
    }
    store.markUnrescuedExpiry(sessionId, appliedExtraRewindMinutes = 0)
    val endEpoch = startEpoch + durationSec * 1_000L
    store.closeSession(sessionId, endEpoch, SmartSleepSurface.NIGHTSTAND)
    store.recordPostResumeManualSeek(
      bookId = "book-habit",
      resumeEpochMs = endEpoch + 6 * 3_600_000L,
      netSeekSecondsWithin3Min = (trueSleepSec - durationSec).toDouble(),
      alreadyRewoundSeconds = 0.0,
    )
  }

  private fun simulateNightstandTriggerSec(
    resolved: org.grakovne.lissen.domain.ResolvedSmartSleepThresholds,
    durationSec: Int,
  ): Int? {
    val engine = SmartSleepScoreEngine(resolved)
    for (sec in 0 until durationSec) {
      val actions =
        engine.onSignal(
          SmartSleepSignalSnapshot(
            elapsedRealtimeMs = sec * 1_000L,
            localMinuteOfDay = 23 * 60,
            screenInteractive = false,
            linearAccelRms3s = 0.01f,
            linearAccelP9560s = 0.02f,
            linearAccelPeak = 0.02f,
            networkTransport = NetworkTransport.OTHER,
          ),
        )
      if (actions.any { it is SmartSleepAction.StartCanaryFade }) return sec
    }
    return null
  }

  private fun simulateMattressTriggerSec(
    resolved: org.grakovne.lissen.domain.ResolvedSmartSleepThresholds,
    durationSec: Int,
    engine: SmartSleepScoreEngine = SmartSleepScoreEngine(resolved),
  ): Int? {
    for (sec in 0 until durationSec) {
      val isToss = sec in 180..182 || sec in 420..422
      val actions =
        engine.onSignal(
          SmartSleepSignalSnapshot(
            elapsedRealtimeMs = sec * 1_000L,
            localMinuteOfDay = (23 * 60 + sec / 60) % 1_440,
            screenInteractive = false,
            linearAccelRms3s = if (isToss) 0.16f else 0.01f,
            linearAccelP9560s = if (isToss) 0.25f else 0.02f,
            linearAccelPeak = if (isToss) 0.55f else 0.02f,
            mattressTossSustained = isToss,
            lux = 1.0f,
            isDndActive = true,
            hoursUntilNextWakeAlarm = 7.0f,
            isFaceDown = true,
            volumeFraction = 0.15f,
            screenBrightness = 0.04f,
            minutesSinceLastUnlock = sec / 60f,
            networkTransport = NetworkTransport.OTHER,
          ),
        )
      if (actions.any { it is SmartSleepAction.StartCanaryFade }) return sec
    }
    return null
  }

  private fun baseFrame(
    elapsedMs: Long,
    localMinuteOfDay: Int = 23 * 60,
    lux: Float? = null,
    linearAccelRms1s: Float = 0.01f,
    linearAccelRms3s: Float = 0.01f,
    linearAccelP9560s: Float = 0.02f,
    linearAccelPeak: Float = 0.02f,
    gyroRms3s: Float? = null,
    isFaceDown: Boolean = false,
    chargingType: ChargingType = ChargingType.NONE,
    dndActive: Boolean = false,
    minutesToNextAlarm: Int? = null,
    volumeFraction: Float = 0.5f,
    screenBrightness: Float? = null,
    secondsSinceUnlock: Int = 0,
    networkTransport: NetworkTransport = NetworkTransport.OTHER,
    airplaneMode: Boolean = false,
    pressureHpa: Float? = null,
    speedKmh: Float? = null,
    audioRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    playbackSpeed: Float = 1.0f,
  ): TelemetryFrame1Hz =
    TelemetryFrame1Hz(
      elapsedMs = elapsedMs,
      lux = lux,
      linearAccelRms1s = linearAccelRms1s,
      linearAccelRms3s = linearAccelRms3s,
      linearAccelP9560s = linearAccelP9560s,
      linearAccelPeak = linearAccelPeak,
      gyroRms1s = gyroRms3s,
      gyroRms3s = gyroRms3s,
      gravityZ = if (isFaceDown) -9.81f else 9.81f,
      isFaceDown = isFaceDown,
      chargingTypeOrdinal = chargingType.ordinal,
      batteryPercent = 80,
      batteryTempDeciC = 280,
      dndActive = dndActive,
      minutesToNextAlarm = minutesToNextAlarm,
      localMinuteOfDay = localMinuteOfDay,
      dayOfWeek = 1,
      utcOffsetMinutes = 0,
      volumeFraction = volumeFraction,
      audioRoute = audioRoute,
      screenInteractive = false,
      deviceLocked = true,
      screenBrightness = screenBrightness,
      secondsSinceUnlock = secondsSinceUnlock,
      networkTransport = networkTransport,
      airplaneMode = airplaneMode,
      pressureHpa = pressureHpa,
      inCarMode = false,
      speedKmh = speedKmh,
      playbackSpeed = playbackSpeed,
      stepCountDelta = 0,
      readiness = 0f,
      phase = SmartSleepPhase.CALIBRATING,
      surface = SmartSleepSurface.UNKNOWN,
    )

  private fun gravityShakeBurst(
    peakMs2: Float,
    startElapsedMs: Long,
  ): ImuBurstWindow {
    // 20 Hz samples with 9.807 m/s^2 gravity on Z + gentle oscillatory shake on X (auto-triggers HighPassGravityFilter)
    val samples =
      (0 until 30).map { i ->
        val axMm =
          if (i in 10..20) {
            (sin(i * 1.6) * peakMs2 * 1_000.0).toInt().toShort()
          } else {
            0
          }
        ImuSample20Hz(50, axMm, 0, 9807, 0, 0, 0, 9807, 0)
      }
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
      startElapsedMs = startElapsedMs,
      samples = samples,
    )
  }

  private fun gravityTossBurst(
    peakMs2: Float,
    startElapsedMs: Long,
  ): ImuBurstWindow {
    val peakMm = (peakMs2 * 1_000f).toInt().toShort()
    val samples =
      (0 until 20).map { i ->
        val axMm = if (i in 10..12) peakMm else 0
        ImuSample20Hz(50, axMm, 0, 9807, 0, 0, 0, 9807, 0)
      }
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.MATTRESS_TOSS_RESET,
      startElapsedMs = startElapsedMs,
      samples = samples,
    )
  }

  private fun gravityMotionBurst(
    accelMs2: Float,
    gyroRadS: Float,
    startElapsedMs: Long,
  ): ImuBurstWindow {
    val aMm = (accelMs2 * 1_000f).toInt().toShort()
    val gMrad = (gyroRadS * 1_000f).toInt().toShort()
    val samples =
      (0 until 20).map { i ->
        val sign = if (i % 2 == 0) 1 else -1
        ImuSample20Hz(50, (sign * aMm).toShort(), 0, 9807, gMrad, 0, 0, 9807, 0)
      }
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.SCREEN_WAKE_RESCUE,
      startElapsedMs = startElapsedMs,
      samples = samples,
    )
  }

  private fun readKnob(
    state: SmartSleepLearnedState,
    key: SmartSleepThresholdKey,
  ): Float? =
    when (key) {
      SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> state.scheduleStartMinutes?.toFloat()
      SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> state.scheduleEndMinutes?.toFloat()
      SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> state.nightstandBaseMinutes?.toFloat()
      SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> state.mattressStillnessMinutes?.toFloat()
      SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> state.mattressTossThresholdMs2
      SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> state.handheldTremorRmsMs2
      SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> state.gyroHandheldThresholdRadS
      SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> state.darkLuxThreshold
      SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> state.brightLuxThreshold
      SmartSleepThresholdKey.CANARY_FADE_SECONDS -> state.canaryFadeSeconds?.toFloat()
      SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> state.shakeThresholdMs2
      SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> state.extraPreFadeRewindMinutes?.toFloat()
      SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> state.quietVolumeThreshold
      SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> state.dimScreenThreshold
      SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> state.alarmProximityMaxHours?.toFloat()
      SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> state.lockDurationRampMinutes?.toFloat()
      SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> state.speedThresholdKmh
      SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> state.cabinPressureThresholdHpa
      SmartSleepThresholdKey.DARK_LUX_BOOST -> state.darkLuxBoost
      SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> state.brightLuxSlowdown
      SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> state.circadianNightBoost
      SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> state.daytimeSlowdown
      SmartSleepThresholdKey.CHARGING_BOOST -> state.chargingBoost
      SmartSleepThresholdKey.DND_BOOST -> state.dndBoost
      SmartSleepThresholdKey.NEXT_ALARM_BOOST -> state.nextAlarmBoost
      SmartSleepThresholdKey.FACE_DOWN_BOOST -> state.faceDownBoost
      SmartSleepThresholdKey.QUIET_DIM_BOOST -> state.quietDimBoost
      SmartSleepThresholdKey.LOCK_DURATION_BOOST -> state.lockDurationBoost
      SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> state.wifiFlightBoost
      SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> state.cellularSlowdown
      SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> state.bluetoothAudioBoost
      SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> state.speakerLoudSlowdown
    }

  private fun withOnlyKnobLocked(
    settings: SleepTimerSettings,
    key: SmartSleepThresholdKey,
  ): SleepTimerSettings =
    when (key) {
      SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> {
        settings.copy(scheduleStartMinutes = settings.scheduleStartMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> {
        settings.copy(scheduleEndMinutes = settings.scheduleEndMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
        settings.copy(nightstandBaseMinutes = settings.nightstandBaseMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
        settings.copy(mattressStillnessMinutes = settings.mattressStillnessMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
        settings.copy(mattressTossThresholdMs2 = settings.mattressTossThresholdMs2.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
        settings.copy(handheldTremorRmsMs2 = settings.handheldTremorRmsMs2.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
        settings.copy(gyroHandheldThresholdRadS = settings.gyroHandheldThresholdRadS.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
        settings.copy(darkLuxThreshold = settings.darkLuxThreshold.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
        settings.copy(brightLuxThreshold = settings.brightLuxThreshold.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CANARY_FADE_SECONDS -> {
        settings.copy(canaryFadeSeconds = settings.canaryFadeSeconds.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> {
        settings.copy(shakeThresholdMs2 = settings.shakeThresholdMs2.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> {
        settings.copy(extraPreFadeRewindMinutes = settings.extraPreFadeRewindMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
        settings.copy(quietVolumeThreshold = settings.quietVolumeThreshold.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
        settings.copy(dimScreenThreshold = settings.dimScreenThreshold.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
        settings.copy(alarmProximityMaxHours = settings.alarmProximityMaxHours.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
        settings.copy(lockDurationRampMinutes = settings.lockDurationRampMinutes.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
        settings.copy(speedThresholdKmh = settings.speedThresholdKmh.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
        settings.copy(cabinPressureThresholdHpa = settings.cabinPressureThresholdHpa.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.DARK_LUX_BOOST -> {
        settings.copy(darkLuxBoost = settings.darkLuxBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> {
        settings.copy(brightLuxSlowdown = settings.brightLuxSlowdown.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> {
        settings.copy(circadianNightBoost = settings.circadianNightBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> {
        settings.copy(daytimeSlowdown = settings.daytimeSlowdown.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CHARGING_BOOST -> {
        settings.copy(chargingBoost = settings.chargingBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.DND_BOOST -> {
        settings.copy(dndBoost = settings.dndBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.NEXT_ALARM_BOOST -> {
        settings.copy(nextAlarmBoost = settings.nextAlarmBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.FACE_DOWN_BOOST -> {
        settings.copy(faceDownBoost = settings.faceDownBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.QUIET_DIM_BOOST -> {
        settings.copy(quietDimBoost = settings.quietDimBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.LOCK_DURATION_BOOST -> {
        settings.copy(lockDurationBoost = settings.lockDurationBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> {
        settings.copy(wifiFlightBoost = settings.wifiFlightBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> {
        settings.copy(cellularSlowdown = settings.cellularSlowdown.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> {
        settings.copy(bluetoothAudioBoost = settings.bluetoothAudioBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
        settings.copy(speakerLoudSlowdown = settings.speakerLoudSlowdown.copy(learnEnabled = false))
      }
    }

  private companion object {
    const val TEN_GB = 10L * 1024L * 1024L * 1024L
    const val DAY_MS = 86_400_000L
  }
}
