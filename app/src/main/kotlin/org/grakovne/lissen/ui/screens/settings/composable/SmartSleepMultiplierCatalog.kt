package org.grakovne.lissen.ui.screens.settings.composable

import androidx.annotation.StringRes
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey

internal data class MultiplierDescriptor(
  @param:StringRes val labelRes: Int,
  val key: SmartSleepThresholdKey,
  val isBoost: Boolean,
  val param: (SleepTimerSettings) -> LearnableFloat,
  val learned: (SmartSleepLearnedState) -> Float?,
)

internal val MULTIPLIER_DESCRIPTORS: List<MultiplierDescriptor> =
  listOf(
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_dark_lux_boost,
      key = SmartSleepThresholdKey.DARK_LUX_BOOST,
      isBoost = true,
      param = SleepTimerSettings::darkLuxBoost,
      learned = SmartSleepLearnedState::darkLuxBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_bright_lux_slowdown,
      key = SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
      isBoost = false,
      param = SleepTimerSettings::brightLuxSlowdown,
      learned = SmartSleepLearnedState::brightLuxSlowdown,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_circadian_night_boost,
      key = SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
      isBoost = true,
      param = SleepTimerSettings::circadianNightBoost,
      learned = SmartSleepLearnedState::circadianNightBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_daytime_slowdown,
      key = SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
      isBoost = false,
      param = SleepTimerSettings::daytimeSlowdown,
      learned = SmartSleepLearnedState::daytimeSlowdown,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_charging_boost,
      key = SmartSleepThresholdKey.CHARGING_BOOST,
      isBoost = true,
      param = SleepTimerSettings::chargingBoost,
      learned = SmartSleepLearnedState::chargingBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_dnd_boost,
      key = SmartSleepThresholdKey.DND_BOOST,
      isBoost = true,
      param = SleepTimerSettings::dndBoost,
      learned = SmartSleepLearnedState::dndBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_next_alarm_boost,
      key = SmartSleepThresholdKey.NEXT_ALARM_BOOST,
      isBoost = true,
      param = SleepTimerSettings::nextAlarmBoost,
      learned = SmartSleepLearnedState::nextAlarmBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_face_down_boost,
      key = SmartSleepThresholdKey.FACE_DOWN_BOOST,
      isBoost = true,
      param = SleepTimerSettings::faceDownBoost,
      learned = SmartSleepLearnedState::faceDownBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_quiet_dim_boost,
      key = SmartSleepThresholdKey.QUIET_DIM_BOOST,
      isBoost = true,
      param = SleepTimerSettings::quietDimBoost,
      learned = SmartSleepLearnedState::quietDimBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_lock_duration_boost,
      key = SmartSleepThresholdKey.LOCK_DURATION_BOOST,
      isBoost = true,
      param = SleepTimerSettings::lockDurationBoost,
      learned = SmartSleepLearnedState::lockDurationBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_wifi_flight_boost,
      key = SmartSleepThresholdKey.WIFI_FLIGHT_BOOST,
      isBoost = true,
      param = SleepTimerSettings::wifiFlightBoost,
      learned = SmartSleepLearnedState::wifiFlightBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_cellular_slowdown,
      key = SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
      isBoost = false,
      param = SleepTimerSettings::cellularSlowdown,
      learned = SmartSleepLearnedState::cellularSlowdown,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_bluetooth_audio_boost,
      key = SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
      isBoost = true,
      param = SleepTimerSettings::bluetoothAudioBoost,
      learned = SmartSleepLearnedState::bluetoothAudioBoost,
    ),
    MultiplierDescriptor(
      labelRes = R.string.smart_sleep_knob_speaker_loud_slowdown,
      key = SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
      isBoost = false,
      param = SleepTimerSettings::speakerLoudSlowdown,
      learned = SmartSleepLearnedState::speakerLoudSlowdown,
    ),
  )

internal val MULTIPLIER_THRESHOLD_KEYS: Set<SmartSleepThresholdKey> =
  MULTIPLIER_DESCRIPTORS.map { it.key }.toSet()

internal data class MultiplierSummary(
  val total: Int,
  val learning: Int,
  val learned: Int,
)

internal fun multiplierSummary(
  settings: SleepTimerSettings,
  learned: SmartSleepLearnedState,
): MultiplierSummary {
  val descriptors = MULTIPLIER_DESCRIPTORS
  return MultiplierSummary(
    total = descriptors.size,
    learning = descriptors.count { it.param(settings).isLearnActive },
    learned = descriptors.count { it.learned(learned) != null },
  )
}
