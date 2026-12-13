package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartSleepOnlineLearnerTest {
  @Test
  fun `learnEnabled false keeps all 32 knobs strictly immutable`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default.withAllLearnEnabled(false)
    val existing =
      SmartSleepLearnedState(
        nightstandBaseMinutes = 25,
        shakeThresholdMs2 = 6.2f,
        darkLuxBoost = 1.30f,
      )
    val observation =
      SmartSleepSessionObservation(
        sessionId = "sess-immutable",
        sessionStartMinuteOfDay = 23 * 60 + 30,
        sessionEndMinuteOfDay = 6 * 60 + 30,
        surface = SmartSleepSurface.NIGHTSTAND,
        outcomeType = SmartSleepOutcomeType.OVERRUN_MORNING_REWIND,
        observedNightstandMinutes = 45f,
        observedMattressStillnessMinutes = 30f,
        observedMattressTossPeakMs2 = 0.40f,
        observedHandheldTremorRmsMs2 = 0.60f,
        observedGyroHandheldRadS = 0.08f,
        observedDarkLux = 8.0f,
        observedBrightLux = 40.0f,
        observedCanaryFadeSeconds = 75f,
        shakeSamplesAxisMs2 = listOf(0f, 4.4f, -4.5f, 4.3f, -4.1f),
        observedExtraRewindMinutes = 5f,
        observedQuietVolume = 0.15f,
        observedDimBrightness = 0.06f,
        observedAlarmProximityHours = 8f,
        observedLockDurationRampMinutes = 25f,
        observedDrivingSpeedKmh = 35f,
        observedCabinPressureHpa = 790f,
        activeBoostSignals = setOf(SmartSleepThresholdKey.DARK_LUX_BOOST, SmartSleepThresholdKey.CHARGING_BOOST),
        activeSlowdownSignals = setOf(SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN),
        multiplierDirection = 1.0f,
      )

    val updated = learner.learnFromSession(settings, existing, observation)

    assertEquals(existing.scheduleStartMinutes, updated.scheduleStartMinutes)
    assertEquals(existing.scheduleEndMinutes, updated.scheduleEndMinutes)
    assertEquals(existing.nightstandBaseMinutes, updated.nightstandBaseMinutes)
    assertEquals(existing.mattressStillnessMinutes, updated.mattressStillnessMinutes)
    assertEquals(existing.mattressTossThresholdMs2, updated.mattressTossThresholdMs2)
    assertEquals(existing.handheldTremorRmsMs2, updated.handheldTremorRmsMs2)
    assertEquals(existing.gyroHandheldThresholdRadS, updated.gyroHandheldThresholdRadS)
    assertEquals(existing.darkLuxThreshold, updated.darkLuxThreshold)
    assertEquals(existing.brightLuxThreshold, updated.brightLuxThreshold)
    assertEquals(existing.canaryFadeSeconds, updated.canaryFadeSeconds)
    assertEquals(existing.shakeThresholdMs2, updated.shakeThresholdMs2)
    assertEquals(existing.extraPreFadeRewindMinutes, updated.extraPreFadeRewindMinutes)
    assertEquals(existing.quietVolumeThreshold, updated.quietVolumeThreshold)
    assertEquals(existing.dimScreenThreshold, updated.dimScreenThreshold)
    assertEquals(existing.alarmProximityMaxHours, updated.alarmProximityMaxHours)
    assertEquals(existing.lockDurationRampMinutes, updated.lockDurationRampMinutes)
    assertEquals(existing.speedThresholdKmh, updated.speedThresholdKmh)
    assertEquals(existing.cabinPressureThresholdHpa, updated.cabinPressureThresholdHpa)
    assertEquals(existing.darkLuxBoost, updated.darkLuxBoost)
    assertEquals(existing.brightLuxSlowdown, updated.brightLuxSlowdown)
    assertEquals(existing.chargingBoost, updated.chargingBoost)
  }

  @Test
  fun `circular midnight wrap maps 23_50 plus 00_10 to 00_00 and ignores 14_00 daytime nap`() {
    val learner = SmartSleepOnlineLearner()
    val settings =
      SleepTimerSettings(
        scheduleStartMinutes = LearnableInt(manualValue = 23 * 60 + 50, learnEnabled = true),
      )

    val wrapped =
      learner.learnFromSession(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        observation =
          SmartSleepSessionObservation(
            sessionId = "midnight-wrap",
            sessionStartMinuteOfDay = 10,
          ),
        emaAlpha = 0.5f,
      )
    assertEquals(0, wrapped.scheduleStartMinutes)

    // 14:00 (840 min) daytime nap MUST be ignored by nocturnal 19:00..05:00 guard
    val afterNap =
      learner.learnFromSession(
        settings = settings,
        currentLearned = wrapped,
        observation =
          SmartSleepSessionObservation(
            sessionId = "afternoon-nap",
            sessionStartMinuteOfDay = 14 * 60,
          ),
        emaAlpha = 0.5f,
      )
    assertEquals(0, afterNap.scheduleStartMinutes)

    // Antipodal hypot < 1e-6 guard (00:00 and 12:00 at alpha = 0.5) returns currentMinute safely
    assertEquals(0, SmartSleepOnlineLearner.circularEmaMinute(currentMinute = 0, observedMinute = 720, alpha = 0.5f))
  }

  @Test
  fun `oscillatory shake guard rejects single phone-lift spike and accepts oscillatory shake`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default

    // Single phone-lift spike (0 reversals) -> rejected
    val afterLift =
      learner.learnFromSession(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        observation =
          SmartSleepSessionObservation(
            sessionId = "lift-spike",
            shakeSamplesAxisMs2 = listOf(0f, 1.5f, 4.3f, 4.9f, 2.8f, 0.4f),
          ),
      )
    assertNull(afterLift.shakeThresholdMs2)

    // Single impulse + one recoil (1 reversal < 2) -> rejected
    val afterSingleRecoil =
      learner.learnFromSession(
        settings = settings,
        currentLearned = afterLift,
        observation =
          SmartSleepSessionObservation(
            sessionId = "single-recoil",
            shakeSamplesAxisMs2 = listOf(0f, 4.8f, -2.5f, 0.1f),
          ),
      )
    assertNull(afterSingleRecoil.shakeThresholdMs2)

    // Oscillatory sub-threshold shake (>= 2 reversals) -> accepted and lowers threshold toward shake peak
    val afterOscillatory =
      learner.learnFromSession(
        settings = settings,
        currentLearned = afterSingleRecoil,
        observation =
          SmartSleepSessionObservation(
            sessionId = "oscillatory-shake",
            shakeSamplesAxisMs2 = listOf(0f, 4.3f, -4.1f, 4.5f, -3.9f, 0.2f),
          ),
      )
    assertNotNull(afterOscillatory.shakeThresholdMs2)
    assertTrue(afterOscillatory.shakeThresholdMs2!! < SleepTimerSettings.DEFAULT_SHAKE_THRESHOLD_MS2)
  }

  @Test
  fun `in-flight airplane Wi-Fi 780 hPa does not poison localGroundPressureHpa`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default
    val baseline = SmartSleepLearnedState(localGroundPressureHpa = 1012.0f)

    // In-flight Wi-Fi at 780 hPa (< 800 hPa) -> rejected
    val afterFlightWifi =
      learner.learnFromSession(
        settings = settings,
        currentLearned = baseline,
        observation =
          SmartSleepSessionObservation(
            sessionId = "flight-wifi",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 780.0f,
          ),
      )
    assertEquals(1012.0f, afterFlightWifi.localGroundPressureHpa)

    // Airplane mode at 950 hPa -> rejected
    val afterAirplane =
      learner.learnFromSession(
        settings = settings,
        currentLearned = baseline,
        observation =
          SmartSleepSessionObservation(
            sessionId = "airplane-mode",
            airplaneMode = true,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 950.0f,
          ),
      )
    assertEquals(1012.0f, afterAirplane.localGroundPressureHpa)

    // Moving GPS speed > 10 km/h -> rejected
    val afterMoving =
      learner.learnFromSession(
        settings = settings,
        currentLearned = baseline,
        observation =
          SmartSleepSessionObservation(
            sessionId = "moving-gps",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 960.0f,
            gpsSpeedKmh = 65.0f,
          ),
      )
    assertEquals(1012.0f, afterMoving.localGroundPressureHpa)

    // Valid stationary ground Wi-Fi at 1002 hPa -> accepted
    val afterGroundWifi =
      learner.learnFromSession(
        settings = settings,
        currentLearned = baseline,
        observation =
          SmartSleepSessionObservation(
            sessionId = "ground-wifi",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 1002.0f,
            gpsSpeedKmh = 0.0f,
          ),
      )
    val groundPressure = requireNotNull(afterGroundWifi.localGroundPressureHpa)
    assertTrue(groundPressure < 1012.0f)
    assertTrue(groundPressure > 1002.0f)
  }

  @Test
  fun `enforces 1-update-per-session cap and sanitizes Float NaN and Infinity`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default

    val first =
      learner.learnFromSession(
        settings = settings,
        currentLearned =
          SmartSleepLearnedState(
            darkLuxBoost = Float.NaN,
            chargingBoost = Float.POSITIVE_INFINITY,
          ),
        observation =
          SmartSleepSessionObservation(
            sessionId = "dup-session",
            observedNightstandMinutes = 40f,
            observedDarkLux = Float.NaN,
            observedBrightLux = Float.POSITIVE_INFINITY,
            pressureHpa = Float.NaN,
          ),
      )
    assertNull(first.darkLuxThreshold)
    assertNull(first.brightLuxThreshold)
    assertNull(first.darkLuxBoost)
    assertNull(first.chargingBoost)
    assertNull(first.localGroundPressureHpa)
    assertNotNull(first.nightstandBaseMinutes)
    assertTrue(first.nightstandBaseMinutes!! > SleepTimerSettings.DEFAULT_NIGHTSTAND_BASE_MINUTES)
    assertEquals(1, first.trainedSessionsCount)

    // Second call with same sessionId is strictly ignored
    val second =
      learner.learnFromSession(
        settings = settings,
        currentLearned = first,
        observation =
          SmartSleepSessionObservation(
            sessionId = "dup-session",
            observedNightstandMinutes = 60f,
          ),
      )
    assertEquals(first, second)
  }

  @Test
  fun `calibrates localGroundPressureHpa down to 700 hPa on stationary Wi-Fi and guards upper 1085 hPa bound`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default

    val at700 =
      learner.learnFromSession(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        observation =
          SmartSleepSessionObservation(
            sessionId = "high-alt-700",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 700.0f,
            gpsSpeedKmh = 0.0f,
          ),
      )
    assertEquals(700.0f, at700.localGroundPressureHpa)

    val atBogota =
      learner.learnFromSession(
        settings = settings,
        currentLearned = at700,
        observation =
          SmartSleepSessionObservation(
            sessionId = "high-alt-bogota",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 750.0f,
            gpsSpeedKmh = 10.0f,
          ),
      )
    assertEquals(710.0f, atBogota.localGroundPressureHpa!!, 1e-4f)

    // Out-of-bounds below 700 hPa or above 1085 hPa are rejected
    val belowMin =
      learner.learnFromSession(
        settings = settings,
        currentLearned = atBogota,
        observation =
          SmartSleepSessionObservation(
            sessionId = "too-low-699",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 699.0f,
            gpsSpeedKmh = 0.0f,
          ),
      )
    assertEquals(710.0f, belowMin.localGroundPressureHpa!!, 1e-4f)

    val aboveMax =
      learner.learnFromSession(
        settings = settings,
        currentLearned = atBogota,
        observation =
          SmartSleepSessionObservation(
            sessionId = "too-high-1086",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 1086.0f,
            gpsSpeedKmh = 0.0f,
          ),
      )
    assertEquals(710.0f, aboveMax.localGroundPressureHpa!!, 1e-4f)

    val atMax =
      learner.learnFromSession(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        observation =
          SmartSleepSessionObservation(
            sessionId = "max-1085",
            airplaneMode = false,
            networkTransport = NetworkTransport.WIFI,
            pressureHpa = 1085.0f,
            gpsSpeedKmh = 0.0f,
          ),
      )
    assertEquals(1085.0f, atMax.localGroundPressureHpa)
  }

  @Test
  fun `clamps raw observations into each knob range before EMA to prevent single-session outlier slam`() {
    val learner = SmartSleepOnlineLearner()
    val settings = SleepTimerSettings.Default

    val updated =
      learner.learnFromSession(
        settings = settings,
        currentLearned = SmartSleepLearnedState.Empty,
        observation =
          SmartSleepSessionObservation(
            sessionId = "outlier-obs",
            observedNightstandMinutes = 10_000f,
            observedDarkLux = 500f,
            observedCanaryFadeSeconds = 9_999f,
          ),
        emaAlpha = 0.20f,
      )

    // Pre-EMA clamp: 10000 -> 90; 20 + 0.20 * (90 - 20) = 34
    assertEquals(34, updated.nightstandBaseMinutes)
    // Pre-EMA clamp: 500 -> 30; 3 + 0.20 * (30 - 3) = 8.4
    assertEquals(8.4f, updated.darkLuxThreshold!!, 1e-4f)
    // Pre-EMA clamp: 9999 -> 120; 45 + 0.20 * (120 - 45) = 60
    assertEquals(60, updated.canaryFadeSeconds)
  }

  @Test
  fun `caps darkLuxThreshold when brightLuxThreshold is locked and preserves disabled knobs after clamping`() {
    val learner = SmartSleepOnlineLearner()
    val settings =
      SleepTimerSettings(
        darkLuxThreshold = LearnableFloat(manualValue = 3.0f, learnEnabled = true),
        brightLuxThreshold = LearnableFloat(manualValue = 15.0f, learnEnabled = false),
      )
    val existing =
      SmartSleepLearnedState(
        darkLuxThreshold = 5.0f,
        brightLuxThreshold = 14.0f,
      )

    val updated =
      learner.learnFromSession(
        settings = settings,
        currentLearned = existing,
        observation =
          SmartSleepSessionObservation(
            sessionId = "locked-bright-lux",
            observedDarkLux = 25.0f,
            observedBrightLux = 120.0f,
          ),
        emaAlpha = 0.50f,
      )

    assertEquals(14.0f, updated.brightLuxThreshold)
    assertTrue(
      (updated.darkLuxThreshold ?: 0f) <= 15.0f / SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO + 1e-4f,
      "Expected darkLuxThreshold <= 6.0f, got ${updated.darkLuxThreshold}",
    )
    assertEquals(15.0f, settings.resolve(updated).brightLuxThreshold, 1e-4f)
  }
}
