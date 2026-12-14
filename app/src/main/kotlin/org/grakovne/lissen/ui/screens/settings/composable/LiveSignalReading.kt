package org.grakovne.lissen.ui.screens.settings.composable

import androidx.annotation.StringRes
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.playback.smart.ChargingType
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import java.util.Locale

data class LiveSignalReading(
  val value: String? = null,
  @param:StringRes val labelRes: Int? = null,
)

fun liveSignalReading(
  key: SmartSleepThresholdKey,
  snapshot: SmartSleepSignalSnapshot,
): LiveSignalReading? =
  when (key) {
    SmartSleepThresholdKey.DARK_LUX_BOOST,
    SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
    -> {
      snapshot.lux.finiteOrNull()?.let { LiveSignalReading(value = String.format(Locale.US, "%.0f lx", it)) } ?: unavailable()
    }

    SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
    SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
    -> {
      LiveSignalReading(value = formatClock(snapshot.localMinuteOfDay))
    }

    SmartSleepThresholdKey.CHARGING_BOOST -> {
      LiveSignalReading(labelRes = snapshot.chargingType.labelRes)
    }

    SmartSleepThresholdKey.DND_BOOST -> {
      LiveSignalReading(
        labelRes = if (snapshot.isDndActive) R.string.smart_sleep_live_dnd_on else R.string.smart_sleep_live_dnd_off,
      )
    }

    SmartSleepThresholdKey.NEXT_ALARM_BOOST -> {
      snapshot.minutesToNextAlarm?.takeIf { it >= 0 }?.let { minutes ->
        val value =
          if (minutes < 90) {
            String.format(Locale.US, "%d min", minutes)
          } else {
            String.format(Locale.US, "%.1f h", minutes / 60f)
          }
        LiveSignalReading(value = value)
      } ?: unavailable()
    }

    SmartSleepThresholdKey.FACE_DOWN_BOOST -> {
      val labelRes =
        when {
          snapshot.isFaceDown -> R.string.smart_sleep_live_face_down
          snapshot.gravityZ >= FACE_UP_GRAVITY_Z -> R.string.smart_sleep_live_face_up
          else -> R.string.smart_sleep_live_unavailable
        }
      LiveSignalReading(labelRes = labelRes)
    }

    SmartSleepThresholdKey.QUIET_DIM_BOOST -> {
      quietDimReading(snapshot)
    }

    SmartSleepThresholdKey.LOCK_DURATION_BOOST -> {
      snapshot.minutesSinceLastUnlock.finiteOrNull()?.let {
        LiveSignalReading(value = String.format(Locale.US, "%.0f min", it))
      } ?: unavailable()
    }

    SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> {
      LiveSignalReading(
        labelRes =
          if (snapshot.airplaneMode) {
            R.string.smart_sleep_live_airplane
          } else {
            snapshot.networkTransport.labelRes
          },
      )
    }

    SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> {
      LiveSignalReading(labelRes = snapshot.networkTransport.labelRes)
    }

    SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> {
      LiveSignalReading(labelRes = snapshot.audioRoute.labelRes)
    }

    SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
      snapshot.volumeFraction.finiteOrNull()?.let {
        LiveSignalReading(value = String.format(Locale.US, "%.0f%%", it * 100f))
      } ?: unavailable()
    }

    else -> {
      null
    }
  }

private fun quietDimReading(snapshot: SmartSleepSignalSnapshot): LiveSignalReading {
  val volume = snapshot.volumeFraction.finiteOrNull() ?: return unavailable()
  val screen = snapshot.screenBrightness.finiteOrNull()
  val value =
    if (screen == null) {
      String.format(Locale.US, "%.0f%% vol", volume * 100f)
    } else {
      String.format(Locale.US, "%.0f%% vol · %.0f%% screen", volume * 100f, screen * 100f)
    }
  return LiveSignalReading(value = value)
}

// Negative minutes mean "before midnight" and wrap to the previous day: -5 min reads 23:55.
private fun formatClock(minuteOfDay: Int): String {
  val minute = Math.floorMod(minuteOfDay, MINUTES_PER_DAY)
  return String.format(Locale.US, "%02d:%02d", minute / 60, minute % 60)
}

private fun unavailable(): LiveSignalReading = LiveSignalReading(labelRes = R.string.smart_sleep_live_unavailable)

private fun Float?.finiteOrNull(): Float? = this?.takeIf { it.isFinite() }

private val ChargingType.labelRes: Int
  get() =
    when (this) {
      ChargingType.NONE -> R.string.smart_sleep_live_charging_off
      ChargingType.AC -> R.string.smart_sleep_live_charging_ac
      ChargingType.USB -> R.string.smart_sleep_live_charging_usb
      ChargingType.WIRELESS -> R.string.smart_sleep_live_charging_wireless
      ChargingType.DOCK -> R.string.smart_sleep_live_charging_dock
    }

private val NetworkTransport.labelRes: Int
  get() =
    when (this) {
      NetworkTransport.NONE -> R.string.smart_sleep_live_network_none
      NetworkTransport.WIFI -> R.string.smart_sleep_live_network_wifi
      NetworkTransport.CELLULAR -> R.string.smart_sleep_live_network_cellular
      NetworkTransport.OTHER -> R.string.smart_sleep_live_network_other
    }

private val AudioOutputRoute.labelRes: Int
  get() =
    when (this) {
      AudioOutputRoute.UNKNOWN -> R.string.smart_sleep_live_route_unknown

      AudioOutputRoute.BUILTIN_SPEAKER -> R.string.smart_sleep_live_route_speaker

      AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
      AudioOutputRoute.BLUETOOTH_BLE,
      -> R.string.smart_sleep_live_route_bluetooth

      AudioOutputRoute.WIRED_HEADSET -> R.string.smart_sleep_live_route_wired

      AudioOutputRoute.USB_AUDIO -> R.string.smart_sleep_live_route_usb

      AudioOutputRoute.CAR_AUDIO -> R.string.smart_sleep_live_route_car
    }

private const val MINUTES_PER_DAY = 24 * 60

// Mirrors SmartSleepSignalCollector.FACE_DOWN_GRAVITY_Z (-7.5f): a reading this far the other way is a confirmed face up.
private const val FACE_UP_GRAVITY_Z = 7.5f
