package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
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
              linearAccelRms1s = 0.01f,
              linearAccelRms3s = 0.01f,
              linearAccelP9560s = 0.02f,
              linearAccelPeak = 0.02f,
              gyroRms1s = null,
              gyroRms3s = null,
              gravityZ = 9.81f,
              isFaceDown = false,
              chargingTypeOrdinal = chargingType.ordinal,
              batteryPercent = 80,
              batteryTempDeciC = 280,
              dndActive = false,
              minutesToNextAlarm = null,
              localMinuteOfDay = 23 * 60,
              dayOfWeek = 1,
              utcOffsetMinutes = 0,
              volumeFraction = 0.5f,
              audioRoute = audioRoute,
              screenInteractive = false,
              deviceLocked = true,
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
}
