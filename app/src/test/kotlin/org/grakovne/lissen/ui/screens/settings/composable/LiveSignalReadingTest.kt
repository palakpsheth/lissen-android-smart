package org.grakovne.lissen.ui.screens.settings.composable

import org.grakovne.lissen.R
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.playback.smart.ChargingType
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

private fun snapshot(
  lux: Float? = null,
  charging: ChargingType = ChargingType.NONE,
  dnd: Boolean = false,
  route: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
  network: NetworkTransport = NetworkTransport.WIFI,
  volume: Float = 0.35f,
  alarmHours: Float? = null,
  alarmMinutes: Int? = null,
  faceDown: Boolean = false,
  gravityZ: Float = 0f,
  screenBrightness: Float? = null,
  minuteOfDay: Int = 22 * 60 + 41,
): SmartSleepSignalSnapshot =
  SmartSleepSignalSnapshot(
    elapsedRealtimeMs = 0L,
    localMinuteOfDay = minuteOfDay,
    screenInteractive = true,
    linearAccelRms3s = 0f,
    linearAccelP9560s = 0f,
    linearAccelPeak = 0f,
    lux = lux,
    chargingType = charging,
    isDndActive = dnd,
    audioRoute = route,
    networkTransport = network,
    volumeFraction = volume,
    hoursUntilNextWakeAlarm = alarmHours,
    minutesToNextAlarm = alarmMinutes,
    isFaceDown = faceDown,
    gravityZ = gravityZ,
    screenBrightness = screenBrightness,
  )

class LiveSignalReadingTest {
  @Test
  fun `lux signals read the snapshot light level`() {
    assertEquals("12 lx", liveSignalReading(SmartSleepThresholdKey.DARK_LUX_BOOST, snapshot(lux = 12.4f))?.value)
    assertEquals("12 lx", liveSignalReading(SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN, snapshot(lux = 12.4f))?.value)
  }

  @Test
  fun `missing or non-finite sensor data reads unavailable instead of zero or NaN`() {
    assertEquals(
      R.string.smart_sleep_live_unavailable,
      liveSignalReading(SmartSleepThresholdKey.DARK_LUX_BOOST, snapshot(lux = null))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_unavailable,
      liveSignalReading(SmartSleepThresholdKey.DARK_LUX_BOOST, snapshot(lux = Float.NaN))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_unavailable,
      liveSignalReading(SmartSleepThresholdKey.NEXT_ALARM_BOOST, snapshot(alarmHours = null))?.labelRes,
    )
  }

  @Test
  fun `state signals expose a label resource`() {
    assertEquals(
      R.string.smart_sleep_live_charging_ac,
      liveSignalReading(SmartSleepThresholdKey.CHARGING_BOOST, snapshot(charging = ChargingType.AC))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_dnd_on,
      liveSignalReading(SmartSleepThresholdKey.DND_BOOST, snapshot(dnd = true))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_route_bluetooth,
      liveSignalReading(
        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
        snapshot(route = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP),
      )?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_route_usb,
      liveSignalReading(SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST, snapshot(route = AudioOutputRoute.USB_AUDIO))?.labelRes,
    )
  }

  @Test
  fun `volume signals read player volume percent and dim adds screen brightness`() {
    assertEquals("35%", liveSignalReading(SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN, snapshot(volume = 0.35f))?.value)
    assertEquals(
      "35% vol · 10% screen",
      liveSignalReading(SmartSleepThresholdKey.QUIET_DIM_BOOST, snapshot(volume = 0.35f, screenBrightness = 0.10f))?.value,
    )
  }

  @Test
  fun `clock reading normalizes out-of-range minute of day`() {
    assertEquals("23:55", liveSignalReading(SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST, snapshot(minuteOfDay = -5))?.value)
    assertEquals("23:59", liveSignalReading(SmartSleepThresholdKey.DAYTIME_SLOWDOWN, snapshot(minuteOfDay = 1439))?.value)
  }

  @Test
  fun `every multiplier key yields a reading from a fully populated snapshot`() {
    val full =
      snapshot(
        lux = 12.4f,
        charging = ChargingType.USB,
        dnd = true,
        route = AudioOutputRoute.BUILTIN_SPEAKER,
        alarmHours = 2.4f,
        screenBrightness = 0.1f,
      )

    assertEquals(14, SmartSleepThresholdKey.entries.count { liveSignalReading(it, full) != null })
    assertNotNull(liveSignalReading(SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN, full))
  }

  @Test
  fun `non multiplier keys have no live reading`() {
    assertEquals(null, liveSignalReading(SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES, snapshot()))
  }

  @Test
  fun `next alarm reads unfiltered minutes even outside the scoring window`() {
    assertEquals(
      "60 min",
      liveSignalReading(SmartSleepThresholdKey.NEXT_ALARM_BOOST, snapshot(alarmMinutes = 60))?.value,
    )
    assertEquals(
      "2.0 h",
      liveSignalReading(SmartSleepThresholdKey.NEXT_ALARM_BOOST, snapshot(alarmMinutes = 120))?.value,
    )
  }

  @Test
  fun `orientation reads face up only from confirmed gravity and unavailable otherwise`() {
    assertEquals(
      R.string.smart_sleep_live_face_down,
      liveSignalReading(SmartSleepThresholdKey.FACE_DOWN_BOOST, snapshot(faceDown = true, gravityZ = -9.8f))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_unavailable,
      liveSignalReading(SmartSleepThresholdKey.FACE_DOWN_BOOST, snapshot(faceDown = false, gravityZ = 0f))?.labelRes,
    )
    assertEquals(
      R.string.smart_sleep_live_face_up,
      liveSignalReading(SmartSleepThresholdKey.FACE_DOWN_BOOST, snapshot(faceDown = false, gravityZ = 9.8f))?.labelRes,
    )
  }
}
