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
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class SmartSleepSignalCollectorModeTest {
  private class Fixture(
    hasLinearSensor: Boolean = true,
    hasGravitySensor: Boolean = true,
    hasStepDetector: Boolean = true,
    hasActivityPermission: Boolean = true,
    throwOnRegisterReceiver: Boolean = false,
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
    val stepCounterSensor: Sensor = mockk(relaxed = true) { every { type } returns Sensor.TYPE_STEP_COUNTER }

    val sensorListenerSlot = slot<SensorEventListener>()
    val proximityListenerSlot = slot<SensorEventListener>()
    val stationaryTriggerSlot = slot<TriggerEventListener>()
    val motionTriggerSlot = slot<TriggerEventListener>()
    val sigMotionTriggerSlot = slot<TriggerEventListener>()

    var nowMs = 10_000L
    var receiverRegisterCount = 0

    val collector: SmartSleepSignalCollector

    init {
      every { context.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { travelProvider.hasActivityRecognitionPermission() } returns hasActivityPermission

      every { sensorManager.getDefaultSensor(any()) } returns null
      if (hasLinearSensor) {
        every { sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) } returns linearSensor
      }
      if (hasGravitySensor) {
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
      if (hasStepDetector) {
        every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } returns stepDetectorSensor
      }
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) } returns stepCounterSensor

      every { sensorManager.registerListener(any<SensorEventListener>(), any<Sensor>(), any<Int>(), any<Int>()) } returns true
      every { sensorManager.registerListener(any<SensorEventListener>(), any<Sensor>(), any<Int>()) } returns true
      val expectedPrimary = if (hasLinearSensor && hasGravitySensor) linearSensor else accelSensor
      every {
        sensorManager.registerListener(capture(sensorListenerSlot), eq(expectedPrimary), any<Int>(), any<Int>())
      } returns true
      every {
        sensorManager.registerListener(capture(proximityListenerSlot), eq(proximitySensor), any<Int>())
      } returns true
      every { sensorManager.requestTriggerSensor(capture(stationaryTriggerSlot), eq(stationarySensor)) } returns true
      every { sensorManager.requestTriggerSensor(capture(motionTriggerSlot), eq(motionSensor)) } returns true
      every { sensorManager.requestTriggerSensor(capture(sigMotionTriggerSlot), eq(sigMotionSensor)) } returns true

      collector =
        SmartSleepSignalCollector(context, travelProvider).apply {
          elapsedRealtimeProvider = { nowMs }
          // Default lambda uses IntentFilter + ContextCompat.registerReceiver(RECEIVER_NOT_EXPORTED),
          // which cannot execute in pure JVM tests without Robolectric.
          registerSystemReceiver = { _, _ ->
            receiverRegisterCount++
            if (throwOnRegisterReceiver) throw SecurityException("denied")
          }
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
    val f = Fixture()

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
      f.stepCounterSensor,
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
  fun `accel only falls back to accelerometer when gravity sensor is missing and filters gravity`() {
    val f = Fixture(hasLinearSensor = true, hasGravitySensor = false)
    val mags = mutableListOf<Float>()
    f.collector.addListener(
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          mags.add(linearAccelMag)
        }
      },
    )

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

    // Two gravity-biased samples 50 ms apart verify the high-pass filter strips static 9.81 m/s^2.
    f.sensorListenerSlot.captured.onSensorChanged(
      f.fakeSensorEvent(f.accelSensor, floatArrayOf(0f, 0f, 9.81f), timestampNs = f.nowMs * 1_000_000L),
    )
    f.nowMs += 50L
    f.sensorListenerSlot.captured.onSensorChanged(
      f.fakeSensorEvent(f.accelSensor, floatArrayOf(6.0f, 0f, 9.81f), timestampNs = f.nowMs * 1_000_000L),
    )
    assertEquals(2, mags.size)
    assertTrue(mags[0] < 0.5f)
    assertTrue(mags[1] > 4.0f)

    f.collector.stop("ambient_wake")
    assertFalse(f.collector.isRunning)
  }

  @Test
  fun `linear registration returning false falls back to accelerometer`() {
    val f = Fixture(hasLinearSensor = true, hasGravitySensor = true)
    every {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    } returns false

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)

    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.accelSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    f.collector.stop("ambient_wake")
  }

  @Test
  fun `upgrading from accel only to full registers aux with exact rates without bouncing primary accel`() {
    val f = Fixture(hasStepDetector = false)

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
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.gyroSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.gravitySensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    verify(exactly = 1) {
      f.sensorManager.registerListener(
        any<SensorEventListener>(),
        eq(f.stepCounterSensor),
        SensorManager.SENSOR_DELAY_NORMAL,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.stationarySensor)) }
    assertEquals(1, f.receiverRegisterCount)

    f.collector.stop("smart_sleep_timer")
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured, eq(f.stepCounterSensor)) }
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.proximityListenerSlot.captured) }
    f.collector.stop("ambient_wake")
  }

  @Test
  fun `downgrading from full to accel only drops aux sensors, resets gravityZ and high rate, suppresses stale triggers, and keeps IMU`() {
    val f = Fixture()
    val samples = mutableListOf<Triple<Long, ImuSample20Hz, Float>>()
    val discreteEvents = mutableListOf<SmartSleepEventType>()
    f.collector.addListener(
      object : SmartSleepSignalCollector.SignalListener {
        override fun onRawImuSample(
          elapsedMs: Long,
          sample: ImuSample20Hz,
          linearAccelMag: Float,
        ) {
          samples.add(Triple(elapsedMs, sample, linearAccelMag))
        }

        override fun onDiscreteSignal(
          type: SmartSleepEventType,
          valueFloat: Float,
        ) {
          discreteEvents.add(type)
        }
      },
    )

    f.collector.start("ambient_wake", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    f.collector.start("smart_sleep_timer", SmartSleepSignalCollector.CollectionMode.FULL)
    f.sensorListenerSlot.captured.onSensorChanged(
      f.fakeSensorEvent(f.gravitySensor, floatArrayOf(0f, 0f, -9.81f), timestampNs = f.nowMs * 1_000_000L),
    )
    f.collector.setHighRateShakeMode(true)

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
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.proximityListenerSlot.captured) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.stationarySensor)) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.motionSensor)) }
    verify(exactly = 1) { f.sensorManager.cancelTriggerSensor(any(), eq(f.sigMotionSensor)) }
    verify(exactly = 1) { f.context.unregisterReceiver(any<BroadcastReceiver>()) }

    // High-rate shake mode resets back to batched 20 Hz on downgrade.
    verify(exactly = 2) {
      f.sensorManager.registerListener(
        f.sensorListenerSlot.captured,
        eq(f.linearSensor),
        SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
        SmartSleepSignalCollector.BATCH_LATENCY_US,
      )
    }

    // Stale trigger callbacks after downgrade must neither emit discrete signals nor re-arm triggers.
    f.stationaryTriggerSlot.captured.onTrigger(mockk<TriggerEvent>(relaxed = true))
    f.motionTriggerSlot.captured.onTrigger(mockk<TriggerEvent>(relaxed = true))
    f.sigMotionTriggerSlot.captured.onTrigger(mockk<TriggerEvent>(relaxed = true))
    assertTrue(discreteEvents.isEmpty())
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.motionSensor)) }
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.stationarySensor)) }
    verify(exactly = 1) { f.sensorManager.requestTriggerSensor(any(), eq(f.sigMotionSensor)) }

    // Stale gravityZ from FULL mode is cleared on downgrade.
    val collected =
      f.collector.collectSignals(
        elapsedRealtimeMs = f.nowMs,
        resolved = SleepTimerSettings.Default.resolve(),
        nowZoned = ZonedDateTime.of(2026, 12, 31, 23, 0, 0, 0, ZoneOffset.UTC),
      )
    assertEquals(0f, collected.gravityZ, 0.001f)
    assertFalse(collected.snapshot.isFaceDown)

    // Primary accelerometer still delivers exact IMU samples for ambient-tail wake.
    f.nowMs += 50L
    f.sensorListenerSlot.captured.onSensorChanged(
      f.fakeSensorEvent(f.linearSensor, floatArrayOf(6.0f, 0f, 0f), timestampNs = f.nowMs * 1_000_000L),
    )
    assertEquals(1, samples.size)
    val (elapsed, sample, mag) = samples.single()
    assertEquals(f.nowMs, elapsed)
    assertEquals(6000.toShort(), sample.axMmS2)
    assertEquals(50, sample.dtMs)
    assertEquals(6.0f, mag, 0.001f)

    f.collector.stop("ambient_wake")
    assertFalse(f.collector.isRunning)
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured) }
  }

  @Test
  fun `direct full start, same-client downgrade, unknown stop, and failed receiver registration behave cleanly`() {
    val f = Fixture(throwOnRegisterReceiver = true)

    // Unknown stop while idle is a safe no-op.
    f.collector.stop("missing")
    assertFalse(f.collector.isRunning)

    // Direct FULL start when receiver registration throws keeps receiverRegistered=false.
    f.collector.start("client-x", SmartSleepSignalCollector.CollectionMode.FULL)
    assertTrue(f.collector.isRunning)
    assertEquals(1, f.receiverRegisterCount)

    // Unknown stop while active leaves FULL intact.
    f.collector.stop("missing")
    verify(exactly = 0) { f.sensorManager.unregisterListener(any<SensorEventListener>(), eq(f.gyroSensor)) }

    // Same-client downgrade drops aux sensors without calling unregisterReceiver for failed registration.
    f.collector.start("client-x", SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY)
    assertTrue(f.collector.isRunning)
    verify(exactly = 1) { f.sensorManager.unregisterListener(f.sensorListenerSlot.captured, eq(f.gyroSensor)) }
    verify(exactly = 0) { f.context.unregisterReceiver(any<BroadcastReceiver>()) }

    f.collector.stop("client-x")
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
