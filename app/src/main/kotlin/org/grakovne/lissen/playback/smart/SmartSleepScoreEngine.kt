package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.ResolvedSmartSleepThresholds
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TravelContextRules
import kotlin.math.ceil

class SmartSleepScoreEngine(
  private var resolved: ResolvedSmartSleepThresholds,
  private var activationSource: TimerActivationSource = TimerActivationSource.MANUAL,
  private var localGroundPressureHpa: Float? = null,
) {
  constructor(
    settings: SleepTimerSettings,
    learned: SmartSleepLearnedState = SmartSleepLearnedState.Empty,
    activationSource: TimerActivationSource = TimerActivationSource.MANUAL,
  ) : this(
    resolved = settings.resolve(learned),
    activationSource = activationSource,
    localGroundPressureHpa = learned.clamped().localGroundPressureHpa,
  )

  @Volatile
  private var readinessDouble: Double = 0.0
  private var lastElapsedMs: Long = Long.MIN_VALUE
  private var previousChargingOrdinal: Int = -1
  private var flatScreenOffSeconds: Float = 0f
  private var handheldSeconds: Float = 0f
  private var committedLightZone: Int = LIGHT_NEUTRAL
  private var pendingLightZone: Int = LIGHT_NEUTRAL
  private var pendingLightSeconds: Float = 0f
  private var lastDedicatedAccelSampleMs: Long = Long.MIN_VALUE
  private var lastShakeHitMs: Long = Long.MIN_VALUE

  @Volatile
  var phase: SmartSleepPhase = SmartSleepPhase.CALIBRATING
    private set

  @Volatile
  var surface: SmartSleepSurface = SmartSleepSurface.UNKNOWN
    private set

  @Volatile
  var isCanaryFading: Boolean = false
    private set

  @Volatile
  var projectedRemainingSeconds: Long? = null
    private set

  @Volatile
  var lastMultiplier: Float = 1.0f
    private set

  val readiness: Float
    get() = readinessDouble.toFloat()

  @Synchronized
  fun updateThresholds(
    resolved: ResolvedSmartSleepThresholds,
    localGroundPressureHpa: Float? = this.localGroundPressureHpa,
  ) {
    this.resolved = resolved
    this.localGroundPressureHpa = localGroundPressureHpa?.takeIf { it.isFinite() }
  }

  @Synchronized
  fun reset() {
    readinessDouble = 0.0
    lastElapsedMs = Long.MIN_VALUE
    previousChargingOrdinal = -1
    flatScreenOffSeconds = 0f
    handheldSeconds = 0f
    committedLightZone = LIGHT_NEUTRAL
    pendingLightZone = LIGHT_NEUTRAL
    pendingLightSeconds = 0f
    lastDedicatedAccelSampleMs = Long.MIN_VALUE
    lastShakeHitMs = Long.MIN_VALUE
    phase = SmartSleepPhase.CALIBRATING
    surface = SmartSleepSurface.UNKNOWN
    isCanaryFading = false
    projectedRemainingSeconds = null
    lastMultiplier = 1.0f
  }

  @Synchronized
  internal fun resetForReplay(
    resolved: ResolvedSmartSleepThresholds,
    activationSource: TimerActivationSource,
    localGroundPressureHpa: Float?,
  ) {
    this.resolved = resolved
    this.activationSource = activationSource
    this.localGroundPressureHpa = localGroundPressureHpa?.takeIf { it.isFinite() }
    reset()
  }

  @Synchronized
  fun onUserInteraction(reason: SmartSleepEventType? = null): List<SmartSleepAction> {
    val wasFading = isCanaryFading
    isCanaryFading = false
    lastShakeHitMs = Long.MIN_VALUE
    readinessDouble = 0.0
    if (phase == SmartSleepPhase.CANARY_FADING) {
      phase = armedPhaseForSurface(surface)
    }
    projectedRemainingSeconds =
      if (phase == SmartSleepPhase.HANDHELD_ACTIVE || phase == SmartSleepPhase.DRIVING_SUPPRESSED) {
        null
      } else {
        computeProjectedRemainingSeconds(baseMinutesForSurface(surface), lastMultiplier)
      }

    val projection =
      SmartSleepAction.UpdateProjection(
        projectedRemainingSeconds = projectedRemainingSeconds,
        phase = phase,
        surface = surface,
        readiness = readiness,
      )
    return if (wasFading) {
      listOf(
        SmartSleepAction.RescueFade(reason ?: SmartSleepEventType.SCREEN_WAKE_RESCUE),
        projection,
      )
    } else {
      listOf(projection)
    }
  }

  @Synchronized
  fun onAccelSample(
    elapsedRealtimeMs: Long,
    linearAccelMagnitude: Float,
  ): SmartSleepAction.RescueFade? {
    if (!isCanaryFading || !resolved.shakeToExtendInFade) {
      return null
    }
    lastDedicatedAccelSampleMs = elapsedRealtimeMs
    if (recordShakeCandidate(elapsedRealtimeMs, linearAccelMagnitude)) {
      cancelCanaryFadeAndReset()
      return SmartSleepAction.RescueFade(SmartSleepEventType.SHAKE_RESCUE)
    }
    return null
  }

  @Synchronized
  fun onSignal(snapshot: SmartSleepSignalSnapshot): List<SmartSleepAction> {
    val outcome =
      evaluateStep(
        elapsedRealtimeMs = snapshot.elapsedRealtimeMs,
        localMinuteOfDay = snapshot.localMinuteOfDay,
        screenInteractive = snapshot.screenInteractive,
        linearAccelRms3s = snapshot.linearAccelRms3s,
        linearAccelP9560s = snapshot.linearAccelP9560s,
        linearAccelPeak = snapshot.linearAccelPeak,
        mattressTossSustained = snapshot.mattressTossSustained,
        gyroRms3sRadS = snapshot.gyroRms3sRadS ?: Float.NaN,
        lux = snapshot.lux ?: Float.NaN,
        chargingTypeOrdinal = snapshot.chargingType.ordinal,
        isDndActive = snapshot.isDndActive,
        hoursUntilNextWakeAlarm = snapshot.hoursUntilNextWakeAlarm ?: Float.NaN,
        isFaceDown = snapshot.isFaceDown,
        volumeFraction = snapshot.volumeFraction,
        screenBrightness = snapshot.screenBrightness ?: Float.NaN,
        minutesSinceLastUnlock = snapshot.minutesSinceLastUnlock,
        networkTransportOrdinal = snapshot.networkTransport.ordinal,
        airplaneMode = snapshot.airplaneMode,
        pressureHpa = snapshot.pressureHpa ?: Float.NaN,
        inCarMode = snapshot.inCarMode,
        hasLocationPermission = snapshot.hasLocationPermission,
        speedKmh = snapshot.speedKmh ?: Float.NaN,
        audioRouteOrdinal = snapshot.audioRoute.ordinal,
        stepsInLast10s = snapshot.stepsInLast10s,
        hardwareStationary = snapshot.hardwareStationary,
      )

    val projection =
      SmartSleepAction.UpdateProjection(
        projectedRemainingSeconds = projectedRemainingSeconds,
        phase = phase,
        surface = surface,
        readiness = readiness,
      )

    return when (outcome) {
      STEP_START_CANARY_FADE -> {
        listOf(
          SmartSleepAction.StartCanaryFade(fadeSeconds = resolved.canaryFadeSeconds),
          projection,
        )
      }

      STEP_RESCUE_SHAKE -> {
        listOf(
          SmartSleepAction.RescueFade(SmartSleepEventType.SHAKE_RESCUE),
          projection,
        )
      }

      STEP_RESCUE_SCREEN -> {
        listOf(
          SmartSleepAction.RescueFade(SmartSleepEventType.SCREEN_WAKE_RESCUE),
          projection,
        )
      }

      STEP_RESCUE_STEP -> {
        listOf(
          SmartSleepAction.RescueFade(SmartSleepEventType.STEP_AWAKE_RESET),
          projection,
        )
      }

      STEP_RESCUE_MATTRESS_TOSS -> {
        listOf(
          SmartSleepAction.RescueFade(SmartSleepEventType.MATTRESS_TOSS_RESET),
          projection,
        )
      }

      STEP_RESCUE_UNPLUG -> {
        listOf(
          SmartSleepAction.RescueFade(SmartSleepEventType.HARDWARE_MOTION),
          projection,
        )
      }

      STEP_CANCEL_CANARY_FADE -> {
        listOf(
          SmartSleepAction.CancelCanaryFade,
          projection,
        )
      }

      else -> {
        listOf(projection)
      }
    }
  }

  internal fun evaluateStep(
    elapsedRealtimeMs: Long,
    localMinuteOfDay: Int,
    screenInteractive: Boolean,
    linearAccelRms3s: Float,
    linearAccelP9560s: Float,
    linearAccelPeak: Float,
    mattressTossSustained: Boolean,
    gyroRms3sRadS: Float,
    lux: Float,
    chargingTypeOrdinal: Int,
    isDndActive: Boolean,
    hoursUntilNextWakeAlarm: Float,
    isFaceDown: Boolean,
    volumeFraction: Float,
    screenBrightness: Float,
    minutesSinceLastUnlock: Float,
    networkTransportOrdinal: Int,
    airplaneMode: Boolean,
    pressureHpa: Float,
    inCarMode: Boolean,
    hasLocationPermission: Boolean,
    speedKmh: Float,
    audioRouteOrdinal: Int,
    stepsInLast10s: Int,
    hardwareStationary: Boolean,
  ): Int {
    val dtSeconds =
      if (lastElapsedMs == Long.MIN_VALUE) {
        lastElapsedMs = elapsedRealtimeMs
        0f
      } else if (elapsedRealtimeMs <= lastElapsedMs) {
        0f
      } else {
        val delta = ((elapsedRealtimeMs - lastElapsedMs) / 1000f).coerceIn(0f, MAX_DT_SECONDS)
        lastElapsedMs = elapsedRealtimeMs
        delta
      }

    val accelRms3s = if (linearAccelRms3s.isFinite()) linearAccelRms3s.coerceAtLeast(0f) else 0f
    val accelP9560s = if (linearAccelP9560s.isFinite()) linearAccelP9560s.coerceAtLeast(0f) else 0f
    val accelPeak = if (linearAccelPeak.isFinite()) linearAccelPeak.coerceAtLeast(0f) else 0f
    val hasGyro = gyroRms3sRadS.isFinite()
    val gyroVal = if (hasGyro) gyroRms3sRadS.coerceAtLeast(0f) else 0f
    val hasLux = lux.isFinite() && lux >= 0f
    val hasAlarm = hoursUntilNextWakeAlarm.isFinite()
    val vol = if (volumeFraction.isFinite()) volumeFraction.coerceIn(0f, 1f) else DEFAULT_VOLUME_FRACTION
    val hasBrightness = screenBrightness.isFinite()
    val brightnessVal = if (hasBrightness) screenBrightness.coerceIn(0f, 1f) else 0f
    val minsUnlock = if (minutesSinceLastUnlock.isFinite()) minutesSinceLastUnlock.coerceAtLeast(0f) else 0f
    val pressureNullable = if (pressureHpa.isFinite()) pressureHpa else null
    val speedNullable = if (speedKmh.isFinite()) speedKmh else null

    val safeChargingOrdinal = chargingTypeOrdinal.coerceIn(0, MAX_CHARGING_ORDINAL)
    val unplugged = previousChargingOrdinal > 0 && safeChargingOrdinal == 0
    previousChargingOrdinal = safeChargingOrdinal

    updateLightHysteresis(hasLux, lux, dtSeconds)

    val onCellular = networkTransportOrdinal == NETWORK_CELLULAR_ORDINAL
    val drivingSuppressed =
      activationSource == TimerActivationSource.SCHEDULED &&
        (inCarMode || (hasLocationPermission && speedNullable != null)) &&
        TravelContextRules.isDrivingSuppressed(
          resolved = resolved,
          inCarMode = inCarMode,
          hasLocationPermission = hasLocationPermission,
          airplaneMode = airplaneMode,
          onCellular = onCellular,
          pressureHpa = pressureNullable,
          localGroundHpa = localGroundPressureHpa,
          speedKmh = speedNullable,
        )

    if (drivingSuppressed) {
      val wasFading = isCanaryFading
      isCanaryFading = false
      lastShakeHitMs = Long.MIN_VALUE
      readinessDouble = 0.0
      flatScreenOffSeconds = 0f
      handheldSeconds = 0f
      phase = SmartSleepPhase.DRIVING_SUPPRESSED
      projectedRemainingSeconds = null
      return if (wasFading) STEP_CANCEL_CANARY_FADE else STEP_PROJECTION
    }

    val stepAwake = resolved.stepDetectorEnabled && stepsInLast10s >= MIN_AWAKE_STEPS_10S

    if (isCanaryFading) {
      val dedicatedActive =
        lastDedicatedAccelSampleMs != Long.MIN_VALUE &&
          (elapsedRealtimeMs - lastDedicatedAccelSampleMs) in 0L..DEDICATED_ACCEL_FRESH_MS
      if (!dedicatedActive && resolved.shakeToExtendInFade && recordShakeCandidate(elapsedRealtimeMs, accelPeak)) {
        cancelCanaryFadeAndReset()
        return STEP_RESCUE_SHAKE
      }
      if (screenInteractive) {
        cancelCanaryFadeAndReset()
        phase = SmartSleepPhase.HANDHELD_ACTIVE
        projectedRemainingSeconds = null
        return STEP_RESCUE_SCREEN
      }
      if (stepAwake) {
        cancelCanaryFadeAndReset()
        return STEP_RESCUE_STEP
      }
      if (unplugged) {
        cancelCanaryFadeAndReset()
        return STEP_RESCUE_UNPLUG
      }
      if (surface == SmartSleepSurface.MATTRESS && mattressTossSustained) {
        cancelCanaryFadeAndReset()
        return STEP_RESCUE_MATTRESS_TOSS
      }
      phase = SmartSleepPhase.CANARY_FADING
      readinessDouble = 1.0
      projectedRemainingSeconds = 0L
      return STEP_PROJECTION
    }

    val handheld =
      screenInteractive ||
        accelRms3s > resolved.handheldTremorRmsMs2 ||
        (hasGyro && gyroVal > resolved.gyroHandheldThresholdRadS)

    if (handheld) {
      flatScreenOffSeconds = 0f
      handheldSeconds += dtSeconds
      if (handheldSeconds >= HANDHELD_SURFACE_RESET_SECONDS) {
        surface = SmartSleepSurface.UNKNOWN
      }
      readinessDouble =
        if (unplugged || stepAwake) {
          0.0
        } else {
          (readinessDouble - HANDHELD_DECAY_PER_SEC * dtSeconds).coerceAtLeast(0.0)
        }
      phase = SmartSleepPhase.HANDHELD_ACTIVE
      projectedRemainingSeconds = null
      return STEP_PROJECTION
    }

    handheldSeconds = 0f
    flatScreenOffSeconds += dtSeconds

    if (flatScreenOffSeconds >= SURFACE_SETTLE_SECONDS && mattressTossSustained) {
      surface = SmartSleepSurface.MATTRESS
    } else if (
      surface == SmartSleepSurface.UNKNOWN &&
      flatScreenOffSeconds >= SURFACE_SETTLE_SECONDS + SURFACE_CLASSIFY_WINDOW_SECONDS &&
      accelP9560s < NIGHTSTAND_ACCEL_P95_MAX &&
      (!hasGyro || gyroVal < NIGHTSTAND_GYRO_MAX)
    ) {
      surface = SmartSleepSurface.NIGHTSTAND
    }

    val awakeReset = unplugged || stepAwake || (surface == SmartSleepSurface.MATTRESS && mattressTossSustained)
    if (awakeReset) {
      readinessDouble = 0.0
    }

    val multiplier =
      computeMultiplier(
        localMinuteOfDay = localMinuteOfDay,
        chargingTypeOrdinal = safeChargingOrdinal,
        isDndActive = isDndActive,
        hasAlarm = hasAlarm,
        hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
        isFaceDown = isFaceDown,
        volumeFraction = vol,
        hasBrightness = hasBrightness,
        screenBrightness = brightnessVal,
        minutesSinceLastUnlock = minsUnlock,
        networkTransportOrdinal = networkTransportOrdinal,
        onCellular = onCellular,
        airplaneMode = airplaneMode,
        pressureNullable = pressureNullable,
        speedNullable = speedNullable,
        hasGyro = hasGyro,
        gyroVal = gyroVal,
        audioRouteOrdinal = audioRouteOrdinal,
        hardwareStationary = hardwareStationary,
      )
    lastMultiplier = multiplier

    val baseMinutes = baseMinutesForSurface(surface)
    if (!awakeReset && dtSeconds > 0f) {
      val increment = (dtSeconds.toDouble() / (baseMinutes.toDouble() * 60.0)) * multiplier.toDouble()
      readinessDouble = (readinessDouble + increment).coerceIn(0.0, 1.0)
    }

    if (readinessDouble >= TRIGGER_READINESS_THRESHOLD) {
      readinessDouble = 1.0
      isCanaryFading = true
      lastShakeHitMs = Long.MIN_VALUE
      phase = SmartSleepPhase.CANARY_FADING
      projectedRemainingSeconds = 0L
      return STEP_START_CANARY_FADE
    }

    phase = armedPhaseForSurface(surface)
    projectedRemainingSeconds = computeProjectedRemainingSeconds(baseMinutes, multiplier)
    return STEP_PROJECTION
  }

  private fun updateLightHysteresis(
    hasLux: Boolean,
    lux: Float,
    dtSeconds: Float,
  ) {
    if (!hasLux) {
      committedLightZone = LIGHT_NEUTRAL
      pendingLightZone = LIGHT_NEUTRAL
      pendingLightSeconds = 0f
      return
    }
    val targetZone =
      when {
        lux <= resolved.darkLuxThreshold -> LIGHT_DARK
        lux >= resolved.brightLuxThreshold -> LIGHT_BRIGHT
        else -> LIGHT_NEUTRAL
      }
    if (targetZone == committedLightZone) {
      pendingLightZone = targetZone
      pendingLightSeconds = 0f
      return
    }
    if (targetZone != pendingLightZone) {
      pendingLightZone = targetZone
      pendingLightSeconds = dtSeconds
    } else {
      pendingLightSeconds += dtSeconds
    }
    if (pendingLightSeconds >= LIGHT_HYSTERESIS_SECONDS) {
      committedLightZone = targetZone
      pendingLightSeconds = 0f
    }
  }

  private fun computeMultiplier(
    localMinuteOfDay: Int,
    chargingTypeOrdinal: Int,
    isDndActive: Boolean,
    hasAlarm: Boolean,
    hoursUntilNextWakeAlarm: Float,
    isFaceDown: Boolean,
    volumeFraction: Float,
    hasBrightness: Boolean,
    screenBrightness: Float,
    minutesSinceLastUnlock: Float,
    networkTransportOrdinal: Int,
    onCellular: Boolean,
    airplaneMode: Boolean,
    pressureNullable: Float?,
    speedNullable: Float?,
    hasGyro: Boolean,
    gyroVal: Float,
    audioRouteOrdinal: Int,
    hardwareStationary: Boolean,
  ): Float {
    val lightMult =
      when (committedLightZone) {
        LIGHT_DARK -> resolved.darkLuxBoost
        LIGHT_BRIGHT -> resolved.brightLuxSlowdown
        else -> 1.0f
      }

    val circadianMult =
      when {
        resolved.isCoreNight(localMinuteOfDay) -> resolved.circadianNightBoost
        resolved.isWithinSchedule(localMinuteOfDay) -> 1.0f
        else -> resolved.daytimeSlowdown
      }

    val chargingMult = if (chargingTypeOrdinal != 0) resolved.chargingBoost else 1.0f
    val dndMult = if (isDndActive) resolved.dndBoost else 1.0f

    val alarmMult =
      if (
        hasAlarm &&
        hoursUntilNextWakeAlarm >= ALARM_PROXIMITY_MIN_HOURS &&
        hoursUntilNextWakeAlarm <= resolved.alarmProximityMaxHours.toFloat()
      ) {
        resolved.nextAlarmBoost
      } else {
        1.0f
      }

    val faceDownMult = if (isFaceDown) resolved.faceDownBoost else 1.0f

    val isQuiet = volumeFraction <= resolved.quietVolumeThreshold
    val isDim = hasBrightness && screenBrightness <= resolved.dimScreenThreshold
    val quietDimMult =
      when {
        isQuiet && (isDim || !hasBrightness) -> resolved.quietDimBoost
        isQuiet || isDim -> 1.0f + (resolved.quietDimBoost - 1.0f) * 0.5f
        else -> 1.0f
      }

    val rampMinutes = resolved.lockDurationRampMinutes.toFloat().coerceAtLeast(1f)
    val lockRampFraction = (minutesSinceLastUnlock / rampMinutes).coerceIn(0f, 1f)
    val lockDurationMult = 1.0f + (resolved.lockDurationBoost - 1.0f) * lockRampFraction

    val inFlight =
      if (airplaneMode || pressureNullable != null || speedNullable != null) {
        TravelContextRules.isFlightDetected(
          airplaneMode = airplaneMode,
          onCellular = onCellular,
          pressureHpa = pressureNullable,
          localGroundHpa = localGroundPressureHpa,
          speedKmh = speedNullable,
          cabinMaxHpa = resolved.cabinPressureThresholdHpa,
        )
      } else {
        false
      }
    val networkMult =
      when {
        inFlight || networkTransportOrdinal == NETWORK_WIFI_ORDINAL -> resolved.wifiFlightBoost
        onCellular -> resolved.cellularSlowdown
        else -> 1.0f
      }

    val gyroMult =
      when {
        !hasGyro -> 1.0f
        gyroVal < NIGHTSTAND_GYRO_MAX -> GYRO_STILL_BOOST
        gyroVal > resolved.gyroHandheldThresholdRadS * 0.5f -> GYRO_RESTLESS_SLOWDOWN
        else -> 1.0f
      }

    val audioRouteMult =
      when (audioRouteOrdinal) {
        AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP.ordinal,
        AudioOutputRoute.BLUETOOTH_BLE.ordinal,
        AudioOutputRoute.WIRED_HEADSET.ordinal,
        AudioOutputRoute.USB_AUDIO.ordinal,
        -> {
          resolved.bluetoothAudioBoost
        }

        AudioOutputRoute.BUILTIN_SPEAKER.ordinal -> {
          if (volumeFraction >= LOUD_SPEAKER_VOLUME_THRESHOLD) {
            resolved.speakerLoudSlowdown
          } else {
            1.0f
          }
        }

        else -> {
          1.0f
        }
      }

    val stationaryMult = if (hardwareStationary) HARDWARE_STATIONARY_BOOST else 1.0f

    val product =
      lightMult *
        circadianMult *
        chargingMult *
        dndMult *
        alarmMult *
        faceDownMult *
        quietDimMult *
        lockDurationMult *
        networkMult *
        gyroMult *
        audioRouteMult *
        stationaryMult

    return if (product.isFinite()) {
      product.coerceIn(MIN_TOTAL_MULTIPLIER, MAX_TOTAL_MULTIPLIER)
    } else {
      1.0f
    }
  }

  private fun recordShakeCandidate(
    elapsedRealtimeMs: Long,
    linearAccelMagnitude: Float,
  ): Boolean {
    if (!linearAccelMagnitude.isFinite() || linearAccelMagnitude < resolved.shakeThresholdMs2) {
      return false
    }
    val previousHit = lastShakeHitMs
    if (previousHit != Long.MIN_VALUE) {
      val gapMs = elapsedRealtimeMs - previousHit
      if (gapMs in MIN_SHAKE_GAP_MS..SHAKE_WINDOW_MS) {
        lastShakeHitMs = Long.MIN_VALUE
        return true
      }
      if (gapMs in 0L until MIN_SHAKE_GAP_MS) {
        return false
      }
    }
    lastShakeHitMs = elapsedRealtimeMs
    return false
  }

  private fun cancelCanaryFadeAndReset() {
    isCanaryFading = false
    lastShakeHitMs = Long.MIN_VALUE
    readinessDouble = 0.0
    phase = armedPhaseForSurface(surface)
    projectedRemainingSeconds = computeProjectedRemainingSeconds(baseMinutesForSurface(surface), lastMultiplier)
  }

  private fun baseMinutesForSurface(surface: SmartSleepSurface): Int =
    when (surface) {
      SmartSleepSurface.MATTRESS -> resolved.mattressStillnessMinutes

      SmartSleepSurface.NIGHTSTAND,
      SmartSleepSurface.UNKNOWN,
      -> resolved.nightstandBaseMinutes
    }

  private fun armedPhaseForSurface(surface: SmartSleepSurface): SmartSleepPhase =
    when (surface) {
      SmartSleepSurface.MATTRESS -> SmartSleepPhase.ARMED_MATTRESS
      SmartSleepSurface.NIGHTSTAND -> SmartSleepPhase.ARMED_NIGHTSTAND
      SmartSleepSurface.UNKNOWN -> SmartSleepPhase.CALIBRATING
    }

  @Synchronized
  internal fun evaluateConstantRun(
    startElapsedMs: Long,
    stepDtMs: Long,
    stepCount: Int,
    localMinuteOfDay: Int,
    screenInteractive: Boolean,
    linearAccelRms3s: Float,
    linearAccelP9560s: Float,
    linearAccelPeak: Float,
    mattressTossSustained: Boolean,
    gyroRms3sRadS: Float,
    lux: Float,
    chargingTypeOrdinal: Int,
    isDndActive: Boolean,
    hoursUntilNextWakeAlarm: Float,
    isFaceDown: Boolean,
    volumeFraction: Float,
    screenBrightness: Float,
    minutesSinceLastUnlock: Float,
    networkTransportOrdinal: Int,
    airplaneMode: Boolean,
    pressureHpa: Float,
    inCarMode: Boolean,
    hasLocationPermission: Boolean,
    speedKmh: Float,
    audioRouteOrdinal: Int,
    stepsInLast10s: Int,
    hardwareStationary: Boolean,
  ): Long {
    val firstOutcome =
      evaluateStep(
        elapsedRealtimeMs = startElapsedMs,
        localMinuteOfDay = localMinuteOfDay,
        screenInteractive = screenInteractive,
        linearAccelRms3s = linearAccelRms3s,
        linearAccelP9560s = linearAccelP9560s,
        linearAccelPeak = linearAccelPeak,
        mattressTossSustained = mattressTossSustained,
        gyroRms3sRadS = gyroRms3sRadS,
        lux = lux,
        chargingTypeOrdinal = chargingTypeOrdinal,
        isDndActive = isDndActive,
        hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
        isFaceDown = isFaceDown,
        volumeFraction = volumeFraction,
        screenBrightness = screenBrightness,
        minutesSinceLastUnlock = minutesSinceLastUnlock,
        networkTransportOrdinal = networkTransportOrdinal,
        airplaneMode = airplaneMode,
        pressureHpa = pressureHpa,
        inCarMode = inCarMode,
        hasLocationPermission = hasLocationPermission,
        speedKmh = speedKmh,
        audioRouteOrdinal = audioRouteOrdinal,
        stepsInLast10s = stepsInLast10s,
        hardwareStationary = hardwareStationary,
      )
    if (firstOutcome == STEP_START_CANARY_FADE) {
      return startElapsedMs
    }

    var remainingSteps = stepCount - 1
    if (remainingSteps <= 0 || stepDtMs <= 0L) {
      return Long.MIN_VALUE
    }

    val hasLux = lux.isFinite() && lux >= 0f
    val stepDtSec = (stepDtMs / 1000f).coerceIn(0f, MAX_DT_SECONDS)
    if (phase == SmartSleepPhase.DRIVING_SUPPRESSED) {
      updateLightHysteresis(hasLux, lux, remainingSteps * stepDtSec)
      lastElapsedMs += remainingSteps * stepDtMs
      return Long.MIN_VALUE
    }

    if (isCanaryFading) {
      if (lastShakeHitMs == Long.MIN_VALUE) {
        updateLightHysteresis(hasLux, lux, remainingSteps * stepDtSec)
        lastElapsedMs += remainingSteps * stepDtMs
        return Long.MIN_VALUE
      }
      while (remainingSteps > 0 && isCanaryFading) {
        val nextMs = lastElapsedMs + stepDtMs
        val outcome =
          evaluateStep(
            elapsedRealtimeMs = nextMs,
            localMinuteOfDay = localMinuteOfDay,
            screenInteractive = screenInteractive,
            linearAccelRms3s = linearAccelRms3s,
            linearAccelP9560s = linearAccelP9560s,
            linearAccelPeak = linearAccelPeak,
            mattressTossSustained = mattressTossSustained,
            gyroRms3sRadS = gyroRms3sRadS,
            lux = lux,
            chargingTypeOrdinal = chargingTypeOrdinal,
            isDndActive = isDndActive,
            hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
            isFaceDown = isFaceDown,
            volumeFraction = volumeFraction,
            screenBrightness = screenBrightness,
            minutesSinceLastUnlock = minutesSinceLastUnlock,
            networkTransportOrdinal = networkTransportOrdinal,
            airplaneMode = airplaneMode,
            pressureHpa = pressureHpa,
            inCarMode = inCarMode,
            hasLocationPermission = hasLocationPermission,
            speedKmh = speedKmh,
            audioRouteOrdinal = audioRouteOrdinal,
            stepsInLast10s = stepsInLast10s,
            hardwareStationary = hardwareStationary,
          )
        remainingSteps--
        if (outcome == STEP_START_CANARY_FADE) {
          return nextMs
        }
      }
      if (remainingSteps <= 0) {
        return Long.MIN_VALUE
      }
    }

    if (phase == SmartSleepPhase.HANDHELD_ACTIVE) {
      val totalDt = remainingSteps * stepDtSec
      updateLightHysteresis(hasLux, lux, totalDt)
      handheldSeconds += totalDt
      if (handheldSeconds >= HANDHELD_SURFACE_RESET_SECONDS) {
        surface = SmartSleepSurface.UNKNOWN
      }
      val stepAwake = resolved.stepDetectorEnabled && stepsInLast10s >= MIN_AWAKE_STEPS_10S
      readinessDouble =
        if (stepAwake) {
          0.0
        } else {
          (readinessDouble - HANDHELD_DECAY_PER_SEC * totalDt).coerceAtLeast(0.0)
        }
      lastElapsedMs += remainingSteps * stepDtMs
      return Long.MIN_VALUE
    }

    val stepAwake = resolved.stepDetectorEnabled && stepsInLast10s >= MIN_AWAKE_STEPS_10S
    val nightstandTotalSec = SURFACE_SETTLE_SECONDS + SURFACE_CLASSIFY_WINDOW_SECONDS

    while (remainingSteps > 0) {
      var stepsToTransition = Int.MAX_VALUE
      if (hasLux && committedLightZone != pendingLightZone) {
        val remLight = (LIGHT_HYSTERESIS_SECONDS - pendingLightSeconds).coerceAtLeast(0f)
        val lightSteps = ceil((remLight / stepDtSec).toDouble() - CEIL_EPSILON).toInt().coerceAtLeast(1)
        if (lightSteps < stepsToTransition) stepsToTransition = lightSteps
      }
      if (mattressTossSustained && flatScreenOffSeconds < SURFACE_SETTLE_SECONDS) {
        val remSettle = (SURFACE_SETTLE_SECONDS - flatScreenOffSeconds).coerceAtLeast(0f)
        val settleSteps = ceil((remSettle / stepDtSec).toDouble() - CEIL_EPSILON).toInt().coerceAtLeast(1)
        if (settleSteps < stepsToTransition) stepsToTransition = settleSteps
      }
      if (surface == SmartSleepSurface.UNKNOWN && flatScreenOffSeconds < nightstandTotalSec) {
        val remClassify = (nightstandTotalSec - flatScreenOffSeconds).coerceAtLeast(0f)
        val classifySteps = ceil((remClassify / stepDtSec).toDouble() - CEIL_EPSILON).toInt().coerceAtLeast(1)
        if (classifySteps < stepsToTransition) stepsToTransition = classifySteps
      }

      if (stepsToTransition <= 1) {
        val nextMs = lastElapsedMs + stepDtMs
        val outcome =
          evaluateStep(
            elapsedRealtimeMs = nextMs,
            localMinuteOfDay = localMinuteOfDay,
            screenInteractive = screenInteractive,
            linearAccelRms3s = linearAccelRms3s,
            linearAccelP9560s = linearAccelP9560s,
            linearAccelPeak = linearAccelPeak,
            mattressTossSustained = mattressTossSustained,
            gyroRms3sRadS = gyroRms3sRadS,
            lux = lux,
            chargingTypeOrdinal = chargingTypeOrdinal,
            isDndActive = isDndActive,
            hoursUntilNextWakeAlarm = hoursUntilNextWakeAlarm,
            isFaceDown = isFaceDown,
            volumeFraction = volumeFraction,
            screenBrightness = screenBrightness,
            minutesSinceLastUnlock = minutesSinceLastUnlock,
            networkTransportOrdinal = networkTransportOrdinal,
            airplaneMode = airplaneMode,
            pressureHpa = pressureHpa,
            inCarMode = inCarMode,
            hasLocationPermission = hasLocationPermission,
            speedKmh = speedKmh,
            audioRouteOrdinal = audioRouteOrdinal,
            stepsInLast10s = stepsInLast10s,
            hardwareStationary = hardwareStationary,
          )
        remainingSteps--
        if (outcome == STEP_START_CANARY_FADE) {
          return nextMs
        }
        continue
      }

      val steadySteps =
        if (stepsToTransition == Int.MAX_VALUE) {
          remainingSteps
        } else {
          minOf(remainingSteps, stepsToTransition - 1)
        }

      val persistentAwakeReset = stepAwake || (surface == SmartSleepSurface.MATTRESS && mattressTossSustained)
      if (persistentAwakeReset) {
        readinessDouble = 0.0
        flatScreenOffSeconds += steadySteps * stepDtSec
        if (hasLux && committedLightZone != pendingLightZone) {
          pendingLightSeconds += steadySteps * stepDtSec
        }
        lastElapsedMs += steadySteps * stepDtMs
        remainingSteps -= steadySteps
        continue
      }

      val baseSeconds = baseMinutesForSurface(surface).toDouble() * 60.0
      val ratePerStep = (stepDtSec.toDouble() / baseSeconds) * lastMultiplier.toDouble()
      if (ratePerStep > 0.0) {
        val stepsToTrigger = ceil((TRIGGER_READINESS_THRESHOLD - readinessDouble) / ratePerStep).toLong()
        if (stepsToTrigger <= steadySteps.toLong()) {
          val hitSteps = stepsToTrigger.coerceAtLeast(1L)
          val triggerMs = lastElapsedMs + hitSteps * stepDtMs
          readinessDouble = 1.0
          isCanaryFading = true
          lastShakeHitMs = Long.MIN_VALUE
          phase = SmartSleepPhase.CANARY_FADING
          projectedRemainingSeconds = 0L
          lastElapsedMs = triggerMs
          return triggerMs
        }
        readinessDouble = (readinessDouble + steadySteps * ratePerStep).coerceIn(0.0, 1.0)
      }

      flatScreenOffSeconds += steadySteps * stepDtSec
      if (hasLux && committedLightZone != pendingLightZone) {
        pendingLightSeconds += steadySteps * stepDtSec
      }
      lastElapsedMs += steadySteps * stepDtMs
      remainingSteps -= steadySteps
    }

    return Long.MIN_VALUE
  }

  private fun computeProjectedRemainingSeconds(
    baseMinutes: Int,
    multiplier: Float,
  ): Long {
    val safeMult = multiplier.toDouble().coerceIn(MIN_TOTAL_MULTIPLIER.toDouble(), MAX_TOTAL_MULTIPLIER.toDouble())
    val exactSeconds = (1.0 - readinessDouble) * baseMinutes.toDouble() * 60.0 / safeMult
    return ceil(exactSeconds - CEIL_EPSILON)
      .toLong()
      .coerceAtLeast(0L)
  }

  companion object {
    const val MAX_DT_SECONDS = 30.0f
    const val HANDHELD_DECAY_PER_SEC = 0.02f
    const val SURFACE_SETTLE_SECONDS = 15.0f
    const val SURFACE_CLASSIFY_WINDOW_SECONDS = 60.0f
    const val NIGHTSTAND_ACCEL_P95_MAX = 0.08f
    const val NIGHTSTAND_GYRO_MAX = 0.003f
    const val LIGHT_HYSTERESIS_SECONDS = 10.0f
    const val ALARM_PROXIMITY_MIN_HOURS = 2.0f
    const val LOUD_SPEAKER_VOLUME_THRESHOLD = 0.75f
    const val MIN_TOTAL_MULTIPLIER = 0.25f
    const val MAX_TOTAL_MULTIPLIER = 2.50f
    const val MIN_SHAKE_GAP_MS = 100L
    const val SHAKE_WINDOW_MS = 600L
    const val MIN_AWAKE_STEPS_10S = 2

    private const val HANDHELD_SURFACE_RESET_SECONDS = 10.0f
    private const val DEFAULT_VOLUME_FRACTION = 0.5f
    private const val GYRO_STILL_BOOST = 1.05f
    private const val GYRO_RESTLESS_SLOWDOWN = 0.90f
    private const val HARDWARE_STATIONARY_BOOST = 1.05f
    private const val DEDICATED_ACCEL_FRESH_MS = 1_000L
    private const val TRIGGER_READINESS_THRESHOLD = 1.0 - 1e-9
    private const val CEIL_EPSILON = 1e-9
    private const val MAX_CHARGING_ORDINAL = 4
    private val NETWORK_WIFI_ORDINAL = NetworkTransport.WIFI.ordinal
    private val NETWORK_CELLULAR_ORDINAL = NetworkTransport.CELLULAR.ordinal

    private const val LIGHT_NEUTRAL = 0
    private const val LIGHT_DARK = 1
    private const val LIGHT_BRIGHT = 2

    internal const val STEP_PROJECTION = 0
    internal const val STEP_START_CANARY_FADE = 1
    internal const val STEP_RESCUE_SHAKE = 2
    internal const val STEP_RESCUE_SCREEN = 3
    internal const val STEP_RESCUE_STEP = 4
    internal const val STEP_RESCUE_MATTRESS_TOSS = 5
    internal const val STEP_RESCUE_UNPLUG = 6
    internal const val STEP_CANCEL_CANARY_FADE = 7
  }
}
