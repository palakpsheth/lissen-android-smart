package org.grakovne.lissen.domain

import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.playback.smart.ActiveMediaControllers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class SleepTimerScheduleTest {
  @Nested
  inner class ScheduleWindow {
    @Test
    fun `handles midnight-wrapping default schedule 22_00 to 06_00`() {
      val resolved = SleepTimerSettings.Default.resolve()

      assertFalse(resolved.isWithinSchedule(21 * 60 + 59))
      assertTrue(resolved.isWithinSchedule(22 * 60))
      assertTrue(resolved.isWithinSchedule(23 * 60 + 59))
      assertTrue(resolved.isWithinSchedule(0))
      assertTrue(resolved.isWithinSchedule(2 * 60))
      assertTrue(resolved.isWithinSchedule(5 * 60 + 59))
      assertFalse(resolved.isWithinSchedule(6 * 60))
      assertFalse(resolved.isWithinSchedule(12 * 60))
    }

    @Test
    fun `handles same-day non-wrapping schedule`() {
      val resolved =
        SleepTimerSettings(
          scheduleStartMinutes = LearnableInt(9 * 60),
          scheduleEndMinutes = LearnableInt(17 * 60),
        ).resolve()

      assertFalse(resolved.isWithinSchedule(8 * 60 + 59))
      assertTrue(resolved.isWithinSchedule(9 * 60))
      assertTrue(resolved.isWithinSchedule(13 * 60))
      assertTrue(resolved.isWithinSchedule(16 * 60 + 59))
      assertFalse(resolved.isWithinSchedule(17 * 60))
    }

    @Test
    fun `treats equal start and end as 24-hour schedule`() {
      val resolved =
        SleepTimerSettings(
          scheduleStartMinutes = LearnableInt(1320),
          scheduleEndMinutes = LearnableInt(1320),
        ).resolve()

      assertTrue(resolved.isWithinSchedule(0))
      assertTrue(resolved.isWithinSchedule(720))
      assertTrue(resolved.isWithinSchedule(1320))
      assertTrue(resolved.isWithinSchedule(1439))
    }

    @Test
    fun `computes core night around modular midpoint for default 22_00 to 06_00`() {
      val resolved = SleepTimerSettings.Default.resolve(SmartSleepLearnedState.Empty)

      assertFalse(resolved.isCoreNight(23 * 60 + 59))
      assertTrue(resolved.isCoreNight(0))
      assertTrue(resolved.isCoreNight(2 * 60))
      assertTrue(resolved.isCoreNight(3 * 60 + 59))
      assertFalse(resolved.isCoreNight(4 * 60))
    }

    @Test
    fun `computes core night wrapping across midnight for 20_00 to 04_00`() {
      val resolved =
        SleepTimerSettings(
          scheduleStartMinutes = LearnableInt(20 * 60),
          scheduleEndMinutes = LearnableInt(4 * 60),
        ).resolve()

      assertFalse(resolved.isCoreNight(21 * 60 + 59))
      assertTrue(resolved.isCoreNight(22 * 60))
      assertTrue(resolved.isCoreNight(0))
      assertTrue(resolved.isCoreNight(1 * 60 + 59))
      assertFalse(resolved.isCoreNight(2 * 60))
    }

    @Test
    fun `caps core night half-width to half of short schedule duration`() {
      val resolved =
        SleepTimerSettings(
          scheduleStartMinutes = LearnableInt(23 * 60),
          scheduleEndMinutes = LearnableInt(1 * 60),
        ).resolve()

      assertFalse(resolved.isCoreNight(22 * 60 + 59))
      assertTrue(resolved.isCoreNight(23 * 60))
      assertTrue(resolved.isCoreNight(0))
      assertTrue(resolved.isCoreNight(59))
      assertFalse(resolved.isCoreNight(60))
    }

    @Test
    fun `returns false for core night when start equals end`() {
      val resolved =
        SleepTimerSettings(
          scheduleStartMinutes = LearnableInt(0),
          scheduleEndMinutes = LearnableInt(0),
        ).resolve()

      assertFalse(resolved.isCoreNight(0))
      assertFalse(resolved.isCoreNight(120))
    }
  }

  @Nested
  inner class ThresholdResolutionAndClamping {
    @Test
    fun `exposes all 32 learnable threshold keys`() {
      assertEquals(32, SmartSleepThresholdKey.entries.size)
    }

    @Test
    fun `prefers learned value when learnEnabled is true and manual when false`() {
      val settings =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(manualValue = 20, learnEnabled = true),
          mattressStillnessMinutes = LearnableInt(manualValue = 12, learnEnabled = false),
          darkLuxBoost = LearnableFloat(manualValue = 1.15f, learnEnabled = true),
          brightLuxSlowdown = LearnableFloat(manualValue = 0.55f, learnEnabled = false),
        )
      val learned =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 35,
          mattressStillnessMinutes = 25,
          darkLuxBoost = 1.50f,
          brightLuxSlowdown = 0.75f,
        )

      val resolved = settings.resolve(learned)

      assertEquals(35, resolved.nightstandBaseMinutes)
      assertEquals(12, resolved.mattressStillnessMinutes)
      assertEquals(1.50f, resolved.darkLuxBoost)
      assertEquals(0.55f, resolved.brightLuxSlowdown)
    }

    @Test
    fun `withAllLearnEnabled toggles every learnable parameter without altering manual values`() {
      val base =
        SleepTimerSettings(
          nightstandBaseMinutes = LearnableInt(manualValue = 33, learnEnabled = true),
          speakerLoudSlowdown = LearnableFloat(manualValue = 0.70f, learnEnabled = true),
        )

      val disabled = base.withAllLearnEnabled(false)
      val learned =
        SmartSleepLearnedState(
          scheduleStartMinutes = 1260,
          nightstandBaseMinutes = 50,
          speakerLoudSlowdown = 0.50f,
        )
      val resolvedDisabled = disabled.resolve(learned)

      assertEquals(1320, resolvedDisabled.scheduleStartMinutes)
      assertEquals(33, resolvedDisabled.nightstandBaseMinutes)
      assertEquals(0.70f, resolvedDisabled.speakerLoudSlowdown)

      val reEnabled = disabled.withAllLearnEnabled(true)
      val resolvedEnabled = reEnabled.resolve(learned)

      assertEquals(1260, resolvedEnabled.scheduleStartMinutes)
      assertEquals(50, resolvedEnabled.nightstandBaseMinutes)
      assertEquals(0.50f, resolvedEnabled.speakerLoudSlowdown)
    }

    @Test
    fun `sanitizes non-finite floats and enforces brightLux at least 2_5x darkLux`() {
      val settings =
        SleepTimerSettings(
          ambientSoundVolume = Float.NaN,
          darkLuxThreshold = LearnableFloat(manualValue = 20.0f, learnEnabled = true),
          brightLuxThreshold = LearnableFloat(manualValue = 25.0f, learnEnabled = true),
          darkLuxBoost = LearnableFloat(manualValue = 1.30f, learnEnabled = true),
          brightLuxSlowdown = LearnableFloat(manualValue = Float.POSITIVE_INFINITY, learnEnabled = false),
        )
      val learned =
        SmartSleepLearnedState(
          darkLuxBoost = Float.NaN,
          chargingBoost = 9.9f,
          cellularSlowdown = 0.10f,
          localGroundPressureHpa = Float.NEGATIVE_INFINITY,
          lastReplayLoss = Float.NaN,
        )

      val clampedLearned = learned.clamped()
      assertNull(clampedLearned.darkLuxBoost)
      assertEquals(2.00f, clampedLearned.chargingBoost)
      assertEquals(0.40f, clampedLearned.cellularSlowdown)
      assertNull(clampedLearned.localGroundPressureHpa)
      assertNull(clampedLearned.lastReplayLoss)

      val resolved = settings.resolve(learned)
      assertEquals(0.15f, resolved.ambientSoundVolume)
      assertEquals(20.0f, resolved.darkLuxThreshold)
      assertEquals(50.0f, resolved.brightLuxThreshold)
      assertEquals(1.30f, resolved.darkLuxBoost)
      assertEquals(0.55f, resolved.brightLuxSlowdown)
      assertEquals(2.00f, resolved.chargingBoost)
      assertEquals(0.40f, resolved.cellularSlowdown)
    }

    @Test
    fun `clearKey clears every single one of the 32 keys individually`() {
      val populated =
        SmartSleepLearnedState(
          scheduleStartMinutes = 1300,
          scheduleEndMinutes = 400,
          nightstandBaseMinutes = 28,
          mattressStillnessMinutes = 18,
          mattressTossThresholdMs2 = 0.25f,
          handheldTremorRmsMs2 = 0.40f,
          gyroHandheldThresholdRadS = 0.06f,
          darkLuxThreshold = 4.0f,
          brightLuxThreshold = 30.0f,
          canaryFadeSeconds = 60,
          shakeThresholdMs2 = 6.0f,
          extraPreFadeRewindMinutes = 3,
          quietVolumeThreshold = 0.20f,
          dimScreenThreshold = 0.08f,
          alarmProximityMaxHours = 8,
          lockDurationRampMinutes = 20,
          speedThresholdKmh = 30.0f,
          cabinPressureThresholdHpa = 810.0f,
          darkLuxBoost = 1.40f,
          brightLuxSlowdown = 0.60f,
          circadianNightBoost = 1.35f,
          daytimeSlowdown = 0.80f,
          chargingBoost = 1.30f,
          dndBoost = 1.25f,
          nextAlarmBoost = 1.20f,
          faceDownBoost = 1.25f,
          quietDimBoost = 1.15f,
          lockDurationBoost = 1.20f,
          wifiFlightBoost = 1.10f,
          cellularSlowdown = 0.75f,
          bluetoothAudioBoost = 1.15f,
          speakerLoudSlowdown = 0.70f,
        )

      val singleCleared = populated.clearKey(SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES)
      assertNull(singleCleared.nightstandBaseMinutes)
      assertEquals(60, singleCleared.canaryFadeSeconds)
      assertEquals(1.40f, singleCleared.darkLuxBoost)

      val allCleared =
        SmartSleepThresholdKey.entries.fold(populated) { acc, key ->
          acc.clearKey(key)
        }
      assertEquals(SmartSleepLearnedState.Empty, allCleared)
    }

    @Test
    fun `clamped SmartSleepLearnedState clamps brightLuxThreshold standalone without darkLux coupling`() {
      val clamped =
        SmartSleepLearnedState(
          darkLuxThreshold = 20.0f,
          brightLuxThreshold = 15.0f,
        ).clamped()

      assertEquals(20.0f, clamped.darkLuxThreshold)
      assertEquals(15.0f, clamped.brightLuxThreshold)

      val lowClamped = SmartSleepLearnedState(brightLuxThreshold = 2.0f).clamped()
      assertEquals(SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD, lowClamped.brightLuxThreshold)

      val highClamped = SmartSleepLearnedState(brightLuxThreshold = 600.0f).clamped()
      assertEquals(SleepTimerSettings.MAX_BRIGHT_LUX_THRESHOLD, highClamped.brightLuxThreshold)
    }

    @Test
    fun `resolve respects locked brightLuxThreshold and caps learnable darkLuxThreshold to bright over 2_5`() {
      val settings =
        SleepTimerSettings(
          darkLuxThreshold = LearnableFloat(manualValue = 3.0f, learnEnabled = true),
          brightLuxThreshold = LearnableFloat(manualValue = 15.0f, learnEnabled = false),
        )
      val learned =
        SmartSleepLearnedState(
          darkLuxThreshold = 12.0f,
          brightLuxThreshold = 45.0f,
        )

      val resolved = settings.resolve(learned)

      assertEquals(15.0f, resolved.brightLuxThreshold, 1e-4f)
      assertEquals(6.0f, resolved.darkLuxThreshold, 1e-4f)

      val manualHighDark =
        SleepTimerSettings(
          darkLuxThreshold = LearnableFloat(manualValue = 10.0f, learnEnabled = true),
          brightLuxThreshold = LearnableFloat(manualValue = 15.0f, learnEnabled = false),
        )
      val resolvedManual = manualHighDark.resolve(SmartSleepLearnedState.Empty)

      assertEquals(15.0f, resolvedManual.brightLuxThreshold, 1e-4f)
      assertEquals(6.0f, resolvedManual.darkLuxThreshold, 1e-4f)
    }
  }

  @Nested
  inner class TravelContext {
    @Test
    fun `detects flight via airplane mode, high speed, or cabin pressure drop off cellular`() {
      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = true,
          onCellular = true,
          pressureHpa = 1013f,
          localGroundHpa = 1013f,
          speedKmh = 0f,
        ),
      )

      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = true,
          pressureHpa = null,
          localGroundHpa = null,
          speedKmh = 250f,
        ),
      )

      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 790f,
          localGroundHpa = 1013f,
          speedKmh = null,
        ),
      )
    }

    @Test
    fun `does not false-trigger flight at high-altitude cities or while on cellular`() {
      // Denver ground pressure ~835 hPa, small weather dip to 810 hPa (< 40 hPa drop)
      assertFalse(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 810f,
          localGroundHpa = 835f,
          speedKmh = null,
        ),
      )

      // On cellular cancels barometric flight inference
      assertFalse(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = true,
          pressureHpa = 790f,
          localGroundHpa = 1013f,
          speedKmh = 50f,
        ),
      )
    }

    @Test
    fun `detects cabin pressure boundaries at 700 and 705 hPa against Denver 835 hPa ground`() {
      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 700f,
          localGroundHpa = 1013f,
          speedKmh = null,
          cabinMaxHpa = 700f,
        ),
      )

      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 705f,
          localGroundHpa = 835f,
          speedKmh = null,
          cabinMaxHpa = 705f,
        ),
      )

      assertFalse(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 705f,
          localGroundHpa = 835f,
          speedKmh = null,
          cabinMaxHpa = 700f,
        ),
      )

      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 600f,
          localGroundHpa = 835f,
          speedKmh = null,
        ),
      )

      assertFalse(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 599f,
          localGroundHpa = 835f,
          speedKmh = null,
        ),
      )

      // Denver ground 835 hPa: 35 hPa dip (800 hPa) does not trigger; 40 hPa drop (795 hPa) triggers
      assertFalse(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 800f,
          localGroundHpa = 835f,
          speedKmh = null,
        ),
      )
      assertTrue(
        TravelContextRules.isFlightDetected(
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 795f,
          localGroundHpa = 835f,
          speedKmh = null,
        ),
      )
    }

    @Test
    fun `suppresses driving in car mode or above speed threshold, but never during detected flights`() {
      val resolved = SleepTimerSettings.Default.resolve(SmartSleepLearnedState.Empty)

      assertTrue(
        TravelContextRules.isDrivingSuppressed(
          resolved = resolved,
          inCarMode = true,
          hasLocationPermission = false,
          airplaneMode = false,
          onCellular = false,
          pressureHpa = null,
          localGroundHpa = null,
          speedKmh = null,
        ),
      )

      assertTrue(
        TravelContextRules.isDrivingSuppressed(
          resolved = resolved,
          inCarMode = false,
          hasLocationPermission = true,
          airplaneMode = false,
          onCellular = true,
          pressureHpa = 1013f,
          localGroundHpa = 1013f,
          speedKmh = 60f,
        ),
      )

      assertFalse(
        TravelContextRules.isDrivingSuppressed(
          resolved = resolved,
          inCarMode = false,
          hasLocationPermission = false,
          airplaneMode = false,
          onCellular = true,
          pressureHpa = 1013f,
          localGroundHpa = 1013f,
          speedKmh = 60f,
        ),
      )

      assertFalse(
        TravelContextRules.isDrivingSuppressed(
          resolved = resolved,
          inCarMode = false,
          hasLocationPermission = true,
          airplaneMode = false,
          onCellular = false,
          pressureHpa = 790f,
          localGroundHpa = 1013f,
          speedKmh = 800f,
        ),
      )
    }
  }

  @Nested
  inner class MediaControllersAndTelemetrySerialization {
    @Test
    fun `tracks Android Auto and automotive media controller packages`() {
      val controllers = ActiveMediaControllers()

      assertFalse(controllers.isAndroidAutoConnected())

      controllers.onConnected("org.grakovne.lissen")
      assertFalse(controllers.isAndroidAutoConnected())

      controllers.onConnected("com.google.android.projection.gearhead")
      assertTrue(controllers.isAndroidAutoConnected())

      controllers.onDisconnected("com.google.android.projection.gearhead")
      assertFalse(controllers.isAndroidAutoConnected())

      controllers.onConnected("com.google.android.gms.car")
      assertTrue(controllers.isAndroidAutoConnected())

      controllers.onDisconnected("com.google.android.gms.car")
      controllers.onConnected("com.android.car.media")
      assertTrue(controllers.isAndroidAutoConnected())
    }

    @Test
    fun `round-trips telemetry manifest and falls back safely on unknown enum values`() {
      val manifest =
        RecordedSleepSessionManifest(
          sessionId = "sess-1",
          startedAtEpochMs = 1_700_000_000_000L,
          endedAtEpochMs = 1_700_003_600_000L,
          bookFingerprint = "0123456789abcdef",
          smartTimerActive = true,
          activationSource = TimerActivationSource.SCHEDULED,
          finalSurface = SmartSleepSurface.MATTRESS,
          outcomeLabel =
            SessionOutcomeLabel(
              outcomeType = SmartSleepOutcomeType.EXACT_HIT,
              inferredTrueSleepElapsedMs = 900_000L,
              closedAtEpochMs = 1_700_020_000_000L,
            ),
        )

      val adapter = moshi.adapter(RecordedSleepSessionManifest::class.java)
      val json = adapter.toJson(manifest)
      assertEquals(manifest, adapter.fromJson(json))

      val futureJson =
        """{"sessionId":"sess-2","startedAtEpochMs":1,"bookFingerprint":"abc","smartTimerActive":true,"activationSource":"FUTURE_SOURCE","finalSurface":"FUTURE_HAMMOCK","outcomeLabel":{"outcomeType":"FUTURE_OUTCOME"}}"""
      val parsed = adapter.fromJson(futureJson)
      assertEquals(TimerActivationSource.MANUAL, parsed?.activationSource)
      assertEquals(SmartSleepSurface.UNKNOWN, parsed?.finalSurface)
      assertEquals(SmartSleepOutcomeType.UNLABELED, parsed?.outcomeLabel?.outcomeType)

      val eventAdapter = moshi.adapter(TelemetryDiscreteEvent::class.java)
      val futureEvent = eventAdapter.fromJson("""{"elapsedMs":100,"epochMs":200,"type":"FUTURE_EVENT"}""")
      assertEquals(SmartSleepEventType.SURFACE_CLASSIFIED, futureEvent?.type)
      assertEquals(AudioOutputRoute.UNKNOWN, moshi.adapter(AudioOutputRoute::class.java).fromJson(""""FUTURE_AUDIO""""))
      assertEquals(NetworkTransport.OTHER, moshi.adapter(NetworkTransport::class.java).fromJson(""""SATELLITE""""))
      assertEquals(SmartSleepPhase.INACTIVE, moshi.adapter(SmartSleepPhase::class.java).fromJson(""""FUTURE_PHASE""""))
    }
  }
}
