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
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TelemetryDiscreteEvent
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SmartSleepCombinatorialFuzzTest {
  private val distinctSettings =
    SleepTimerSettings.Default.copy(
      scheduleStartMinutes = LearnableInt(22 * 60),
      scheduleEndMinutes = LearnableInt(6 * 60),
      nightstandBaseMinutes = LearnableInt(20),
      mattressStillnessMinutes = LearnableInt(15),
      darkLuxThreshold = LearnableFloat(3.0f),
      brightLuxThreshold = LearnableFloat(25.0f),
      quietVolumeThreshold = LearnableFloat(0.25f),
      dimScreenThreshold = LearnableFloat(0.10f),
      alarmProximityMaxHours = LearnableInt(10),
      lockDurationRampMinutes = LearnableInt(15),
      gyroHandheldThresholdRadS = LearnableFloat(0.04f),
      darkLuxBoost = LearnableFloat(1.18f),
      brightLuxSlowdown = LearnableFloat(0.58f),
      circadianNightBoost = LearnableFloat(1.27f),
      daytimeSlowdown = LearnableFloat(0.81f),
      chargingBoost = LearnableFloat(1.22f),
      dndBoost = LearnableFloat(1.19f),
      nextAlarmBoost = LearnableFloat(1.16f),
      faceDownBoost = LearnableFloat(1.24f),
      quietDimBoost = LearnableFloat(1.13f),
      lockDurationBoost = LearnableFloat(1.17f),
      wifiFlightBoost = LearnableFloat(1.09f),
      cellularSlowdown = LearnableFloat(0.83f),
      bluetoothAudioBoost = LearnableFloat(1.12f),
      speakerLoudSlowdown = LearnableFloat(0.76f),
    )

  @Test
  fun `exhaustive 2^12 multiplier bitmask sweep verifies exact analytic product, monotonicity, clamping, and non-finite safety`() {
    val resolved = distinctSettings.resolve(SmartSleepLearnedState.Empty)
    val engine = SmartSleepScoreEngine(resolved, TimerActivationSource.MANUAL, localGroundPressureHpa = 1013f)

    // Part A: All 4,096 boost combinations across 12 orthogonal channels
    val boostResults = FloatArray(1 shl 12)
    for (mask in 0 until (1 shl 12)) {
      val bLight = (mask and (1 shl 0)) != 0
      val bCirc = (mask and (1 shl 1)) != 0
      val bCharge = (mask and (1 shl 2)) != 0
      val bDnd = (mask and (1 shl 3)) != 0
      val bAlarm = (mask and (1 shl 4)) != 0
      val bFace = (mask and (1 shl 5)) != 0
      val bQuietDim = (mask and (1 shl 6)) != 0
      val bLock = (mask and (1 shl 7)) != 0
      val bWifi = (mask and (1 shl 8)) != 0
      val bGyro = (mask and (1 shl 9)) != 0
      val bAudio = (mask and (1 shl 10)) != 0
      val bStationary = (mask and (1 shl 11)) != 0

      val snap0 =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = 0L,
          localMinuteOfDay = if (bCirc) 2 * 60 else 22 * 60 + 15,
          screenInteractive = false,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.02f,
          gyroRms3sRadS = if (bGyro) 0.001f else null,
          lux = if (bLight) 1.0f else 10.0f,
          chargingType = if (bCharge) ChargingType.AC else ChargingType.NONE,
          isDndActive = bDnd,
          hoursUntilNextWakeAlarm = if (bAlarm) 6.5f else null,
          isFaceDown = bFace,
          volumeFraction = if (bQuietDim) 0.15f else 0.50f,
          screenBrightness = if (bQuietDim) 0.04f else 0.30f,
          minutesSinceLastUnlock = if (bLock) 20f else 0f,
          networkTransport = if (bWifi) NetworkTransport.WIFI else NetworkTransport.OTHER,
          audioRoute = if (bAudio) AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP else AudioOutputRoute.UNKNOWN,
          hardwareStationary = bStationary,
        )

      engine.reset()
      engine.onSignal(snap0)
      engine.onSignal(snap0.copy(elapsedRealtimeMs = 10_000L))

      val rawExpected =
        (if (bLight) resolved.darkLuxBoost else 1.0f) *
          (if (bCirc) resolved.circadianNightBoost else 1.0f) *
          (if (bCharge) resolved.chargingBoost else 1.0f) *
          (if (bDnd) resolved.dndBoost else 1.0f) *
          (if (bAlarm) resolved.nextAlarmBoost else 1.0f) *
          (if (bFace) resolved.faceDownBoost else 1.0f) *
          (if (bQuietDim) resolved.quietDimBoost else 1.0f) *
          (if (bLock) resolved.lockDurationBoost else 1.0f) *
          (if (bWifi) resolved.wifiFlightBoost else 1.0f) *
          (if (bGyro) GYRO_STILL_BOOST else 1.0f) *
          (if (bAudio) resolved.bluetoothAudioBoost else 1.0f) *
          (if (bStationary) HARDWARE_STATIONARY_BOOST else 1.0f)
      val expected = rawExpected.coerceIn(SmartSleepScoreEngine.MIN_TOTAL_MULTIPLIER, SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER)
      val actual = engine.lastMultiplier
      assertEquals(expected, actual, 1e-5f, "Boost bitmask $mask mismatch")
      assertTrue(actual in SmartSleepScoreEngine.MIN_TOTAL_MULTIPLIER..SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER)
      assertTrue(engine.readiness.isFinite() && engine.readiness in 0f..1f)
      boostResults[mask] = actual
    }

    // Verify monotonicity across all 4,096 * 12 = 49,152 single-bit boost edges
    for (mask in 0 until (1 shl 12)) {
      val baseVal = boostResults[mask]
      for (bit in 0 until 12) {
        if ((mask and (1 shl bit)) == 0) {
          val raisedVal = boostResults[mask or (1 shl bit)]
          assertTrue(
            raisedVal >= baseVal - 1e-6f,
            "Monotonicity violated on boost bit $bit from mask $mask: $baseVal -> $raisedVal",
          )
          if (baseVal < SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER - 1e-4f) {
            assertTrue(
              raisedVal > baseVal,
              "Unclamped boost bit $bit from mask $mask failed to strictly raise multiplier ($baseVal -> $raisedVal)",
            )
          }
        }
      }
    }

    // Part B: All 4,096 mixed boost + slowdown combinations (bits 0, 1, 8, 9, 10 drive slowdown branches)
    val mixedResults = FloatArray(1 shl 12)
    for (mask in 0 until (1 shl 12)) {
      val sBright = (mask and (1 shl 0)) != 0
      val sDay = (mask and (1 shl 1)) != 0
      val bCharge = (mask and (1 shl 2)) != 0
      val bDnd = (mask and (1 shl 3)) != 0
      val bAlarm = (mask and (1 shl 4)) != 0
      val bFace = (mask and (1 shl 5)) != 0
      val bQuietDim = (mask and (1 shl 6)) != 0
      val bLock = (mask and (1 shl 7)) != 0
      val sCell = (mask and (1 shl 8)) != 0
      val sRestless = (mask and (1 shl 9)) != 0
      val sSpeaker = (mask and (1 shl 10)) != 0
      val bStationary = (mask and (1 shl 11)) != 0

      val volume =
        when {
          bQuietDim -> 0.15f
          sSpeaker -> 0.85f
          else -> 0.50f
        }
      val snap0 =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = 0L,
          localMinuteOfDay = if (sDay) 14 * 60 else 22 * 60 + 15,
          screenInteractive = false,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.02f,
          gyroRms3sRadS = if (sRestless) 0.03f else null,
          lux = if (sBright) 80.0f else 10.0f,
          chargingType = if (bCharge) ChargingType.AC else ChargingType.NONE,
          isDndActive = bDnd,
          hoursUntilNextWakeAlarm = if (bAlarm) 6.5f else null,
          isFaceDown = bFace,
          volumeFraction = volume,
          screenBrightness = if (bQuietDim) 0.04f else 0.30f,
          minutesSinceLastUnlock = if (bLock) 20f else 0f,
          networkTransport = if (sCell) NetworkTransport.CELLULAR else NetworkTransport.OTHER,
          audioRoute = if (sSpeaker) AudioOutputRoute.BUILTIN_SPEAKER else AudioOutputRoute.UNKNOWN,
          hardwareStationary = bStationary,
        )

      engine.reset()
      engine.onSignal(snap0)
      engine.onSignal(snap0.copy(elapsedRealtimeMs = 10_000L))

      val speakerMult = if (sSpeaker && !bQuietDim) resolved.speakerLoudSlowdown else 1.0f
      val rawExpected =
        (if (sBright) resolved.brightLuxSlowdown else 1.0f) *
          (if (sDay) resolved.daytimeSlowdown else 1.0f) *
          (if (bCharge) resolved.chargingBoost else 1.0f) *
          (if (bDnd) resolved.dndBoost else 1.0f) *
          (if (bAlarm) resolved.nextAlarmBoost else 1.0f) *
          (if (bFace) resolved.faceDownBoost else 1.0f) *
          (if (bQuietDim) resolved.quietDimBoost else 1.0f) *
          (if (bLock) resolved.lockDurationBoost else 1.0f) *
          (if (sCell) resolved.cellularSlowdown else 1.0f) *
          (if (sRestless) GYRO_RESTLESS_SLOWDOWN else 1.0f) *
          speakerMult *
          (if (bStationary) HARDWARE_STATIONARY_BOOST else 1.0f)
      val expected = rawExpected.coerceIn(SmartSleepScoreEngine.MIN_TOTAL_MULTIPLIER, SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER)
      val actual = engine.lastMultiplier
      assertEquals(expected, actual, 1e-5f, "Mixed slowdown bitmask $mask mismatch")
      mixedResults[mask] = actual
    }

    val slowdownBits = intArrayOf(0, 1, 8, 9, 10)
    for (mask in 0 until (1 shl 12)) {
      val baseVal = mixedResults[mask]
      for (bit in slowdownBits) {
        if ((mask and (1 shl bit)) == 0) {
          val slowedVal = mixedResults[mask or (1 shl bit)]
          assertTrue(
            slowedVal <= baseVal + 1e-6f,
            "Slowdown monotonicity violated on bit $bit from mask $mask: $baseVal -> $slowedVal",
          )
          val speakerBlockedByQuiet = bit == 10 && ((mask and (1 shl 6)) != 0)
          if (
            !speakerBlockedByQuiet &&
            baseVal > SmartSleepScoreEngine.MIN_TOTAL_MULTIPLIER + 1e-4f &&
            baseVal < SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER - 1e-4f
          ) {
            assertTrue(
              slowedVal < baseVal,
              "Unclamped slowdown bit $bit from mask $mask failed to lower multiplier ($baseVal -> $slowedVal)",
            )
          }
        }
      }
    }

    // Part C: Sub-mode interpolation checks (half quiet/dim boost, mid lock ramp, barometer-only flight)
    engine.reset()
    val halfQuiet =
      SmartSleepSignalSnapshot(
        elapsedRealtimeMs = 0L,
        localMinuteOfDay = 22 * 60 + 15,
        screenInteractive = false,
        linearAccelRms3s = 0.01f,
        linearAccelP9560s = 0.02f,
        linearAccelPeak = 0.02f,
        volumeFraction = 0.15f,
        screenBrightness = 0.50f,
        minutesSinceLastUnlock = 7.5f,
        networkTransport = NetworkTransport.OTHER,
        pressureHpa = 780f,
      )
    engine.onSignal(halfQuiet)
    engine.onSignal(halfQuiet.copy(elapsedRealtimeMs = 1_000L))
    val expectedSubMode =
      (1.0f + (resolved.quietDimBoost - 1.0f) * 0.5f) *
        (1.0f + (resolved.lockDurationBoost - 1.0f) * 0.5f) *
        resolved.wifiFlightBoost
    assertEquals(expectedSubMode, engine.lastMultiplier, 1e-5f)

    // Part D: null / NaN / +/-Inf / out-of-range adversarial sensor values never produce NaN/Inf or crash
    val extremeFloats = listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -999f, 0f, 99999f)
    val extremeNullable = listOf<Float?>(null) + extremeFloats
    for (idx in extremeNullable.indices) {
      val vNull = extremeNullable[idx]
      val vNonNull = extremeFloats[idx % extremeFloats.size]
      engine.reset()
      val adversarial =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = 0L,
          localMinuteOfDay = if (idx % 2 == 0) -500 else 9_999,
          screenInteractive = false,
          linearAccelRms3s = vNonNull,
          linearAccelP9560s = vNonNull,
          linearAccelPeak = vNonNull,
          gyroRms3sRadS = vNull,
          lux = vNull,
          chargingType = ChargingType.entries[idx % ChargingType.entries.size],
          hoursUntilNextWakeAlarm = vNull,
          volumeFraction = vNonNull,
          screenBrightness = vNull,
          minutesSinceLastUnlock = vNonNull,
          networkTransport = NetworkTransport.entries[idx % NetworkTransport.entries.size],
          pressureHpa = vNull,
          speedKmh = vNull,
          audioRoute = AudioOutputRoute.entries[idx % AudioOutputRoute.entries.size],
          stepsInLast10s = if (idx % 2 == 0) -10 else 0,
        )
      engine.onSignal(adversarial)
      engine.onSignal(adversarial.copy(elapsedRealtimeMs = 10_000L))
      assertTrue(engine.lastMultiplier.isFinite())
      assertTrue(engine.lastMultiplier in SmartSleepScoreEngine.MIN_TOTAL_MULTIPLIER..SmartSleepScoreEngine.MAX_TOTAL_MULTIPLIER)
      assertTrue(engine.readiness.isFinite() && engine.readiness in 0f..1f)
    }
  }

  private enum class TravelMode {
    STATIONARY,
    GROUND_DRIVING,
    CRUISE_FLIGHT,
  }

  private enum class HandheldMode {
    NONE,
    SCREEN_ON,
    ACCEL_TREMOR,
    GYRO_HANDHELD,
  }

  private enum class AwakeResetMode {
    NONE,
    UNPLUG,
    STEPS,
    MATTRESS_TOSS,
    TWO_HIT_SHAKE,
  }

  @Test
  fun `cartesian veto-gate precedence matrix verifies all 720 state transitions`() {
    val settings =
      SleepTimerSettings.Default.copy(
        nightstandBaseMinutes = LearnableInt(5),
        mattressStillnessMinutes = LearnableInt(5),
        shakeThresholdMs2 = LearnableFloat(5.5f),
      )
    val resolved = settings.resolve(SmartSleepLearnedState.Empty)
    var evaluatedCells = 0

    for (activation in TimerActivationSource.entries) {
      for (travel in TravelMode.entries) {
        for (preCanaryFading in listOf(false, true)) {
          for (preSurface in SmartSleepSurface.entries) {
            for (handheld in HandheldMode.entries) {
              for (awakeReset in AwakeResetMode.entries) {
                evaluatedCells++
                val cellDesc =
                  "[$activation|$travel|fade=$preCanaryFading|$preSurface|$handheld|$awakeReset]"
                val engine =
                  SmartSleepScoreEngine(
                    resolved = resolved,
                    activationSource = activation,
                    localGroundPressureHpa = 1013f,
                  )

                var t = 0L

                fun warmupTick(
                  dtMs: Long,
                  p95: Float = 0.10f,
                  toss: Boolean = false,
                  charging: ChargingType = ChargingType.NONE,
                ) {
                  t += dtMs
                  engine.onSignal(
                    SmartSleepSignalSnapshot(
                      elapsedRealtimeMs = t,
                      localMinuteOfDay = 22 * 60 + 15,
                      screenInteractive = false,
                      linearAccelRms3s = 0.01f,
                      linearAccelP9560s = p95,
                      linearAccelPeak = if (toss) 0.45f else 0.02f,
                      mattressTossSustained = toss,
                      chargingType = charging,
                      networkTransport = NetworkTransport.OTHER,
                      pressureHpa = 1013f,
                    ),
                  )
                }

                // Step 1: Establish exact preSurface with readiness > 0.25f and flatScreenOffSeconds >= 15f
                val keepP95 = if (preSurface == SmartSleepSurface.NIGHTSTAND) 0.02f else 0.10f
                when (preSurface) {
                  SmartSleepSurface.UNKNOWN -> {
                    warmupTick(0L, p95 = 0.10f)
                    repeat(9) { warmupTick(10_000L, p95 = 0.10f) }
                  }

                  SmartSleepSurface.NIGHTSTAND -> {
                    warmupTick(0L, p95 = 0.02f)
                    repeat(9) { warmupTick(10_000L, p95 = 0.02f) }
                  }

                  SmartSleepSurface.MATTRESS -> {
                    warmupTick(0L, p95 = 0.10f)
                    warmupTick(20_000L, p95 = 0.10f, toss = true)
                    repeat(9) { warmupTick(10_000L, p95 = 0.10f, toss = false) }
                  }
                }
                assertEquals(preSurface, engine.surface, "Warmup surface mismatch $cellDesc")
                assertFalse(engine.isCanaryFading, "Warmup should not yet fade $cellDesc")
                assertTrue(engine.readiness in 0.25f..0.50f, "Warmup readiness unexpected $cellDesc: ${engine.readiness}")

                // Step 2: Drive into CANARY_FADING if required
                if (preCanaryFading) {
                  var guard = 0
                  while (!engine.isCanaryFading && guard < 40) {
                    warmupTick(10_000L, p95 = keepP95)
                    guard++
                  }
                  assertTrue(engine.isCanaryFading, "Failed to enter canary fade $cellDesc")
                }

                // Step 3: Arm charging edge for UNPLUG or first shake hit for TWO_HIT_SHAKE
                if (awakeReset == AwakeResetMode.UNPLUG) {
                  warmupTick(1_000L, p95 = keepP95, charging = ChargingType.AC)
                }
                if (awakeReset == AwakeResetMode.TWO_HIT_SHAKE) {
                  t += 1_000L
                  engine.onSignal(
                    SmartSleepSignalSnapshot(
                      elapsedRealtimeMs = t,
                      localMinuteOfDay = 22 * 60 + 15,
                      screenInteractive = false,
                      linearAccelRms3s = 0.01f,
                      linearAccelP9560s = keepP95,
                      linearAccelPeak = 7.0f,
                      networkTransport = NetworkTransport.OTHER,
                      pressureHpa = 1013f,
                    ),
                  )
                }

                val preReadiness = engine.readiness
                val probeDtMs = if (awakeReset == AwakeResetMode.TWO_HIT_SHAKE) 250L else 5_000L
                t += probeDtMs

                val probe =
                  SmartSleepSignalSnapshot(
                    elapsedRealtimeMs = t,
                    localMinuteOfDay = 22 * 60 + 15,
                    screenInteractive = handheld == HandheldMode.SCREEN_ON,
                    linearAccelRms3s = if (handheld == HandheldMode.ACCEL_TREMOR) 0.60f else 0.01f,
                    linearAccelP9560s = keepP95,
                    linearAccelPeak =
                      when (awakeReset) {
                        AwakeResetMode.TWO_HIT_SHAKE -> 7.0f
                        AwakeResetMode.MATTRESS_TOSS -> 0.45f
                        else -> 0.02f
                      },
                    mattressTossSustained = awakeReset == AwakeResetMode.MATTRESS_TOSS,
                    gyroRms3sRadS = if (handheld == HandheldMode.GYRO_HANDHELD) 0.12f else null,
                    chargingType = ChargingType.NONE,
                    networkTransport =
                      when (travel) {
                        TravelMode.GROUND_DRIVING -> NetworkTransport.CELLULAR
                        TravelMode.CRUISE_FLIGHT -> NetworkTransport.NONE
                        TravelMode.STATIONARY -> NetworkTransport.OTHER
                      },
                    airplaneMode = travel == TravelMode.CRUISE_FLIGHT,
                    pressureHpa = if (travel == TravelMode.CRUISE_FLIGHT) 780f else 1013f,
                    inCarMode = travel == TravelMode.GROUND_DRIVING,
                    hasLocationPermission = true,
                    speedKmh =
                      when (travel) {
                        TravelMode.GROUND_DRIVING -> 55f
                        TravelMode.CRUISE_FLIGHT -> 820f
                        TravelMode.STATIONARY -> 0f
                      },
                    stepsInLast10s = if (awakeReset == AwakeResetMode.STEPS) 3 else 0,
                  )

                val actions = engine.onSignal(probe)
                val projection = actions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
                val drivingShouldSuppress =
                  activation == TimerActivationSource.SCHEDULED && travel == TravelMode.GROUND_DRIVING

                when {
                  // Tier 1: Driving suppression overrides everything
                  drivingShouldSuppress -> {
                    assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, projection.phase, cellDesc)
                    assertEquals(0f, projection.readiness, 1e-6f, cellDesc)
                    assertNull(projection.projectedRemainingSeconds, cellDesc)
                    assertFalse(engine.isCanaryFading, cellDesc)
                    val cancelled = actions.any { it is SmartSleepAction.CancelCanaryFade }
                    assertEquals(preCanaryFading, cancelled, "CancelCanaryFade mismatch $cellDesc")
                  }

                  // Tier 2: Canary fade rescues in strict priority order
                  preCanaryFading -> {
                    val expectedRescue: SmartSleepEventType? =
                      when {
                        awakeReset == AwakeResetMode.TWO_HIT_SHAKE -> {
                          SmartSleepEventType.SHAKE_RESCUE
                        }

                        handheld == HandheldMode.SCREEN_ON -> {
                          SmartSleepEventType.SCREEN_WAKE_RESCUE
                        }

                        awakeReset == AwakeResetMode.STEPS -> {
                          SmartSleepEventType.STEP_AWAKE_RESET
                        }

                        awakeReset == AwakeResetMode.UNPLUG -> {
                          SmartSleepEventType.HARDWARE_MOTION
                        }

                        preSurface == SmartSleepSurface.MATTRESS && awakeReset == AwakeResetMode.MATTRESS_TOSS -> {
                          SmartSleepEventType.MATTRESS_TOSS_RESET
                        }

                        else -> {
                          null
                        }
                      }
                    val actualRescue = actions.filterIsInstance<SmartSleepAction.RescueFade>().singleOrNull()?.reason
                    assertEquals(expectedRescue, actualRescue, "Canary rescue precedence mismatch $cellDesc")
                    if (expectedRescue != null) {
                      assertFalse(engine.isCanaryFading, cellDesc)
                      assertEquals(0f, projection.readiness, 1e-6f, cellDesc)
                      if (expectedRescue == SmartSleepEventType.SCREEN_WAKE_RESCUE) {
                        assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, projection.phase, cellDesc)
                        assertNull(projection.projectedRemainingSeconds, cellDesc)
                      } else {
                        assertNotNull(projection.projectedRemainingSeconds, cellDesc)
                      }
                    } else {
                      assertTrue(engine.isCanaryFading, "Non-rescue signal falsely broke fade $cellDesc")
                      assertEquals(SmartSleepPhase.CANARY_FADING, projection.phase, cellDesc)
                      assertEquals(0L, projection.projectedRemainingSeconds, cellDesc)
                    }
                  }

                  // Tier 3: Handheld active decays readiness (or zeros on unplug/steps) and nulls projection
                  handheld != HandheldMode.NONE -> {
                    assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, projection.phase, cellDesc)
                    assertNull(projection.projectedRemainingSeconds, cellDesc)
                    assertFalse(engine.isCanaryFading, cellDesc)
                    if (awakeReset == AwakeResetMode.UNPLUG || awakeReset == AwakeResetMode.STEPS) {
                      assertEquals(0f, projection.readiness, 1e-6f, cellDesc)
                    } else {
                      assertTrue(
                        projection.readiness < preReadiness,
                        "Handheld must decay readiness ($preReadiness -> ${projection.readiness}) $cellDesc",
                      )
                    }
                  }

                  // Tier 4: Still & armed
                  else -> {
                    val effectiveSurface =
                      if (awakeReset == AwakeResetMode.MATTRESS_TOSS) SmartSleepSurface.MATTRESS else preSurface
                    assertEquals(effectiveSurface, projection.surface, cellDesc)
                    assertNotNull(projection.projectedRemainingSeconds, cellDesc)
                    val shouldReset =
                      awakeReset == AwakeResetMode.UNPLUG ||
                        awakeReset == AwakeResetMode.STEPS ||
                        awakeReset == AwakeResetMode.MATTRESS_TOSS
                    if (shouldReset) {
                      assertEquals(0f, projection.readiness, 1e-6f, cellDesc)
                    } else {
                      assertTrue(
                        projection.readiness > preReadiness,
                        "Still armed tick must increase readiness ($preReadiness -> ${projection.readiness}) $cellDesc",
                      )
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

    assertEquals(720, evaluatedCells)
  }

  private data class FuzzSegment(
    val stepDtMs: Long,
    val stepCount: Int,
    val localMinuteOfDay: Int,
    val screenInteractive: Boolean,
    val linearAccelRms3s: Float,
    val linearAccelP9560s: Float,
    val linearAccelPeak: Float,
    val mattressTossSustained: Boolean,
    val gyroRms3sRadS: Float?,
    val lux: Float?,
    val chargingType: ChargingType,
    val isDndActive: Boolean,
    val hoursUntilNextWakeAlarm: Float?,
    val isFaceDown: Boolean,
    val volumeFraction: Float,
    val screenBrightness: Float?,
    val minutesSinceLastUnlock: Float,
    val networkTransport: NetworkTransport,
    val airplaneMode: Boolean,
    val pressureHpa: Float?,
    val inCarMode: Boolean,
    val hasLocationPermission: Boolean,
    val speedKmh: Float?,
    val audioRoute: AudioOutputRoute,
    val stepsInLast10s: Int,
    val hardwareStationary: Boolean,
  ) {
    fun toSnapshot(elapsedMs: Long): SmartSleepSignalSnapshot =
      SmartSleepSignalSnapshot(
        elapsedRealtimeMs = elapsedMs,
        localMinuteOfDay = localMinuteOfDay,
        screenInteractive = screenInteractive,
        linearAccelRms3s = linearAccelRms3s,
        linearAccelP9560s = linearAccelP9560s,
        linearAccelPeak = linearAccelPeak,
        mattressTossSustained = mattressTossSustained,
        gyroRms3sRadS = gyroRms3sRadS,
        lux = lux,
        chargingType = chargingType,
        isDndActive = isDndActive,
        hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
        isFaceDown = isFaceDown,
        volumeFraction = volumeFraction,
        screenBrightness = screenBrightness,
        minutesSinceLastUnlock = minutesSinceLastUnlock,
        networkTransport = networkTransport,
        airplaneMode = airplaneMode,
        pressureHpa = pressureHpa,
        inCarMode = inCarMode,
        hasLocationPermission = hasLocationPermission,
        speedKmh = speedKmh,
        audioRoute = audioRoute,
        stepsInLast10s = stepsInLast10s,
        hardwareStationary = hardwareStationary,
      )
  }

  @Test
  fun `seeded 250-trace differential fuzzer proves exact millisecond onSignal vs evaluateConstantRun parity and optimizer monotonicity`() {
    val rng = Random(0x51EE_9F02L)
    val dtChoices = longArrayOf(500L, 1_000L, 2_000L, 5_000L, 35_000L)
    val luxChoices = arrayOf<Float?>(null, 0.5f, 2.5f, 10.0f, 50.0f)
    val gyroChoices = arrayOf<Float?>(null, 0.001f, 0.01f, 0.03f, 0.08f)
    val alarmChoices = arrayOf<Float?>(null, 1.0f, 6.0f, 14.0f)
    val brightnessChoices = arrayOf<Float?>(null, 0.03f, 0.40f)
    val pressureChoices = arrayOf<Float?>(null, 745f, 785f, 1013f)
    val speedChoices = arrayOf<Float?>(null, 0f, 45f, 820f)

    var triggeredTraces = 0
    var rescuedContinuingTraces = 0

    for (traceIdx in 0 until 250) {
      val activation = if (rng.nextBoolean()) TimerActivationSource.MANUAL else TimerActivationSource.SCHEDULED
      val settings =
        distinctSettings.copy(
          nightstandBaseMinutes = LearnableInt(5 + rng.nextInt(8)),
          mattressStillnessMinutes = LearnableInt(5 + rng.nextInt(6)),
          stepDetectorEnabled = rng.nextBoolean(),
          shakeToExtendInFade = rng.nextBoolean(),
        )
      val groundPressure = if (rng.nextBoolean()) 1013f else null
      val resolved = settings.resolve(SmartSleepLearnedState(localGroundPressureHpa = groundPressure))

      val segmentCount = 15 + rng.nextInt(21)
      val segments =
        List(segmentCount) {
          val dtMs = dtChoices[rng.nextInt(dtChoices.size)]
          val steps = 1 + rng.nextInt(20)
          val stillBias = rng.nextDouble() < 0.72
          val screenOn = !stillBias && rng.nextDouble() < 0.35
          val accelRms =
            if (stillBias) {
              0.01f
            } else if (rng.nextDouble() < 0.3) {
              0.55f
            } else {
              0.02f
            }
          val accelP95 = if (stillBias && rng.nextDouble() < 0.6) 0.02f else 0.12f
          val toss = !screenOn && rng.nextDouble() < 0.12
          val shake = rng.nextDouble() < 0.10
          val accelPeak =
            when {
              shake -> 7.0f
              toss -> 0.45f
              else -> 0.02f
            }
          val gyro = if (stillBias && rng.nextDouble() < 0.7) gyroChoices[rng.nextInt(3)] else gyroChoices[rng.nextInt(gyroChoices.size)]
          val net = NetworkTransport.entries[rng.nextInt(NetworkTransport.entries.size)]
          val airplane = rng.nextDouble() < 0.10
          val inCar = rng.nextDouble() < 0.08
          val speed = speedChoices[rng.nextInt(speedChoices.size)]

          FuzzSegment(
            stepDtMs = dtMs,
            stepCount = steps,
            localMinuteOfDay =
              if (rng.nextBoolean()) {
                2 * 60
              } else if (rng.nextBoolean()) {
                22 * 60 + 15
              } else {
                14 * 60
              },
            screenInteractive = screenOn,
            linearAccelRms3s = accelRms,
            linearAccelP9560s = accelP95,
            linearAccelPeak = accelPeak,
            mattressTossSustained = toss,
            gyroRms3sRadS = gyro,
            lux = luxChoices[rng.nextInt(luxChoices.size)],
            chargingType = if (rng.nextBoolean()) ChargingType.AC else ChargingType.NONE,
            isDndActive = rng.nextBoolean(),
            hoursUntilNextWakeAlarm = alarmChoices[rng.nextInt(alarmChoices.size)],
            isFaceDown = rng.nextBoolean(),
            volumeFraction =
              if (rng.nextBoolean()) {
                0.15f
              } else if (rng.nextBoolean()) {
                0.50f
              } else {
                0.85f
              },
            screenBrightness = brightnessChoices[rng.nextInt(brightnessChoices.size)],
            minutesSinceLastUnlock = if (rng.nextBoolean()) 0f else 20f,
            networkTransport = net,
            airplaneMode = airplane,
            pressureHpa = pressureChoices[rng.nextInt(pressureChoices.size)],
            inCarMode = inCar,
            hasLocationPermission = rng.nextBoolean(),
            speedKmh = speed,
            audioRoute = AudioOutputRoute.entries[rng.nextInt(AudioOutputRoute.entries.size)],
            stepsInLast10s = if (rng.nextDouble() < 0.08) 3 else 0,
            hardwareStationary = rng.nextBoolean(),
          )
        }

      // Pass A: Exact first-trigger timestamp parity (mirrors SmartSleepReplayOptimizer.simulateSessionLoss)
      val liveFirst = SmartSleepScoreEngine(resolved, activation, groundPressure)
      val rleFirst = SmartSleepScoreEngine(resolved, activation, groundPressure)
      var liveTriggerMs: Long? = null
      var rleTriggerMs: Long? = null
      var liveNow = 0L
      var rleNow = 0L

      for ((segIdx, seg) in segments.withIndex()) {
        val segStart = if (segIdx == 0) 0L else liveNow + seg.stepDtMs
        if (liveTriggerMs == null) {
          var t = segStart
          for (k in 0 until seg.stepCount) {
            val actions = liveFirst.onSignal(seg.toSnapshot(t))
            liveNow = t
            if (actions.any { it is SmartSleepAction.StartCanaryFade }) {
              liveTriggerMs = t
              break
            }
            if (k + 1 < seg.stepCount) t += seg.stepDtMs
          }
        }
        val rleSegStart = if (segIdx == 0) 0L else rleNow + seg.stepDtMs
        if (rleTriggerMs == null) {
          val trig = runRleSegment(rleFirst, rleSegStart, seg.stepDtMs, seg.stepCount, seg)
          rleNow = if (trig != Long.MIN_VALUE) trig else rleSegStart + (seg.stepCount - 1) * seg.stepDtMs
          if (trig != Long.MIN_VALUE) {
            rleTriggerMs = trig
          }
        }
        if (liveTriggerMs != null && rleTriggerMs != null) break
      }

      assertEquals(liveTriggerMs, rleTriggerMs, "First-trigger parity mismatch on fuzz trace #$traceIdx")
      if (liveTriggerMs != null) {
        triggeredTraces++
      } else {
        assertEngineStateParity(liveFirst, rleFirst, "Pass A non-triggering trace #$traceIdx")
      }

      // Pass B: Full-trace continuation parity through triggers, mid-fade rescues, and post-rescue runs
      val liveFull = SmartSleepScoreEngine(resolved, activation, groundPressure)
      val rleFull = SmartSleepScoreEngine(resolved, activation, groundPressure)
      var liveFullTriggerCount = 0
      var rleFullTriggerCount = 0
      var fullNow = 0L
      var sawRescue = false

      for ((segIdx, seg) in segments.withIndex()) {
        val segStart = if (segIdx == 0) 0L else fullNow + seg.stepDtMs
        var t = segStart
        for (k in 0 until seg.stepCount) {
          val actions = liveFull.onSignal(seg.toSnapshot(t))
          if (actions.any { it is SmartSleepAction.StartCanaryFade }) liveFullTriggerCount++
          if (actions.any { it is SmartSleepAction.RescueFade || it is SmartSleepAction.CancelCanaryFade }) sawRescue = true
          if (k + 1 < seg.stepCount) t += seg.stepDtMs
        }

        // Advance rleFull across the same segment; if evaluateConstantRun exits early on StartCanaryFade,
        // resume the remaining ticks of the segment so timestamps stay 100% aligned.
        var curStart = segStart
        var stepsLeft = seg.stepCount
        while (stepsLeft > 0) {
          val trig = runRleSegment(rleFull, curStart, seg.stepDtMs, stepsLeft, seg)
          if (trig != Long.MIN_VALUE) {
            rleFullTriggerCount++
            val consumed = (((trig - curStart) / seg.stepDtMs) + 1L).toInt()
            stepsLeft -= consumed
            curStart = trig + seg.stepDtMs
          } else {
            stepsLeft = 0
          }
        }
        fullNow = segStart + (seg.stepCount - 1) * seg.stepDtMs
      }

      if (sawRescue) rescuedContinuingTraces++
      assertEquals(liveFullTriggerCount, rleFullTriggerCount, "Full-trace trigger count mismatch on trace #$traceIdx")
      assertEngineStateParity(liveFull, rleFull, "Pass B full-continuation trace #$traceIdx")
    }

    assertTrue(triggeredTraces >= 50, "Expected >= 50 fuzz traces to reach Canary Fade, got $triggeredTraces")
    assertTrue(rescuedContinuingTraces >= 20, "Expected >= 20 fuzz traces to exercise mid-fade rescues, got $rescuedContinuingTraces")

    // Part C: 30 randomized multi-session SmartSleepReplayOptimizer datasets
    val optimizer = SmartSleepReplayOptimizer()
    val nowEpochMs = 1_750_000_000_000L
    val allKeys = SmartSleepThresholdKey.entries
    for (dsIdx in 0 until 30) {
      val lockedKeys = allKeys.filter { rng.nextDouble() < 0.25 }.toSet()
      var settings = SleepTimerSettings.Default
      for (k in lockedKeys) {
        settings = lockKnob(settings, k)
      }
      val initialLearned =
        SmartSleepLearnedState(
          nightstandBaseMinutes = if (rng.nextBoolean()) 18 + rng.nextInt(15) else null,
          mattressStillnessMinutes = if (rng.nextBoolean()) 12 + rng.nextInt(12) else null,
          darkLuxThreshold = if (rng.nextBoolean()) 2.0f + rng.nextFloat() * 4.0f else null,
          brightLuxThreshold = if (rng.nextBoolean()) 20.0f + rng.nextFloat() * 40.0f else null,
          darkLuxBoost = if (rng.nextBoolean()) 1.10f + rng.nextFloat() * 0.25f else null,
          chargingBoost = if (rng.nextBoolean()) 1.05f + rng.nextFloat() * 0.25f else null,
          cellularSlowdown = if (rng.nextBoolean()) 0.65f + rng.nextFloat() * 0.25f else null,
        ).clamped()

      val numSessions = 3 + rng.nextInt(6)
      val sessions =
        List(numSessions) { sIdx ->
          val ageDays = 1 + rng.nextInt(35)
          val startEpoch = nowEpochMs - ageDays * 86_400_000L
          val durationSec = 900 + rng.nextInt(1_500)
          val trueSleepSec = 420 + rng.nextInt(durationSec - 300)
          val outcome =
            when (rng.nextInt(5)) {
              0 -> SmartSleepOutcomeType.OVERRUN_MORNING_REWIND
              1 -> SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP
              2 -> SmartSleepOutcomeType.EXACT_HIT
              3 -> SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE
              else -> SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION
            }
          val rescues =
            when (outcome) {
              SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE -> {
                List(1 + rng.nextInt(2)) { (300 + rng.nextInt(durationSec - 360)) * 1_000L }
              }

              else -> {
                emptyList()
              }
            }
          val luxVal =
            if (rng.nextBoolean()) {
              1.0f
            } else if (rng.nextBoolean()) {
              60.0f
            } else {
              null
            }
          val isMattress = rng.nextBoolean()
          val net = if (rng.nextBoolean()) NetworkTransport.WIFI else NetworkTransport.CELLULAR
          val frames =
            List(durationSec) { sec ->
              val isToss = isMattress && (sec in 180..182)
              TelemetryFrame1Hz(
                elapsedMs = sec * 1_000L,
                lux = luxVal,
                linearAccelRms1s = if (isToss) 0.18f else 0.01f,
                linearAccelRms3s = if (isToss) 0.16f else 0.01f,
                linearAccelP9560s = if (isToss) 0.25f else 0.02f,
                linearAccelPeak = if (isToss) 0.55f else 0.02f,
                gyroRms1s = 0.002f,
                gyroRms3s = 0.002f,
                gravityZ = 9.81f,
                isFaceDown = rng.nextBoolean() && sec == 0,
                chargingTypeOrdinal = if (sIdx % 2 == 0) ChargingType.AC.ordinal else ChargingType.NONE.ordinal,
                batteryPercent = 80,
                batteryTempDeciC = 280,
                dndActive = sIdx % 2 == 0,
                minutesToNextAlarm = 420,
                localMinuteOfDay = if (outcome == SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION) 14 * 60 else 23 * 60,
                dayOfWeek = 1,
                utcOffsetMinutes = 0,
                volumeFraction = 0.20f,
                audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
                screenInteractive = false,
                deviceLocked = true,
                screenBrightness = 0.05f,
                secondsSinceUnlock = 900,
                networkTransport = net,
                airplaneMode = false,
                pressureHpa = 1012f,
                inCarMode = false,
                speedKmh = 0f,
                playbackSpeed = 1.0f,
                stepCountDelta = 0,
                readiness = 0f,
                phase = SmartSleepPhase.CALIBRATING,
                surface = SmartSleepSurface.UNKNOWN,
              )
            }
          val bursts =
            if (rng.nextBoolean()) {
              listOf(
                ImuBurstWindow(
                  triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
                  startElapsedMs = 600_000L,
                  samples =
                    List(24) { i ->
                      val ax = if (i in 6..18) (sin(2.0 * PI * 2.5 * i * 0.05) * 4_500.0).toInt().toShort() else 0
                      ImuSample20Hz(50, ax, 0, 9807, 0, 0, 0, 9807, 0)
                    },
                ),
              )
            } else {
              emptyList()
            }
          val events =
            if (bursts.isNotEmpty()) {
              listOf(
                TelemetryDiscreteEvent(600_000L, startEpoch + 600_000L, SmartSleepEventType.CANARY_FADE_START),
                TelemetryDiscreteEvent(640_000L, startEpoch + 640_000L, SmartSleepEventType.SHAKE_RESCUE),
              )
            } else {
              emptyList()
            }
          ReplayableSessionRecord(
            manifest =
              RecordedSleepSessionManifest(
                sessionId = "fuzz-$dsIdx-$sIdx",
                schemaVersion = 1,
                startedAtEpochMs = startEpoch,
                endedAtEpochMs = startEpoch + durationSec * 1_000L,
                bookFingerprint = "fp-$dsIdx",
                smartTimerActive = true,
                activationSource = TimerActivationSource.MANUAL,
                finalSurface = if (isMattress) SmartSleepSurface.MATTRESS else SmartSleepSurface.NIGHTSTAND,
                outcomeLabel =
                  SessionOutcomeLabel(
                    outcomeType = outcome,
                    inferredTrueSleepElapsedMs =
                      if (outcome == SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE ||
                        outcome == SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION
                      ) {
                        null
                      } else {
                        trueSleepSec * 1_000L
                      },
                    morningUnlockEpochMs = startEpoch + 8L * 3_600_000L,
                    netMorningSeekSeconds =
                      when (outcome) {
                        SmartSleepOutcomeType.OVERRUN_MORNING_REWIND -> -240.0
                        SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP -> 120.0
                        SmartSleepOutcomeType.EXACT_HIT -> 0.0
                        else -> null
                      },
                    awakeRescueElapsedMsList = rescues,
                    closedAtEpochMs = startEpoch + durationSec * 1_000L,
                  ),
              ),
            frames1Hz = frames,
            bursts20Hz = bursts,
            events = events,
          )
        }

      val opt1 = optimizer.optimize(settings, initialLearned, sessions, nowEpochMs)
      assertTrue(opt1.initialLoss.isFinite() && opt1.initialLoss >= 0f, "ds#$dsIdx opt1 initialLoss invalid")
      assertTrue(opt1.finalLoss.isFinite() && opt1.finalLoss >= 0f, "ds#$dsIdx opt1 finalLoss invalid")
      assertTrue(
        opt1.finalLoss <= opt1.initialLoss + 1e-5f,
        "ds#$dsIdx opt1 regressed: ${opt1.initialLoss} -> ${opt1.finalLoss}",
      )

      val opt2 = optimizer.optimize(settings, opt1.updatedState, sessions, nowEpochMs)
      assertTrue(
        opt2.finalLoss <= opt2.initialLoss + 1e-5f,
        "ds#$dsIdx opt2 regressed: ${opt2.initialLoss} -> ${opt2.finalLoss}",
      )

      // Every locked knob must remain 100% immutable across both passes
      for (k in lockedKeys) {
        assertEquals(readKnob(initialLearned, k), readKnob(opt1.updatedState, k), "ds#$dsIdx opt1 mutated locked $k")
        assertEquals(readKnob(initialLearned, k), readKnob(opt2.updatedState, k), "ds#$dsIdx opt2 mutated locked $k")
      }

      // Coupled dark/bright lux invariant must hold in resolved thresholds
      val resolvedAfter = settings.resolve(opt2.updatedState)
      assertTrue(
        resolvedAfter.brightLuxThreshold >= resolvedAfter.darkLuxThreshold * SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO - 1e-3f,
        "ds#$dsIdx lux coupling violated: dark=${resolvedAfter.darkLuxThreshold}, bright=${resolvedAfter.brightLuxThreshold}",
      )
    }
  }

  private fun runRleSegment(
    engine: SmartSleepScoreEngine,
    startElapsedMs: Long,
    stepDtMs: Long,
    stepCount: Int,
    seg: FuzzSegment,
  ): Long =
    engine.evaluateConstantRun(
      startElapsedMs = startElapsedMs,
      stepDtMs = stepDtMs,
      stepCount = stepCount,
      localMinuteOfDay = seg.localMinuteOfDay,
      screenInteractive = seg.screenInteractive,
      linearAccelRms3s = seg.linearAccelRms3s,
      linearAccelP9560s = seg.linearAccelP9560s,
      linearAccelPeak = seg.linearAccelPeak,
      mattressTossSustained = seg.mattressTossSustained,
      gyroRms3sRadS = seg.gyroRms3sRadS ?: Float.NaN,
      lux = seg.lux ?: Float.NaN,
      chargingTypeOrdinal = seg.chargingType.ordinal,
      isDndActive = seg.isDndActive,
      hoursUntilNextWakeAlarm = seg.hoursUntilNextWakeAlarm ?: Float.NaN,
      isFaceDown = seg.isFaceDown,
      volumeFraction = seg.volumeFraction,
      screenBrightness = seg.screenBrightness ?: Float.NaN,
      minutesSinceLastUnlock = seg.minutesSinceLastUnlock,
      networkTransportOrdinal = seg.networkTransport.ordinal,
      airplaneMode = seg.airplaneMode,
      pressureHpa = seg.pressureHpa ?: Float.NaN,
      inCarMode = seg.inCarMode,
      hasLocationPermission = seg.hasLocationPermission,
      speedKmh = seg.speedKmh ?: Float.NaN,
      audioRouteOrdinal = seg.audioRoute.ordinal,
      stepsInLast10s = seg.stepsInLast10s,
      hardwareStationary = seg.hardwareStationary,
    )

  private fun assertEngineStateParity(
    live: SmartSleepScoreEngine,
    rle: SmartSleepScoreEngine,
    label: String,
  ) {
    assertEquals(live.phase, rle.phase, "$label: phase mismatch")
    assertEquals(live.surface, rle.surface, "$label: surface mismatch")
    assertEquals(live.isCanaryFading, rle.isCanaryFading, "$label: isCanaryFading mismatch")
    assertEquals(live.readiness, rle.readiness, 1e-5f, "$label: readiness mismatch")
    assertEquals(live.lastMultiplier, rle.lastMultiplier, 1e-5f, "$label: lastMultiplier mismatch")
    val liveRem = live.projectedRemainingSeconds
    val rleRem = rle.projectedRemainingSeconds
    if (liveRem == null || rleRem == null) {
      assertEquals(liveRem, rleRem, "$label: projectedRemainingSeconds nullability mismatch")
    } else {
      assertTrue(abs(liveRem - rleRem) <= 1L, "$label: projectedRemainingSeconds $liveRem vs $rleRem")
    }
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

  private fun lockKnob(
    settings: SleepTimerSettings,
    key: SmartSleepThresholdKey,
  ): SleepTimerSettings =
    when (key) {
      SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> {
        settings.copy(
          scheduleStartMinutes = settings.scheduleStartMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> {
        settings.copy(
          scheduleEndMinutes = settings.scheduleEndMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
        settings.copy(
          nightstandBaseMinutes = settings.nightstandBaseMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
        settings.copy(
          mattressStillnessMinutes = settings.mattressStillnessMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
        settings.copy(
          mattressTossThresholdMs2 = settings.mattressTossThresholdMs2.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
        settings.copy(
          handheldTremorRmsMs2 = settings.handheldTremorRmsMs2.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
        settings.copy(
          gyroHandheldThresholdRadS = settings.gyroHandheldThresholdRadS.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
        settings.copy(darkLuxThreshold = settings.darkLuxThreshold.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
        settings.copy(
          brightLuxThreshold = settings.brightLuxThreshold.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.CANARY_FADE_SECONDS -> {
        settings.copy(canaryFadeSeconds = settings.canaryFadeSeconds.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> {
        settings.copy(shakeThresholdMs2 = settings.shakeThresholdMs2.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> {
        settings.copy(
          extraPreFadeRewindMinutes = settings.extraPreFadeRewindMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
        settings.copy(
          quietVolumeThreshold = settings.quietVolumeThreshold.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
        settings.copy(
          dimScreenThreshold = settings.dimScreenThreshold.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
        settings.copy(
          alarmProximityMaxHours = settings.alarmProximityMaxHours.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
        settings.copy(
          lockDurationRampMinutes = settings.lockDurationRampMinutes.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
        settings.copy(speedThresholdKmh = settings.speedThresholdKmh.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
        settings.copy(
          cabinPressureThresholdHpa = settings.cabinPressureThresholdHpa.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.DARK_LUX_BOOST -> {
        settings.copy(darkLuxBoost = settings.darkLuxBoost.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> {
        settings.copy(brightLuxSlowdown = settings.brightLuxSlowdown.copy(learnEnabled = false))
      }

      SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> {
        settings.copy(
          circadianNightBoost = settings.circadianNightBoost.copy(learnEnabled = false),
        )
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
        settings.copy(
          bluetoothAudioBoost = settings.bluetoothAudioBoost.copy(learnEnabled = false),
        )
      }

      SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
        settings.copy(
          speakerLoudSlowdown = settings.speakerLoudSlowdown.copy(learnEnabled = false),
        )
      }
    }

  private companion object {
    const val GYRO_STILL_BOOST = 1.05f
    const val GYRO_RESTLESS_SLOWDOWN = 0.90f
    const val HARDWARE_STATIONARY_BOOST = 1.05f
  }
}
