package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TravelContextRules
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

data class SmartSleepSessionObservation(
  val sessionId: String,
  val sessionStartMinuteOfDay: Int? = null,
  val sessionEndMinuteOfDay: Int? = null,
  val surface: SmartSleepSurface = SmartSleepSurface.UNKNOWN,
  val outcomeType: SmartSleepOutcomeType = SmartSleepOutcomeType.UNLABELED,
  val inferredSleepMinutes: Float? = null,
  val observedNightstandMinutes: Float? = null,
  val observedMattressStillnessMinutes: Float? = null,
  val observedMattressTossPeakMs2: Float? = null,
  val observedHandheldTremorRmsMs2: Float? = null,
  val observedGyroHandheldRadS: Float? = null,
  val observedDarkLux: Float? = null,
  val observedBrightLux: Float? = null,
  val observedCanaryFadeSeconds: Float? = null,
  val shakeSamplesAxisMs2: List<Float> = emptyList(),
  val observedExtraRewindMinutes: Float? = null,
  val observedQuietVolume: Float? = null,
  val observedDimBrightness: Float? = null,
  val observedAlarmProximityHours: Float? = null,
  val observedLockDurationRampMinutes: Float? = null,
  val observedDrivingSpeedKmh: Float? = null,
  val observedCabinPressureHpa: Float? = null,
  val pressureHpa: Float? = null,
  val airplaneMode: Boolean = false,
  val networkTransport: NetworkTransport = NetworkTransport.WIFI,
  val gpsSpeedKmh: Float? = null,
  val activeBoostSignals: Set<SmartSleepThresholdKey> = emptySet(),
  val activeSlowdownSignals: Set<SmartSleepThresholdKey> = emptySet(),
  val multiplierDirection: Float = 0f,
  val lastUnrescuedExpiry: LastUnrescuedExpiry? = null,
)

