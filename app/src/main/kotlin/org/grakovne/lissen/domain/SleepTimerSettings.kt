package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class SleepTimerSettings(
  val fadeEnabled: Boolean = false,
  val fadeSeconds: Int = DEFAULT_FADE_SECONDS,
  /** Caps the Smart Sleep projected countdown at [maxProjectionMinutes] when enabled. */
  val maxProjectionEnabled: Boolean = true,
  val maxProjectionMinutes: Int = DEFAULT_MAX_PROJECTION_MINUTES,
  val scheduleEnabled: Boolean = true,
  val shakeToExtendInFade: Boolean = true,
  val resetChimeEnabled: Boolean = true,
  val resetChimeSound: ResetChimeSound = ResetChimeSound.SOFT_CHIME,
  val resetChimeVolume: Float = DEFAULT_RESET_CHIME_VOLUME,
  val createLastAwakeBookmark: Boolean = true,
  val suppressInAndroidAuto: Boolean = true,
  val suppressAboveSpeedEnabled: Boolean = true,
  val stepDetectorEnabled: Boolean = true,
  val ambientSoundMode: AmbientSoundMode = AmbientSoundMode.OFF,
  val ambientSoundMinutes: Int = DEFAULT_AMBIENT_SOUND_MINUTES,
  val ambientSoundVolume: Float = DEFAULT_AMBIENT_SOUND_VOLUME,
  val localTelemetryEnabled: Boolean = true,
  val rawWaveformFlightRecorderEnabled: Boolean = true,
  val autoReplayOptimizationEnabled: Boolean = true,
  val localTelemetryMaxStorageMb: Int = DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB,
  val scheduleStartMinutes: LearnableInt = LearnableInt(DEFAULT_SCHEDULE_START_MINUTES),
  val scheduleEndMinutes: LearnableInt = LearnableInt(DEFAULT_SCHEDULE_END_MINUTES),
  val nightstandBaseMinutes: LearnableInt = LearnableInt(DEFAULT_NIGHTSTAND_BASE_MINUTES),
  val mattressStillnessMinutes: LearnableInt = LearnableInt(DEFAULT_MATTRESS_STILLNESS_MINUTES),
  val mattressTossThresholdMs2: LearnableFloat = LearnableFloat(DEFAULT_MATTRESS_TOSS_THRESHOLD_MS2),
  val handheldTremorRmsMs2: LearnableFloat = LearnableFloat(DEFAULT_HANDHELD_TREMOR_RMS_MS2),
  val gyroHandheldThresholdRadS: LearnableFloat = LearnableFloat(DEFAULT_GYRO_HANDHELD_THRESHOLD_RAD_S),
  val darkLuxThreshold: LearnableFloat = LearnableFloat(DEFAULT_DARK_LUX_THRESHOLD),
  val brightLuxThreshold: LearnableFloat = LearnableFloat(DEFAULT_BRIGHT_LUX_THRESHOLD),
  val canaryFadeSeconds: LearnableInt = LearnableInt(DEFAULT_CANARY_FADE_SECONDS),
  val shakeThresholdMs2: LearnableFloat = LearnableFloat(DEFAULT_SHAKE_THRESHOLD_MS2),
  val extraPreFadeRewindMinutes: LearnableInt = LearnableInt(DEFAULT_EXTRA_PRE_FADE_REWIND_MINUTES),
  val quietVolumeThreshold: LearnableFloat = LearnableFloat(DEFAULT_QUIET_VOLUME_THRESHOLD),
  val dimScreenThreshold: LearnableFloat = LearnableFloat(DEFAULT_DIM_SCREEN_THRESHOLD),
  val alarmProximityMaxHours: LearnableInt = LearnableInt(DEFAULT_ALARM_PROXIMITY_MAX_HOURS),
  val lockDurationRampMinutes: LearnableInt = LearnableInt(DEFAULT_LOCK_DURATION_RAMP_MINUTES),
  val speedThresholdKmh: LearnableFloat = LearnableFloat(DEFAULT_SPEED_THRESHOLD_KMH),
  val cabinPressureThresholdHpa: LearnableFloat = LearnableFloat(DEFAULT_CABIN_PRESSURE_THRESHOLD_HPA),
  val darkLuxBoost: LearnableFloat = LearnableFloat(DEFAULT_DARK_LUX_BOOST),
  val brightLuxSlowdown: LearnableFloat = LearnableFloat(DEFAULT_BRIGHT_LUX_SLOWDOWN),
  val circadianNightBoost: LearnableFloat = LearnableFloat(DEFAULT_CIRCADIAN_NIGHT_BOOST),
  val daytimeSlowdown: LearnableFloat = LearnableFloat(DEFAULT_DAYTIME_SLOWDOWN),
  val chargingBoost: LearnableFloat = LearnableFloat(DEFAULT_CHARGING_BOOST),
  val dndBoost: LearnableFloat = LearnableFloat(DEFAULT_DND_BOOST),
  val nextAlarmBoost: LearnableFloat = LearnableFloat(DEFAULT_NEXT_ALARM_BOOST),
  val faceDownBoost: LearnableFloat = LearnableFloat(DEFAULT_FACE_DOWN_BOOST),
  val quietDimBoost: LearnableFloat = LearnableFloat(DEFAULT_QUIET_DIM_BOOST),
  val lockDurationBoost: LearnableFloat = LearnableFloat(DEFAULT_LOCK_DURATION_BOOST),
  val wifiFlightBoost: LearnableFloat = LearnableFloat(DEFAULT_WIFI_FLIGHT_BOOST),
  val cellularSlowdown: LearnableFloat = LearnableFloat(DEFAULT_CELLULAR_SLOWDOWN),
  val bluetoothAudioBoost: LearnableFloat = LearnableFloat(DEFAULT_BLUETOOTH_AUDIO_BOOST),
  val speakerLoudSlowdown: LearnableFloat = LearnableFloat(DEFAULT_SPEAKER_LOUD_SLOWDOWN),
) {
  fun clamped(): SleepTimerSettings {
    val clampedDarkLux: LearnableFloat
    val clampedBrightLux: LearnableFloat
    if (!brightLuxThreshold.learnEnabled && darkLuxThreshold.learnEnabled) {
      clampedBrightLux =
        brightLuxThreshold.clamped(
          default = DEFAULT_BRIGHT_LUX_THRESHOLD,
          min = MIN_BRIGHT_LUX_THRESHOLD,
          max = MAX_BRIGHT_LUX_THRESHOLD,
        )
      val maxDarkLux =
        minOf(
          MAX_DARK_LUX_THRESHOLD,
          clampedBrightLux.manualValue / BRIGHT_TO_DARK_LUX_MIN_RATIO,
        ).coerceAtLeast(MIN_DARK_LUX_THRESHOLD)
      clampedDarkLux =
        darkLuxThreshold.clamped(
          default = DEFAULT_DARK_LUX_THRESHOLD,
          min = MIN_DARK_LUX_THRESHOLD,
          max = maxDarkLux,
        )
    } else {
      clampedDarkLux =
        darkLuxThreshold.clamped(
          default = DEFAULT_DARK_LUX_THRESHOLD,
          min = MIN_DARK_LUX_THRESHOLD,
          max = MAX_DARK_LUX_THRESHOLD,
        )
      val minBrightLux = maxOf(MIN_BRIGHT_LUX_THRESHOLD, clampedDarkLux.manualValue * BRIGHT_TO_DARK_LUX_MIN_RATIO)
      clampedBrightLux =
        brightLuxThreshold.clamped(
          default = DEFAULT_BRIGHT_LUX_THRESHOLD,
          min = minBrightLux,
          max = MAX_BRIGHT_LUX_THRESHOLD,
        )
    }

    return copy(
      fadeSeconds = fadeSeconds.coerceIn(MIN_FADE_SECONDS, MAX_FADE_SECONDS),
      maxProjectionMinutes = maxProjectionMinutes.coerceIn(MIN_MAX_PROJECTION_MINUTES, MAX_MAX_PROJECTION_MINUTES),
      resetChimeVolume = clampResetChimeVolume(resetChimeVolume),
      ambientSoundMinutes = ambientSoundMinutes.coerceIn(MIN_AMBIENT_SOUND_MINUTES, MAX_AMBIENT_SOUND_MINUTES),
      ambientSoundVolume =
        ambientSoundVolume.finiteOrDefault(
          default = DEFAULT_AMBIENT_SOUND_VOLUME,
          min = MIN_AMBIENT_SOUND_VOLUME,
          max = MAX_AMBIENT_SOUND_VOLUME,
        ),
      localTelemetryMaxStorageMb =
        localTelemetryMaxStorageMb.coerceIn(
          MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB,
          MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB,
        ),
      scheduleStartMinutes = scheduleStartMinutes.clamped(0, MAX_MINUTE_OF_DAY),
      scheduleEndMinutes = scheduleEndMinutes.clamped(0, MAX_MINUTE_OF_DAY),
      nightstandBaseMinutes = nightstandBaseMinutes.clamped(MIN_NIGHTSTAND_BASE_MINUTES, MAX_NIGHTSTAND_BASE_MINUTES),
      mattressStillnessMinutes =
        mattressStillnessMinutes.clamped(
          MIN_MATTRESS_STILLNESS_MINUTES,
          MAX_MATTRESS_STILLNESS_MINUTES,
        ),
      mattressTossThresholdMs2 =
        mattressTossThresholdMs2.clamped(
          default = DEFAULT_MATTRESS_TOSS_THRESHOLD_MS2,
          min = MIN_MATTRESS_TOSS_THRESHOLD_MS2,
          max = MAX_MATTRESS_TOSS_THRESHOLD_MS2,
        ),
      handheldTremorRmsMs2 =
        handheldTremorRmsMs2.clamped(
          default = DEFAULT_HANDHELD_TREMOR_RMS_MS2,
          min = MIN_HANDHELD_TREMOR_RMS_MS2,
          max = MAX_HANDHELD_TREMOR_RMS_MS2,
        ),
      gyroHandheldThresholdRadS =
        gyroHandheldThresholdRadS.clamped(
          default = DEFAULT_GYRO_HANDHELD_THRESHOLD_RAD_S,
          min = MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
          max = MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
        ),
      darkLuxThreshold = clampedDarkLux,
      brightLuxThreshold = clampedBrightLux,
      canaryFadeSeconds = canaryFadeSeconds.clamped(MIN_CANARY_FADE_SECONDS, MAX_CANARY_FADE_SECONDS),
      shakeThresholdMs2 =
        shakeThresholdMs2.clamped(
          default = DEFAULT_SHAKE_THRESHOLD_MS2,
          min = MIN_SHAKE_THRESHOLD_MS2,
          max = MAX_SHAKE_THRESHOLD_MS2,
        ),
      extraPreFadeRewindMinutes =
        extraPreFadeRewindMinutes.clamped(
          MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
          MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
        ),
      quietVolumeThreshold =
        quietVolumeThreshold.clamped(
          default = DEFAULT_QUIET_VOLUME_THRESHOLD,
          min = MIN_QUIET_VOLUME_THRESHOLD,
          max = MAX_QUIET_VOLUME_THRESHOLD,
        ),
      dimScreenThreshold =
        dimScreenThreshold.clamped(
          default = DEFAULT_DIM_SCREEN_THRESHOLD,
          min = MIN_DIM_SCREEN_THRESHOLD,
          max = MAX_DIM_SCREEN_THRESHOLD,
        ),
      alarmProximityMaxHours = alarmProximityMaxHours.clamped(MIN_ALARM_PROXIMITY_MAX_HOURS, MAX_ALARM_PROXIMITY_MAX_HOURS),
      lockDurationRampMinutes =
        lockDurationRampMinutes.clamped(
          MIN_LOCK_DURATION_RAMP_MINUTES,
          MAX_LOCK_DURATION_RAMP_MINUTES,
        ),
      speedThresholdKmh =
        speedThresholdKmh.clamped(
          default = DEFAULT_SPEED_THRESHOLD_KMH,
          min = MIN_SPEED_THRESHOLD_KMH,
          max = MAX_SPEED_THRESHOLD_KMH,
        ),
      cabinPressureThresholdHpa =
        cabinPressureThresholdHpa.clamped(
          default = DEFAULT_CABIN_PRESSURE_THRESHOLD_HPA,
          min = MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          max = MAX_CABIN_PRESSURE_THRESHOLD_HPA,
        ),
      darkLuxBoost = darkLuxBoost.clampedBoost(DEFAULT_DARK_LUX_BOOST),
      brightLuxSlowdown = brightLuxSlowdown.clampedSlowdown(DEFAULT_BRIGHT_LUX_SLOWDOWN),
      circadianNightBoost = circadianNightBoost.clampedBoost(DEFAULT_CIRCADIAN_NIGHT_BOOST),
      daytimeSlowdown = daytimeSlowdown.clampedSlowdown(DEFAULT_DAYTIME_SLOWDOWN),
      chargingBoost = chargingBoost.clampedBoost(DEFAULT_CHARGING_BOOST),
      dndBoost = dndBoost.clampedBoost(DEFAULT_DND_BOOST),
      nextAlarmBoost = nextAlarmBoost.clampedBoost(DEFAULT_NEXT_ALARM_BOOST),
      faceDownBoost = faceDownBoost.clampedBoost(DEFAULT_FACE_DOWN_BOOST),
      quietDimBoost = quietDimBoost.clampedBoost(DEFAULT_QUIET_DIM_BOOST),
      lockDurationBoost = lockDurationBoost.clampedBoost(DEFAULT_LOCK_DURATION_BOOST),
      wifiFlightBoost = wifiFlightBoost.clampedBoost(DEFAULT_WIFI_FLIGHT_BOOST),
      cellularSlowdown = cellularSlowdown.clampedSlowdown(DEFAULT_CELLULAR_SLOWDOWN),
      bluetoothAudioBoost = bluetoothAudioBoost.clampedBoost(DEFAULT_BLUETOOTH_AUDIO_BOOST),
      speakerLoudSlowdown = speakerLoudSlowdown.clampedSlowdown(DEFAULT_SPEAKER_LOUD_SLOWDOWN),
    )
  }

  fun resolve(learned: SmartSleepLearnedState = SmartSleepLearnedState.Empty): ResolvedSmartSleepThresholds {
    val cleanSettings = clamped()
    val cleanLearned = learned.clamped()

    val resolvedDarkLux: Float
    val resolvedBrightLux: Float
    if (!cleanSettings.brightLuxThreshold.learnEnabled && cleanSettings.darkLuxThreshold.learnEnabled) {
      resolvedBrightLux =
        resolveFloat(
          param = cleanSettings.brightLuxThreshold,
          learnedValue = cleanLearned.brightLuxThreshold,
          default = DEFAULT_BRIGHT_LUX_THRESHOLD,
          min = MIN_BRIGHT_LUX_THRESHOLD,
          max = MAX_BRIGHT_LUX_THRESHOLD,
        )
      val maxDarkLux =
        minOf(
          MAX_DARK_LUX_THRESHOLD,
          resolvedBrightLux / BRIGHT_TO_DARK_LUX_MIN_RATIO,
        ).coerceAtLeast(MIN_DARK_LUX_THRESHOLD)
      resolvedDarkLux =
        resolveFloat(
          param = cleanSettings.darkLuxThreshold,
          learnedValue = cleanLearned.darkLuxThreshold,
          default = DEFAULT_DARK_LUX_THRESHOLD,
          min = MIN_DARK_LUX_THRESHOLD,
          max = maxDarkLux,
        )
    } else {
      resolvedDarkLux =
        resolveFloat(
          param = cleanSettings.darkLuxThreshold,
          learnedValue = cleanLearned.darkLuxThreshold,
          default = DEFAULT_DARK_LUX_THRESHOLD,
          min = MIN_DARK_LUX_THRESHOLD,
          max = MAX_DARK_LUX_THRESHOLD,
        )
      val minBrightLux = maxOf(MIN_BRIGHT_LUX_THRESHOLD, resolvedDarkLux * BRIGHT_TO_DARK_LUX_MIN_RATIO)
      resolvedBrightLux =
        resolveFloat(
          param = cleanSettings.brightLuxThreshold,
          learnedValue = cleanLearned.brightLuxThreshold,
          default = DEFAULT_BRIGHT_LUX_THRESHOLD,
          min = minBrightLux,
          max = MAX_BRIGHT_LUX_THRESHOLD,
        )
    }

    return ResolvedSmartSleepThresholds(
      fadeEnabled = cleanSettings.fadeEnabled,
      fadeSeconds = cleanSettings.fadeSeconds,
      maxProjectionSeconds = if (cleanSettings.maxProjectionEnabled) cleanSettings.maxProjectionMinutes * 60 else null,
      scheduleEnabled = cleanSettings.scheduleEnabled,
      shakeToExtendInFade = cleanSettings.shakeToExtendInFade,
      resetChimeEnabled = cleanSettings.resetChimeEnabled,
      resetChimeSound = cleanSettings.resetChimeSound,
      resetChimeVolume = cleanSettings.resetChimeVolume,
      createLastAwakeBookmark = cleanSettings.createLastAwakeBookmark,
      suppressInAndroidAuto = cleanSettings.suppressInAndroidAuto,
      suppressAboveSpeedEnabled = cleanSettings.suppressAboveSpeedEnabled,
      stepDetectorEnabled = cleanSettings.stepDetectorEnabled,
      ambientSoundMode = cleanSettings.ambientSoundMode,
      ambientSoundMinutes = cleanSettings.ambientSoundMinutes,
      ambientSoundVolume = cleanSettings.ambientSoundVolume,
      localTelemetryEnabled = cleanSettings.localTelemetryEnabled,
      rawWaveformFlightRecorderEnabled = cleanSettings.rawWaveformFlightRecorderEnabled,
      autoReplayOptimizationEnabled = cleanSettings.autoReplayOptimizationEnabled,
      localTelemetryMaxStorageMb = cleanSettings.localTelemetryMaxStorageMb,
      scheduleStartMinutes =
        resolveInt(
          param = cleanSettings.scheduleStartMinutes,
          learnedValue = cleanLearned.scheduleStartMinutes,
          min = 0,
          max = MAX_MINUTE_OF_DAY,
        ),
      scheduleEndMinutes =
        resolveInt(
          param = cleanSettings.scheduleEndMinutes,
          learnedValue = cleanLearned.scheduleEndMinutes,
          min = 0,
          max = MAX_MINUTE_OF_DAY,
        ),
      nightstandBaseMinutes =
        resolveInt(
          param = cleanSettings.nightstandBaseMinutes,
          learnedValue = cleanLearned.nightstandBaseMinutes,
          min = MIN_NIGHTSTAND_BASE_MINUTES,
          max = MAX_NIGHTSTAND_BASE_MINUTES,
        ),
      mattressStillnessMinutes =
        resolveInt(
          param = cleanSettings.mattressStillnessMinutes,
          learnedValue = cleanLearned.mattressStillnessMinutes,
          min = MIN_MATTRESS_STILLNESS_MINUTES,
          max = MAX_MATTRESS_STILLNESS_MINUTES,
        ),
      mattressTossThresholdMs2 =
        resolveFloat(
          param = cleanSettings.mattressTossThresholdMs2,
          learnedValue = cleanLearned.mattressTossThresholdMs2,
          default = DEFAULT_MATTRESS_TOSS_THRESHOLD_MS2,
          min = MIN_MATTRESS_TOSS_THRESHOLD_MS2,
          max = MAX_MATTRESS_TOSS_THRESHOLD_MS2,
        ),
      handheldTremorRmsMs2 =
        resolveFloat(
          param = cleanSettings.handheldTremorRmsMs2,
          learnedValue = cleanLearned.handheldTremorRmsMs2,
          default = DEFAULT_HANDHELD_TREMOR_RMS_MS2,
          min = MIN_HANDHELD_TREMOR_RMS_MS2,
          max = MAX_HANDHELD_TREMOR_RMS_MS2,
        ),
      gyroHandheldThresholdRadS =
        resolveFloat(
          param = cleanSettings.gyroHandheldThresholdRadS,
          learnedValue = cleanLearned.gyroHandheldThresholdRadS,
          default = DEFAULT_GYRO_HANDHELD_THRESHOLD_RAD_S,
          min = MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
          max = MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
        ),
      darkLuxThreshold = resolvedDarkLux,
      brightLuxThreshold = resolvedBrightLux,
      canaryFadeSeconds =
        resolveInt(
          param = cleanSettings.canaryFadeSeconds,
          learnedValue = cleanLearned.canaryFadeSeconds,
          min = MIN_CANARY_FADE_SECONDS,
          max = MAX_CANARY_FADE_SECONDS,
        ),
      shakeThresholdMs2 =
        resolveFloat(
          param = cleanSettings.shakeThresholdMs2,
          learnedValue = cleanLearned.shakeThresholdMs2,
          default = DEFAULT_SHAKE_THRESHOLD_MS2,
          min = MIN_SHAKE_THRESHOLD_MS2,
          max = MAX_SHAKE_THRESHOLD_MS2,
        ),
      extraPreFadeRewindMinutes =
        resolveInt(
          param = cleanSettings.extraPreFadeRewindMinutes,
          learnedValue = cleanLearned.extraPreFadeRewindMinutes,
          min = MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
          max = MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
        ),
      quietVolumeThreshold =
        resolveFloat(
          param = cleanSettings.quietVolumeThreshold,
          learnedValue = cleanLearned.quietVolumeThreshold,
          default = DEFAULT_QUIET_VOLUME_THRESHOLD,
          min = MIN_QUIET_VOLUME_THRESHOLD,
          max = MAX_QUIET_VOLUME_THRESHOLD,
        ),
      dimScreenThreshold =
        resolveFloat(
          param = cleanSettings.dimScreenThreshold,
          learnedValue = cleanLearned.dimScreenThreshold,
          default = DEFAULT_DIM_SCREEN_THRESHOLD,
          min = MIN_DIM_SCREEN_THRESHOLD,
          max = MAX_DIM_SCREEN_THRESHOLD,
        ),
      alarmProximityMaxHours =
        resolveInt(
          param = cleanSettings.alarmProximityMaxHours,
          learnedValue = cleanLearned.alarmProximityMaxHours,
          min = MIN_ALARM_PROXIMITY_MAX_HOURS,
          max = MAX_ALARM_PROXIMITY_MAX_HOURS,
        ),
      lockDurationRampMinutes =
        resolveInt(
          param = cleanSettings.lockDurationRampMinutes,
          learnedValue = cleanLearned.lockDurationRampMinutes,
          min = MIN_LOCK_DURATION_RAMP_MINUTES,
          max = MAX_LOCK_DURATION_RAMP_MINUTES,
        ),
      speedThresholdKmh =
        resolveFloat(
          param = cleanSettings.speedThresholdKmh,
          learnedValue = cleanLearned.speedThresholdKmh,
          default = DEFAULT_SPEED_THRESHOLD_KMH,
          min = MIN_SPEED_THRESHOLD_KMH,
          max = MAX_SPEED_THRESHOLD_KMH,
        ),
      cabinPressureThresholdHpa =
        resolveFloat(
          param = cleanSettings.cabinPressureThresholdHpa,
          learnedValue = cleanLearned.cabinPressureThresholdHpa,
          default = DEFAULT_CABIN_PRESSURE_THRESHOLD_HPA,
          min = MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          max = MAX_CABIN_PRESSURE_THRESHOLD_HPA,
        ),
      darkLuxBoost = resolveBoost(cleanSettings.darkLuxBoost, cleanLearned.darkLuxBoost, DEFAULT_DARK_LUX_BOOST),
      brightLuxSlowdown =
        resolveSlowdown(
          cleanSettings.brightLuxSlowdown,
          cleanLearned.brightLuxSlowdown,
          DEFAULT_BRIGHT_LUX_SLOWDOWN,
        ),
      circadianNightBoost =
        resolveBoost(
          cleanSettings.circadianNightBoost,
          cleanLearned.circadianNightBoost,
          DEFAULT_CIRCADIAN_NIGHT_BOOST,
        ),
      daytimeSlowdown = resolveSlowdown(cleanSettings.daytimeSlowdown, cleanLearned.daytimeSlowdown, DEFAULT_DAYTIME_SLOWDOWN),
      chargingBoost = resolveBoost(cleanSettings.chargingBoost, cleanLearned.chargingBoost, DEFAULT_CHARGING_BOOST),
      dndBoost = resolveBoost(cleanSettings.dndBoost, cleanLearned.dndBoost, DEFAULT_DND_BOOST),
      nextAlarmBoost = resolveBoost(cleanSettings.nextAlarmBoost, cleanLearned.nextAlarmBoost, DEFAULT_NEXT_ALARM_BOOST),
      faceDownBoost = resolveBoost(cleanSettings.faceDownBoost, cleanLearned.faceDownBoost, DEFAULT_FACE_DOWN_BOOST),
      quietDimBoost = resolveBoost(cleanSettings.quietDimBoost, cleanLearned.quietDimBoost, DEFAULT_QUIET_DIM_BOOST),
      lockDurationBoost =
        resolveBoost(
          cleanSettings.lockDurationBoost,
          cleanLearned.lockDurationBoost,
          DEFAULT_LOCK_DURATION_BOOST,
        ),
      wifiFlightBoost = resolveBoost(cleanSettings.wifiFlightBoost, cleanLearned.wifiFlightBoost, DEFAULT_WIFI_FLIGHT_BOOST),
      cellularSlowdown =
        resolveSlowdown(
          cleanSettings.cellularSlowdown,
          cleanLearned.cellularSlowdown,
          DEFAULT_CELLULAR_SLOWDOWN,
        ),
      bluetoothAudioBoost =
        resolveBoost(
          cleanSettings.bluetoothAudioBoost,
          cleanLearned.bluetoothAudioBoost,
          DEFAULT_BLUETOOTH_AUDIO_BOOST,
        ),
      speakerLoudSlowdown =
        resolveSlowdown(
          cleanSettings.speakerLoudSlowdown,
          cleanLearned.speakerLoudSlowdown,
          DEFAULT_SPEAKER_LOUD_SLOWDOWN,
        ),
    )
  }

  fun withAllLearnEnabled(enabled: Boolean): SleepTimerSettings =
    copy(
      scheduleStartMinutes = scheduleStartMinutes.copy(learnEnabled = enabled),
      scheduleEndMinutes = scheduleEndMinutes.copy(learnEnabled = enabled),
      nightstandBaseMinutes = nightstandBaseMinutes.copy(learnEnabled = enabled),
      mattressStillnessMinutes = mattressStillnessMinutes.copy(learnEnabled = enabled),
      mattressTossThresholdMs2 = mattressTossThresholdMs2.copy(learnEnabled = enabled),
      handheldTremorRmsMs2 = handheldTremorRmsMs2.copy(learnEnabled = enabled),
      gyroHandheldThresholdRadS = gyroHandheldThresholdRadS.copy(learnEnabled = enabled),
      darkLuxThreshold = darkLuxThreshold.copy(learnEnabled = enabled),
      brightLuxThreshold = brightLuxThreshold.copy(learnEnabled = enabled),
      canaryFadeSeconds = canaryFadeSeconds.copy(learnEnabled = enabled),
      shakeThresholdMs2 = shakeThresholdMs2.copy(learnEnabled = enabled),
      extraPreFadeRewindMinutes = extraPreFadeRewindMinutes.copy(learnEnabled = enabled),
      quietVolumeThreshold = quietVolumeThreshold.copy(learnEnabled = enabled),
      dimScreenThreshold = dimScreenThreshold.copy(learnEnabled = enabled),
      alarmProximityMaxHours = alarmProximityMaxHours.copy(learnEnabled = enabled),
      lockDurationRampMinutes = lockDurationRampMinutes.copy(learnEnabled = enabled),
      speedThresholdKmh = speedThresholdKmh.copy(learnEnabled = enabled),
      cabinPressureThresholdHpa = cabinPressureThresholdHpa.copy(learnEnabled = enabled),
      darkLuxBoost = darkLuxBoost.copy(learnEnabled = enabled),
      brightLuxSlowdown = brightLuxSlowdown.copy(learnEnabled = enabled),
      circadianNightBoost = circadianNightBoost.copy(learnEnabled = enabled),
      daytimeSlowdown = daytimeSlowdown.copy(learnEnabled = enabled),
      chargingBoost = chargingBoost.copy(learnEnabled = enabled),
      dndBoost = dndBoost.copy(learnEnabled = enabled),
      nextAlarmBoost = nextAlarmBoost.copy(learnEnabled = enabled),
      faceDownBoost = faceDownBoost.copy(learnEnabled = enabled),
      quietDimBoost = quietDimBoost.copy(learnEnabled = enabled),
      lockDurationBoost = lockDurationBoost.copy(learnEnabled = enabled),
      wifiFlightBoost = wifiFlightBoost.copy(learnEnabled = enabled),
      cellularSlowdown = cellularSlowdown.copy(learnEnabled = enabled),
      bluetoothAudioBoost = bluetoothAudioBoost.copy(learnEnabled = enabled),
      speakerLoudSlowdown = speakerLoudSlowdown.copy(learnEnabled = enabled),
    )

  fun withThresholdEnabled(
    key: SmartSleepThresholdKey,
    enabled: Boolean,
  ): SleepTimerSettings =
    when (key) {
      SmartSleepThresholdKey.DARK_LUX_BOOST -> copy(darkLuxBoost = darkLuxBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> copy(brightLuxSlowdown = brightLuxSlowdown.copy(enabled = enabled))
      SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> copy(circadianNightBoost = circadianNightBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> copy(daytimeSlowdown = daytimeSlowdown.copy(enabled = enabled))
      SmartSleepThresholdKey.CHARGING_BOOST -> copy(chargingBoost = chargingBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.DND_BOOST -> copy(dndBoost = dndBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.NEXT_ALARM_BOOST -> copy(nextAlarmBoost = nextAlarmBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.FACE_DOWN_BOOST -> copy(faceDownBoost = faceDownBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.QUIET_DIM_BOOST -> copy(quietDimBoost = quietDimBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.LOCK_DURATION_BOOST -> copy(lockDurationBoost = lockDurationBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> copy(wifiFlightBoost = wifiFlightBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> copy(cellularSlowdown = cellularSlowdown.copy(enabled = enabled))
      SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> copy(bluetoothAudioBoost = bluetoothAudioBoost.copy(enabled = enabled))
      SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> copy(speakerLoudSlowdown = speakerLoudSlowdown.copy(enabled = enabled))
      else -> this
    }

  companion object {
    const val MIN_FADE_SECONDS = 1
    const val MAX_FADE_SECONDS = 60
    const val DEFAULT_FADE_SECONDS = 30

    const val MIN_MAX_PROJECTION_MINUTES = 15
    const val MAX_MAX_PROJECTION_MINUTES = 480
    const val DEFAULT_MAX_PROJECTION_MINUTES = 120

    const val MINUTES_PER_DAY = 1440
    const val MAX_MINUTE_OF_DAY = 1439
    const val DEFAULT_SCHEDULE_START_MINUTES = 1320
    const val DEFAULT_SCHEDULE_END_MINUTES = 360

    const val MIN_AMBIENT_SOUND_MINUTES = 1
    const val MAX_AMBIENT_SOUND_MINUTES = 60
    const val DEFAULT_AMBIENT_SOUND_MINUTES = 10

    const val MIN_AMBIENT_SOUND_VOLUME = 0.05f
    const val MAX_AMBIENT_SOUND_VOLUME = 0.50f
    const val DEFAULT_AMBIENT_SOUND_VOLUME = 0.15f

    const val MIN_RESET_CHIME_VOLUME = 0.05f
    const val MAX_RESET_CHIME_VOLUME = 1.00f
    const val DEFAULT_RESET_CHIME_VOLUME = 0.35f

    fun clampResetChimeVolume(volume: Float): Float =
      volume.finiteOrDefault(
        default = DEFAULT_RESET_CHIME_VOLUME,
        min = MIN_RESET_CHIME_VOLUME,
        max = MAX_RESET_CHIME_VOLUME,
      )

    const val MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB = 25
    const val MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB = 1024
    const val DEFAULT_LOCAL_TELEMETRY_MAX_STORAGE_MB = 250

    const val MIN_NIGHTSTAND_BASE_MINUTES = 5
    const val MAX_NIGHTSTAND_BASE_MINUTES = 90
    const val DEFAULT_NIGHTSTAND_BASE_MINUTES = 20

    const val MIN_MATTRESS_STILLNESS_MINUTES = 5
    const val MAX_MATTRESS_STILLNESS_MINUTES = 60
    const val DEFAULT_MATTRESS_STILLNESS_MINUTES = 12

    const val MIN_MATTRESS_TOSS_THRESHOLD_MS2 = 0.08f
    const val MAX_MATTRESS_TOSS_THRESHOLD_MS2 = 1.20f
    const val DEFAULT_MATTRESS_TOSS_THRESHOLD_MS2 = 0.20f

    const val MIN_HANDHELD_TREMOR_RMS_MS2 = 0.15f
    const val MAX_HANDHELD_TREMOR_RMS_MS2 = 1.50f
    const val DEFAULT_HANDHELD_TREMOR_RMS_MS2 = 0.35f

    const val MIN_GYRO_HANDHELD_THRESHOLD_RAD_S = 0.01f
    const val MAX_GYRO_HANDHELD_THRESHOLD_RAD_S = 0.30f
    const val DEFAULT_GYRO_HANDHELD_THRESHOLD_RAD_S = 0.04f

    const val MIN_DARK_LUX_THRESHOLD = 0.5f
    const val MAX_DARK_LUX_THRESHOLD = 30.0f
    const val DEFAULT_DARK_LUX_THRESHOLD = 3.0f

    const val MIN_BRIGHT_LUX_THRESHOLD = 8.0f
    const val MAX_BRIGHT_LUX_THRESHOLD = 250.0f
    const val DEFAULT_BRIGHT_LUX_THRESHOLD = 25.0f
    const val BRIGHT_TO_DARK_LUX_MIN_RATIO = 2.5f

    const val MIN_CANARY_FADE_SECONDS = 15
    const val MAX_CANARY_FADE_SECONDS = 120
    const val DEFAULT_CANARY_FADE_SECONDS = 45

    const val MIN_SHAKE_THRESHOLD_MS2 = 3.5f
    const val MAX_SHAKE_THRESHOLD_MS2 = 12.0f
    const val DEFAULT_SHAKE_THRESHOLD_MS2 = 5.5f

    const val MIN_EXTRA_PRE_FADE_REWIND_MINUTES = 0
    const val MAX_EXTRA_PRE_FADE_REWIND_MINUTES = 15
    const val DEFAULT_EXTRA_PRE_FADE_REWIND_MINUTES = 0

    const val MIN_QUIET_VOLUME_THRESHOLD = 0.05f
    const val MAX_QUIET_VOLUME_THRESHOLD = 0.60f
    const val DEFAULT_QUIET_VOLUME_THRESHOLD = 0.25f

    const val MIN_DIM_SCREEN_THRESHOLD = 0.02f
    const val MAX_DIM_SCREEN_THRESHOLD = 0.40f
    const val DEFAULT_DIM_SCREEN_THRESHOLD = 0.10f

    const val MIN_ALARM_PROXIMITY_MAX_HOURS = 4
    const val MAX_ALARM_PROXIMITY_MAX_HOURS = 14
    const val DEFAULT_ALARM_PROXIMITY_MAX_HOURS = 10

    const val MIN_LOCK_DURATION_RAMP_MINUTES = 5
    const val MAX_LOCK_DURATION_RAMP_MINUTES = 45
    const val DEFAULT_LOCK_DURATION_RAMP_MINUTES = 15

    const val MIN_SPEED_THRESHOLD_KMH = 10.0f
    const val MAX_SPEED_THRESHOLD_KMH = 60.0f
    const val DEFAULT_SPEED_THRESHOLD_KMH = 25.0f

    const val MIN_CABIN_PRESSURE_THRESHOLD_HPA = 700.0f
    const val MAX_CABIN_PRESSURE_THRESHOLD_HPA = 920.0f
    const val DEFAULT_CABIN_PRESSURE_THRESHOLD_HPA = 820.0f

    const val DEFAULT_DARK_LUX_BOOST = 1.15f
    const val DEFAULT_BRIGHT_LUX_SLOWDOWN = 0.55f
    const val DEFAULT_CIRCADIAN_NIGHT_BOOST = 1.25f
    const val DEFAULT_DAYTIME_SLOWDOWN = 0.85f
    const val DEFAULT_CHARGING_BOOST = 1.20f
    const val DEFAULT_DND_BOOST = 1.20f
    const val DEFAULT_NEXT_ALARM_BOOST = 1.15f
    const val DEFAULT_FACE_DOWN_BOOST = 1.20f
    const val DEFAULT_QUIET_DIM_BOOST = 1.10f
    const val DEFAULT_LOCK_DURATION_BOOST = 1.15f
    const val DEFAULT_WIFI_FLIGHT_BOOST = 1.05f
    const val DEFAULT_CELLULAR_SLOWDOWN = 0.85f
    const val DEFAULT_BLUETOOTH_AUDIO_BOOST = 1.10f
    const val DEFAULT_SPEAKER_LOUD_SLOWDOWN = 0.80f

    val Default = SleepTimerSettings()
  }
}

data class ResolvedSmartSleepThresholds(
  val fadeEnabled: Boolean,
  val fadeSeconds: Int,
  val maxProjectionSeconds: Int?,
  val scheduleEnabled: Boolean,
  val shakeToExtendInFade: Boolean,
  val resetChimeEnabled: Boolean,
  val resetChimeSound: ResetChimeSound,
  val resetChimeVolume: Float,
  val createLastAwakeBookmark: Boolean,
  val suppressInAndroidAuto: Boolean,
  val suppressAboveSpeedEnabled: Boolean,
  val stepDetectorEnabled: Boolean,
  val ambientSoundMode: AmbientSoundMode,
  val ambientSoundMinutes: Int,
  val ambientSoundVolume: Float,
  val localTelemetryEnabled: Boolean,
  val rawWaveformFlightRecorderEnabled: Boolean,
  val autoReplayOptimizationEnabled: Boolean,
  val localTelemetryMaxStorageMb: Int,
  val scheduleStartMinutes: Int,
  val scheduleEndMinutes: Int,
  val nightstandBaseMinutes: Int,
  val mattressStillnessMinutes: Int,
  val mattressTossThresholdMs2: Float,
  val handheldTremorRmsMs2: Float,
  val gyroHandheldThresholdRadS: Float,
  val darkLuxThreshold: Float,
  val brightLuxThreshold: Float,
  val canaryFadeSeconds: Int,
  val shakeThresholdMs2: Float,
  val extraPreFadeRewindMinutes: Int,
  val quietVolumeThreshold: Float,
  val dimScreenThreshold: Float,
  val alarmProximityMaxHours: Int,
  val lockDurationRampMinutes: Int,
  val speedThresholdKmh: Float,
  val cabinPressureThresholdHpa: Float,
  val darkLuxBoost: Float,
  val brightLuxSlowdown: Float,
  val circadianNightBoost: Float,
  val daytimeSlowdown: Float,
  val chargingBoost: Float,
  val dndBoost: Float,
  val nextAlarmBoost: Float,
  val faceDownBoost: Float,
  val quietDimBoost: Float,
  val lockDurationBoost: Float,
  val wifiFlightBoost: Float,
  val cellularSlowdown: Float,
  val bluetoothAudioBoost: Float,
  val speakerLoudSlowdown: Float,
) {
  fun isWithinSchedule(localMinuteOfDay: Int): Boolean =
    isMinuteWithinSchedule(
      startMinutes = scheduleStartMinutes,
      endMinutes = scheduleEndMinutes,
      localMinuteOfDay = localMinuteOfDay,
    )

  fun isCoreNight(localMinuteOfDay: Int): Boolean =
    isMinuteInCoreNight(
      startMinutes = scheduleStartMinutes,
      endMinutes = scheduleEndMinutes,
      localMinuteOfDay = localMinuteOfDay,
    )
}

private fun isMinuteWithinSchedule(
  startMinutes: Int,
  endMinutes: Int,
  localMinuteOfDay: Int,
): Boolean {
  val start = startMinutes.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
  val end = endMinutes.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
  if (start == end) return true

  val minute = normalizeMinuteOfDay(localMinuteOfDay)
  val duration = (end - start + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY
  val offset = (minute - start + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY
  return offset < duration
}

private fun isMinuteInCoreNight(
  startMinutes: Int,
  endMinutes: Int,
  localMinuteOfDay: Int,
): Boolean {
  val start = startMinutes.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
  val end = endMinutes.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
  val duration = (end - start + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY
  val halfWidth = minOf(120, duration / 2)
  if (halfWidth <= 0) return false

  val mid = (start + duration / 2) % SleepTimerSettings.MINUTES_PER_DAY
  val coreStart = (mid - halfWidth + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY
  val minute = normalizeMinuteOfDay(localMinuteOfDay)
  val offset = (minute - coreStart + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY
  return offset < halfWidth * 2
}

private fun normalizeMinuteOfDay(localMinuteOfDay: Int): Int =
  ((localMinuteOfDay % SleepTimerSettings.MINUTES_PER_DAY) + SleepTimerSettings.MINUTES_PER_DAY) % SleepTimerSettings.MINUTES_PER_DAY

private fun Float.finiteOrDefault(
  default: Float,
  min: Float,
  max: Float,
): Float = (if (isFinite()) this else default).coerceIn(min, max)

private fun LearnableInt.clamped(
  min: Int,
  max: Int,
): LearnableInt = copy(manualValue = manualValue.coerceIn(min, max))

private fun LearnableFloat.clamped(
  default: Float,
  min: Float,
  max: Float,
): LearnableFloat = copy(manualValue = manualValue.finiteOrDefault(default, min, max))

private fun LearnableFloat.clampedBoost(default: Float): LearnableFloat =
  clamped(
    default = default,
    min = SmartSleepLearnedState.MIN_BOOST_MULTIPLIER,
    max = SmartSleepLearnedState.MAX_BOOST_MULTIPLIER,
  )

private fun LearnableFloat.clampedSlowdown(default: Float): LearnableFloat =
  clamped(
    default = default,
    min = SmartSleepLearnedState.MIN_SLOWDOWN_MULTIPLIER,
    max = SmartSleepLearnedState.MAX_SLOWDOWN_MULTIPLIER,
  )

private fun resolveInt(
  param: LearnableInt,
  learnedValue: Int?,
  min: Int,
  max: Int,
): Int = (if (param.learnEnabled) learnedValue ?: param.manualValue else param.manualValue).coerceIn(min, max)

private fun resolveFloat(
  param: LearnableFloat,
  learnedValue: Float?,
  default: Float,
  min: Float,
  max: Float,
): Float {
  val finiteLearned = if (param.learnEnabled) learnedValue?.takeIf { it.isFinite() } else null
  val raw = finiteLearned ?: param.manualValue.takeIf { it.isFinite() } ?: default
  return raw.coerceIn(min, max)
}

private fun resolveBoost(
  param: LearnableFloat,
  learnedValue: Float?,
  default: Float,
): Float =
  if (!param.enabled) {
    1.0f
  } else {
    resolveFloat(
      param = param,
      learnedValue = learnedValue,
      default = default,
      min = SmartSleepLearnedState.MIN_BOOST_MULTIPLIER,
      max = SmartSleepLearnedState.MAX_BOOST_MULTIPLIER,
    )
  }

private fun resolveSlowdown(
  param: LearnableFloat,
  learnedValue: Float?,
  default: Float,
): Float =
  if (!param.enabled) {
    1.0f
  } else {
    resolveFloat(
      param = param,
      learnedValue = learnedValue,
      default = default,
      min = SmartSleepLearnedState.MIN_SLOWDOWN_MULTIPLIER,
      max = SmartSleepLearnedState.MAX_SLOWDOWN_MULTIPLIER,
    )
  }
