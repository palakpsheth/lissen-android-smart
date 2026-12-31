package org.grakovne.lissen.playback.smart

import android.content.BroadcastReceiver
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.grakovne.lissen.domain.ImuSample20Hz
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartSleepSignalCollectorModeTest {
  private class Fixture(
    hasLinearAndGravity: Boolean = true,
    hasActivityPermission: Boolean = true,
  ) {
    val context: Context = mockk(relaxed = true)
    val sensorManager: SensorManager = mockk(relaxed = true)
    val travelProvider: TravelContextProvider = mockk(relaxed = true)

    val linearSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_LINEAR_ACCELERATION }
    val gravitySensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_GRAVITY }
    val accelSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_ACCELEROMETER }
    val gyroSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_GYROSCOPE }
    val rotationSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_ROTATION_VECTOR }
    val lightSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_LIGHT }
    val pressureSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_PRESSURE }
    val proximitySensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_PROXIMITY }
    val stationarySensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_STATIONARY_DETECT }
    val motionSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_MOTION_DETECT }
    val sigMotionSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_SIGNIFICANT_MOTION }
    val stepDetectorSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_STEP_DETECTOR }

    val sensorListenerSlot = slot<SensorEventListener>()
    val stationaryTriggerSlot = slot<TriggerEventListener>()

    var nowMs = 10_000L
    var receiverRegisterCount = 0

    val collector: SmartSleepSignalCollector

    init {
      every { context.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { travelProvider.hasActivityRecognitionPermission() } returns hasActivityPermission

      every { sensorManager.getDefaultSensor(any()) } returns null
      if (hasLinearAndGravity) {
        every { sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) } returns linearSensor
        every { sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) } returns gravitySensor
      }
      every { sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } returns accelSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) } returns gyroSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) } returns rotationSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT) } returns lightSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) } returns pressureSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY) } returns proximitySensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STATIONARY_DETECT) } returns stationarySensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_MOTION_DETECT) } returns motionSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) } returns sigMotionSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } returns stepDetectorSensor

      val expectedPrimary = if (hasLinearAndGravity) linearSensor else accelSensor
      every {
        sensorManager.registerListener(
          capture(sensorListenerSlot),
          eq(expectedPrimary),
          any<Int>(),
          any<Int>(),
        )
      } returns true
      every {
        sensorManager.requestTriggerSensor(capture(stationaryTriggerSlot), eq(stationarySensor))
      } returns true

      collector =
        SmartSleepSignalCollector(context, travelProvider).apply {
          elapsedRealtimeProvider = { nowMs }
          registerSystemReceiver = { _, _ -> receiverRegisterCount++ }
        }
    }

    fun fakeSensorEvent(
      sensor: Sensor,
      values: FloatArray,
      timestampNs: Long,
    ): SensorEvent =
      mockk<SensorEvent>(relaxed = true).also { event ->
        event.sensor = sensor
        event.timestamp = timestampNs
        val field = SensorEvent::class.java.getField("values")
        field.isAccessible = true
        field.set(event, values)
      }
  }

  @Test
  fun `accel only registers only linear accel and skips aux sensors, triggers, steps, and receiver`() {
    val f = Fixture(hasLinearAndGravity = true)

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    assertTrue(f.collector.isRunning)

    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    listOf(
      f.accelSensor,
      f.gravitySensor,
      f.gyroSensor,
      f.rotationSensor,
      f.lightSensor,
      f.pressureSensor,
      f.proximitySensor,
      f.stepDetectorSensor,
    ).forEach { sensor ->
      verify(exactly = 0) { f.sensorManager.registerListener(any<SensorEventListener>(), eq(sensor), any<Int>(), any<Int>()) }
      verify(exactly = 0) { f.sensorManager.registerListener(any<SensorEventListener>(), eq(sensor), any<Int>()) }
    }
    verify(exactly = 0) { f.sensorManager.requestTriggerSensor(any(), any()) }
    assertEquals(0, f.receiverRegisterCount)

    f.collector.stop("ambient_wake")
    assertFalse(f.collector.isRunning)
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured) }
  }

  @Test
  fun `accel only falls back to accelerometer when linear or gravity sensor is missing`() {
    val f = Fixture(hasLinearAndGravity = false)

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.accelSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    verify(exactly = 0) { f.sensorManager.registerListener(any<SensorEventListener>(), eq(f.gyroSensor), any<Int>(), any<Int>()) }
    verify(exactly = 0) { f.sensorManager.requestTriggerSensor(any(), any()) }
    assertEquals(0, f.receiverRegisterCount)

    f.collector.stop("ambient_wake")
    assertFalse(f.collector.isRunning)
  }

  @Test
  fun `upgrading from accel only to full registers aux without bouncing primary accel`() {
    val f = Fixture()

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    f.collector.start("smart_sleep_timer", SmartSleepSignalCollector.CollectionMode.FULL)

    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    verify(exactly = 1) {
      f.sensorManager.registerListener(any<SensorEventListener>(), eq(f.gyroSensor), any<Int>(), any<Int>())
    }
    verify(exactly = 1) {
      f.sensorManager.registerListener(any<SensorEventListener>(), eq(f.gravitySensor), any<Int>(), any<Int>())
    }
    verify(exactly = 1) {
      f.sensorManager.registerListener(any<SensorEventListener>(), eq(f.stepDetectorSensor), any<Int>(), any<Int>())
    }
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.stationarySensor)) }
    assertEquals(1, f.receiverRegisterCount)
  }

  @Test
  fun `downgrading from full to accel only drops aux sensors individually, ignores stale triggers, and keeps shake samples flowing`() {
    val f = Fixture()
    val samples = mutableListOf<Float>()
    f.collector.addListener(
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          samples.add(linearAccelMag)
        }
      },
    )

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    f.collector.start("smart_sleep_timer", SmartSleepSignalCollector.CollectionMode.FULL)
    f.collector.stop("smart_sleep_timer")

    assertTrue(f.collector.isRunning)
    verify(exactly = 0) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured) }
    listOf(
      f.gravitySensor,
      f.gyroSensor,
      f.rotationSensor,
      f.lightSensor,
      f.pressureSensor,
      f.stepDetectorSensor,
    ).forEach { auxSensor ->
      verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured, eq(auxSensor)) }
    }
    verify(exactly = 0) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured, eq(f.linearSensor)) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.stationarySensor)) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.motionSensor)) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.sigMotionSensor)) }
    verify(exactly = 1) { f.context.unregisterReceiver(any<BroadcastReceiver>()) }

    // Stale trigger callback after downgrade must not re-arm motion trigger.
    f.stationaryTriggerSlot.captured.onTrigger(mockk<TriggerEvent>(relaxed = true))
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.motionSensor)) }

    // Primary accelerometer still delivers IMU samples for ambient-tail wake.
    f.nowMs += 50L
    f.sensorListenerSlot.captured.onSensorChanged(
      f.fakeSensorEvent(f.linearSensor, floatArrayOf(6.0f, 0f, 0f), timestampNs = f.nowMs * 1_000_000L),
    )
    assertEquals(1, samples.size)
    assertTrue(samples.single() > 5.0f)

    f.collector.stop("ambient_wake")
    assertFalse(f.collector.isRunning)
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured) }
  }

  @Test
  fun `setHighRateShakeMode works in accel only mode`() {
    val f = Fixture()
    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    f.collector.setHighRateShakeMode(true)
    verify(exactly = 1) {
      f.sensorManager.registerListener(
        f.sensorListenerSlot.captured,
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        0,
      )
    }
    f.collector.setHighRateShakeMode(false)
    verify(exactly = 2) {
      f.sensorManager.registerListener(
        f.sensorListenerSlot.captured,
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    f.collector.stop("ambient_wake")
  }
}
