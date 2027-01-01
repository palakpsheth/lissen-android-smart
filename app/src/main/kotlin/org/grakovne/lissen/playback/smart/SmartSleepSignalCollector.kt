package org.grakovne.lissen.playback.smart

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.ResolvedSmartSleepThresholds
import org.grakovne.lissen.domain.SmartSleepEventType
import timber.log.Timber
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Null-safe 13-signal sensor & OS context collector for Smart Sleep Timer and local telemetry.
 * Uses named client leases so sensors register once while active and unregister 100% inside
 * `try/finally` when the last client stops (`0.0%` overnight idle drain).
 */
@Singleton
class SmartSleepSignalCollector
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val travelContextProvider: TravelContextProvider,
  ) {
    /**
     * Sensor lease mode:
     * - [FULL]: Registers all motion, environmental, trigger, step, and broadcast-receiver listeners.
     * - [ACCEL_ONLY]: Registers only the primary linear-acceleration (or accelerometer high-pass
     *   fallback) stream for shake wake while skipping all auxiliary sensors, triggers, steps, and
     *   the broadcast receiver. Note: on devices where `TYPE_LINEAR_ACCELERATION` is HAL-fused from
     *   gyro+accel, the HAL may still keep internal fusion active to avoid mid-stream sensor swaps.
     */
    enum class CollectionMode {
      FULL,
      ACCEL_ONLY,
    }

    data class CollectedSignals(
      val snapshot: SmartSleepSignalSnapshot,
      val linearAccelRms1s: Float,
      val gyroRms1sRadS: Float?,
      val gravityZ: Float,
      val batteryPercent: Int,
      val batteryTempDeciC: Int,
      val deviceLocked: Boolean,
      val secondsSinceUnlock: Int,
      val minutesToNextAlarm: Int?,
      val stepCountDelta: Int,
      val isPowerSaveMode: Boolean,
    )

    interface SignalListener {
      fun onRawImuSample(
        elapsedMs: Long,
        sample: ImuSample20Hz,
        linearAccelMag: Float,
      ) = Unit

      fun onDiscreteSignal(
        type: SmartSleepEventType,
        valueFloat: Float = 0f,
      ) = Unit
    }

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime

    @VisibleForTesting
    internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

    @VisibleForTesting
    internal var isAppInForegroundProvider: () -> Boolean = {
      runCatching {
        ProcessLifecycleOwner
          .get()
          .lifecycle.currentState
          .isAtLeast(Lifecycle.State.STARTED)
      }.getOrDefault(false)
    }

    @VisibleForTesting
    internal var registerSystemReceiver: (Context, BroadcastReceiver) -> Unit = { ctx, receiver ->
      val filter =
        IntentFilter().apply {
          addAction(Intent.ACTION_SCREEN_ON)
          addAction(Intent.ACTION_USER_PRESENT)
          addAction(Intent.ACTION_POWER_DISCONNECTED)
          addAction(ACTION_VOLUME_CHANGED)
        }
      ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    // Lock ordering: always acquire hardwareLock before stateLock (never stateLock -> hardwareLock).
    private val hardwareLock = Any()
    private val stateLock = Any()
    private val activeClients = LinkedHashMap<String, CollectionMode>()
    private val listeners = CopyOnWriteArraySet<SignalListener>()

    @Volatile
    var isRunning: Boolean = false
      private set

    private var accelDesired = false

    @Volatile
    private var auxRegistered = false
    private var hwAccelRegistered = false
    private var hwAuxRegistered = false
    private val registeredAuxSensors = ArrayList<Sensor>()
    private val registeredTriggers = ArrayList<Pair<Sensor, TriggerEventListener>>()
    private var registeredPrimarySensor: Sensor? = null
    private var receiverRegistered = false
    private var highRateShakeMode = false
    private var useGravityHighPassFallback = true

    private val gravityFilter = HighPassGravityFilter()

    // Bounded rolling IMU windows (protected by stateLock)
    private val accel1s = TimedFloatRing(MAX_ACCEL_1S_SAMPLES)
    private val accel3s = TimedFloatRing(MAX_ACCEL_3S_SAMPLES)
    private val accelP9560s = TimedFloatRing(MAX_ACCEL_60S_SAMPLES)
    private val gyro1s = TimedFloatRing(MAX_ACCEL_1S_SAMPLES)
    private val gyro3s = TimedFloatRing(MAX_ACCEL_3S_SAMPLES)
    private val stepTimestampsMs = ArrayDeque<Long>()

    private var latestGravityZ: Float = 0f
    private var latestGyroX: Float = 0f
    private var latestGyroY: Float = 0f
    private var latestGyroZ: Float = 0f
    private var hasGyroReadings = false
    private var latestLux: Float? = null
    private var latestPressureHpa: Float? = null
    private var proximityNear: Boolean? = null
    private var hardwareStationary = false
    private var lastImuSampleElapsedMs: Long = Long.MIN_VALUE
    private var lastUnlockElapsedMs: Long = Long.MIN_VALUE
    private var totalStepsObserved: Long = 0L
    private val consumerStepCursors = HashMap<String, Long>()
    private var lastStepCounterTotal: Float = Float.NaN
    private var lastReportedMusicVolume: Int = -1

    private val sensorManager: SensorManager?
      get() = runCatching { context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }.getOrNull()

    private val sensorEventListener =
      object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
          val sampleElapsedMs =
            if (event.timestamp > 0L) {
              event.timestamp / NANOS_PER_MILLISECOND
            } else {
              runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)
            }
          handleSensorEvent(event, sampleElapsedMs)
        }

        override fun onAccuracyChanged(
          sensor: Sensor?,
          accuracy: Int,
        ) = Unit
      }

    private val proximityEventListener =
      object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
          val maxRange = event.sensor?.maximumRange ?: PROXIMITY_NEAR_FALLBACK_CM
          val reading = event.values.firstOrNull() ?: return
          synchronized(stateLock) {
            if (!auxRegistered) return
            proximityNear = reading < minOf(maxRange, PROXIMITY_NEAR_FALLBACK_CM)
          }
          // One-shot proximity read: unregister immediately to save battery.
          try {
            sensorManager?.unregisterListener(this)
          } catch (_: Exception) {
          }
        }

        override fun onAccuracyChanged(
          sensor: Sensor?,
          accuracy: Int,
        ) = Unit
      }

    private val stationaryTriggerListener: TriggerEventListener =
      object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
          synchronized(stateLock) {
            if (!auxRegistered) return
            hardwareStationary = true
          }
          notifyDiscrete(SmartSleepEventType.HARDWARE_STATIONARY)
          synchronized(hardwareLock) {
            if (synchronized(stateLock) { auxRegistered }) {
              requestTriggerSensorSafe(Sensor.TYPE_MOTION_DETECT, motionTriggerListener)
            }
          }
        }
      }

    private val motionTriggerListener: TriggerEventListener =
      object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
          synchronized(stateLock) {
            if (!auxRegistered) return
            hardwareStationary = false
          }
          notifyDiscrete(SmartSleepEventType.HARDWARE_MOTION)
          synchronized(hardwareLock) {
            if (synchronized(stateLock) { auxRegistered }) {
              requestTriggerSensorSafe(Sensor.TYPE_STATIONARY_DETECT, stationaryTriggerListener)
            }
          }
        }
      }

    private val significantMotionTriggerListener: TriggerEventListener =
      object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
          synchronized(stateLock) {
            if (!auxRegistered) return
            hardwareStationary = false
          }
          notifyDiscrete(SmartSleepEventType.HARDWARE_MOTION)
          synchronized(hardwareLock) {
            if (synchronized(stateLock) { auxRegistered }) {
              requestTriggerSensorSafe(Sensor.TYPE_SIGNIFICANT_MOTION, this)
            }
          }
        }
      }

    private val systemReceiver =
      object : BroadcastReceiver() {
        override fun onReceive(
          context: Context?,
          intent: Intent?,
        ) {
          if (!synchronized(stateLock) { auxRegistered }) return
          val action = intent?.action ?: return
          val nowMs = runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)
          when (action) {
            Intent.ACTION_SCREEN_ON -> {
              notifyDiscrete(SmartSleepEventType.SCREEN_WAKE_RESCUE)
            }

            Intent.ACTION_USER_PRESENT -> {
              synchronized(stateLock) {
                lastUnlockElapsedMs = nowMs
              }
              notifyDiscrete(SmartSleepEventType.SCREEN_WAKE_RESCUE)
            }

            Intent.ACTION_POWER_DISCONNECTED -> {
              notifyDiscrete(SmartSleepEventType.HARDWARE_MOTION)
            }

            ACTION_VOLUME_CHANGED -> {
              val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, AudioManager.STREAM_MUSIC)
              if (streamType == AudioManager.STREAM_MUSIC) {
                val newVol = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
                val changed =
                  synchronized(stateLock) {
                    val didChange = newVol < 0 || lastReportedMusicVolume < 0 || newVol != lastReportedMusicVolume
                    if (newVol >= 0) lastReportedMusicVolume = newVol
                    didChange
                  }
                if (changed) {
                  notifyDiscrete(SmartSleepEventType.VOLUME_RESCUE)
                }
              }
            }
          }
        }
      }

    fun addListener(listener: SignalListener) {
      listeners.add(listener)
    }

    fun removeListener(listener: SignalListener) {
      listeners.remove(listener)
    }

    fun start(
      clientId: String,
      mode: CollectionMode = CollectionMode.FULL,
    ) {
      val wantsAuxNow: Boolean
      synchronized(stateLock) {
        if (!isRunning) {
          isRunning = true
          resetTransientStateLocked()
        }
        val previousMode = activeClients.put(clientId, mode)
        if (previousMode == null || (previousMode == CollectionMode.ACCEL_ONLY && mode == CollectionMode.FULL)) {
          consumerStepCursors[clientId] = totalStepsObserved
        }
        accelDesired = true
        wantsAuxNow = activeClients.values.any { it == CollectionMode.FULL }
        auxRegistered = wantsAuxNow
      }

      if (wantsAuxNow) {
        val isInteractive = readPowerInteractive()
        val nowMs = runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)
        synchronized(stateLock) {
          if (auxRegistered && isInteractive && lastUnlockElapsedMs == Long.MIN_VALUE) {
            lastUnlockElapsedMs = nowMs
          }
        }
      }

      reconcileHardware()
    }

    fun stop(clientId: String) {
      synchronized(stateLock) {
        activeClients.remove(clientId)
        consumerStepCursors.remove(clientId)
        if (activeClients.isEmpty()) {
          isRunning = false
          accelDesired = false
          auxRegistered = false
        } else {
          auxRegistered = activeClients.values.any { it == CollectionMode.FULL }
        }
      }

      reconcileHardware()
    }

    private fun reconcileHardware() {
      synchronized(hardwareLock) {
        val wantAccel: Boolean
        val wantAux: Boolean
        synchronized(stateLock) {
          wantAccel = accelDesired
          wantAux = auxRegistered
        }

        if (!wantAccel) {
          if (hwAccelRegistered || hwAuxRegistered || receiverRegistered || registeredAuxSensors.isNotEmpty() ||
            registeredTriggers.isNotEmpty()
          ) {
            unregisterAllHardwareLocked()
          }
          return
        }

        if (!hwAccelRegistered) {
          registerAccelHardwareLocked()
        }
        if (wantAux && !hwAuxRegistered) {
          registerAuxHardwareLocked()
        } else if (!wantAux && hwAuxRegistered) {
          unregisterAuxHardwareLocked()
        }
      }
    }

    fun setHighRateShakeMode(enabled: Boolean) {
      synchronized(hardwareLock) {
        val primarySensor: Sensor?
        synchronized(stateLock) {
          if (!isRunning || !hwAccelRegistered || highRateShakeMode == enabled) {
            return
          }
          highRateShakeMode = enabled
          primarySensor = registeredPrimarySensor
        }

        val manager = sensorManager ?: return
        val sensor =
          primarySensor
            ?: run {
              val useFallback = synchronized(stateLock) { useGravityHighPassFallback }
              val type = if (useFallback) Sensor.TYPE_ACCELEROMETER else Sensor.TYPE_LINEAR_ACCELERATION
              runCatching { manager.getDefaultSensor(type) }.getOrNull()
            }
            ?: return
        val latencyUs = if (enabled) 0 else BATCH_LATENCY_US

        try {
          manager.unregisterListener(sensorEventListener, sensor)
          manager.registerListener(sensorEventListener, sensor, SAMPLING_PERIOD_20HZ_US, latencyUs)
        } catch (_: Exception) {
        }
      }
    }

    fun collectSignals(
      elapsedRealtimeMs: Long,
      resolved: ResolvedSmartSleepThresholds,
      nowZoned: ZonedDateTime,
      consumerId: String = DEFAULT_CONSUMER_ID,
    ): CollectedSignals {
      val screenInteractive = readPowerInteractive()
      val isPowerSaveMode = readPowerSaveMode()
      val deviceLocked = readDeviceLocked()
      val isDndActive = readDndActive()
      val (chargingType, batteryPercent, batteryTempDeciC) = readBatteryInfo()
      val (audioRoute, volumeFraction) = readAudioInfo()
      val screenBrightness = readNormalizedScreenBrightness()
      val networkTransport = readNetworkTransport()
      val airplaneMode = travelContextProvider.isAirplaneModeOn()
      val inCarMode = travelContextProvider.isInCarMode()
      val hasLocationPermission = travelContextProvider.hasLocationPermission()
      val speedKmh =
        if (hasLocationPermission && isAppInForegroundProvider()) {
          try {
            travelContextProvider.readPassiveSpeedKmh()
          } catch (_: SecurityException) {
            null
          }
        } else {
          null
        }

      val minutesToNextAlarm = readMinutesToNextAlarm(nowZoned.toInstant().toEpochMilli())
      val hoursUntilNextWakeAlarm =
        minutesToNextAlarm
          ?.let { it / 60f }
          ?.takeIf {
            it >= SmartSleepScoreEngine.ALARM_PROXIMITY_MIN_HOURS &&
              it <= resolved.alarmProximityMaxHours.toFloat()
          }

      val localMinuteOfDay = nowZoned.hour * 60 + nowZoned.minute

      val linearAccelRms1s: Float
      val linearAccelRms3s: Float
      val linearAccelP9560s: Float
      val linearAccelPeak: Float
      val gyroRms1s: Float?
      val gyroRms3s: Float?
      val gravityZ: Float
      val lux: Float?
      val pressureHpa: Float?
      val isFaceDown: Boolean
      val secondsSinceUnlock: Int
      val stepsIn10s: Int
      val stepDelta: Int
      val stationary: Boolean

      synchronized(stateLock) {
        if (screenInteractive && !deviceLocked) {
          lastUnlockElapsedMs = elapsedRealtimeMs
        }
        linearAccelRms1s = accel1s.rms(elapsedRealtimeMs, WINDOW_1S_MS)
        linearAccelRms3s = accel3s.rms(elapsedRealtimeMs, WINDOW_3S_MS)
        linearAccelP9560s = accelP9560s.percentile95(elapsedRealtimeMs, WINDOW_60S_MS)
        linearAccelPeak = accel1s.max(elapsedRealtimeMs, WINDOW_1S_MS)
        gyroRms1s = if (hasGyroReadings) gyro1s.rms(elapsedRealtimeMs, WINDOW_1S_MS) else null
        gyroRms3s = if (hasGyroReadings) gyro3s.rms(elapsedRealtimeMs, WINDOW_3S_MS) else null
        gravityZ = latestGravityZ
        lux = latestLux
        pressureHpa = latestPressureHpa
        isFaceDown = (gravityZ <= FACE_DOWN_GRAVITY_Z) || (proximityNear == true && gravityZ <= FACE_DOWN_PROX_GRAVITY_Z)
        secondsSinceUnlock =
          if (lastUnlockElapsedMs == Long.MIN_VALUE || elapsedRealtimeMs <= lastUnlockElapsedMs) {
            0
          } else {
            ((elapsedRealtimeMs - lastUnlockElapsedMs) / 1000L).toInt().coerceAtLeast(0)
          }

        while (stepTimestampsMs.isNotEmpty() && elapsedRealtimeMs - stepTimestampsMs.first() > STEP_WINDOW_MS) {
          stepTimestampsMs.removeFirst()
        }
        stepsIn10s = stepTimestampsMs.size
        val previousCursor = consumerStepCursors[consumerId]
        stepDelta =
          if (previousCursor == null) {
            totalStepsObserved.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
          } else {
            (totalStepsObserved - previousCursor).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
          }
        consumerStepCursors[consumerId] = totalStepsObserved
        stationary = hardwareStationary
      }

      val tossThreshold = resolved.mattressTossThresholdMs2
      val mattressTossSustained =
        !screenInteractive &&
          linearAccelRms3s <= resolved.handheldTremorRmsMs2 &&
          linearAccelPeak >= tossThreshold &&
          linearAccelRms1s >= tossThreshold * TOSS_RMS_FLOOR_FACTOR

      val snapshot =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = elapsedRealtimeMs,
          localMinuteOfDay = localMinuteOfDay,
          screenInteractive = screenInteractive,
          linearAccelRms3s = linearAccelRms3s,
          linearAccelP9560s = linearAccelP9560s,
          linearAccelPeak = linearAccelPeak,
          mattressTossSustained = mattressTossSustained,
          gyroRms3sRadS = gyroRms3s,
          lux = lux,
          chargingType = chargingType,
          isDndActive = isDndActive,
          hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
          minutesToNextAlarm = minutesToNextAlarm,
          isFaceDown = isFaceDown,
          gravityZ = gravityZ,
          volumeFraction = volumeFraction,
          screenBrightness = screenBrightness,
          minutesSinceLastUnlock = secondsSinceUnlock / 60f,
          networkTransport = networkTransport,
          airplaneMode = airplaneMode,
          pressureHpa = pressureHpa,
          inCarMode = inCarMode,
          hasLocationPermission = hasLocationPermission,
          speedKmh = speedKmh,
          audioRoute = audioRoute,
          stepsInLast10s = stepsIn10s,
          hardwareStationary = stationary,
        )

      return CollectedSignals(
        snapshot = snapshot,
        linearAccelRms1s = linearAccelRms1s,
        gyroRms1sRadS = gyroRms1s,
        gravityZ = gravityZ,
        batteryPercent = batteryPercent,
        batteryTempDeciC = batteryTempDeciC,
        deviceLocked = deviceLocked,
        secondsSinceUnlock = secondsSinceUnlock,
        minutesToNextAlarm = minutesToNextAlarm,
        stepCountDelta = stepDelta,
        isPowerSaveMode = isPowerSaveMode,
      )
    }

    private fun registerAccelHardwareLocked() {
      val manager = sensorManager ?: return
      val linearSensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) }.getOrNull()
      val gravitySensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_GRAVITY) }.getOrNull()
      val accelSensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) }.getOrNull()

      // Keep the primary accel choice identical across ACCEL_ONLY <-> FULL so mode transitions never swap sensors.
      var useFallback = linearSensor == null || gravitySensor == null
      val latencyUs = synchronized(stateLock) { if (highRateShakeMode) 0 else BATCH_LATENCY_US }

      var primarySensor: Sensor? = if (useFallback) accelSensor else linearSensor
      var registered = registerSensorSafe(manager, primarySensor, SAMPLING_PERIOD_20HZ_US, latencyUs)
      if (!registered && !useFallback && accelSensor != null) {
        useFallback = true
        primarySensor = accelSensor
        registered = registerSensorSafe(manager, accelSensor, SAMPLING_PERIOD_20HZ_US, latencyUs)
      }

      synchronized(stateLock) {
        useGravityHighPassFallback = useFallback
        registeredPrimarySensor = if (registered) primarySensor else null
        hwAccelRegistered = registered
      }
    }

    private fun registerAuxHardwareLocked() {
      hwAuxRegistered = true
      val manager = sensorManager
      if (manager != null) {
        registerAuxSensorLocked(manager, Sensor.TYPE_GRAVITY, SAMPLING_PERIOD_20HZ_US, BATCH_LATENCY_US)
        registerAuxSensorLocked(manager, Sensor.TYPE_GYROSCOPE, SAMPLING_PERIOD_20HZ_US, BATCH_LATENCY_US)
        registerAuxSensorLocked(manager, Sensor.TYPE_ROTATION_VECTOR, SAMPLING_PERIOD_20HZ_US, BATCH_LATENCY_US)
        registerAuxSensorLocked(manager, Sensor.TYPE_LIGHT, SensorManager.SENSOR_DELAY_NORMAL, 0)
        registerAuxSensorLocked(manager, Sensor.TYPE_PRESSURE, SensorManager.SENSOR_DELAY_NORMAL, 0)

        // One-shot proximity probe
        try {
          runCatching { manager.getDefaultSensor(Sensor.TYPE_PROXIMITY) }.getOrNull()?.let { prox ->
            manager.registerListener(proximityEventListener, prox, SensorManager.SENSOR_DELAY_NORMAL)
          }
        } catch (_: Exception) {
        }

        // Hardware stationary/motion triggers (null-safe)
        requestTriggerSensorSafe(Sensor.TYPE_STATIONARY_DETECT, stationaryTriggerListener)
        requestTriggerSensorSafe(Sensor.TYPE_MOTION_DETECT, motionTriggerListener)
        requestTriggerSensorSafe(Sensor.TYPE_SIGNIFICANT_MOTION, significantMotionTriggerListener)

        // Step sensors strictly gated behind ACTIVITY_RECOGNITION runtime permission + SecurityException catch
        if (travelContextProvider.hasActivityRecognitionPermission()) {
          try {
            val stepDetector = runCatching { manager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) }.getOrNull()
            if (stepDetector != null) {
              if (registerSensorSafe(manager, stepDetector, SensorManager.SENSOR_DELAY_NORMAL, BATCH_LATENCY_US)) {
                registeredAuxSensors.add(stepDetector)
              }
            } else {
              runCatching { manager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) }.getOrNull()?.let { stepCounter ->
                if (registerSensorSafe(manager, stepCounter, SensorManager.SENSOR_DELAY_NORMAL, BATCH_LATENCY_US)) {
                  registeredAuxSensors.add(stepCounter)
                }
              }
            }
          } catch (e: SecurityException) {
            Timber.w(e, "Step sensor registration denied despite permission check")
          } catch (e: Exception) {
            Timber.w(e, "Unable to register step sensor")
          }
        }
      }

      try {
        registerSystemReceiver(context, systemReceiver)
        synchronized(stateLock) { receiverRegistered = true }
      } catch (e: Exception) {
        synchronized(stateLock) { receiverRegistered = false }
        Timber.w(e, "Unable to register SmartSleepSignalCollector system receiver")
      }
    }

    private fun registerAuxSensorLocked(
      manager: SensorManager,
      sensorType: Int,
      periodUs: Int,
      latencyUs: Int,
    ) {
      val sensor = runCatching { manager.getDefaultSensor(sensorType) }.getOrNull() ?: return
      if (registerSensorSafe(manager, sensor, periodUs, latencyUs)) {
        registeredAuxSensors.add(sensor)
      }
    }

    private fun unregisterAuxHardwareLocked() {
      val manager = sensorManager
      try {
        registeredAuxSensors.forEach { sensor ->
          try {
            manager?.unregisterListener(sensorEventListener, sensor)
          } catch (_: Exception) {
          }
        }
        registeredAuxSensors.clear()
      } finally {
        try {
          val restoreBatchOnPrimary: Sensor?
          synchronized(stateLock) {
            if (highRateShakeMode) {
              highRateShakeMode = false
              restoreBatchOnPrimary = registeredPrimarySensor
            } else {
              restoreBatchOnPrimary = null
            }
          }
          if (restoreBatchOnPrimary != null && manager != null) {
            try {
              manager.unregisterListener(sensorEventListener, restoreBatchOnPrimary)
              manager.registerListener(sensorEventListener, restoreBatchOnPrimary, SAMPLING_PERIOD_20HZ_US, BATCH_LATENCY_US)
            } catch (_: Exception) {
            }
          }
        } finally {
          try {
            unregisterProximityTriggersAndReceiverLocked(manager)
          } finally {
            synchronized(stateLock) {
              hwAuxRegistered = false
              resetAuxStateLocked()
            }
          }
        }
      }
    }

    private fun unregisterAllHardwareLocked() {
      val manager = sensorManager
      try {
        try {
          manager?.unregisterListener(sensorEventListener)
        } catch (_: Exception) {
        }
        registeredAuxSensors.clear()
      } finally {
        try {
          unregisterProximityTriggersAndReceiverLocked(manager)
        } finally {
          synchronized(stateLock) {
            hwAccelRegistered = false
            hwAuxRegistered = false
            registeredPrimarySensor = null
            highRateShakeMode = false
            resetTransientStateLocked()
          }
        }
      }
    }

    private fun unregisterProximityTriggersAndReceiverLocked(manager: SensorManager?) {
      try {
        try {
          manager?.unregisterListener(proximityEventListener)
        } catch (_: Exception) {
        }
      } finally {
        try {
          registeredTriggers.forEach { (sensor, listener) ->
            try {
              manager?.cancelTriggerSensor(listener, sensor)
            } catch (_: Exception) {
            }
          }
          registeredTriggers.clear()
        } finally {
          val wasRegistered =
            synchronized(stateLock) {
              val current = receiverRegistered
              receiverRegistered = false
              current
            }
          if (wasRegistered) {
            try {
              context.unregisterReceiver(systemReceiver)
            } catch (_: Exception) {
            }
          }
        }
      }
    }

    private fun handleSensorEvent(
      event: SensorEvent,
      nowMs: Long,
    ) {
      val type = event.sensor?.type ?: return
      val values = event.values
      when (type) {
        Sensor.TYPE_ACCELEROMETER -> {
          if (values.size < 3) return
          var sampleToEmit: ImuSample20Hz? = null
          var magToEmit = 0f
          synchronized(stateLock) {
            if (useGravityHighPassFallback) {
              val linear = gravityFilter.filter(values[0], values[1], values[2])
              latestGravityZ = gravityFilter.gravityZ
              val mag = linear.magnitude
              recordAccelSampleLocked(nowMs, linear.x, linear.y, linear.z, mag).also { (sample, m) ->
                sampleToEmit = sample
                magToEmit = m
              }
            }
          }
          sampleToEmit?.let { emitRawImu(nowMs, it, magToEmit) }
        }

        Sensor.TYPE_LINEAR_ACCELERATION -> {
          if (values.size < 3) return
          var sampleToEmit: ImuSample20Hz? = null
          var magToEmit = 0f
          synchronized(stateLock) {
            if (!useGravityHighPassFallback) {
              val ax = values[0]
              val ay = values[1]
              val az = values[2]
              val mag = sqrt(ax * ax + ay * ay + az * az)
              recordAccelSampleLocked(nowMs, ax, ay, az, mag).also { (sample, m) ->
                sampleToEmit = sample
                magToEmit = m
              }
            }
          }
          sampleToEmit?.let { emitRawImu(nowMs, it, magToEmit) }
        }

        Sensor.TYPE_GRAVITY -> {
          if (values.size >= 3 && values[2].isFinite()) {
            synchronized(stateLock) {
              latestGravityZ = values[2]
            }
          }
        }

        Sensor.TYPE_GYROSCOPE -> {
          if (values.size < 3) return
          val wx = values[0]
          val wy = values[1]
          val wz = values[2]
          if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) return
          val mag = sqrt(wx * wx + wy * wy + wz * wz)
          synchronized(stateLock) {
            hasGyroReadings = true
            latestGyroX = wx
            latestGyroY = wy
            latestGyroZ = wz
            gyro1s.add(nowMs, mag)
            gyro3s.add(nowMs, mag)
          }
        }

        Sensor.TYPE_ROTATION_VECTOR -> {
          if (values.size >= 3) {
            val qx = values[0]
            val qy = values[1]
            if (qx.isFinite() && qy.isFinite()) {
              val zProj = 1f - 2f * (qx * qx + qy * qy)
              synchronized(stateLock) {
                if (latestGravityZ == 0f) {
                  latestGravityZ = zProj * GRAVITY_STANDARD_MS2
                }
              }
            }
          }
        }

        Sensor.TYPE_LIGHT -> {
          val lux = values.firstOrNull() ?: return
          if (lux.isFinite() && lux >= 0f) {
            synchronized(stateLock) { latestLux = lux }
          }
        }

        Sensor.TYPE_PRESSURE -> {
          val hpa = values.firstOrNull() ?: return
          if (hpa.isFinite() && hpa in MIN_VALID_PRESSURE_HPA..MAX_VALID_PRESSURE_HPA) {
            synchronized(stateLock) { latestPressureHpa = hpa }
          }
        }

        Sensor.TYPE_STEP_DETECTOR -> {
          synchronized(stateLock) {
            stepTimestampsMs.addLast(nowMs)
            totalStepsObserved += 1L
          }
          notifyDiscrete(SmartSleepEventType.STEP_AWAKE_RESET, 1f)
        }

        Sensor.TYPE_STEP_COUNTER -> {
          val total = values.firstOrNull() ?: return
          if (!total.isFinite() || total < 0f) return
          var added = 0
          synchronized(stateLock) {
            if (lastStepCounterTotal.isFinite() && total > lastStepCounterTotal) {
              added = (total - lastStepCounterTotal).roundToInt().coerceIn(0, MAX_STEP_DELTA_PER_EVENT)
              repeat(added) { stepTimestampsMs.addLast(nowMs) }
              totalStepsObserved += added.toLong()
            }
            lastStepCounterTotal = total
          }
          if (added > 0) {
            notifyDiscrete(SmartSleepEventType.STEP_AWAKE_RESET, added.toFloat())
          }
        }
      }
    }

    private fun recordAccelSampleLocked(
      nowMs: Long,
      ax: Float,
      ay: Float,
      az: Float,
      mag: Float,
    ): Pair<ImuSample20Hz, Float> {
      val safeMag = if (mag.isFinite()) mag.coerceAtLeast(0f) else 0f
      accel1s.add(nowMs, safeMag)
      accel3s.add(nowMs, safeMag)
      accelP9560s.add(nowMs, safeMag)

      val dtMs =
        if (lastImuSampleElapsedMs == Long.MIN_VALUE) {
          DEFAULT_IMU_DT_MS
        } else {
          (nowMs - lastImuSampleElapsedMs).toInt().coerceIn(1, MAX_IMU_DT_MS)
        }
      lastImuSampleElapsedMs = nowMs

      val flags =
        (if (highRateShakeMode) FLAG_HIGH_RATE_SHAKE else 0) or
          (if (hasGyroReadings) FLAG_HAS_GYRO else 0)

      val sample =
        ImuSample20Hz(
          dtMs = dtMs,
          axMmS2 = scaleToShort(ax),
          ayMmS2 = scaleToShort(ay),
          azMmS2 = scaleToShort(az),
          wxMradS = scaleToShort(latestGyroX),
          wyMradS = scaleToShort(latestGyroY),
          wzMradS = scaleToShort(latestGyroZ),
          gravZMmS2 = scaleToShort(latestGravityZ),
          flags = flags.toShort(),
        )
      return sample to safeMag
    }

    private fun emitRawImu(
      elapsedMs: Long,
      sample: ImuSample20Hz,
      linearAccelMag: Float,
    ) {
      listeners.forEach { listener ->
        try {
          listener.onRawImuSample(elapsedMs, sample, linearAccelMag)
        } catch (_: Exception) {
        }
      }
    }

    private fun notifyDiscrete(
      type: SmartSleepEventType,
      valueFloat: Float = 0f,
    ) {
      listeners.forEach { listener ->
        try {
          listener.onDiscreteSignal(type, valueFloat)
        } catch (_: Exception) {
        }
      }
    }

    private fun resetAuxStateLocked() {
      gyro1s.clear()
      gyro3s.clear()
      stepTimestampsMs.clear()
      if (!useGravityHighPassFallback) {
        latestGravityZ = 0f
      }
      latestGyroX = 0f
      latestGyroY = 0f
      latestGyroZ = 0f
      hasGyroReadings = false
      latestLux = null
      latestPressureHpa = null
      proximityNear = null
      hardwareStationary = false
      lastUnlockElapsedMs = Long.MIN_VALUE
      lastStepCounterTotal = Float.NaN
      lastReportedMusicVolume = -1
    }

    private fun resetTransientStateLocked() {
      gravityFilter.reset()
      accel1s.clear()
      accel3s.clear()
      accelP9560s.clear()
      latestGravityZ = 0f
      lastImuSampleElapsedMs = Long.MIN_VALUE
      totalStepsObserved = 0L
      consumerStepCursors.clear()
      resetAuxStateLocked()
    }

    private fun registerSensorSafe(
      manager: SensorManager,
      sensor: Sensor?,
      periodUs: Int,
      latencyUs: Int,
    ): Boolean {
      if (sensor == null) return false
      return try {
        if (latencyUs > 0) {
          manager.registerListener(sensorEventListener, sensor, periodUs, latencyUs)
        } else {
          manager.registerListener(sensorEventListener, sensor, periodUs)
        }
      } catch (_: Exception) {
        false
      }
    }

    private fun requestTriggerSensorSafe(
      sensorType: Int,
      listener: TriggerEventListener,
    ) {
      try {
        val manager = sensorManager ?: return
        val sensor = runCatching { manager.getDefaultSensor(sensorType) }.getOrNull() ?: return
        if (manager.requestTriggerSensor(listener, sensor)) {
          val entry = sensor to listener
          if (entry !in registeredTriggers) {
            registeredTriggers.add(entry)
          }
        }
      } catch (_: Exception) {
      }
    }

    private fun readPowerInteractive(): Boolean =
      runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: false
      }.getOrDefault(false)

    private fun readPowerSaveMode(): Boolean =
      runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode ?: false
      }.getOrDefault(false)

    private fun readDeviceLocked(): Boolean =
      runCatching {
        (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked ?: false
      }.getOrDefault(false)

    private fun readDndActive(): Boolean =
      runCatching {
        val filter =
          (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?.currentInterruptionFilter
            ?: NotificationManager.INTERRUPTION_FILTER_ALL
        filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
          filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
      }.getOrDefault(false)

    private fun readBatteryInfo(): Triple<ChargingType, Int, Int> =
      runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging =
          when {
            (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> ChargingType.AC
            (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> ChargingType.USB
            (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> ChargingType.WIRELESS
            sdkIntProvider() >= Build.VERSION_CODES.TIRAMISU && (plugged and BatteryManager.BATTERY_PLUGGED_DOCK) != 0 -> ChargingType.DOCK
            else -> ChargingType.NONE
          }
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent =
          if (level >= 0 && scale > 0) {
            ((level * 100f) / scale.toFloat()).roundToInt().coerceIn(0, 100)
          } else {
            DEFAULT_BATTERY_PERCENT
          }
        val tempDeciC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        Triple(charging, percent, tempDeciC)
      }.getOrDefault(Triple(ChargingType.NONE, DEFAULT_BATTERY_PERCENT, 0))

    private fun readAudioInfo(): Pair<AudioOutputRoute, Float> =
      runCatching {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val maxVol = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        val curVol = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val fraction =
          if (maxVol > 0) {
            (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
          } else {
            DEFAULT_VOLUME_FRACTION
          }
        val route =
          if (travelContextProvider.isInCarMode()) {
            AudioOutputRoute.CAR_AUDIO
          } else {
            val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            classifyAudioOutputRoute(devices)
          }
        route to fraction
      }.getOrDefault(AudioOutputRoute.UNKNOWN to DEFAULT_VOLUME_FRACTION)

    private fun classifyAudioOutputRoute(devices: Array<out AudioDeviceInfo>): AudioOutputRoute {
      var hasSpeaker = false
      for (device in devices) {
        when (device.type) {
          AudioDeviceInfo.TYPE_BUS -> {
            return AudioOutputRoute.CAR_AUDIO
          }

          AudioDeviceInfo.TYPE_BLE_HEADSET,
          AudioDeviceInfo.TYPE_BLE_SPEAKER,
          AudioDeviceInfo.TYPE_BLE_BROADCAST,
          -> {
            return AudioOutputRoute.BLUETOOTH_BLE
          }

          AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
          AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
          AudioDeviceInfo.TYPE_HEARING_AID,
          -> {
            return AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP
          }

          AudioDeviceInfo.TYPE_WIRED_HEADSET,
          AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
          AudioDeviceInfo.TYPE_LINE_ANALOG,
          AudioDeviceInfo.TYPE_LINE_DIGITAL,
          -> {
            return AudioOutputRoute.WIRED_HEADSET
          }

          AudioDeviceInfo.TYPE_USB_HEADSET,
          AudioDeviceInfo.TYPE_USB_DEVICE,
          AudioDeviceInfo.TYPE_USB_ACCESSORY,
          -> {
            return AudioOutputRoute.USB_AUDIO
          }

          AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
          AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
          -> {
            hasSpeaker = true
          }
        }
      }
      return if (hasSpeaker) AudioOutputRoute.BUILTIN_SPEAKER else AudioOutputRoute.UNKNOWN
    }

    private fun readNormalizedScreenBrightness(): Float? =
      runCatching {
        val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        val resId = context.resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
        val configuredMax = if (resId != 0) context.resources.getInteger(resId) else null
        normalizeScreenBrightness(raw, configuredMax)
      }.getOrNull()

    private fun readNetworkTransport(): NetworkTransport =
      runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching NetworkTransport.NONE
        val active = cm.activeNetwork ?: return@runCatching NetworkTransport.NONE
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching NetworkTransport.NONE
        when {
          caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransport.WIFI
          caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransport.CELLULAR
          else -> NetworkTransport.OTHER
        }
      }.getOrDefault(NetworkTransport.NONE)

    private fun readMinutesToNextAlarm(nowEpochMs: Long): Int? =
      runCatching {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return@runCatching null
        val triggerMs = alarmManager.nextAlarmClock?.triggerTime ?: return@runCatching null
        val deltaMinutes = ((triggerMs - nowEpochMs) / 60_000L).toInt()
        deltaMinutes.takeIf { it in 1..MAX_NEXT_ALARM_MINUTES }
      }.getOrNull()

    private class TimedFloatRing(
      private val capacity: Int,
    ) {
      private val times = LongArray(capacity)
      private val values = FloatArray(capacity)
      private var head = 0
      private var size = 0

      fun add(
        elapsedMs: Long,
        value: Float,
      ) {
        val idx = (head + size) % capacity
        times[idx] = elapsedMs
        values[idx] = value
        if (size < capacity) {
          size++
        } else {
          head = (head + 1) % capacity
        }
      }

      fun clear() {
        head = 0
        size = 0
      }

      fun rms(
        nowMs: Long,
        windowMs: Long,
      ): Float {
        if (size == 0) return 0f
        var sumSq = 0.0
        var count = 0
        for (i in 0 until size) {
          val idx = (head + i) % capacity
          if (nowMs - times[idx] <= windowMs) {
            val v = values[idx]
            sumSq += v * v
            count++
          }
        }
        return if (count == 0) 0f else sqrt(sumSq / count).toFloat()
      }

      fun max(
        nowMs: Long,
        windowMs: Long,
      ): Float {
        if (size == 0) return 0f
        var maxVal = 0f
        for (i in 0 until size) {
          val idx = (head + i) % capacity
          if (nowMs - times[idx] <= windowMs && values[idx] > maxVal) {
            maxVal = values[idx]
          }
        }
        return maxVal
      }

      fun percentile95(
        nowMs: Long,
        windowMs: Long,
      ): Float {
        if (size == 0) return 0f
        val recent = FloatArray(size)
        var count = 0
        for (i in 0 until size) {
          val idx = (head + i) % capacity
          if (nowMs - times[idx] <= windowMs) {
            recent[count++] = values[idx]
          }
        }
        if (count == 0) return 0f
        recent.sort(0, count)
        val p95Index = ((count - 1) * 0.95f).roundToInt().coerceIn(0, count - 1)
        return recent[p95Index]
      }
    }

    companion object {
      const val DEFAULT_CONSUMER_ID = "default"
      const val SAMPLING_PERIOD_20HZ_US = 50_000
      const val BATCH_LATENCY_US = 500_000
      const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
      const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
      const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

      private const val MAX_ACCEL_1S_SAMPLES = 32
      private const val MAX_ACCEL_3S_SAMPLES = 96
      private const val MAX_ACCEL_60S_SAMPLES = 1_280
      private const val WINDOW_1S_MS = 1_000L
      private const val WINDOW_3S_MS = 3_000L
      private const val WINDOW_60S_MS = 60_000L
      private const val STEP_WINDOW_MS = 10_000L
      private const val NANOS_PER_MILLISECOND = 1_000_000L
      private const val MAX_STEP_DELTA_PER_EVENT = 200
      private const val DEFAULT_IMU_DT_MS = 50
      private const val MAX_IMU_DT_MS = 5_000
      private const val FACE_DOWN_GRAVITY_Z = -7.5f
      private const val FACE_DOWN_PROX_GRAVITY_Z = -5.0f
      private const val GRAVITY_STANDARD_MS2 = 9.81f
      private const val PROXIMITY_NEAR_FALLBACK_CM = 5.0f
      private const val MIN_VALID_PRESSURE_HPA = 300.0f
      private const val MAX_VALID_PRESSURE_HPA = 1_200.0f
      private const val DEFAULT_BATTERY_PERCENT = 50
      private const val DEFAULT_VOLUME_FRACTION = 0.5f
      private const val MAX_NEXT_ALARM_MINUTES = 24 * 60
      private const val TOSS_RMS_FLOOR_FACTOR = 0.4f
      private const val FLAG_HIGH_RATE_SHAKE = 1
      private const val FLAG_HAS_GYRO = 2

      fun normalizeScreenBrightness(
        rawBrightness: Int,
        configuredMax: Int?,
      ): Float? {
        if (rawBrightness < 0) return null
        val maxScale =
          when {
            configuredMax != null && configuredMax > 0 && rawBrightness <= configuredMax -> configuredMax.toFloat()
            rawBrightness <= 255 -> 255f
            rawBrightness <= 1023 -> 1023f
            rawBrightness <= 4095 -> 4095f
            else -> rawBrightness.toFloat()
          }
        return (rawBrightness / maxScale).coerceIn(0f, 1f)
      }

      private fun scaleToShort(value: Float): Short {
        if (!value.isFinite()) return 0
        return (value * 1000f)
          .roundToInt()
          .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
          .toShort()
      }
    }
  }