@Singleton
class SmartSleepOnlineLearner
  @Inject
  constructor() {
    private val updatedSessionIds = LinkedHashSet<String>()

    fun learnFromSession(
      settings: SleepTimerSettings,
      currentLearned: SmartSleepLearnedState,
      observation: SmartSleepSessionObservation,
      emaAlpha: Float = DEFAULT_EMA_ALPHA,
    ): SmartSleepLearnedState {
      val cleanSettings = settings.clamped()
      val cleanLearned = currentLearned.clamped()
      val alpha = emaAlpha.takeIf { it.isFinite() }?.coerceIn(MIN_EMA_ALPHA, MAX_EMA_ALPHA) ?: DEFAULT_EMA_ALPHA

      if (observation.sessionId.isNotBlank() && observation.sessionId in updatedSessionIds) {
        return cleanLearned
      }
      if (observation.sessionId.isNotBlank()) {
        recordSessionId(observation.sessionId)
      }

      val nextScheduleStart =
        updateCircularMinute(
          param = cleanSettings.scheduleStartMinutes,
          current = cleanLearned.scheduleStartMinutes,
          observed = observation.sessionStartMinuteOfDay?.takeIf(::isNocturnalMinute),
          alpha = alpha,
        )

      val nextScheduleEnd =
        updateCircularMinute(
          param = cleanSettings.scheduleEndMinutes,
          current = cleanLearned.scheduleEndMinutes,
          observed = observation.sessionEndMinuteOfDay?.takeIf(::isMorningEndMinute),
          alpha = alpha,
        )

      val nightstandObs =
        observation.observedNightstandMinutes?.takeIf { it.isFinite() && it > 0f }
          ?: observation.inferredSleepMinutes?.takeIf {
            it.isFinite() &&
              it > 0f &&
              (observation.surface == SmartSleepSurface.NIGHTSTAND || observation.surface == SmartSleepSurface.UNKNOWN)
          }
          ?: outcomeDurationNudge(
            outcomeType = observation.outcomeType,
            baseline = cleanLearned.nightstandBaseMinutes ?: cleanSettings.nightstandBaseMinutes.manualValue,
            matchesSurface = observation.surface == SmartSleepSurface.NIGHTSTAND || observation.surface == SmartSleepSurface.UNKNOWN,
          )
      val nextNightstandMinutes =
        updateIntKnob(
          param = cleanSettings.nightstandBaseMinutes,
          current = cleanLearned.nightstandBaseMinutes,
          observed = nightstandObs,
          min = SleepTimerSettings.MIN_NIGHTSTAND_BASE_MINUTES,
          max = SleepTimerSettings.MAX_NIGHTSTAND_BASE_MINUTES,
          alpha = alpha,
        )

      val mattressObs =
        observation.observedMattressStillnessMinutes?.takeIf { it.isFinite() && it > 0f }
          ?: observation.inferredSleepMinutes?.takeIf {
            it.isFinite() && it > 0f && observation.surface == SmartSleepSurface.MATTRESS
          }
          ?: outcomeDurationNudge(
            outcomeType = observation.outcomeType,
            baseline = cleanLearned.mattressStillnessMinutes ?: cleanSettings.mattressStillnessMinutes.manualValue,
            matchesSurface = observation.surface == SmartSleepSurface.MATTRESS,
          )
      val nextMattressMinutes =
        updateIntKnob(
          param = cleanSettings.mattressStillnessMinutes,
          current = cleanLearned.mattressStillnessMinutes,
          observed = mattressObs,
          min = SleepTimerSettings.MIN_MATTRESS_STILLNESS_MINUTES,
          max = SleepTimerSettings.MAX_MATTRESS_STILLNESS_MINUTES,
          alpha = alpha,
        )

      val nextMattressToss =
        updateFloatKnob(
          param = cleanSettings.mattressTossThresholdMs2,
          current = cleanLearned.mattressTossThresholdMs2,
          observed = observation.observedMattressTossPeakMs2?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2,
          max = SleepTimerSettings.MAX_MATTRESS_TOSS_THRESHOLD_MS2,
          alpha = alpha,
        )

      val nextHandheldTremor =
        updateFloatKnob(
          param = cleanSettings.handheldTremorRmsMs2,
          current = cleanLearned.handheldTremorRmsMs2,
          observed = observation.observedHandheldTremorRmsMs2?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2,
          max = SleepTimerSettings.MAX_HANDHELD_TREMOR_RMS_MS2,
          alpha = alpha,
        )

      val nextGyroHandheld =
        updateFloatKnob(
          param = cleanSettings.gyroHandheldThresholdRadS,
          current = cleanLearned.gyroHandheldThresholdRadS,
          observed = observation.observedGyroHandheldRadS?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
          max = SleepTimerSettings.MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
          alpha = alpha,
        )

      val maxDarkLux =
        if (!cleanSettings.brightLuxThreshold.learnEnabled) {
          minOf(
            SleepTimerSettings.MAX_DARK_LUX_THRESHOLD,
            cleanSettings.brightLuxThreshold.manualValue / SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO,
          ).coerceAtLeast(SleepTimerSettings.MIN_DARK_LUX_THRESHOLD)
        } else {
          SleepTimerSettings.MAX_DARK_LUX_THRESHOLD
        }
      val rawNextDarkLux =
        updateFloatKnob(
          param = cleanSettings.darkLuxThreshold,
          current = cleanLearned.darkLuxThreshold,
          observed = observation.observedDarkLux?.takeIf { it.isFinite() && it >= 0f },
          min = SleepTimerSettings.MIN_DARK_LUX_THRESHOLD,
          max = maxDarkLux,
          alpha = alpha,
        )
      val nextDarkLux =
        if (cleanSettings.darkLuxThreshold.learnEnabled && !cleanSettings.brightLuxThreshold.learnEnabled) {
          rawNextDarkLux?.coerceAtMost(maxDarkLux)
        } else {
          rawNextDarkLux
        }

      val nextBrightLux =
        updateFloatKnob(
          param = cleanSettings.brightLuxThreshold,
          current = cleanLearned.brightLuxThreshold,
          observed = observation.observedBrightLux?.takeIf { it.isFinite() && it >= 0f },
          min = SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD,
          max = SleepTimerSettings.MAX_BRIGHT_LUX_THRESHOLD,
          alpha = alpha,
        )

      val nextCanaryFade =
        updateIntKnob(
          param = cleanSettings.canaryFadeSeconds,
          current = cleanLearned.canaryFadeSeconds,
          observed = observation.observedCanaryFadeSeconds?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_CANARY_FADE_SECONDS,
          max = SleepTimerSettings.MAX_CANARY_FADE_SECONDS,
          alpha = alpha,
        )

      val oscillatoryShakeTarget = extractOscillatoryShakeTarget(observation.shakeSamplesAxisMs2)
      val nextShakeThreshold =
        updateFloatKnob(
          param = cleanSettings.shakeThresholdMs2,
          current = cleanLearned.shakeThresholdMs2,
          observed = oscillatoryShakeTarget,
          min = SleepTimerSettings.MIN_SHAKE_THRESHOLD_MS2,
          max = SleepTimerSettings.MAX_SHAKE_THRESHOLD_MS2,
          alpha = alpha,
        )

      val nextExtraRewind =
        updateIntKnob(
          param = cleanSettings.extraPreFadeRewindMinutes,
          current = cleanLearned.extraPreFadeRewindMinutes,
          observed = observation.observedExtraRewindMinutes?.takeIf { it.isFinite() && it >= 0f },
          min = SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
          max = SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
          alpha = alpha,
        )

      val nextQuietVolume =
        updateFloatKnob(
          param = cleanSettings.quietVolumeThreshold,
          current = cleanLearned.quietVolumeThreshold,
          observed = observation.observedQuietVolume?.takeIf { it.isFinite() && it in 0f..1f },
          min = SleepTimerSettings.MIN_QUIET_VOLUME_THRESHOLD,
          max = SleepTimerSettings.MAX_QUIET_VOLUME_THRESHOLD,
          alpha = alpha,
        )

      val nextDimScreen =
        updateFloatKnob(
          param = cleanSettings.dimScreenThreshold,
          current = cleanLearned.dimScreenThreshold,
          observed = observation.observedDimBrightness?.takeIf { it.isFinite() && it in 0f..1f },
          min = SleepTimerSettings.MIN_DIM_SCREEN_THRESHOLD,
          max = SleepTimerSettings.MAX_DIM_SCREEN_THRESHOLD,
          alpha = alpha,
        )

      val nextAlarmProximity =
        updateIntKnob(
          param = cleanSettings.alarmProximityMaxHours,
          current = cleanLearned.alarmProximityMaxHours,
          observed = observation.observedAlarmProximityHours?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_ALARM_PROXIMITY_MAX_HOURS,
          max = SleepTimerSettings.MAX_ALARM_PROXIMITY_MAX_HOURS,
          alpha = alpha,
        )

      val nextLockRamp =
        updateIntKnob(
          param = cleanSettings.lockDurationRampMinutes,
          current = cleanLearned.lockDurationRampMinutes,
          observed = observation.observedLockDurationRampMinutes?.takeIf { it.isFinite() && it > 0f },
          min = SleepTimerSettings.MIN_LOCK_DURATION_RAMP_MINUTES,
          max = SleepTimerSettings.MAX_LOCK_DURATION_RAMP_MINUTES,
          alpha = alpha,
        )

      val validDrivingSpeed =
        if (!observation.airplaneMode) {
          observation.observedDrivingSpeedKmh?.takeIf {
            it.isFinite() &&
              it in SleepTimerSettings.MIN_SPEED_THRESHOLD_KMH..SleepTimerSettings.MAX_SPEED_THRESHOLD_KMH
          }
        } else {
          null
        }
      val nextSpeedThreshold =
        updateFloatKnob(
          param = cleanSettings.speedThresholdKmh,
          current = cleanLearned.speedThresholdKmh,
          observed = validDrivingSpeed,
          min = SleepTimerSettings.MIN_SPEED_THRESHOLD_KMH,
          max = SleepTimerSettings.MAX_SPEED_THRESHOLD_KMH,
          alpha = alpha,
        )

      val validCabinPressure =
        if (observation.airplaneMode || observation.networkTransport != NetworkTransport.CELLULAR) {
          observation.observedCabinPressureHpa?.takeIf {
            it.isFinite() &&
              it in SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA..SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA
          }
        } else {
          null
        }
      val nextCabinPressure =
        updateFloatKnob(
          param = cleanSettings.cabinPressureThresholdHpa,
          current = cleanLearned.cabinPressureThresholdHpa,
          observed = validCabinPressure,
          min = SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          max = SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA,
          alpha = alpha,
        )

      val direction =
        resolveMultiplierDirection(
          explicitDirection = observation.multiplierDirection,
          outcomeType = observation.outcomeType,
        )

      val nextLocalGroundPressure =
        updateLocalGroundPressure(
          current = cleanLearned.localGroundPressureHpa,
          observation = observation,
          alpha = alpha,
        )

      val clamped =
        cleanLearned
          .copy(
            scheduleStartMinutes = nextScheduleStart,
            scheduleEndMinutes = nextScheduleEnd,
            nightstandBaseMinutes = nextNightstandMinutes,
            mattressStillnessMinutes = nextMattressMinutes,
            mattressTossThresholdMs2 = nextMattressToss,
            handheldTremorRmsMs2 = nextHandheldTremor,
            gyroHandheldThresholdRadS = nextGyroHandheld,
            darkLuxThreshold = nextDarkLux,
            brightLuxThreshold = nextBrightLux,
            canaryFadeSeconds = nextCanaryFade,
            shakeThresholdMs2 = nextShakeThreshold,
            extraPreFadeRewindMinutes = nextExtraRewind,
            quietVolumeThreshold = nextQuietVolume,
            dimScreenThreshold = nextDimScreen,
            alarmProximityMaxHours = nextAlarmProximity,
            lockDurationRampMinutes = nextLockRamp,
            speedThresholdKmh = nextSpeedThreshold,
            cabinPressureThresholdHpa = nextCabinPressure,
            darkLuxBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.DARK_LUX_BOOST,
                param = cleanSettings.darkLuxBoost,
                current = cleanLearned.darkLuxBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            brightLuxSlowdown =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
                param = cleanSettings.brightLuxSlowdown,
                current = cleanLearned.brightLuxSlowdown,
                activeKeys = observation.activeSlowdownSignals,
                direction = direction,
              ),
            circadianNightBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
                param = cleanSettings.circadianNightBoost,
                current = cleanLearned.circadianNightBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            daytimeSlowdown =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
                param = cleanSettings.daytimeSlowdown,
                current = cleanLearned.daytimeSlowdown,
                activeKeys = observation.activeSlowdownSignals,
                direction = direction,
              ),
            chargingBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.CHARGING_BOOST,
                param = cleanSettings.chargingBoost,
                current = cleanLearned.chargingBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            dndBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.DND_BOOST,
                param = cleanSettings.dndBoost,
                current = cleanLearned.dndBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            nextAlarmBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.NEXT_ALARM_BOOST,
                param = cleanSettings.nextAlarmBoost,
                current = cleanLearned.nextAlarmBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            faceDownBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.FACE_DOWN_BOOST,
                param = cleanSettings.faceDownBoost,
                current = cleanLearned.faceDownBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            quietDimBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.QUIET_DIM_BOOST,
                param = cleanSettings.quietDimBoost,
                current = cleanLearned.quietDimBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            lockDurationBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.LOCK_DURATION_BOOST,
                param = cleanSettings.lockDurationBoost,
                current = cleanLearned.lockDurationBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            wifiFlightBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.WIFI_FLIGHT_BOOST,
                param = cleanSettings.wifiFlightBoost,
                current = cleanLearned.wifiFlightBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            cellularSlowdown =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
                param = cleanSettings.cellularSlowdown,
                current = cleanLearned.cellularSlowdown,
                activeKeys = observation.activeSlowdownSignals,
                direction = direction,
              ),
            bluetoothAudioBoost =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
                param = cleanSettings.bluetoothAudioBoost,
                current = cleanLearned.bluetoothAudioBoost,
                activeKeys = observation.activeBoostSignals,
                direction = direction,
              ),
            speakerLoudSlowdown =
              updateMultiplierKnob(
                key = SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
                param = cleanSettings.speakerLoudSlowdown,
                current = cleanLearned.speakerLoudSlowdown,
                activeKeys = observation.activeSlowdownSignals,
                direction = direction,
              ),
            localGroundPressureHpa = nextLocalGroundPressure,
            trainedSessionsCount = cleanLearned.trainedSessionsCount + 1,
            lastUnrescuedExpiry = observation.lastUnrescuedExpiry ?: cleanLearned.lastUnrescuedExpiry,
          ).clamped()

      return restoreDisabledKnobs(cleanSettings, cleanLearned, clamped)
    }

    private fun restoreDisabledKnobs(
      settings: SleepTimerSettings,
      original: SmartSleepLearnedState,
      updated: SmartSleepLearnedState,
    ): SmartSleepLearnedState =
      updated.copy(
        scheduleStartMinutes =
          if (settings.scheduleStartMinutes.learnEnabled) updated.scheduleStartMinutes else original.scheduleStartMinutes,
        scheduleEndMinutes =
          if (settings.scheduleEndMinutes.learnEnabled) updated.scheduleEndMinutes else original.scheduleEndMinutes,
        nightstandBaseMinutes =
          if (settings.nightstandBaseMinutes.learnEnabled) updated.nightstandBaseMinutes else original.nightstandBaseMinutes,
        mattressStillnessMinutes =
          if (settings.mattressStillnessMinutes.learnEnabled) updated.mattressStillnessMinutes else original.mattressStillnessMinutes,
        mattressTossThresholdMs2 =
          if (settings.mattressTossThresholdMs2.learnEnabled) updated.mattressTossThresholdMs2 else original.mattressTossThresholdMs2,
        handheldTremorRmsMs2 =
          if (settings.handheldTremorRmsMs2.learnEnabled) updated.handheldTremorRmsMs2 else original.handheldTremorRmsMs2,
        gyroHandheldThresholdRadS =
          if (settings.gyroHandheldThresholdRadS.learnEnabled) updated.gyroHandheldThresholdRadS else original.gyroHandheldThresholdRadS,
        darkLuxThreshold =
          if (settings.darkLuxThreshold.learnEnabled) updated.darkLuxThreshold else original.darkLuxThreshold,
        brightLuxThreshold =
          if (settings.brightLuxThreshold.learnEnabled) updated.brightLuxThreshold else original.brightLuxThreshold,
        canaryFadeSeconds =
          if (settings.canaryFadeSeconds.learnEnabled) updated.canaryFadeSeconds else original.canaryFadeSeconds,
        shakeThresholdMs2 =
          if (settings.shakeThresholdMs2.learnEnabled) updated.shakeThresholdMs2 else original.shakeThresholdMs2,
        extraPreFadeRewindMinutes =
          if (settings.extraPreFadeRewindMinutes.learnEnabled) updated.extraPreFadeRewindMinutes else original.extraPreFadeRewindMinutes,
        quietVolumeThreshold =
          if (settings.quietVolumeThreshold.learnEnabled) updated.quietVolumeThreshold else original.quietVolumeThreshold,
        dimScreenThreshold =
          if (settings.dimScreenThreshold.learnEnabled) updated.dimScreenThreshold else original.dimScreenThreshold,
        alarmProximityMaxHours =
          if (settings.alarmProximityMaxHours.learnEnabled) updated.alarmProximityMaxHours else original.alarmProximityMaxHours,
        lockDurationRampMinutes =
          if (settings.lockDurationRampMinutes.learnEnabled) updated.lockDurationRampMinutes else original.lockDurationRampMinutes,
        speedThresholdKmh =
          if (settings.speedThresholdKmh.learnEnabled) updated.speedThresholdKmh else original.speedThresholdKmh,
        cabinPressureThresholdHpa =
          if (settings.cabinPressureThresholdHpa.learnEnabled) updated.cabinPressureThresholdHpa else original.cabinPressureThresholdHpa,
        darkLuxBoost = if (settings.darkLuxBoost.isLearnActive) updated.darkLuxBoost else original.darkLuxBoost,
        brightLuxSlowdown =
          if (settings.brightLuxSlowdown.isLearnActive) updated.brightLuxSlowdown else original.brightLuxSlowdown,
        circadianNightBoost =
          if (settings.circadianNightBoost.isLearnActive) updated.circadianNightBoost else original.circadianNightBoost,
        daytimeSlowdown =
          if (settings.daytimeSlowdown.isLearnActive) updated.daytimeSlowdown else original.daytimeSlowdown,
        chargingBoost = if (settings.chargingBoost.isLearnActive) updated.chargingBoost else original.chargingBoost,
        dndBoost = if (settings.dndBoost.isLearnActive) updated.dndBoost else original.dndBoost,
        nextAlarmBoost = if (settings.nextAlarmBoost.isLearnActive) updated.nextAlarmBoost else original.nextAlarmBoost,
        faceDownBoost = if (settings.faceDownBoost.isLearnActive) updated.faceDownBoost else original.faceDownBoost,
        quietDimBoost = if (settings.quietDimBoost.isLearnActive) updated.quietDimBoost else original.quietDimBoost,
        lockDurationBoost =
          if (settings.lockDurationBoost.isLearnActive) updated.lockDurationBoost else original.lockDurationBoost,
        wifiFlightBoost = if (settings.wifiFlightBoost.isLearnActive) updated.wifiFlightBoost else original.wifiFlightBoost,
        cellularSlowdown =
          if (settings.cellularSlowdown.isLearnActive) updated.cellularSlowdown else original.cellularSlowdown,
        bluetoothAudioBoost =
          if (settings.bluetoothAudioBoost.isLearnActive) updated.bluetoothAudioBoost else original.bluetoothAudioBoost,
        speakerLoudSlowdown =
          if (settings.speakerLoudSlowdown.isLearnActive) updated.speakerLoudSlowdown else original.speakerLoudSlowdown,
      )

    private fun recordSessionId(sessionId: String) {
      if (updatedSessionIds.size >= MAX_TRACKED_SESSIONS) {
        val oldest = updatedSessionIds.iterator().next()
        updatedSessionIds.remove(oldest)
      }
      updatedSessionIds.add(sessionId)
    }

    private fun updateCircularMinute(
      param: LearnableInt,
      current: Int?,
      observed: Int?,
      alpha: Float,
    ): Int? {
      if (!param.learnEnabled || observed == null) return current
      val anchor = current ?: param.manualValue
      return circularEmaMinute(anchor, observed, alpha)
    }

    private fun updateIntKnob(
      param: LearnableInt,
      current: Int?,
      observed: Float?,
      min: Int,
      max: Int,
      alpha: Float,
    ): Int? {
      if (!param.learnEnabled || observed == null || !observed.isFinite()) return current
      val clampedObserved = observed.coerceIn(min.toFloat(), max.toFloat())
      val anchor = (current ?: param.manualValue).coerceIn(min, max).toFloat()
      val updated = anchor + alpha * (clampedObserved - anchor)
      return if (updated.isFinite()) updated.roundToInt().coerceIn(min, max) else current
    }

    private fun updateFloatKnob(
      param: LearnableFloat,
      current: Float?,
      observed: Float?,
      min: Float,
      max: Float,
      alpha: Float,
    ): Float? {
      if (!param.learnEnabled || observed == null || !observed.isFinite()) return current
      val clampedObserved = observed.coerceIn(min, max)
      val anchor = (current?.takeIf { it.isFinite() } ?: param.manualValue).coerceIn(min, max)
      val updated = anchor + alpha * (clampedObserved - anchor)
      return if (updated.isFinite()) updated.coerceIn(min, max) else current
    }

    private fun updateMultiplierKnob(
      key: SmartSleepThresholdKey,
      param: LearnableFloat,
      current: Float?,
      activeKeys: Set<SmartSleepThresholdKey>,
      direction: Float,
    ): Float? {
      if (!param.isLearnActive || key !in activeKeys || direction == 0f || !direction.isFinite()) {
        return current
      }
      val anchor = current?.takeIf { it.isFinite() } ?: param.manualValue
      val step = direction.coerceIn(-1f, 1f) * MULTIPLIER_STEP
      val updated = anchor + step
      return if (updated.isFinite()) updated else current
    }

    private fun outcomeDurationNudge(
      outcomeType: SmartSleepOutcomeType,
      baseline: Int,
      matchesSurface: Boolean,
    ): Float? {
      if (!matchesSurface) return null
      return when (outcomeType) {
        SmartSleepOutcomeType.OVERRUN_MORNING_REWIND -> (baseline - 1).toFloat()
        SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE -> (baseline + 2).toFloat()
        else -> null
      }
    }

    private fun resolveMultiplierDirection(
      explicitDirection: Float,
      outcomeType: SmartSleepOutcomeType,
    ): Float {
      if (explicitDirection.isFinite() && explicitDirection != 0f) {
        return explicitDirection.coerceIn(-1f, 1f)
      }
      return when (outcomeType) {
        SmartSleepOutcomeType.OVERRUN_MORNING_REWIND -> 1.0f
        SmartSleepOutcomeType.CENSORED_AWAKE_RESCUE -> -1.0f
        else -> 0f
      }
    }

    private fun updateLocalGroundPressure(
      current: Float?,
      observation: SmartSleepSessionObservation,
      alpha: Float,
    ): Float? {
      val pressure = observation.pressureHpa ?: return current
      if (
        !isValidGroundPressureSample(
          pressureHpa = pressure,
          airplaneMode = observation.airplaneMode,
          networkTransport = observation.networkTransport,
          speedKmh = observation.gpsSpeedKmh,
        )
      ) {
        return current
      }
      val anchor = current?.takeIf { it.isFinite() } ?: return pressure
      val updated = anchor + alpha * (pressure - anchor)
      return if (updated.isFinite()) updated else current
    }

    companion object {
      const val DEFAULT_EMA_ALPHA = 0.20f
      const val MIN_GROUND_PRESSURE_GUARD_HPA = 700.0f
      const val MAX_GROUND_PRESSURE_GUARD_HPA = 1085.0f
      const val MAX_GROUND_CALIBRATION_SPEED_KMH = 10.0f
      const val OSCILLATORY_DEADBAND_MS2 = 1.5f
      const val MIN_OSCILLATORY_REVERSALS = 2
      const val HYPOT_SINGULARITY_EPSILON = 1e-6

      internal fun isValidGroundPressureSample(
        pressureHpa: Float,
        airplaneMode: Boolean,
        networkTransport: NetworkTransport,
        speedKmh: Float?,
      ): Boolean {
        if (!pressureHpa.isFinite()) return false
        if (airplaneMode || networkTransport != NetworkTransport.WIFI) return false
        if (pressureHpa !in MIN_GROUND_PRESSURE_GUARD_HPA..MAX_GROUND_PRESSURE_GUARD_HPA) return false
        if (speedKmh != null && (!speedKmh.isFinite() || speedKmh < 0f || speedKmh > MAX_GROUND_CALIBRATION_SPEED_KMH)) {
          return false
        }
        if (pressureHpa <= TravelContextRules.CABIN_PRESSURE_MAX_HPA && speedKmh == null) {
          return false
        }
        return true
      }

      private const val MIN_EMA_ALPHA = 0.01f
      private const val MAX_EMA_ALPHA = 0.90f
      private const val MULTIPLIER_STEP = 0.03f
      private const val NOCTURNAL_START_MINUTE = 19 * 60
      private const val NOCTURNAL_END_MINUTE = 5 * 60
      private const val MORNING_END_MIN_MINUTE = 3 * 60
      private const val MORNING_END_MAX_MINUTE = 12 * 60
      private const val MIN_SUB_THRESHOLD_SHAKE_PEAK_MS2 = 2.5f
      private const val SHAKE_MARGIN_FACTOR = 0.85f
      private const val MAX_TRACKED_SESSIONS = 512

      fun isNocturnalMinute(minuteOfDay: Int): Boolean {
        val norm = normalizeMinute(minuteOfDay)
        return norm >= NOCTURNAL_START_MINUTE || norm <= NOCTURNAL_END_MINUTE
      }

      fun isMorningEndMinute(minuteOfDay: Int): Boolean {
        val norm = normalizeMinute(minuteOfDay)
        return norm in MORNING_END_MIN_MINUTE..MORNING_END_MAX_MINUTE
      }

      fun circularEmaMinute(
        currentMinute: Int,
        observedMinute: Int,
        alpha: Float,
      ): Int {
        val safeAlpha = alpha.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: DEFAULT_EMA_ALPHA
        val current = normalizeMinute(currentMinute)
        val observed = normalizeMinute(observedMinute)
        val twoPi = 2.0 * PI
        val thetaCurr = twoPi * (current.toDouble() / SleepTimerSettings.MINUTES_PER_DAY.toDouble())
        val thetaObs = twoPi * (observed.toDouble() / SleepTimerSettings.MINUTES_PER_DAY.toDouble())

        val x = (1.0 - safeAlpha) * cos(thetaCurr) + safeAlpha * cos(thetaObs)
        val y = (1.0 - safeAlpha) * sin(thetaCurr) + safeAlpha * sin(thetaObs)

        if (hypot(x, y) < HYPOT_SINGULARITY_EPSILON) {
          return current
        }

        val angle = atan2(y, x)
        val positiveAngle = if (angle < 0.0) angle + twoPi else angle
        val minute = (positiveAngle / twoPi * SleepTimerSettings.MINUTES_PER_DAY).roundToInt()
        return normalizeMinute(minute)
      }

      fun isOscillatoryShake(samples: List<Float>): Boolean {
        var prevSign = 0
        var reversals = 0
        for (sample in samples) {
          if (!sample.isFinite() || abs(sample) < OSCILLATORY_DEADBAND_MS2) continue
          val sign = if (sample > 0f) 1 else -1
          if (prevSign != 0 && sign != prevSign) {
            reversals++
            if (reversals >= MIN_OSCILLATORY_REVERSALS) {
              return true
            }
          }
          prevSign = sign
        }
        return false
      }

      internal fun extractOscillatoryShakeTarget(samples: List<Float>): Float? {
        if (!isOscillatoryShake(samples)) return null
        var peak = 0f
        for (sample in samples) {
          if (sample.isFinite()) {
            val mag = abs(sample)
            if (mag > peak) peak = mag
          }
        }
        if (peak < MIN_SUB_THRESHOLD_SHAKE_PEAK_MS2) return null
        return (peak * SHAKE_MARGIN_FACTOR).coerceIn(
          SleepTimerSettings.MIN_SHAKE_THRESHOLD_MS2,
          SleepTimerSettings.MAX_SHAKE_THRESHOLD_MS2,
        )
      }

      private fun normalizeMinute(minuteOfDay: Int): Int =
        ((minuteOfDay % SleepTimerSettings.MINUTES_PER_DAY) + SleepTimerSettings.MINUTES_PER_DAY) %
          SleepTimerSettings.MINUTES_PER_DAY
    }
  }
