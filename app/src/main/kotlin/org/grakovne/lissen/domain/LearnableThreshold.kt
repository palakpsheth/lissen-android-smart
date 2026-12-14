package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class LearnableInt(
  val manualValue: Int,
  val learnEnabled: Boolean = true,
)

@Keep
@JsonClass(generateAdapter = true)
data class LearnableFloat(
  val manualValue: Float,
  val learnEnabled: Boolean = true,
  val enabled: Boolean = true,
) {
  val isLearnActive: Boolean get() = enabled && learnEnabled
}

@Keep
enum class SmartSleepThresholdKey {
  SCHEDULE_START_MINUTES,
  SCHEDULE_END_MINUTES,
  NIGHTSTAND_BASE_MINUTES,
  MATTRESS_STILLNESS_MINUTES,
  MATTRESS_TOSS_THRESHOLD_MS2,
  HANDHELD_TREMOR_RMS_MS2,
  GYRO_HANDHELD_THRESHOLD_RAD_S,
  DARK_LUX_THRESHOLD,
  BRIGHT_LUX_THRESHOLD,
  CANARY_FADE_SECONDS,
  SHAKE_THRESHOLD_MS2,
  EXTRA_PRE_FADE_REWIND_MINUTES,
  QUIET_VOLUME_THRESHOLD,
  DIM_SCREEN_THRESHOLD,
  ALARM_PROXIMITY_MAX_HOURS,
  LOCK_DURATION_RAMP_MINUTES,
  SPEED_THRESHOLD_KMH,
  CABIN_PRESSURE_THRESHOLD_HPA,
  DARK_LUX_BOOST,
  BRIGHT_LUX_SLOWDOWN,
  CIRCADIAN_NIGHT_BOOST,
  DAYTIME_SLOWDOWN,
  CHARGING_BOOST,
  DND_BOOST,
  NEXT_ALARM_BOOST,
  FACE_DOWN_BOOST,
  QUIET_DIM_BOOST,
  LOCK_DURATION_BOOST,
  WIFI_FLIGHT_BOOST,
  CELLULAR_SLOWDOWN,
  BLUETOOTH_AUDIO_BOOST,
  SPEAKER_LOUD_SLOWDOWN,
}
