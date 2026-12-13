package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class LastUnrescuedExpiry(
  val bookId: String,
  val expiryEpochMs: Long,
  val rewoundToBookSeconds: Double,
  val appliedExtraRewindMinutes: Int,
  val surface: SmartSleepSurface = SmartSleepSurface.UNKNOWN,
)

@Keep
@JsonClass(generateAdapter = true)
data class SmartSleepLearnedState(
  val scheduleStartMinutes: Int? = null,
  val scheduleEndMinutes: Int? = null,
  val nightstandBaseMinutes: Int? = null,
  val mattressStillnessMinutes: Int? = null,
  val mattressTossThresholdMs2: Float? = null,
  val handheldTremorRmsMs2: Float? = null,
  val gyroHandheldThresholdRadS: Float? = null,
  val darkLuxThreshold: Float? = null,
  val brightLuxThreshold: Float? = null,
  val canaryFadeSeconds: Int? = null,
  val shakeThresholdMs2: Float? = null,
  val extraPreFadeRewindMinutes: Int? = null,
  val quietVolumeThreshold: Float? = null,
  val dimScreenThreshold: Float? = null,
  val alarmProximityMaxHours: Int? = null,
  val lockDurationRampMinutes: Int? = null,
  val speedThresholdKmh: Float? = null,
  val cabinPressureThresholdHpa: Float? = null,
  val darkLuxBoost: Float? = null,
  val brightLuxSlowdown: Float? = null,
  val circadianNightBoost: Float? = null,
  val daytimeSlowdown: Float? = null,
  val chargingBoost: Float? = null,
  val dndBoost: Float? = null,
  val nextAlarmBoost: Float? = null,
  val faceDownBoost: Float? = null,
  val quietDimBoost: Float? = null,
  val lockDurationBoost: Float? = null,
  val wifiFlightBoost: Float? = null,
  val cellularSlowdown: Float? = null,
  val bluetoothAudioBoost: Float? = null,
  val speakerLoudSlowdown: Float? = null,
  val localGroundPressureHpa: Float? = null,
  val trainedSessionsCount: Int = 0,
  val lastOptimizedAtEpochMs: Long? = null,
  val lastReplayLoss: Float? = null,
  val lastUnrescuedExpiry: LastUnrescuedExpiry? = null,
) {
  fun clamped(): SmartSleepLearnedState {
    val clampedDarkLux =
      darkLuxThreshold.finiteCoerceIn(
        SleepTimerSettings.MIN_DARK_LUX_THRESHOLD,
        SleepTimerSettings.MAX_DARK_LUX_THRESHOLD,
      )
    val minBrightLux =
      if (clampedDarkLux != null) {
        maxOf(
          SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD,
          clampedDarkLux * SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO,
        )
      } else {
        SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD
      }
    val clampedBrightLux =
      brightLuxThreshold.finiteCoerceIn(
        minBrightLux,
        SleepTimerSettings.MAX_BRIGHT_LUX_THRESHOLD,
      )

    return copy(
      scheduleStartMinutes = scheduleStartMinutes?.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY),
      scheduleEndMinutes = scheduleEndMinutes?.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY),
      nightstandBaseMinutes =
        nightstandBaseMinutes?.coerceIn(
          SleepTimerSettings.MIN_NIGHTSTAND_BASE_MINUTES,
          SleepTimerSettings.MAX_NIGHTSTAND_BASE_MINUTES,
        ),
      mattressStillnessMinutes =
        mattressStillnessMinutes?.coerceIn(
          SleepTimerSettings.MIN_MATTRESS_STILLNESS_MINUTES,
          SleepTimerSettings.MAX_MATTRESS_STILLNESS_MINUTES,
        ),
      mattressTossThresholdMs2 =
        mattressTossThresholdMs2.finiteCoerceIn(
          SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2,
          SleepTimerSettings.MAX_MATTRESS_TOSS_THRESHOLD_MS2,
        ),
      handheldTremorRmsMs2 =
        handheldTremorRmsMs2.finiteCoerceIn(
          SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2,
          SleepTimerSettings.MAX_HANDHELD_TREMOR_RMS_MS2,
        ),
      gyroHandheldThresholdRadS =
        gyroHandheldThresholdRadS.finiteCoerceIn(
          SleepTimerSettings.MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
          SleepTimerSettings.MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
        ),
      darkLuxThreshold = clampedDarkLux,
      brightLuxThreshold = clampedBrightLux,
      canaryFadeSeconds =
        canaryFadeSeconds?.coerceIn(
          SleepTimerSettings.MIN_CANARY_FADE_SECONDS,
          SleepTimerSettings.MAX_CANARY_FADE_SECONDS,
        ),
      shakeThresholdMs2 =
        shakeThresholdMs2.finiteCoerceIn(
          SleepTimerSettings.MIN_SHAKE_THRESHOLD_MS2,
          SleepTimerSettings.MAX_SHAKE_THRESHOLD_MS2,
        ),
      extraPreFadeRewindMinutes =
        extraPreFadeRewindMinutes?.coerceIn(
          SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
          SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
        ),
      quietVolumeThreshold =
        quietVolumeThreshold.finiteCoerceIn(
          SleepTimerSettings.MIN_QUIET_VOLUME_THRESHOLD,
          SleepTimerSettings.MAX_QUIET_VOLUME_THRESHOLD,
        ),
      dimScreenThreshold =
        dimScreenThreshold.finiteCoerceIn(
          SleepTimerSettings.MIN_DIM_SCREEN_THRESHOLD,
          SleepTimerSettings.MAX_DIM_SCREEN_THRESHOLD,
        ),
      alarmProximityMaxHours =
        alarmProximityMaxHours?.coerceIn(
          SleepTimerSettings.MIN_ALARM_PROXIMITY_MAX_HOURS,
          SleepTimerSettings.MAX_ALARM_PROXIMITY_MAX_HOURS,
        ),
      lockDurationRampMinutes =
        lockDurationRampMinutes?.coerceIn(
          SleepTimerSettings.MIN_LOCK_DURATION_RAMP_MINUTES,
          SleepTimerSettings.MAX_LOCK_DURATION_RAMP_MINUTES,
        ),
      speedThresholdKmh =
        speedThresholdKmh.finiteCoerceIn(
          SleepTimerSettings.MIN_SPEED_THRESHOLD_KMH,
          SleepTimerSettings.MAX_SPEED_THRESHOLD_KMH,
        ),
      cabinPressureThresholdHpa =
        cabinPressureThresholdHpa.finiteCoerceIn(
          SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA,
        ),
      darkLuxBoost = darkLuxBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      brightLuxSlowdown = brightLuxSlowdown.finiteCoerceIn(MIN_SLOWDOWN_MULTIPLIER, MAX_SLOWDOWN_MULTIPLIER),
      circadianNightBoost = circadianNightBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      daytimeSlowdown = daytimeSlowdown.finiteCoerceIn(MIN_SLOWDOWN_MULTIPLIER, MAX_SLOWDOWN_MULTIPLIER),
      chargingBoost = chargingBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      dndBoost = dndBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      nextAlarmBoost = nextAlarmBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      faceDownBoost = faceDownBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      quietDimBoost = quietDimBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      lockDurationBoost = lockDurationBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      wifiFlightBoost = wifiFlightBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      cellularSlowdown = cellularSlowdown.finiteCoerceIn(MIN_SLOWDOWN_MULTIPLIER, MAX_SLOWDOWN_MULTIPLIER),
      bluetoothAudioBoost = bluetoothAudioBoost.finiteCoerceIn(MIN_BOOST_MULTIPLIER, MAX_BOOST_MULTIPLIER),
      speakerLoudSlowdown = speakerLoudSlowdown.finiteCoerceIn(MIN_SLOWDOWN_MULTIPLIER, MAX_SLOWDOWN_MULTIPLIER),
      localGroundPressureHpa = localGroundPressureHpa.finiteCoerceIn(MIN_GROUND_PRESSURE_HPA, MAX_GROUND_PRESSURE_HPA),
      trainedSessionsCount = trainedSessionsCount.coerceAtLeast(0),
      lastReplayLoss = lastReplayLoss?.takeIf { it.isFinite() }?.coerceAtLeast(0f),
      lastUnrescuedExpiry =
        lastUnrescuedExpiry?.let { expiry ->
          expiry.copy(
            rewoundToBookSeconds =
              if (expiry.rewoundToBookSeconds.isFinite()) {
                expiry.rewoundToBookSeconds.coerceAtLeast(0.0)
              } else {
                0.0
              },
            appliedExtraRewindMinutes =
              expiry.appliedExtraRewindMinutes.coerceIn(
                SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
                SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
              ),
          )
        },
    )
  }

  fun clearKey(key: SmartSleepThresholdKey): SmartSleepLearnedState =
    when (key) {
      SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> copy(scheduleStartMinutes = null)
      SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> copy(scheduleEndMinutes = null)
      SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> copy(nightstandBaseMinutes = null)
      SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> copy(mattressStillnessMinutes = null)
      SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> copy(mattressTossThresholdMs2 = null)
      SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> copy(handheldTremorRmsMs2 = null)
      SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> copy(gyroHandheldThresholdRadS = null)
      SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> copy(darkLuxThreshold = null)
      SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> copy(brightLuxThreshold = null)
      SmartSleepThresholdKey.CANARY_FADE_SECONDS -> copy(canaryFadeSeconds = null)
      SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> copy(shakeThresholdMs2 = null)
      SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> copy(extraPreFadeRewindMinutes = null)
      SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> copy(quietVolumeThreshold = null)
      SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> copy(dimScreenThreshold = null)
      SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> copy(alarmProximityMaxHours = null)
      SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> copy(lockDurationRampMinutes = null)
      SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> copy(speedThresholdKmh = null)
      SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> copy(cabinPressureThresholdHpa = null)
      SmartSleepThresholdKey.DARK_LUX_BOOST -> copy(darkLuxBoost = null)
      SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> copy(brightLuxSlowdown = null)
      SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> copy(circadianNightBoost = null)
      SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> copy(daytimeSlowdown = null)
      SmartSleepThresholdKey.CHARGING_BOOST -> copy(chargingBoost = null)
      SmartSleepThresholdKey.DND_BOOST -> copy(dndBoost = null)
      SmartSleepThresholdKey.NEXT_ALARM_BOOST -> copy(nextAlarmBoost = null)
      SmartSleepThresholdKey.FACE_DOWN_BOOST -> copy(faceDownBoost = null)
      SmartSleepThresholdKey.QUIET_DIM_BOOST -> copy(quietDimBoost = null)
      SmartSleepThresholdKey.LOCK_DURATION_BOOST -> copy(lockDurationBoost = null)
      SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> copy(wifiFlightBoost = null)
      SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> copy(cellularSlowdown = null)
      SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> copy(bluetoothAudioBoost = null)
      SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> copy(speakerLoudSlowdown = null)
    }

  companion object {
    const val MIN_BOOST_MULTIPLIER = 1.00f
    const val MAX_BOOST_MULTIPLIER = 2.00f
    const val MIN_SLOWDOWN_MULTIPLIER = 0.40f
    const val MAX_SLOWDOWN_MULTIPLIER = 1.00f
    const val MIN_GROUND_PRESSURE_HPA = 600.0f
    const val MAX_GROUND_PRESSURE_HPA = 1100.0f

    val Empty = SmartSleepLearnedState()
  }
}

private fun Float?.finiteCoerceIn(
  min: Float,
  max: Float,
): Float? = this?.takeIf { it.isFinite() }?.coerceIn(min, max)
