package org.grakovne.lissen.domain

object TravelContextRules {
  const val FLIGHT_SPEED_THRESHOLD_KMH = 225f
  const val CABIN_PRESSURE_MIN_HPA = 720f
  const val CABIN_PRESSURE_MAX_HPA = 820f
  const val CABIN_GROUND_DROP_MIN_HPA = 40f

  fun isFlightDetected(
    airplaneMode: Boolean,
    onCellular: Boolean,
    pressureHpa: Float?,
    localGroundHpa: Float?,
    speedKmh: Float?,
    cabinMaxHpa: Float = CABIN_PRESSURE_MAX_HPA,
  ): Boolean {
    if (airplaneMode) return true
    if (speedKmh != null && speedKmh.isFinite() && speedKmh > FLIGHT_SPEED_THRESHOLD_KMH) return true

    val clampedCabinMax =
      cabinMaxHpa
        .takeIf { it.isFinite() }
        ?.coerceIn(
          SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA,
        )
        ?: CABIN_PRESSURE_MAX_HPA

    return pressureHpa != null &&
      pressureHpa.isFinite() &&
      pressureHpa in CABIN_PRESSURE_MIN_HPA..clampedCabinMax &&
      !onCellular &&
      (
        localGroundHpa == null ||
          !localGroundHpa.isFinite() ||
          (localGroundHpa - pressureHpa) >= CABIN_GROUND_DROP_MIN_HPA
      )
  }

  fun isDrivingSuppressed(
    resolved: ResolvedSmartSleepThresholds,
    inCarMode: Boolean,
    hasLocationPermission: Boolean,
    airplaneMode: Boolean,
    onCellular: Boolean,
    pressureHpa: Float?,
    localGroundHpa: Float?,
    speedKmh: Float?,
  ): Boolean {
    if (resolved.suppressInAndroidAuto && inCarMode) return true

    if (
      resolved.suppressAboveSpeedEnabled &&
      hasLocationPermission &&
      speedKmh != null &&
      speedKmh.isFinite()
    ) {
      val inFlight =
        isFlightDetected(
          airplaneMode = airplaneMode,
          onCellular = onCellular,
          pressureHpa = pressureHpa,
          localGroundHpa = localGroundHpa,
          speedKmh = speedKmh,
          cabinMaxHpa = resolved.cabinPressureThresholdHpa,
        )
      return !inFlight && speedKmh >= resolved.speedThresholdKmh
    }

    return false
  }
}
