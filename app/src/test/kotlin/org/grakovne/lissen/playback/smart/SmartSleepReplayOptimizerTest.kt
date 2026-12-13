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
    // replay loss jumps (sessions never trigger) and optimizer MUST revert bestState.
    val lockOtherSettings =
      SleepTimerSettings.Default.withAllLearnEnabled(false).copy(
        handheldTremorRmsMs2 = LearnableFloat(manualValue = 0.35f, learnEnabled = true),
      )
    val regressionSessions =
      (1..4).map { i ->
        syntheticNightstandSession(
          id = "burst-regress-$i",
          ageDays = i,
          durationSeconds = 1_800,
          inferredTrueSleepElapsedMs = 20 * 60_000L,
          linearAccelRms3s = 0.30f,
          bursts = listOf(syntheticMotionBurst(accelMs2 = 0.18f, gyroRadS = 0.0f)),
        )
      }
    val regressResult = optimizer.optimize(lockOtherSettings, SmartSleepLearnedState.Empty, regressionSessions, nowEpochMs)
    assertTrue(
      regressResult.finalLoss <= regressResult.initialLoss + 1e-5f,
      "Expected finalLoss (${regressResult.finalLoss}) <= initialLoss (${regressResult.initialLoss})",
    )
    assertNull(regressResult.updatedState.handheldTremorRmsMs2)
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
    networkTransport: NetworkTransport = NetworkTransport.OTHER,
    pressureHpa: Float? = null,
    speedKmh: Float? = null,
    linearAccelRms3s: Float = 0.01f,
    bursts: List<ImuBurstWindow> = emptyList(),
    events: List<TelemetryDiscreteEvent> = emptyList(),
  ): ReplayableSessionRecord {
    val startEpoch = nowEpochMs - ageDays * 86_400_000L
    val endEpoch = startEpoch + durationSeconds * 1_000L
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
              utcOffsetMinutes = 0,
              volumeFraction = 0.5f,
              audioRoute = audioRoute,
              screenInteractive = false,
              deviceLocked = true,
              screenBrightness = null,
              secondsSinceUnlock = 0,
              networkTransport = networkTransport,
              airplaneMode = false,
              pressureHpa = pressureHpa,
              inCarMode = false,
              speedKmh = speedKmh,
              playbackSpeed = 1.0f,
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
          smartTimerActive = true,
          activationSource = TimerActivationSource.MANUAL,
          finalSurface = SmartSleepSurface.NIGHTSTAND,
          outcomeLabel =
            SessionOutcomeLabel(
              outcomeType = outcomeType,
              inferredTrueSleepElapsedMs = inferredTrueSleepElapsedMs,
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
