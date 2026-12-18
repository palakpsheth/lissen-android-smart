package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.math.ceil

class SmartSleepScoreEngineTest {
  @Nested
  inner class GravityFilter {
    @Test
    fun `seeded HighPassGravityFilter outputs zero linear accel on stationary first sample`() {
      val filter = HighPassGravityFilter(alpha = 0.8f)

      val first = filter.filter(0f, 0f, 9.80665f)
      assertEquals(0f, first.x, 1e-6f)
      assertEquals(0f, first.y, 1e-6f)
      assertEquals(0f, first.z, 1e-6f)
      assertEquals(0f, first.magnitude, 1e-6f)

      val second = filter.filter(0f, 0f, 9.80665f)
      assertEquals(0f, second.magnitude, 1e-5f)

      val shake = filter.filter(6.0f, 0f, 9.80665f)
      assertTrue(shake.x > 4.5f)
      assertEquals(0f, shake.z, 1e-4f)

      val invalid = filter.filter(Float.NaN, 0f, 9.80665f)
      assertEquals(0f, invalid.magnitude, 1e-6f)
    }
  }

  @Nested
  inner class OverridesAndResets {
    @Test
    fun `driving suppression in SCHEDULED mode emits DRIVING_SUPPRESSED and null projection`() {
      val engine =
        SmartSleepScoreEngine(
          settings = SleepTimerSettings.Default,
          learned = SmartSleepLearnedState.Empty,
          activationSource = TimerActivationSource.SCHEDULED,
        )

      engine.onSignal(quietStillSnapshot(elapsedMs = 0L))
      engine.onSignal(quietStillSnapshot(elapsedMs = 20_000L))
      assertTrue(engine.readiness > 0f)

      val actions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = 21_000L,
            inCarMode = true,
          ),
        )
      val projection = actions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, projection.phase)
      assertEquals(0f, projection.readiness, 1e-6f)
      assertNull(projection.projectedRemainingSeconds)

      val speedActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = 22_000L,
            inCarMode = false,
            hasLocationPermission = true,
            networkTransport = NetworkTransport.CELLULAR,
            speedKmh = 60f,
          ),
        )
      val speedProjection = speedActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, speedProjection.phase)
      assertNull(speedProjection.projectedRemainingSeconds)
    }

    @Test
    fun `driving suppression during active canary fade emits CancelCanaryFade before DRIVING_SUPPRESSED projection`() {
      val settings =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(5),
          canaryFadeSeconds = LearnableInt(45),
        )
      val engine =
        SmartSleepScoreEngine(
          settings = settings,
          learned = SmartSleepLearnedState.Empty,
          activationSource = TimerActivationSource.SCHEDULED,
        )

      var t = 0L
      while (!engine.isCanaryFading && t < 600_000L) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 30_000L
      }
      assertTrue(engine.isCanaryFading)
      assertEquals(SmartSleepPhase.CANARY_FADING, engine.phase)

      val actions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = t,
            inCarMode = true,
          ),
        )
      assertEquals(2, actions.size)
      assertEquals(SmartSleepAction.CancelCanaryFade, actions[0])
      val projection = actions[1] as SmartSleepAction.UpdateProjection
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, projection.phase)
      assertEquals(0f, projection.readiness, 1e-6f)
      assertNull(projection.projectedRemainingSeconds)
      assertFalse(engine.isCanaryFading)

      // Subsequent driving-suppressed tick does NOT re-emit CancelCanaryFade
      val nextActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = t + 1_000L,
            inCarMode = true,
          ),
        )
      assertEquals(1, nextActions.size)
      assertTrue(nextActions[0] is SmartSleepAction.UpdateProjection)
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, (nextActions[0] as SmartSleepAction.UpdateProjection).phase)

      // evaluateConstantRun while in canary fade also clears fade when driving suppression engages
      val replayEngine =
        SmartSleepScoreEngine(
          settings = settings,
          learned = SmartSleepLearnedState.Empty,
          activationSource = TimerActivationSource.SCHEDULED,
        )
      var rt = 0L
      while (!replayEngine.isCanaryFading && rt < 600_000L) {
        replayEngine.onSignal(quietStillSnapshot(elapsedMs = rt))
        rt += 30_000L
      }
      assertTrue(replayEngine.isCanaryFading)
      val triggerMs =
        replayEngine.evaluateConstantRun(
          startElapsedMs = rt,
          stepDtMs = 1_000L,
          stepCount = 10,
          localMinuteOfDay = 23 * 60,
          screenInteractive = false,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.02f,
          mattressTossSustained = false,
          gyroRms3sRadS = Float.NaN,
          lux = Float.NaN,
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
          inCarMode = true,
          hasLocationPermission = false,
          speedKmh = Float.NaN,
          audioRouteOrdinal = AudioOutputRoute.UNKNOWN.ordinal,
          stepsInLast10s = 0,
          hardwareStationary = false,
        )
      assertEquals(Long.MIN_VALUE, triggerMs)
      assertFalse(replayEngine.isCanaryFading)
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, replayEngine.phase)
      assertEquals(0f, replayEngine.readiness, 1e-6f)
    }

    @Test
    fun `MANUAL activation is not suppressed by driving and flights are never suppressed`() {
      val manualEngine =
        SmartSleepScoreEngine(
          settings = SleepTimerSettings.Default,
          learned = SmartSleepLearnedState.Empty,
          activationSource = TimerActivationSource.MANUAL,
        )

      manualEngine.onSignal(quietStillSnapshot(elapsedMs = 0L, inCarMode = true))
      val manualActions = manualEngine.onSignal(quietStillSnapshot(elapsedMs = 10_000L, inCarMode = true))
      val manualProjection = manualActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertTrue(manualProjection.phase != SmartSleepPhase.DRIVING_SUPPRESSED)
      assertNotNull(manualProjection.projectedRemainingSeconds)

      val flightEngine =
        SmartSleepScoreEngine(
          settings = SleepTimerSettings.Default,
          learned = SmartSleepLearnedState(localGroundPressureHpa = 1013f),
          activationSource = TimerActivationSource.SCHEDULED,
        )
      flightEngine.onSignal(
        quietStillSnapshot(
          elapsedMs = 0L,
          hasLocationPermission = true,
          networkTransport = NetworkTransport.WIFI,
          pressureHpa = 790f,
          speedKmh = 800f,
        ),
      )
      val flightActions =
        flightEngine.onSignal(
          quietStillSnapshot(
            elapsedMs = 10_000L,
            hasLocationPermission = true,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 790f,
            speedKmh = 800f,
          ),
        )
      val flightProjection = flightActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertTrue(flightProjection.phase != SmartSleepPhase.DRIVING_SUPPRESSED)
      assertNotNull(flightProjection.projectedRemainingSeconds)
    }

    @Test
    fun `HANDHELD_ACTIVE via screen, tremor, or gyro decays readiness and emits null projection`() {
      val engine = SmartSleepScoreEngine(SleepTimerSettings.Default)
      var t = 0L
      repeat(10) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 20_000L
      }
      val peakReadiness = engine.readiness
      assertTrue(peakReadiness > 0.1f)

      val screenActions = engine.onSignal(quietStillSnapshot(elapsedMs = t, screenInteractive = true))
      val screenProjection = screenActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, screenProjection.phase)
      assertNull(screenProjection.projectedRemainingSeconds)
      val expectedAfterScreen = (peakReadiness - 0.02f * 20f).coerceAtLeast(0f)
      assertEquals(expectedAfterScreen, screenProjection.readiness, 1e-4f)

      // Rebuild readiness and test accel tremor trigger
      t += 1_000L
      repeat(10) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 20_000L
      }
      val beforeTremor = engine.readiness
      val tremorActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = t,
            linearAccelRms3s = SleepTimerSettings.DEFAULT_HANDHELD_TREMOR_RMS_MS2 + 0.10f,
          ),
        )
      val tremorProjection = tremorActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, tremorProjection.phase)
      assertNull(tremorProjection.projectedRemainingSeconds)
      assertTrue(tremorProjection.readiness < beforeTremor)

      // Rebuild readiness and test gyro trigger
      t += 1_000L
      repeat(10) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 20_000L
      }
      val beforeGyro = engine.readiness
      val gyroActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = t,
            gyroRms3sRadS = SleepTimerSettings.DEFAULT_GYRO_HANDHELD_THRESHOLD_RAD_S + 0.02f,
          ),
        )
      val gyroProjection = gyroActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, gyroProjection.phase)
      assertNull(gyroProjection.projectedRemainingSeconds)
      assertTrue(gyroProjection.readiness < beforeGyro)
    }

    @Test
    fun `stepsInLast10s at least 2, unplugging, and user interaction reset readiness to zero`() {
      val engine = SmartSleepScoreEngine(SleepTimerSettings.Default)
      engine.onSignal(quietStillSnapshot(elapsedMs = 0L, chargingType = ChargingType.AC))
      engine.onSignal(quietStillSnapshot(elapsedMs = 20_000L, chargingType = ChargingType.AC))
      assertTrue(engine.readiness > 0f)

      // Steps >= 2 resets readiness
      engine.onSignal(quietStillSnapshot(elapsedMs = 25_000L, chargingType = ChargingType.AC, stepsInLast10s = 2))
      assertEquals(0f, engine.readiness, 1e-6f)

      // Rebuild then unplug AC -> NONE resets readiness
      engine.onSignal(quietStillSnapshot(elapsedMs = 45_000L, chargingType = ChargingType.AC))
      assertTrue(engine.readiness > 0f)
      engine.onSignal(quietStillSnapshot(elapsedMs = 46_000L, chargingType = ChargingType.NONE))
      assertEquals(0f, engine.readiness, 1e-6f)

      // Rebuild then explicit user interaction resets readiness
      engine.onSignal(quietStillSnapshot(elapsedMs = 66_000L, chargingType = ChargingType.NONE))
      assertTrue(engine.readiness > 0f)
      engine.onUserInteraction()
      assertEquals(0f, engine.readiness, 1e-6f)

      // Disabled step detector ignores steps
      val noStepsEngine = SmartSleepScoreEngine(SleepTimerSettings(stepDetectorEnabled = false))
      noStepsEngine.onSignal(quietStillSnapshot(elapsedMs = 0L))
      noStepsEngine.onSignal(quietStillSnapshot(elapsedMs = 20_000L, stepsInLast10s = 5))
      assertTrue(noStepsEngine.readiness > 0f)
    }
  }

  @Nested
  inner class SurfaceAndMultipliers {
    @Test
    fun `classifies NIGHTSTAND after 15s settle plus 60s stillness and dynamically upgrades to MATTRESS on toss`() {
      val engine = SmartSleepScoreEngine(SleepTimerSettings.Default)

      var lastProjection: SmartSleepAction.UpdateProjection? = null
      for (sec in 0..74) {
        val actions =
          engine.onSignal(
            quietStillSnapshot(
              elapsedMs = sec * 1_000L,
              linearAccelP9560s = 0.02f,
              gyroRms3sRadS = 0.001f,
            ),
          )
        lastProjection = actions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      }
      assertEquals(SmartSleepSurface.UNKNOWN, lastProjection?.surface)
      assertEquals(SmartSleepPhase.CALIBRATING, lastProjection?.phase)

      val classifiedActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = 75_000L,
            linearAccelP9560s = 0.02f,
            gyroRms3sRadS = 0.001f,
          ),
        )
      val nightstandProj = classifiedActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepSurface.NIGHTSTAND, nightstandProj.surface)
      assertEquals(SmartSleepPhase.ARMED_NIGHTSTAND, nightstandProj.phase)
      assertTrue(nightstandProj.readiness > 0f)

      // Later mattress toss dynamically upgrades surface to MATTRESS and resets readiness
      val upgradeActions =
        engine.onSignal(
          quietStillSnapshot(
            elapsedMs = 90_000L,
            mattressTossSustained = true,
            linearAccelP9560s = 0.12f,
          ),
        )
      val mattressProj = upgradeActions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()
      assertEquals(SmartSleepSurface.MATTRESS, mattressProj.surface)
      assertEquals(SmartSleepPhase.ARMED_MATTRESS, mattressProj.phase)
      assertEquals(0f, mattressProj.readiness, 1e-6f)
    }

    @Test
    fun `handles all-null optional sensors with zero NPE and valid projection`() {
      val engine = SmartSleepScoreEngine(SleepTimerSettings.Default)
      val nullSensorSnapshot =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = 0L,
          localMinuteOfDay = 23 * 60,
          screenInteractive = false,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.03f,
          mattressTossSustained = false,
          gyroRms3sRadS = null,
          lux = null,
          chargingType = ChargingType.NONE,
          isDndActive = false,
          hoursUntilNextWakeAlarm = null,
          isFaceDown = false,
          volumeFraction = 0.5f,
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
        )

      engine.onSignal(nullSensorSnapshot)
      val actions = engine.onSignal(nullSensorSnapshot.copy(elapsedRealtimeMs = 10_000L))
      val proj = actions.filterIsInstance<SmartSleepAction.UpdateProjection>().single()

      assertTrue(proj.readiness.isFinite() && proj.readiness > 0f)
      assertNotNull(proj.projectedRemainingSeconds)
      val expectedRemaining =
        ceil((1.0 - proj.readiness.toDouble()) * SleepTimerSettings.DEFAULT_NIGHTSTAND_BASE_MINUTES * 60.0).toLong()
      assertEquals(expectedRemaining, proj.projectedRemainingSeconds)
    }

    @Test
    fun `applies Bluetooth boost vs loud speaker slowdown and 10s light hysteresis`() {
      val settings =
        SleepTimerSettings(
          bluetoothAudioBoost = LearnableFloat(1.30f),
          speakerLoudSlowdown = LearnableFloat(0.60f),
          darkLuxBoost = LearnableFloat(1.40f),
          brightLuxSlowdown = LearnableFloat(0.50f),
        )
      val btEngine = SmartSleepScoreEngine(settings)
      val wiredEngine = SmartSleepScoreEngine(settings)
      val speakerLoudEngine = SmartSleepScoreEngine(settings)
      val speakerQuietEngine = SmartSleepScoreEngine(settings)

      listOf(btEngine, wiredEngine, speakerLoudEngine, speakerQuietEngine).forEach {
        it.onSignal(quietStillSnapshot(elapsedMs = 0L))
      }

      btEngine.onSignal(
        quietStillSnapshot(
          elapsedMs = 20_000L,
          audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
          volumeFraction = 0.5f,
        ),
      )
      wiredEngine.onSignal(
        quietStillSnapshot(
          elapsedMs = 20_000L,
          audioRoute = AudioOutputRoute.WIRED_HEADSET,
          volumeFraction = 0.5f,
        ),
      )
      speakerLoudEngine.onSignal(
        quietStillSnapshot(
          elapsedMs = 20_000L,
          audioRoute = AudioOutputRoute.BUILTIN_SPEAKER,
          volumeFraction = 0.85f,
        ),
      )
      speakerQuietEngine.onSignal(
        quietStillSnapshot(
          elapsedMs = 20_000L,
          audioRoute = AudioOutputRoute.BUILTIN_SPEAKER,
          volumeFraction = 0.50f,
        ),
      )

      assertEquals(btEngine.readiness, wiredEngine.readiness, 1e-6f)
      assertTrue(btEngine.readiness > speakerQuietEngine.readiness)
      assertTrue(speakerQuietEngine.readiness > speakerLoudEngine.readiness)

      // 10s light hysteresis: brief 5s bright flash does NOT drop dark multiplier
      val lightEngine = SmartSleepScoreEngine(settings)
      for (sec in 0..11) {
        lightEngine.onSignal(quietStillSnapshot(elapsedMs = sec * 1_000L, lux = 0.5f))
      }
      val darkMult = lightEngine.lastMultiplier
      assertTrue(darkMult > 1.2f)

      // 5 seconds of bright lux (< 10s hysteresis) retains dark multiplier
      for (sec in 12..16) {
        lightEngine.onSignal(quietStillSnapshot(elapsedMs = sec * 1_000L, lux = 80f))
      }
      assertEquals(darkMult, lightEngine.lastMultiplier, 1e-4f)

      // Continuing bright lux past 10s total switches to bright slowdown
      for (sec in 17..23) {
        lightEngine.onSignal(quietStillSnapshot(elapsedMs = sec * 1_000L, lux = 80f))
      }
      assertTrue(lightEngine.lastMultiplier < 0.7f)
    }

    @Test
    fun `disabling the bedtime schedule drops the circadian multiplier`() {
      fun multiplierAt(
        minuteOfDay: Int,
        scheduleEnabled: Boolean,
      ): Float {
        val engine = SmartSleepScoreEngine(SleepTimerSettings(scheduleEnabled = scheduleEnabled))
        engine.onSignal(quietStillSnapshot(elapsedMs = 0L, localMinuteOfDay = minuteOfDay))
        engine.onSignal(quietStillSnapshot(elapsedMs = 1_000L, localMinuteOfDay = minuteOfDay))
        return engine.lastMultiplier
      }

      assertEquals(0.85f, multiplierAt(minuteOfDay = 13 * 60, scheduleEnabled = true), 1e-4f)
      assertEquals(1.0f, multiplierAt(minuteOfDay = 13 * 60, scheduleEnabled = false), 1e-4f)
      assertEquals(1.25f, multiplierAt(minuteOfDay = 2 * 60, scheduleEnabled = true), 1e-4f)
      assertEquals(1.0f, multiplierAt(minuteOfDay = 2 * 60, scheduleEnabled = false), 1e-4f)
    }

    @Test
    fun `clamps combined multiplier product to 0_25 through 2_50 and dt to 30s`() {
      val extremeBoostSettings =
        SleepTimerSettings(
          darkLuxBoost = LearnableFloat(2.00f),
          circadianNightBoost = LearnableFloat(2.00f),
          chargingBoost = LearnableFloat(2.00f),
          dndBoost = LearnableFloat(2.00f),
          nextAlarmBoost = LearnableFloat(2.00f),
          faceDownBoost = LearnableFloat(2.00f),
          quietDimBoost = LearnableFloat(2.00f),
          lockDurationBoost = LearnableFloat(2.00f),
          wifiFlightBoost = LearnableFloat(2.00f),
          bluetoothAudioBoost = LearnableFloat(2.00f),
        )
      val boostEngine = SmartSleepScoreEngine(extremeBoostSettings)
      for (sec in 0..12) {
        boostEngine.onSignal(
          quietStillSnapshot(
            elapsedMs = sec * 1_000L,
            localMinuteOfDay = 2 * 60,
            lux = 0.1f,
            chargingType = ChargingType.AC,
            isDndActive = true,
            hoursUntilNextWakeAlarm = 6.0f,
            isFaceDown = true,
            volumeFraction = 0.1f,
            screenBrightness = 0.05f,
            minutesSinceLastUnlock = 20f,
            networkTransport = NetworkTransport.WIFI,
            audioRoute = AudioOutputRoute.BLUETOOTH_BLE,
            gyroRms3sRadS = 0.001f,
          ),
        )
      }
      assertEquals(2.50f, boostEngine.lastMultiplier, 1e-5f)

      val extremeSlowSettings =
        SleepTimerSettings(
          brightLuxSlowdown = LearnableFloat(0.40f),
          daytimeSlowdown = LearnableFloat(0.40f),
          cellularSlowdown = LearnableFloat(0.40f),
          speakerLoudSlowdown = LearnableFloat(0.40f),
        )
      val slowEngine = SmartSleepScoreEngine(extremeSlowSettings)
      for (sec in 0..12) {
        slowEngine.onSignal(
          quietStillSnapshot(
            elapsedMs = sec * 1_000L,
            localMinuteOfDay = 13 * 60,
            lux = 100f,
            networkTransport = NetworkTransport.CELLULAR,
            audioRoute = AudioOutputRoute.BUILTIN_SPEAKER,
            volumeFraction = 0.90f,
          ),
        )
      }
      assertEquals(0.25f, slowEngine.lastMultiplier, 1e-5f)

      // dt clamp: a 10-minute jump counts as at most 30s
      val dtEngine = SmartSleepScoreEngine(SleepTimerSettings(nightstandBaseMinutes = LearnableInt(10)))
      dtEngine.onSignal(quietStillSnapshot(elapsedMs = 0L))
      dtEngine.onSignal(quietStillSnapshot(elapsedMs = 600_000L))
      // 30s / 600s = 0.05 readiness (neutral multiplier 1.0)
      assertEquals(0.05f, dtEngine.readiness, 1e-4f)
    }

    @Test
    fun `evaluateConstantRun updates light hysteresis during HANDHELD_ACTIVE and DRIVING_SUPPRESSED`() {
      val settings =
        SleepTimerSettings(
          darkLuxBoost = LearnableFloat(1.40f),
        )
      val resolved = settings.resolve()

      // 1. HANDHELD_ACTIVE in dark for 30s -> put down
      val handheldEngine = SmartSleepScoreEngine(resolved)
      handheldEngine.evaluateConstantRun(
        startElapsedMs = 0L,
        stepDtMs = 1_000L,
        stepCount = 30,
        localMinuteOfDay = 23 * 60,
        screenInteractive = true,
        linearAccelRms3s = 0.01f,
        linearAccelP9560s = 0.02f,
        linearAccelPeak = 0.02f,
        mattressTossSustained = false,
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
      assertEquals(SmartSleepPhase.HANDHELD_ACTIVE, handheldEngine.phase)
      handheldEngine.onSignal(quietStillSnapshot(elapsedMs = 30_000L, screenInteractive = false, lux = 0.5f))
      assertEquals(1.40f, handheldEngine.lastMultiplier, 1e-4f)

      // 2. DRIVING_SUPPRESSED in dark for 30s -> parked
      val drivingEngine =
        SmartSleepScoreEngine(
          resolved = resolved,
          activationSource = TimerActivationSource.SCHEDULED,
        )
      drivingEngine.evaluateConstantRun(
        startElapsedMs = 0L,
        stepDtMs = 1_000L,
        stepCount = 30,
        localMinuteOfDay = 23 * 60,
        screenInteractive = false,
        linearAccelRms3s = 0.01f,
        linearAccelP9560s = 0.02f,
        linearAccelPeak = 0.02f,
        mattressTossSustained = false,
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
        inCarMode = true,
        hasLocationPermission = false,
        speedKmh = Float.NaN,
        audioRouteOrdinal = AudioOutputRoute.UNKNOWN.ordinal,
        stepsInLast10s = 0,
        hardwareStationary = false,
      )
      assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, drivingEngine.phase)
      drivingEngine.onSignal(quietStillSnapshot(elapsedMs = 30_000L, inCarMode = false, lux = 0.5f))
      assertEquals(1.40f, drivingEngine.lastMultiplier, 1e-4f)
    }
  }

  @Nested
  inner class FadeOnlyShakeRescue {
    @Test
    fun `ignores shake when not fading and rejects nightstand double-knock or single spike during fade`() {
      val settings =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(5),
          canaryFadeSeconds = LearnableInt(45),
          shakeThresholdMs2 = LearnableFloat(5.5f),
          shakeToExtendInFade = true,
        )
      val engine = SmartSleepScoreEngine(settings)

      // Strong shake BEFORE canary fade is completely ignored
      engine.onSignal(quietStillSnapshot(elapsedMs = 0L))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = 100L, linearAccelMagnitude = 9.0f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = 300L, linearAccelMagnitude = 9.5f))
      assertFalse(engine.isCanaryFading)

      // Advance until canary fade triggers (5 min = 300s -> 11 steps of 30s)
      var t = 0L
      var fadeStarted: SmartSleepAction.StartCanaryFade? = null
      while (fadeStarted == null && t < 600_000L) {
        t += 30_000L
        val actions = engine.onSignal(quietStillSnapshot(elapsedMs = t))
        fadeStarted = actions.filterIsInstance<SmartSleepAction.StartCanaryFade>().firstOrNull()
      }
      assertNotNull(fadeStarted)
      assertEquals(45, fadeStarted?.fadeSeconds)
      assertTrue(engine.isCanaryFading)

      // Nightstand double-knock (below shakeThresholdMs2 = 5.5) does NOT rescue
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 100L, linearAccelMagnitude = 4.2f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 350L, linearAccelMagnitude = 4.4f))
      assertTrue(engine.isCanaryFading)

      // Single strong spike, followed by another > 600ms later, does NOT rescue
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 1_000L, linearAccelMagnitude = 7.0f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 1_700L, linearAccelMagnitude = 7.2f))
      assertTrue(engine.isCanaryFading)

      // >= 2 samples >= shakeThresholdMs2 within 600ms emits RescueFade(SHAKE_RESCUE)
      val rescue = engine.onAccelSample(elapsedRealtimeMs = t + 2_000L, linearAccelMagnitude = 6.5f)
      assertEquals(SmartSleepAction.RescueFade(SmartSleepEventType.SHAKE_RESCUE), rescue)
      assertFalse(engine.isCanaryFading)
      assertEquals(0f, engine.readiness, 1e-6f)
    }

    @Test
    fun `respects shakeToExtendInFade false even during canary fade`() {
      val settings =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(5),
          shakeToExtendInFade = false,
          shakeThresholdMs2 = LearnableFloat(5.5f),
        )
      val engine = SmartSleepScoreEngine(settings)
      var t = 0L
      while (!engine.isCanaryFading && t < 600_000L) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 30_000L
      }
      assertTrue(engine.isCanaryFading)

      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 100L, linearAccelMagnitude = 9.0f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 250L, linearAccelMagnitude = 9.0f))
      assertTrue(engine.isCanaryFading)
    }

    @Test
    fun `requires at least 100ms gap between shake hits to reject single multi-sample bump`() {
      val settings =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(5),
          shakeThresholdMs2 = LearnableFloat(5.5f),
          shakeToExtendInFade = true,
        )
      val engine = SmartSleepScoreEngine(settings)
      var t = 0L
      while (!engine.isCanaryFading && t < 600_000L) {
        engine.onSignal(quietStillSnapshot(elapsedMs = t))
        t += 30_000L
      }
      assertTrue(engine.isCanaryFading)

      // Sub-100ms consecutive samples from a single bump MUST NOT trigger shake rescue
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 100L, linearAccelMagnitude = 8.0f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 150L, linearAccelMagnitude = 8.2f))
      assertNull(engine.onAccelSample(elapsedRealtimeMs = t + 199L, linearAccelMagnitude = 7.9f))
      assertTrue(engine.isCanaryFading)

      // Reaching >= 100ms after first hit (within 600ms window) triggers shake rescue
      val rescue = engine.onAccelSample(elapsedRealtimeMs = t + 200L, linearAccelMagnitude = 7.5f)
      assertEquals(SmartSleepAction.RescueFade(SmartSleepEventType.SHAKE_RESCUE), rescue)
      assertFalse(engine.isCanaryFading)
    }
  }

  @Nested
  inner class ProjectionCap {
    private fun engineWith(maxProjectionMinutes: Int?) =
      SmartSleepScoreEngine(
        settings =
          SleepTimerSettings(
            maxProjectionEnabled = maxProjectionMinutes != null,
            maxProjectionMinutes = maxProjectionMinutes ?: SleepTimerSettings.DEFAULT_MAX_PROJECTION_MINUTES,
            nightstandBaseMinutes = LearnableInt(90, learnEnabled = false),
            brightLuxSlowdown = LearnableFloat(0.55f),
          ),
        learned = SmartSleepLearnedState.Empty,
      )

    private fun projectionAt(
      engine: SmartSleepScoreEngine,
      elapsedMs: Long,
    ): SmartSleepAction.UpdateProjection =
      engine
        .onSignal(
          quietStillSnapshot(
            elapsedMs = elapsedMs,
            localMinuteOfDay = 12 * 60,
            lux = 120f,
            volumeFraction = 1.0f,
            networkTransport = NetworkTransport.CELLULAR,
          ),
        ).filterIsInstance<SmartSleepAction.UpdateProjection>()
        .last()

    @Test
    fun `the projection is capped at the configured maximum`() {
      assertEquals(7_200L, projectionAt(engineWith(120), 20_000L).projectedRemainingSeconds)
    }

    @Test
    fun `off leaves the projection uncapped`() {
      val raw = projectionAt(engineWith(null), 20_000L).projectedRemainingSeconds ?: 0L
      // strictly between the 2h cap and the 8h cap, so the 480-minute comparison is not vacuous
      assertTrue(raw in 7_201L until 28_800L, "raw projection $raw is not in the interesting range")
    }

    @Test
    fun `a value below the cap is unchanged`() {
      assertEquals(
        projectionAt(engineWith(null), 20_000L).projectedRemainingSeconds,
        projectionAt(engineWith(480), 20_000L).projectedRemainingSeconds,
      )
    }

    @Test
    fun `the cap only changes the projected seconds`() {
      val capped = engineWith(15)
      val uncapped = engineWith(null)

      repeat(600) { i ->
        val t = i * 1_000L

        fun snap() =
          quietStillSnapshot(
            elapsedMs = t,
            localMinuteOfDay = 12 * 60,
            lux = 120f,
            volumeFraction = 1.0f,
            networkTransport = NetworkTransport.CELLULAR,
          )

        val a = capped.onSignal(snap()).filterIsInstance<SmartSleepAction.UpdateProjection>().lastOrNull()
        val b = uncapped.onSignal(snap()).filterIsInstance<SmartSleepAction.UpdateProjection>().lastOrNull()

        assertEquals(b?.readiness, a?.readiness)
        assertEquals(b?.phase, a?.phase)
        assertEquals(minOf(b?.projectedRemainingSeconds ?: 0L, 900L), a?.projectedRemainingSeconds)
      }
    }
  }

  private fun quietStillSnapshot(
    elapsedMs: Long,
    localMinuteOfDay: Int = 23 * 60,
    screenInteractive: Boolean = false,
    linearAccelRms3s: Float = 0.01f,
    linearAccelP9560s: Float = 0.02f,
    linearAccelPeak: Float = 0.02f,
    mattressTossSustained: Boolean = false,
    gyroRms3sRadS: Float? = null,
    lux: Float? = null,
    chargingType: ChargingType = ChargingType.NONE,
    isDndActive: Boolean = false,
    hoursUntilNextWakeAlarm: Float? = null,
    isFaceDown: Boolean = false,
    volumeFraction: Float = 0.5f,
    screenBrightness: Float? = null,
    minutesSinceLastUnlock: Float = 0f,
    networkTransport: NetworkTransport = NetworkTransport.OTHER,
    airplaneMode: Boolean = false,
    pressureHpa: Float? = null,
    inCarMode: Boolean = false,
    hasLocationPermission: Boolean = false,
    speedKmh: Float? = null,
    audioRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    stepsInLast10s: Int = 0,
    hardwareStationary: Boolean = false,
  ): SmartSleepSignalSnapshot =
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
