package org.grakovne.lissen.playback.smart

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
    assertNotNull(afterGroundWifi.localGroundPressureHpa)
    assertTrue(afterGroundWifi.localGroundPressureHpa!! < 1012.0f)
    assertTrue(afterGroundWifi.localGroundPressureHpa!! > 1002.0f)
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
}
