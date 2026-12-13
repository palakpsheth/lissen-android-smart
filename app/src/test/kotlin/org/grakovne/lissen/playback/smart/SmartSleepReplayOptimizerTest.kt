package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.RecordedSleepSessionManifest
import org.grakovne.lissen.domain.ReplayableSessionRecord
import org.grakovne.lissen.domain.SessionOutcomeLabel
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class SmartSleepReplayOptimizerTest {
  private val optimizer = SmartSleepReplayOptimizer()
  private val nowEpochMs = 1_750_000_000_000L

  @Test
  fun `recovers known synthetic thresholds across 15 simulated labeled nights and reduces loss`() {
    val trueNightstandMinutes = 34
    val settings = SleepTimerSettings.Default // default nightstandBaseMinutes = 20
    val sessions =
      (1..15).map { dayIndex ->
        syntheticNightstandSession(
          id = "night-$dayIndex",
          ageDays = dayIndex,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = trueNightstandMinutes * 60_000L,
        )
      }

    val result = optimizer.optimize(settings, SmartSleepLearnedState.Empty, sessions, nowEpochMs)

    assertEquals(15, result.sessionsEvaluated)
    assertTrue(result.finalLoss < result.initialLoss, "Expected finalLoss < initialLoss (${result.finalLoss} vs ${result.initialLoss})")
    assertTrue(result.optimizedKnobsCount >= 1)
    val recovered = result.updatedState.nightstandBaseMinutes
    assertNotNull(recovered)
    assertTrue(
      abs(recovered!! - trueNightstandMinutes) <= 2,
      "Expected recovered nightstandBaseMinutes near $trueNightstandMinutes, got $recovered",
    )
  }

  @Test
  fun `enforces 3x premature-fade asymmetry against right-censored awake rescues`() {
    val settings = SleepTimerSettings.Default

    // Symmetric pair of single-session evaluations: 5 min premature vs 5 min late
    val prematureSession =
      syntheticNightstandSession(
        id = "premature",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 25 * 60_000L,
        awakeRescueElapsedMsList = listOf(22 * 60_000L),
      )
    val lateSession =
      syntheticNightstandSession(
        id = "late",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 15 * 60_000L,
      )

    val prematureLoss = optimizer.optimize(settings, SmartSleepLearnedState.Empty, listOf(prematureSession), nowEpochMs).initialLoss
    val lateLoss = optimizer.optimize(settings, SmartSleepLearnedState.Empty, listOf(lateSession), nowEpochMs).initialLoss
    assertTrue(
      prematureLoss > lateLoss * 2.5f,
      "Expected >= 3x premature-trigger penalty ($prematureLoss vs $lateLoss)",
    )

    // Across 6 nights with awake rescue at 26 min, optimizer pushes nightstandBaseMinutes past 26 min
    val rescueNights =
      (1..6).map { i ->
        syntheticNightstandSession(
          id = "rescue-$i",
          ageDays = i,
          durationSeconds = 2_400,
          inferredTrueSleepElapsedMs = null,
          outcomeType = SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE,
          awakeRescueElapsedMsList = listOf(26 * 60_000L),
        )
      }
    val res = optimizer.optimize(settings, SmartSleepLearnedState.Empty, rescueNights, nowEpochMs)
    assertTrue(res.finalLoss < res.initialLoss)
    assertTrue((res.updatedState.nightstandBaseMinutes ?: 20) >= 27)
  }

  @Test
  fun `holds learnEnabled false knobs strictly immutable`() {
    val settings =
      SleepTimerSettings.Default.copy(
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = false),
      )
    val priorLearned = SmartSleepLearnedState(nightstandBaseMinutes = 25)
    val sessions =
      (1..10).map { i ->
        syntheticNightstandSession(
          id = "locked-$i",
          ageDays = i,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = 36 * 60_000L,
          chargingType = ChargingType.AC,
        )
      }

    val result = optimizer.optimize(settings, priorLearned, sessions, nowEpochMs)

    assertEquals(25, result.updatedState.nightstandBaseMinutes)
    // Resolved value still strictly pins to manualValue = 20
    assertEquals(20, settings.resolve(result.updatedState).nightstandBaseMinutes)
  }

  @Test
  fun `enforces cold-start burn-in for N less than 3 and multiplier burn-in for N less than 5`() {
    val settings = SleepTimerSettings.Default

    val twoNights =
      (1..2).map { i ->
        syntheticNightstandSession(
          id = "cold-$i",
          ageDays = i,
          durationSeconds = 3_600,
          inferredTrueSleepElapsedMs = 55 * 60_000L,
          chargingType = ChargingType.AC,
        )
      }
    val coldResult = optimizer.optimize(settings, SmartSleepLearnedState.Empty, twoNights, nowEpochMs)
    assertEquals(2, coldResult.sessionsEvaluated)
    assertEquals(0, coldResult.optimizedKnobsCount)
    assertNull(coldResult.updatedState.nightstandBaseMinutes)
    assertNull(coldResult.updatedState.chargingBoost)

    // 4 nights: thresholds can optimize (N >= 3), multipliers stay untouched (N < 5)
    val fourNights =
      (1..4).map { i ->
        syntheticNightstandSession(
          id = "warm-$i",
          ageDays = i,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = 32 * 60_000L,
          chargingType = ChargingType.AC,
        )
      }
    val fourResult = optimizer.optimize(settings, SmartSleepLearnedState.Empty, fourNights, nowEpochMs)
    assertEquals(4, fourResult.sessionsEvaluated)
    assertNotNull(fourResult.updatedState.nightstandBaseMinutes)
    assertNull(fourResult.updatedState.chargingBoost)
  }

  @Test
  fun `evaluates 20Hz IMU bursts for shakeThresholdMs2 with N_min 2 burn-in`() {
    val settings = SleepTimerSettings.Default
    val singleBurstSession =
      listOf(
        syntheticNightstandSession(
          id = "burst-1",
          ageDays = 1,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          bursts = listOf(syntheticShakeBurst(peakMs2 = 4.6f)),
          events =
            listOf(
              TelemetryDiscreteEvent(elapsedMs = 1_200_000L, epochMs = nowEpochMs - 60_000L, type = SmartSleepEventType.CANARY_FADE_START),
              TelemetryDiscreteEvent(elapsedMs = 1_240_000L, epochMs = nowEpochMs - 20_000L, type = SmartSleepEventType.SHAKE_RESCUE),
            ),
        ),
      )

    val oneBurstResult = optimizer.optimize(settings, SmartSleepLearnedState.Empty, singleBurstSession, nowEpochMs)
    assertNull(oneBurstResult.updatedState.shakeThresholdMs2)

    val twoBurstSessions =
      (1..2).map { i ->
        syntheticNightstandSession(
          id = "burst-$i",
          ageDays = i,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          bursts = listOf(syntheticShakeBurst(peakMs2 = 4.8f)),
          events =
            listOf(
              TelemetryDiscreteEvent(elapsedMs = 1_200_000L, epochMs = nowEpochMs - 60_000L, type = SmartSleepEventType.CANARY_FADE_START),
              TelemetryDiscreteEvent(elapsedMs = 1_255_000L, epochMs = nowEpochMs - 5_000L, type = SmartSleepEventType.SHAKE_RESCUE),
            ),
        )
      }
    val twoBurstResult = optimizer.optimize(settings, SmartSleepLearnedState.Empty, twoBurstSessions, nowEpochMs)
    assertNotNull(twoBurstResult.updatedState.shakeThresholdMs2)
    assertTrue(twoBurstResult.updatedState.shakeThresholdMs2!! < SleepTimerSettings.DEFAULT_SHAKE_THRESHOLD_MS2)
    assertNotNull(twoBurstResult.updatedState.canaryFadeSeconds)
    assertTrue(twoBurstResult.updatedState.canaryFadeSeconds!! > SleepTimerSettings.DEFAULT_CANARY_FADE_SECONDS)
  }

  @Test
  fun `executes 90 synthetic 1-hour nights in under 500 ms on JVM`() {
    val settings = SleepTimerSettings.Default
    val sessions =
      (1..90).map { i ->
        syntheticNightstandSession(
          id = "perf-$i",
          ageDays = i,
          durationSeconds = 3_600,
          inferredTrueSleepElapsedMs = (24 + (i % 5)) * 60_000L,
          chargingType = if (i % 2 == 0) ChargingType.AC else ChargingType.NONE,
          lux = if (i % 3 == 0) 1.0f else null,
          audioRoute = if (i % 4 == 0) AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP else AudioOutputRoute.UNKNOWN,
        )
      }

    // One short warmup on 5 sessions so JIT compiles hot replay loop, then measure full 90-night run
    optimizer.optimize(settings, SmartSleepLearnedState.Empty, sessions.take(5), nowEpochMs)

    val startNs = System.nanoTime()
    val result = optimizer.optimize(settings, SmartSleepLearnedState.Empty, sessions, nowEpochMs)
    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

    assertEquals(90, result.sessionsEvaluated)
    assertTrue(result.finalLoss <= result.initialLoss)
    assertTrue(elapsedMs < 500L, "90 synthetic 1-hour nights took $elapsedMs ms (budget < 500 ms)")
  }

  @Test
  fun `coalesced fast replay matches step-by-step engine trigger time to exact millisecond`() {
    val settings = SleepTimerSettings.Default
    val resolved = settings.resolve(SmartSleepLearnedState.Empty)
    val session =
      syntheticNightstandSession(
        id = "parity-1",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 0L,
        chargingType = ChargingType.AC,
        lux = 1.0f,
        audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
      )

    // Reference step-by-step SmartSleepScoreEngine.onSignal
    val refEngine = SmartSleepScoreEngine(settings)
    var refTriggerMs: Long? = null
    for (f in session.frames1Hz) {
      val actions =
        refEngine.onSignal(
          SmartSleepSignalSnapshot(
            elapsedRealtimeMs = f.elapsedMs,
            localMinuteOfDay = f.localMinuteOfDay,
            screenInteractive = f.screenInteractive,
            linearAccelRms3s = f.linearAccelRms3s,
            linearAccelP9560s = f.linearAccelP9560s,
            linearAccelPeak = f.linearAccelPeak,
            mattressTossSustained = false,
            gyroRms3sRadS = f.gyroRms3s,
            lux = f.lux,
            chargingType = ChargingType.fromOrdinal(f.chargingTypeOrdinal),
            isDndActive = f.dndActive,
            hoursUntilNextWakeAlarm = f.minutesToNextAlarm?.let { it / 60f },
            isFaceDown = f.isFaceDown,
            volumeFraction = f.volumeFraction,
            screenBrightness = f.screenBrightness,
            minutesSinceLastUnlock = f.secondsSinceUnlock / 60f,
            networkTransport = f.networkTransport,
            airplaneMode = f.airplaneMode,
            pressureHpa = f.pressureHpa,
            inCarMode = f.inCarMode,
            hasLocationPermission = f.speedKmh != null,
            speedKmh = f.speedKmh,
            audioRoute = f.audioRoute,
            stepsInLast10s = 0,
            hardwareStationary = false,
          ),
        )
      if (actions.any { it is SmartSleepAction.StartCanaryFade }) {
        refTriggerMs = f.elapsedMs
        break
      }
    }
    assertNotNull(refTriggerMs)

    // Fast coalesced engine run
    val fastEngine = SmartSleepScoreEngine(resolved)
    val fastTriggerMs =
      fastEngine.evaluateConstantRun(
        startElapsedMs = 0L,
        stepDtMs = 1_000L,
        stepCount = 2_400,
        localMinuteOfDay = 23 * 60,
        screenInteractive = false,
        linearAccelRms3s = 0.01f,
        linearAccelP9560s = 0.02f,
        linearAccelPeak = 0.02f,
        mattressTossSustained = false,
        gyroRms3sRadS = Float.NaN,
        lux = 1.0f,
        chargingTypeOrdinal = ChargingType.AC.ordinal,
        isDndActive = false,
        hoursUntilNextWakeAlarm = Float.NaN,
        isFaceDown = false,
        volumeFraction = 0.5f,
        screenBrightness = Float.NaN,
        minutesSinceLastUnlock = 0f,
        networkTransportOrdinal = NetworkTransport.OTHER.ordinal,
        airplaneMode = false,
        pressureHpa = Float.NaN,
        inCarMode = false,
        hasLocationPermission = false,
        speedKmh = Float.NaN,
        audioRouteOrdinal = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP.ordinal,
        stepsInLast10s = 0,
        hardwareStationary = false,
      )
    assertEquals(refTriggerMs, fastTriggerMs)
  }

  @Test
  fun `multi-phase parity matches step-by-step engine across HANDHELD_ACTIVE in dark, put-down, and mattress toss`() {
    val settings =
      SleepTimerSettings(
        darkLuxBoost = LearnableFloat(1.40f),
        mattressStillnessMinutes = LearnableInt(10),
      )
    val resolved = settings.resolve()

    // Phase 1 (0..29s): HANDHELD_ACTIVE in dark -> commits LIGHT_DARK during handheld
    // Phase 2 (30..54s): put-down for 25s -> passes 15s settle window
    // Phase 3 (55..57s): sustained mattress toss -> classifies MATTRESS and resets readiness
    // Phase 4 (58..1800s): stillness on mattress until canary fade triggers
    val frames = ArrayList<TelemetryFrame1Hz>(1_800)
    for (sec in 0 until 1_800) {
      val handheld = sec < 30
      val toss = sec in 55..57
      frames.add(
        TelemetryFrame1Hz(
          elapsedMs = sec * 1_000L,
          lux = 0.5f,
          linearAccelRms1s = if (toss) 0.15f else 0.01f,
          linearAccelRms3s = if (toss) 0.15f else 0.01f,
          linearAccelP9560s = if (toss) 0.25f else 0.02f,
          linearAccelPeak = if (toss) 0.45f else 0.02f,
          gyroRms1s = null,
          gyroRms3s = null,
          gravityZ = 9.81f,
          isFaceDown = false,
          chargingTypeOrdinal = ChargingType.NONE.ordinal,
          batteryPercent = 80,
          batteryTempDeciC = 280,
          dndActive = false,
          minutesToNextAlarm = null,
          localMinuteOfDay = 23 * 60,
          dayOfWeek = 1,
          utcOffsetMinutes = 0,
          volumeFraction = 0.5f,
          audioRoute = AudioOutputRoute.UNKNOWN,
          screenInteractive = handheld,
          deviceLocked = !handheld,
          screenBrightness = null,
          secondsSinceUnlock = 0,
          networkTransport = NetworkTransport.OTHER,
          airplaneMode = false,
          pressureHpa = null,
          inCarMode = false,
          speedKmh = null,
          playbackSpeed = 1.0f,
          stepCountDelta = 0,
          readiness = 0f,
          phase = SmartSleepPhase.CALIBRATING,
          surface = SmartSleepSurface.UNKNOWN,
        ),
      )
    }

    val refEngine = SmartSleepScoreEngine(resolved)
    var refTriggerMs: Long? = null
    var refReadinessAfterPutDown = 0f
    var refMultiplierOnFirstPutDown = 0f
    for (f in frames) {
      val tossSustained =
        !f.screenInteractive &&
          f.linearAccelRms3s <= resolved.handheldTremorRmsMs2 &&
          f.linearAccelPeak >= resolved.mattressTossThresholdMs2 &&
          f.linearAccelRms1s >= resolved.mattressTossThresholdMs2 * 0.4f
      val actions =
        refEngine.onSignal(
          SmartSleepSignalSnapshot(
            elapsedRealtimeMs = f.elapsedMs,
            localMinuteOfDay = f.localMinuteOfDay,
            screenInteractive = f.screenInteractive,
            linearAccelRms3s = f.linearAccelRms3s,
            linearAccelP9560s = f.linearAccelP9560s,
            linearAccelPeak = f.linearAccelPeak,
            mattressTossSustained = tossSustained,
            gyroRms3sRadS = f.gyroRms3s,
            lux = f.lux,
            chargingType = ChargingType.NONE,
            isDndActive = false,
            hoursUntilNextWakeAlarm = null,
            isFaceDown = false,
            volumeFraction = f.volumeFraction,
            screenBrightness = null,
            minutesSinceLastUnlock = 0f,
            networkTransport = NetworkTransport.OTHER,
            airplaneMode = false,
            pressureHpa = null,
            inCarMode = false,
            hasLocationPermission = false,
            speedKmh = null,
            audioRoute = AudioOutputRoute.UNKNOWN,
            stepsInLast10s = 0,
            hardwareStationary = false,
          ),
        )
      if (f.elapsedMs == 30_000L) {
        refMultiplierOnFirstPutDown = refEngine.lastMultiplier
      }
      if (f.elapsedMs == 54_000L) {
        refReadinessAfterPutDown = refEngine.readiness
      }
      if (actions.any { it is SmartSleepAction.StartCanaryFade }) {
        refTriggerMs = f.elapsedMs
        break
      }
    }
    assertNotNull(refTriggerMs)
    assertEquals(1.40f, refMultiplierOnFirstPutDown, 1e-4f)
    assertEquals(SmartSleepSurface.MATTRESS, refEngine.surface)

    val fastEngine = SmartSleepScoreEngine(resolved)
    val runs =
      listOf(
        Triple(0L, 30, Triple(true, 0.01f, false)),
        Triple(30_000L, 25, Triple(false, 0.01f, false)),
        Triple(55_000L, 3, Triple(false, 0.15f, true)),
        Triple(58_000L, 1_742, Triple(false, 0.01f, false)),
      )
    var fastTriggerMs: Long? = null
    for ((idx, run) in runs.withIndex()) {
      val (startMs, count, state) = run
      val (interactive, rms3s, toss) = state
      val trig =
        fastEngine.evaluateConstantRun(
          startElapsedMs = startMs,
          stepDtMs = 1_000L,
          stepCount = count,
          localMinuteOfDay = 23 * 60,
          screenInteractive = interactive,
          linearAccelRms3s = rms3s,
          linearAccelP9560s = if (toss) 0.25f else 0.02f,
          linearAccelPeak = if (toss) 0.45f else 0.02f,
          mattressTossSustained = toss,
          gyroRms3sRadS = Float.NaN,
          lux = 0.5f,
          chargingTypeOrdinal = ChargingType.NONE.ordinal,
          isDndActive = false,
          hoursUntilNextWakeAlarm = Float.NaN,
          isFaceDown = false,
          volumeFraction = 0.5f,
          screenBrightness = Float.NaN,
          minutesSinceLastUnlock = 0f,
          networkTransportOrdinal = NetworkTransport.OTHER.ordinal,
          airplaneMode = false,
          pressureHpa = Float.NaN,
          inCarMode = false,
          hasLocationPermission = false,
          speedKmh = Float.NaN,
          audioRouteOrdinal = AudioOutputRoute.UNKNOWN.ordinal,
          stepsInLast10s = 0,
          hardwareStationary = false,
        )
      if (idx == 1) {
        assertEquals(refMultiplierOnFirstPutDown, fastEngine.lastMultiplier, 1e-4f)
        assertEquals(refReadinessAfterPutDown, fastEngine.readiness, 1e-5f)
      }
      if (trig != Long.MIN_VALUE) {
        fastTriggerMs = trig
        break
      }
    }

    assertEquals(refTriggerMs, fastTriggerMs)
    assertEquals(SmartSleepSurface.MATTRESS, fastEngine.surface)
  }

  @Test
  fun `holds locked burst-DSP, multiplier, and brightLux knobs immutable while capping darkLux`() {
    val settings =
      SleepTimerSettings(
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = false),
        shakeThresholdMs2 = LearnableFloat(manualValue = 5.5f, learnEnabled = false),
        canaryFadeSeconds = LearnableInt(manualValue = 45, learnEnabled = false),
        mattressTossThresholdMs2 = LearnableFloat(manualValue = 0.20f, learnEnabled = false),
        chargingBoost = LearnableFloat(manualValue = 1.20f, learnEnabled = false),
        brightLuxThreshold = LearnableFloat(manualValue = 15.0f, learnEnabled = false),
        darkLuxThreshold = LearnableFloat(manualValue = 3.0f, learnEnabled = true),
        darkLuxBoost = LearnableFloat(manualValue = 1.60f, learnEnabled = false),
      )
    val priorLearned =
      SmartSleepLearnedState(
        shakeThresholdMs2 = 6.1f,
        canaryFadeSeconds = 52,
        mattressTossThresholdMs2 = 0.24f,
        chargingBoost = 1.35f,
        brightLuxThreshold = 12.0f,
        darkLuxThreshold = 5.0f,
      )
    val sessions =
      (1..8).map { i ->
        syntheticNightstandSession(
          id = "multi-lock-$i",
          ageDays = i,
          durationSeconds = 2_400,
          inferredTrueSleepElapsedMs = 11 * 60_000L,
          chargingType = ChargingType.AC,
          lux = 8.0f,
          bursts =
            listOf(
              syntheticShakeBurst(peakMs2 = 4.5f),
              syntheticTossBurst(peakMs2 = 0.80f),
            ),
          events =
            listOf(
              TelemetryDiscreteEvent(elapsedMs = 1_000_000L, epochMs = nowEpochMs - 60_000L, type = SmartSleepEventType.CANARY_FADE_START),
              TelemetryDiscreteEvent(elapsedMs = 1_055_000L, epochMs = nowEpochMs - 5_000L, type = SmartSleepEventType.SHAKE_RESCUE),
            ),
        )
      }

    val result = optimizer.optimize(settings, priorLearned, sessions, nowEpochMs)
    val updated = result.updatedState

    assertEquals(6.1f, updated.shakeThresholdMs2)
    assertEquals(52, updated.canaryFadeSeconds)
    assertEquals(0.24f, updated.mattressTossThresholdMs2)
    assertEquals(1.35f, updated.chargingBoost)
    assertEquals(12.0f, updated.brightLuxThreshold)
    assertTrue(
      (updated.darkLuxThreshold ?: 0f) <= 15.0f / SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO + 1e-4f,
      "Expected darkLuxThreshold <= 6.0f when brightLux locked at 15f, got ${updated.darkLuxThreshold}",
    )
    assertEquals(15.0f, settings.resolve(updated).brightLuxThreshold, 1e-4f)
  }

  @Test
  fun `custom schedule 20_00 to 04_00 optimizes circadianNightBoost at 22_30 and daytimeSlowdown at 04_30`() {
    val customSettings =
      SleepTimerSettings(
        scheduleStartMinutes = LearnableInt(20 * 60),
        scheduleEndMinutes = LearnableInt(4 * 60),
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = false),
      )

    // 22:30 is core night for 20:00..04:00 (midpoint 00:00 +/- 2h = 22:00..02:00)
    val coreNightSessions =
      (1..6).map { i ->
        syntheticNightstandSession(
          id = "custom-core-$i",
          ageDays = i,
          durationSeconds = 2_400,
          inferredTrueSleepElapsedMs = 12 * 60_000L,
          localMinuteOfDay = 22 * 60 + 30,
        )
      }
    val coreResult = optimizer.optimize(customSettings, SmartSleepLearnedState.Empty, coreNightSessions, nowEpochMs)
    assertNotNull(coreResult.updatedState.circadianNightBoost)
    assertTrue(coreResult.updatedState.circadianNightBoost!! > SleepTimerSettings.DEFAULT_CIRCADIAN_NIGHT_BOOST)
    assertTrue(coreResult.finalLoss < coreResult.initialLoss)

    // 04:30 is outside 20:00..04:00 schedule (daytime slowdown applies)
    val daytimeSessions =
      (1..6).map { i ->
        syntheticNightstandSession(
          id = "custom-day-$i",
          ageDays = i,
          durationSeconds = 3_000,
          inferredTrueSleepElapsedMs = 36 * 60_000L,
          localMinuteOfDay = 4 * 60 + 30,
        )
      }
    val dayResult = optimizer.optimize(customSettings, SmartSleepLearnedState.Empty, daytimeSessions, nowEpochMs)
    assertNotNull(dayResult.updatedState.daytimeSlowdown)
    assertTrue(dayResult.updatedState.daytimeSlowdown!! < SleepTimerSettings.DEFAULT_DAYTIME_SLOWDOWN)
    assertTrue(dayResult.finalLoss < dayResult.initialLoss)
  }

  @Test
  fun `marks high-speed flights for wifiFlightBoost and calibrates localGroundPressureHpa from stationary Wi-Fi`() {
    val flightSettings =
      SleepTimerSettings(
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = false),
      )
    val flightSessions =
      (1..6).map { i ->
        syntheticNightstandSession(
          id = "fast-flight-$i",
          ageDays = i,
          durationSeconds = 2_400,
          inferredTrueSleepElapsedMs = 13 * 60_000L,
          networkTransport = NetworkTransport.OTHER,
          speedKmh = 300f,
        )
      }
    val flightResult = optimizer.optimize(flightSettings, SmartSleepLearnedState.Empty, flightSessions, nowEpochMs)
    assertNotNull(flightResult.updatedState.wifiFlightBoost)
    assertTrue(flightResult.updatedState.wifiFlightBoost!! > SleepTimerSettings.DEFAULT_WIFI_FLIGHT_BOOST)
    assertTrue(flightResult.finalLoss < flightResult.initialLoss)

    // Calibrate localGroundPressureHpa from stationary Bogota Wi-Fi (745 hPa, speed 0) and reject in-flight Wi-Fi (780 hPa, speed null)
    val bogotaSession =
      syntheticNightstandSession(
        id = "bogota-ground",
        ageDays = 2,
        durationSeconds = 60,
        inferredTrueSleepElapsedMs = 20 * 60_000L,
        networkTransport = NetworkTransport.WIFI,
        pressureHpa = 745f,
        speedKmh = 0f,
      )
    val inFlightWifiSession =
      syntheticNightstandSession(
        id = "inflight-wifi",
        ageDays = 1,
        durationSeconds = 60,
        inferredTrueSleepElapsedMs = 20 * 60_000L,
        networkTransport = NetworkTransport.WIFI,
        pressureHpa = 780f,
        speedKmh = null,
      )
    val groundResult =
      optimizer.optimize(
        settings = SleepTimerSettings.Default,
        currentLearned = SmartSleepLearnedState.Empty,
        sessions = listOf(bogotaSession, inFlightWifiSession),
        nowEpochMs = nowEpochMs,
      )
    assertEquals(745f, groundResult.updatedState.localGroundPressureHpa)
  }

  @Test
  fun `blocks motion burst refinement below 3 sessions, handles empty bursts, and reverts burst-DSP loss regression`() {
    // 1. N = 2 sessions with 2 toss + 2 motion bursts must NOT bypass N_min = 3 burn-in
    val twoSessionsWithBursts =
      (1..2).map { i ->
        syntheticNightstandSession(
          id = "burnin-burst-$i",
          ageDays = i,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          bursts =
            listOf(
              syntheticTossBurst(peakMs2 = 0.90f),
              syntheticMotionBurst(accelMs2 = 0.85f, gyroRadS = 0.14f),
              ImuBurstWindow(triggerEvent = SmartSleepEventType.SHAKE_RESCUE, startElapsedMs = 0L, samples = emptyList()),
            ),
        )
      }
    val burnInResult = optimizer.optimize(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, twoSessionsWithBursts, nowEpochMs)
    assertNull(burnInResult.updatedState.mattressTossThresholdMs2)
    assertNull(burnInResult.updatedState.handheldTremorRmsMs2)
    assertNull(burnInResult.updatedState.gyroHandheldThresholdRadS)

    // 2. When burst-DSP lowers handheldTremorRmsMs2 below session's resting RMS (0.30 m/s^2),
    // replay data loss jumps from ~0 (triggers at 20m) to untriggered and optimizer MUST revert
    // handheldTremorRmsMs2 while preserving valid mattressTossThresholdMs2 & shakeThresholdMs2 burst updates.
    val lockOtherSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        mattressTossThresholdMs2 = LearnableFloat(manualValue = 0.50f, learnEnabled = true),
        handheldTremorRmsMs2 = LearnableFloat(manualValue = 0.35f, learnEnabled = true),
        shakeThresholdMs2 = LearnableFloat(manualValue = 5.5f, learnEnabled = true),
      )
    val regressionSessions =
      (1..4).map { i ->
        syntheticNightstandSession(
          id = "burst-regress-$i",
          ageDays = i,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          linearAccelRms3s = 0.30f,
          bursts =
            listOf(
              syntheticMotionBurst(accelMs2 = 0.18f, gyroRadS = 0.0f),
              syntheticTossBurst(peakMs2 = 0.90f),
              syntheticShakeBurst(peakMs2 = 4.6f),
            ),
        )
      }
    val regressResult = optimizer.optimize(lockOtherSettings, SmartSleepLearnedState.Empty, regressionSessions, nowEpochMs)
    assertTrue(
      regressResult.initialLoss < 0.05f,
      "Expected baseline resting RMS 0.30 to trigger near 20m, got initialLoss=${regressResult.initialLoss}",
    )
    assertTrue(
      regressResult.finalLoss <= regressResult.initialLoss + 1e-5f,
      "Expected finalLoss (${regressResult.finalLoss}) <= initialLoss (${regressResult.initialLoss})",
    )
    assertNull(regressResult.updatedState.handheldTremorRmsMs2)
    assertNotNull(regressResult.updatedState.mattressTossThresholdMs2)
    assertNotNull(regressResult.updatedState.shakeThresholdMs2)
  }

  @Test
  fun `repeated optimize on static sessions with motion bursts is idempotent and enforces exact burn-in boundaries`() {
    // N = 0 empty list -> zero evaluation, zero mutation
    val emptyRes = optimizer.optimize(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, emptyList(), nowEpochMs)
    assertEquals(0, emptyRes.sessionsEvaluated)
    assertEquals(0, emptyRes.optimizedKnobsCount)

    // Exact N = 3 boundary -> thresholds unlock, multipliers stay null
    val threeSessions =
      (1..3).map { i ->
        syntheticNightstandSession(
          id = "exact3-$i",
          ageDays = i,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = 32 * 60_000L,
          chargingType = ChargingType.AC,
          bursts = listOf(syntheticTossBurst(peakMs2 = 0.80f), syntheticShakeBurst(peakMs2 = 4.8f)),
        )
      }
    val threeRes = optimizer.optimize(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, threeSessions, nowEpochMs)
    assertEquals(3, threeRes.sessionsEvaluated)
    assertNotNull(threeRes.updatedState.nightstandBaseMinutes)
    assertNull(threeRes.updatedState.chargingBoost)

    // Exact N = 5 boundary -> multipliers unlock, and immediate second optimize on same sessions is idempotent
    val fiveSessions =
      (1..5).map { i ->
        syntheticNightstandSession(
          id = "exact5-$i",
          ageDays = i,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = 34 * 60_000L,
          chargingType = ChargingType.AC,
          bursts = listOf(syntheticTossBurst(peakMs2 = 0.80f), syntheticShakeBurst(peakMs2 = 4.8f)),
        )
      }
    val first = optimizer.optimize(SleepTimerSettings.Default, SmartSleepLearnedState.Empty, fiveSessions, nowEpochMs)
    assertEquals(5, first.sessionsEvaluated)
    assertNotNull(first.updatedState.mattressTossThresholdMs2)
    assertNotNull(first.updatedState.shakeThresholdMs2)

    val second = optimizer.optimize(SleepTimerSettings.Default, first.updatedState, fiveSessions, nowEpochMs)
    assertEquals(0, second.optimizedKnobsCount, "Repeated optimize on static sessions must be idempotent")
    assertEquals(first.finalLoss, second.initialLoss, 1e-4f)
    assertEquals(first.finalLoss, second.finalLoss, 1e-4f)

    // Repeated optimize when burst DSP targets lie outside the initial trust radius must stay anchored
    // to manual settings and remain strictly idempotent across toss, handheld, gyro, shake, and canary fade.
    val wideBurstSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        mattressTossThresholdMs2 = LearnableFloat(manualValue = 0.20f, learnEnabled = true),
        handheldTremorRmsMs2 = LearnableFloat(manualValue = 0.20f, learnEnabled = true),
        gyroHandheldThresholdRadS = LearnableFloat(manualValue = 0.04f, learnEnabled = true),
        shakeThresholdMs2 = LearnableFloat(manualValue = 3.5f, learnEnabled = true),
        canaryFadeSeconds = LearnableInt(manualValue = 20, learnEnabled = true),
      )
    val wideBurstSessions =
      (1..4).map { i ->
        syntheticNightstandSession(
          id = "wide-burst-$i",
          ageDays = i,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          bursts =
            listOf(
              syntheticTossBurst(peakMs2 = 1.00f), // target = 0.70 > 0.20 + 0.35 trust radius
              syntheticMotionBurst(accelMs2 = 0.90f, gyroRadS = 0.22f), // targets > initial trust radii
              syntheticShakeBurst(peakMs2 = 10.0f), // target = 8.0 > 3.5 + 2.0 trust radius
            ),
          events =
            listOf(
              TelemetryDiscreteEvent(elapsedMs = 600_000L, epochMs = nowEpochMs - 60_000L, type = SmartSleepEventType.CANARY_FADE_START),
              TelemetryDiscreteEvent(elapsedMs = 660_000L, epochMs = nowEpochMs, type = SmartSleepEventType.SHAKE_RESCUE),
            ),
        )
      }
    val wideFirst = optimizer.optimize(wideBurstSettings, SmartSleepLearnedState.Empty, wideBurstSessions, nowEpochMs)
    assertEquals(0.55f, wideFirst.updatedState.mattressTossThresholdMs2!!, 1e-3f)
    assertEquals(0.60f, wideFirst.updatedState.handheldTremorRmsMs2!!, 1e-3f)
    assertEquals(0.14f, wideFirst.updatedState.gyroHandheldThresholdRadS!!, 1e-3f)
    assertEquals(5.5f, wideFirst.updatedState.shakeThresholdMs2!!, 1e-3f)
    assertEquals(50, wideFirst.updatedState.canaryFadeSeconds)

    val wideSecond = optimizer.optimize(wideBurstSettings, wideFirst.updatedState, wideBurstSessions, nowEpochMs)
    assertEquals(0, wideSecond.optimizedKnobsCount, "Repeated optimize with out-of-radius bursts must be idempotent")
    assertEquals(wideFirst.updatedState, wideSecond.updatedState)
  }

  @Test
  fun `DARK_LUX_THRESHOLD re-evaluates bright-only sessions via MASK_BRIGHT_LUX coupling`() {
    // darkLuxThreshold (10f) and brightLuxThreshold (25f) are both learnable; nightstandBaseMinutes is locked.
    // All sessions sit at lux=31f (> MAX_DARK_LUX_THRESHOLD=30f so MASK_DARK_LUX is 0; only MASK_BRIGHT_LUX is set).
    // Because DARK_LUX_THRESHOLD runs before BRIGHT_LUX_THRESHOLD, its first step (+3f -> 13f) pushes
    // coupled resolvedBrightLux = max(25f, 13 * 2.5 = 32.5f) > 31f, clearing brightLuxSlowdown on step 1.
    val settings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        darkLuxThreshold = LearnableFloat(manualValue = 10f, learnEnabled = true),
        brightLuxThreshold = LearnableFloat(manualValue = 25f, learnEnabled = true),
        brightLuxSlowdown = LearnableFloat(manualValue = 0.70f, learnEnabled = false),
      )
    val brightOnlySessions =
      (1..5).map { i ->
        syntheticNightstandSession(
          id = "bright-coupled-$i",
          ageDays = i,
          durationSeconds = 2_400,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          lux = 31f,
          localMinuteOfDay = 20 * 60, // outside core night so circadianNightBoost does not shift trigger
        )
      }

    val opt1 = optimizer.optimize(settings, SmartSleepLearnedState.Empty, brightOnlySessions, nowEpochMs)
    assertNotNull(opt1.updatedState.darkLuxThreshold, "Expected darkLuxThreshold to update on bright-only sessions")
    assertTrue(
      opt1.updatedState.darkLuxThreshold!! >= 12.5f,
      "Expected darkLuxThreshold >= 12.5f so coupled bright threshold exceeds 31 lux, got ${opt1.updatedState.darkLuxThreshold}",
    )
    assertTrue(opt1.finalLoss < opt1.initialLoss, "Expected loss drop (${opt1.initialLoss} -> ${opt1.finalLoss})")

    // Fresh evaluation from opt1.updatedState must agree exactly with opt1.finalLoss (no stale cached losses).
    val opt2 = optimizer.optimize(settings, opt1.updatedState, brightOnlySessions, nowEpochMs)
    assertEquals(opt1.finalLoss, opt2.initialLoss, 1e-4f)
  }

  @Test
  fun `rescue floor never shrinks below confirmed-awake rescue and avoids cliff at exact true sleep onset`() {
    val lockedSettings = SleepTimerSettings.Default.withAllLearnEnabled(false)

    // Case 1: User rescued awake at 22m, next morning rewound back to 15m (inferredTrueSleep < rescueMs).
    // Default 20m trigger fires BEFORE confirmed-awake 22m -> must still pay premature rescue penalty (> 3.0).
    val rewindPastRescue =
      syntheticNightstandSession(
        id = "rewind-past-rescue",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 15 * 60_000L,
        awakeRescueElapsedMsList = listOf(22 * 60_000L),
      )
    val noRescueSameSleep =
      syntheticNightstandSession(
        id = "no-rescue-same-sleep",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 15 * 60_000L,
      )
    val withRescueLoss = optimizer.optimize(lockedSettings, SmartSleepLearnedState.Empty, listOf(rewindPastRescue), nowEpochMs).initialLoss
    val withoutRescueLoss =
      optimizer.optimize(lockedSettings, SmartSleepLearnedState.Empty, listOf(noRescueSameSleep), nowEpochMs).initialLoss
    assertTrue(
      withRescueLoss > withoutRescueLoss + 3.0f,
      "Confirmed-awake rescue at 22m must still penalize 20m trigger even when rewind < rescue ($withRescueLoss vs $withoutRescueLoss)",
    )

    // Case 2: Rescue at 18m, true sleep at 20m (exact default trigger == 20m) -> zero +3.0 cliff at exact true sleep!
    val exactSleepAfterRescue =
      syntheticNightstandSession(
        id = "exact-sleep-after-rescue",
        ageDays = 1,
        durationSeconds = 2_400,
        inferredTrueSleepElapsedMs = 20 * 60_000L,
        awakeRescueElapsedMsList = listOf(18 * 60_000L),
      )
    val exactLoss = optimizer.optimize(lockedSettings, SmartSleepLearnedState.Empty, listOf(exactSleepAfterRescue), nowEpochMs).initialLoss
    assertTrue(
      exactLoss < 0.05f,
      "Exact sleep onset (20m) after 18m rescue must not suffer +3.0 rescue cliff, got $exactLoss",
    )
  }

  @Test
  fun `learns scheduleEndMinutes via midnight-wrap-safe circular mean respecting burn-in and learnEnabled`() {
    val onlyScheduleEndSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        scheduleEndMinutes = LearnableInt(manualValue = 6 * 60, learnEnabled = true),
      )

    // Base UTC midnight: 2025-06-01T00:00:00Z = 1_748_736_000_000L
    val baseMidnightUtc = 1_748_736_000_000L
    // UTC-7 (-420 min): local 07:30 = 14:30 UTC; 07:45 = 14:45 UTC; 08:00 = 15:00 UTC -> mean = 07:45 (465)
    val wakeLocalMinutes = listOf(7 * 60 + 30, 7 * 60 + 45, 8 * 60)
    val morningSessions =
      wakeLocalMinutes.mapIndexed { idx, localMin ->
        val dayStartUtc = baseMidnightUtc + idx * 86_400_000L
        val utcOffsetMin = -420
        val unlockUtc = dayStartUtc + (localMin - utcOffsetMin) * 60_000L
        syntheticNightstandSession(
          id = "wake-$idx",
          ageDays = idx + 1,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          outcomeType = SmartSleepOutcomeType.EXACT_HIT,
          utcOffsetMinutes = utcOffsetMin,
          morningUnlockEpochMs = unlockUtc,
          closedAtEpochMs = unlockUtc - 8L * 3_600_000L,
        )
      }

    // Cold-start burn-in: 2 sessions -> unchanged
    val cold = optimizer.optimize(onlyScheduleEndSettings, SmartSleepLearnedState.Empty, morningSessions.take(2), nowEpochMs)
    assertNull(cold.updatedState.scheduleEndMinutes)
    assertEquals(0, cold.optimizedKnobsCount)

    // 3 sessions -> learns 07:45 (465) and increments optimizedKnobsCount
    val learned = optimizer.optimize(onlyScheduleEndSettings, SmartSleepLearnedState.Empty, morningSessions, nowEpochMs)
    assertEquals(465, learned.updatedState.scheduleEndMinutes)
    assertEquals(1, learned.optimizedKnobsCount)

    // Disabled knob stays immutable
    val disabledSettings = onlyScheduleEndSettings.copy(scheduleEndMinutes = LearnableInt(6 * 60, learnEnabled = false))
    val disabled = optimizer.optimize(disabledSettings, SmartSleepLearnedState(scheduleEndMinutes = 390), morningSessions, nowEpochMs)
    assertEquals(390, disabled.updatedState.scheduleEndMinutes)
    assertEquals(0, disabled.optimizedKnobsCount)

    // Midnight wrap-safe circular mean: 23:50, 00:05, 00:15 (post-expiry wakes ~8h after close) -> 00:03 (3)
    val wrapMinutes = listOf(23 * 60 + 50, 5, 15)
    val wrapSessions =
      wrapMinutes.mapIndexed { idx, localMin ->
        val dayStartUtc = baseMidnightUtc + idx * 86_400_000L
        val unlockUtc = dayStartUtc + localMin * 60_000L
        syntheticNightstandSession(
          id = "wrap-$idx",
          ageDays = idx + 1,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          outcomeType = SmartSleepOutcomeType.EXACT_HIT,
          utcOffsetMinutes = 0,
          morningUnlockEpochMs = unlockUtc,
          closedAtEpochMs = unlockUtc - 8L * 3_600_000L,
        )
      }
    val wrapped = optimizer.optimize(onlyScheduleEndSettings, SmartSleepLearnedState.Empty, wrapSessions, nowEpochMs)
    assertEquals(3, wrapped.updatedState.scheduleEndMinutes)
    assertEquals(1, wrapped.optimizedKnobsCount)

    // Fallback to closedAtEpochMs when morningUnlockEpochMs is null (05:30, 06:00, 06:30 -> 06:00? use 07:00, 07:15, 07:30 -> 07:15)
    // and ignore DAYTIME_AWAKE_CALIBRATION + bedtime 23:00 outliers
    val closedFallbackSessions =
      listOf(7 * 60, 7 * 60 + 15, 7 * 60 + 30).mapIndexed { idx, localMin ->
        val dayStartUtc = baseMidnightUtc + idx * 86_400_000L
        syntheticNightstandSession(
          id = "closed-wake-$idx",
          ageDays = idx + 1,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          outcomeType = SmartSleepOutcomeType.EXACT_HIT,
          utcOffsetMinutes = 0,
          morningUnlockEpochMs = null,
          closedAtEpochMs = dayStartUtc + localMin * 60_000L,
        )
      } +
        listOf(
          syntheticNightstandSession(
            id = "daytime-ignore",
            ageDays = 4,
            durationSeconds = 1_800,
            inferredTrueSleepElapsedMs = null,
            outcomeType = SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION,
            utcOffsetMinutes = 0,
            morningUnlockEpochMs = baseMidnightUtc + 11 * 60 * 60_000L,
            closedAtEpochMs = baseMidnightUtc + 10 * 60 * 60_000L,
          ),
          syntheticNightstandSession(
            id = "bedtime-closed-ignore",
            ageDays = 5,
            durationSeconds = 1_800,
            inferredTrueSleepElapsedMs = 20 * 60_000L,
            outcomeType = SmartSleepOutcomeType.OVERRUN_MORNING_REWIND,
            utcOffsetMinutes = 0,
            morningUnlockEpochMs = null,
            closedAtEpochMs = baseMidnightUtc + 23 * 60 * 60_000L,
          ),
        )
    val fallbackResult =
      optimizer.optimize(onlyScheduleEndSettings, SmartSleepLearnedState.Empty, closedFallbackSessions, nowEpochMs)
    assertEquals(7 * 60 + 15, fallbackResult.updatedState.scheduleEndMinutes)
    assertEquals(1, fallbackResult.optimizedKnobsCount)
  }

  @Test
  fun `learns extraPreFadeRewindMinutes minimizing L1 error using applied rewind and trailing speed`() {
    val onlyRewindSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        extraPreFadeRewindMinutes = LearnableInt(manualValue = 0, learnEnabled = true),
      )

    // At 2.0x playback speed: applied=1m, netSeek=-240s media (-120s wall = -2m) -> ideal = 1 - (-2) = 3 min
    val sessions =
      listOf(-240.0, -240.0, -360.0).mapIndexed { idx, netSeek ->
        syntheticNightstandSession(
          id = "rewind-$idx",
          ageDays = idx + 1,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          outcomeType = SmartSleepOutcomeType.OVERRUN_MORNING_REWIND,
          playbackSpeed = 2.0f,
          appliedExtraRewindMinutes = 1,
          netMorningSeekSeconds = netSeek,
        )
      }

    // Burn-in guard (N < 3)
    val cold = optimizer.optimize(onlyRewindSettings, SmartSleepLearnedState.Empty, sessions.take(2), nowEpochMs)
    assertNull(cold.updatedState.extraPreFadeRewindMinutes)
    assertEquals(0, cold.optimizedKnobsCount)

    // Ideal targets = [3, 3, 4] -> L1 minimum at 3 min
    val result = optimizer.optimize(onlyRewindSettings, SmartSleepLearnedState.Empty, sessions, nowEpochMs)
    assertEquals(3, result.updatedState.extraPreFadeRewindMinutes)
    assertEquals(1, result.optimizedKnobsCount)

    // Over-rewind sessions pull learned value back down (applied=5m, +180s media @ 1.0x -> ideal = 2 min)
    val overRewindSessions =
      (1..3).map { idx ->
        syntheticNightstandSession(
          id = "over-rewind-$idx",
          ageDays = idx,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          outcomeType = SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP,
          playbackSpeed = 1.0f,
          appliedExtraRewindMinutes = 5,
          netMorningSeekSeconds = 180.0,
        )
      }
    val reduced =
      optimizer.optimize(
        onlyRewindSettings,
        SmartSleepLearnedState(extraPreFadeRewindMinutes = 5),
        overRewindSessions,
        nowEpochMs,
      )
    assertEquals(2, reduced.updatedState.extraPreFadeRewindMinutes)
    assertEquals(1, reduced.optimizedKnobsCount)

    // Disabled knob stays immutable
    val locked =
      optimizer.optimize(
        onlyRewindSettings.copy(extraPreFadeRewindMinutes = LearnableInt(0, learnEnabled = false)),
        SmartSleepLearnedState(extraPreFadeRewindMinutes = 4),
        sessions,
        nowEpochMs,
      )
    assertEquals(4, locked.updatedState.extraPreFadeRewindMinutes)
    assertEquals(0, locked.optimizedKnobsCount)
  }

  @Test
  fun `prepareSession slices frames from smartTimerActivatedElapsedMs and preserves activationSource`() {
    val onlyNightstandSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = true),
      )

    // 45 min total session: first 15 min unarmed stillness, timer armed at t=15m, true sleep at t=35m (20m AFTER arming)
    val midArmedSessions =
      (1..6).map { idx ->
        syntheticNightstandSession(
          id = "mid-arm-$idx",
          ageDays = idx,
          durationSeconds = 2_700,
          inferredTrueSleepElapsedMs = 35 * 60_000L,
          smartTimerActive = true,
          smartTimerActivatedElapsedMs = 15 * 60_000L,
          activationSource = TimerActivationSource.MANUAL,
        )
      }

    // With slicing from 15m, baseline 20m nightstand fires right at 35m (near-zero initial loss!)
    val res = optimizer.optimize(onlyNightstandSettings, SmartSleepLearnedState.Empty, midArmedSessions, nowEpochMs)
    assertEquals(6, res.sessionsEvaluated)
    assertTrue(res.initialLoss < 0.05f, "Expected near-zero initial loss when sliced at 15m, got ${res.initialLoss}")
    val effectiveNightstand = res.updatedState.nightstandBaseMinutes ?: 20
    assertTrue(abs(effectiveNightstand - 20) <= 1, "Expected nightstandBaseMinutes ~20, got $effectiveNightstand")

    // Activation source preserved: SCHEDULED suppresses driving (never triggers), whereas MANUAL triggers at 20m
    val drivingScheduled =
      syntheticNightstandSession(
        id = "drive-sched",
        ageDays = 1,
        durationSeconds = 1_800,
        inferredTrueSleepElapsedMs = 20 * 60_000L,
        activationSource = TimerActivationSource.SCHEDULED,
        inCarMode = true,
      )
    val drivingManual =
      syntheticNightstandSession(
        id = "drive-manual",
        ageDays = 1,
        durationSeconds = 1_800,
        inferredTrueSleepElapsedMs = 20 * 60_000L,
        activationSource = TimerActivationSource.MANUAL,
        inCarMode = true,
      )
    val schedLoss =
      optimizer
        .optimize(onlyNightstandSettings, SmartSleepLearnedState.Empty, listOf(drivingScheduled), nowEpochMs)
        .initialLoss
    val manualLoss =
      optimizer
        .optimize(onlyNightstandSettings, SmartSleepLearnedState.Empty, listOf(drivingManual), nowEpochMs)
        .initialLoss
    assertTrue(
      schedLoss > manualLoss + 10f,
      "Expected SCHEDULED driving session to be suppressed (high untriggered loss $schedLoss vs MANUAL $manualLoss)",
    )

    // Session whose frames all precede smartTimerActivatedElapsedMs is skipped cleanly without crashing
    val emptyAfterSlice =
      syntheticNightstandSession(
        id = "empty-after-slice",
        ageDays = 1,
        durationSeconds = 60,
        inferredTrueSleepElapsedMs = 120_000L,
        smartTimerActive = true,
        smartTimerActivatedElapsedMs = 120_000L,
      )
    val emptySliceResult =
      optimizer.optimize(onlyNightstandSettings, SmartSleepLearnedState.Empty, listOf(emptyAfterSlice), nowEpochMs)
    assertEquals(0, emptySliceResult.sessionsEvaluated)
  }

  private fun syntheticNightstandSession(
    id: String,
    ageDays: Int,
    durationSeconds: Int,
    inferredTrueSleepElapsedMs: Long?,
    outcomeType: SmartSleepOutcomeType = SmartSleepOutcomeType.OVERRUN_MORNING_REWIND,
    awakeRescueElapsedMsList: List<Long> = emptyList(),
    chargingType: ChargingType = ChargingType.NONE,
    lux: Float? = null,
    audioRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    localMinuteOfDay: Int = 23 * 60,
    utcOffsetMinutes: Int = 0,
    networkTransport: NetworkTransport = NetworkTransport.OTHER,
    pressureHpa: Float? = null,
    speedKmh: Float? = null,
    inCarMode: Boolean = false,
    playbackSpeed: Float = 1.0f,
    linearAccelRms3s: Float = 0.01f,
    smartTimerActive: Boolean = true,
    activationSource: TimerActivationSource? = TimerActivationSource.MANUAL,
    smartTimerActivatedElapsedMs: Long? = null,
    appliedExtraRewindMinutes: Int = 0,
    morningUnlockEpochMs: Long? = null,
    netMorningSeekSeconds: Double? = null,
    closedAtEpochMs: Long? = null,
    bursts: List<ImuBurstWindow> = emptyList(),
    events: List<TelemetryDiscreteEvent> = emptyList(),
  ): ReplayableSessionRecord {
    val startEpoch = nowEpochMs - ageDays * 86_400_000L
    val endEpoch = closedAtEpochMs ?: (startEpoch + durationSeconds * 1_000L)
    val frames =
      ArrayList<TelemetryFrame1Hz>(durationSeconds).apply {
        for (sec in 0 until durationSeconds) {
          add(
            TelemetryFrame1Hz(
              elapsedMs = sec * 1_000L,
              lux = lux,
              linearAccelRms1s = linearAccelRms3s,
              linearAccelRms3s = linearAccelRms3s,
              linearAccelP9560s = maxOf(0.02f, linearAccelRms3s),
              linearAccelPeak = maxOf(0.02f, linearAccelRms3s),
              gyroRms1s = null,
              gyroRms3s = null,
              gravityZ = 9.81f,
              isFaceDown = false,
              chargingTypeOrdinal = chargingType.ordinal,
              batteryPercent = 80,
              batteryTempDeciC = 280,
              dndActive = false,
              minutesToNextAlarm = null,
              localMinuteOfDay = localMinuteOfDay,
              dayOfWeek = 1,
              utcOffsetMinutes = utcOffsetMinutes,
              volumeFraction = 0.5f,
              audioRoute = audioRoute,
              screenInteractive = false,
              deviceLocked = true,
              screenBrightness = null,
              secondsSinceUnlock = 0,
              networkTransport = networkTransport,
              airplaneMode = false,
              pressureHpa = pressureHpa,
              inCarMode = inCarMode,
              speedKmh = speedKmh,
              playbackSpeed = playbackSpeed,
              stepCountDelta = 0,
              readiness = 0f,
              phase = SmartSleepPhase.CALIBRATING,
              surface = SmartSleepSurface.UNKNOWN,
            ),
          )
        }
      }

    return ReplayableSessionRecord(
      manifest =
        RecordedSleepSessionManifest(
          sessionId = id,
          startedAtEpochMs = startEpoch,
          endedAtEpochMs = endEpoch,
          bookFingerprint = "0123456789abcdef",
          smartTimerActive = smartTimerActive,
          activationSource = activationSource,
          smartTimerActivatedElapsedMs = smartTimerActivatedElapsedMs,
          appliedExtraRewindMinutes = appliedExtraRewindMinutes,
          finalSurface = SmartSleepSurface.NIGHTSTAND,
          outcomeLabel =
            SessionOutcomeLabel(
              outcomeType = outcomeType,
              inferredTrueSleepElapsedMs = inferredTrueSleepElapsedMs,
              morningUnlockEpochMs = morningUnlockEpochMs,
              netMorningSeekSeconds = netMorningSeekSeconds,
              awakeRescueElapsedMsList = awakeRescueElapsedMsList,
              closedAtEpochMs = endEpoch,
            ),
        ),
      frames1Hz = frames,
      bursts20Hz = bursts,
      events = events,
    )
  }

  private fun syntheticShakeBurst(peakMs2: Float): ImuBurstWindow {
    val p = (peakMs2 * 1000f).toInt().toShort()
    val negP = (-peakMs2 * 950f).toInt().toShort()
    val samples =
      listOf(
        ImuSample20Hz(50, 0, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, p, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, negP, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, p, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, negP, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, 0, 0, 0, 0, 0, 0, 9807, 0),
      )
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
      startElapsedMs = 1_210_000L,
      samples = samples,
    )
  }

  private fun syntheticTossBurst(peakMs2: Float): ImuBurstWindow {
    val p = (peakMs2 * 1000f).toInt().toShort()
    val samples =
      listOf(
        ImuSample20Hz(50, 0, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, p, 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, (p / 2).toShort(), 0, 0, 0, 0, 0, 9807, 0),
        ImuSample20Hz(50, 0, 0, 0, 0, 0, 0, 9807, 0),
      )
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.MATTRESS_TOSS_RESET,
      startElapsedMs = 300_000L,
      samples = samples,
    )
  }

  private fun syntheticMotionBurst(
    accelMs2: Float,
    gyroRadS: Float,
  ): ImuBurstWindow {
    val a = (accelMs2 * 1000f).toInt().toShort()
    val g = (gyroRadS * 1000f).toInt().toShort()
    val samples = List(6) { ImuSample20Hz(50, a, 0, 0, g, 0, 0, 9807, 0) }
    return ImuBurstWindow(
      triggerEvent = SmartSleepEventType.SCREEN_WAKE_RESCUE,
      startElapsedMs = 600_000L,
      samples = samples,
    )
  }
}
