package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import kotlin.math.sqrt

enum class ChargingType {
  NONE,
  AC,
  USB,
  WIRELESS,
  DOCK,
  ;

  val isPlugged: Boolean
    get() = this != NONE

  companion object {
    fun fromOrdinal(ordinal: Int): ChargingType = entries.getOrElse(ordinal) { NONE }
  }
}

data class SmartSleepSignalSnapshot(
  val elapsedRealtimeMs: Long,
  val localMinuteOfDay: Int,
  val screenInteractive: Boolean,
  val linearAccelRms3s: Float,
  val linearAccelP9560s: Float,
  val linearAccelPeak: Float,
  val mattressTossSustained: Boolean = false,
  val gyroRms3sRadS: Float? = null,
  val lux: Float? = null,
  val chargingType: ChargingType = ChargingType.NONE,
  val isDndActive: Boolean = false,
  val hoursUntilNextWakeAlarm: Float? = null,
  val isFaceDown: Boolean = false,
  val volumeFraction: Float = 0.5f,
  val screenBrightness: Float? = null,
  val minutesSinceLastUnlock: Float = 0f,
  val networkTransport: NetworkTransport = NetworkTransport.WIFI,
  val airplaneMode: Boolean = false,
  val pressureHpa: Float? = null,
  val inCarMode: Boolean = false,
  val hasLocationPermission: Boolean = false,
  val speedKmh: Float? = null,
  val audioRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
  val stepsInLast10s: Int = 0,
  val hardwareStationary: Boolean = false,
)

sealed interface SmartSleepAction {
  data class UpdateProjection(
    val projectedRemainingSeconds: Long?,
    val phase: SmartSleepPhase,
    val surface: SmartSleepSurface,
    val readiness: Float,
  ) : SmartSleepAction

  data class StartCanaryFade(
    val fadeSeconds: Int,
  ) : SmartSleepAction

  data class RescueFade(
    val reason: SmartSleepEventType,
  ) : SmartSleepAction

  data class PersistLearnedState(
    val state: SmartSleepLearnedState,
  ) : SmartSleepAction
}

data class LinearAcceleration(
  val x: Float,
  val y: Float,
  val z: Float,
) {
  val magnitude: Float
    get() = sqrt(x * x + y * y + z * z)
}

class HighPassGravityFilter(
  private val alpha: Float = DEFAULT_ALPHA,
) {
  private val clampedAlpha: Float = alpha.takeIf { it.isFinite() }?.coerceIn(0f, MAX_ALPHA) ?: DEFAULT_ALPHA
  private var initialized: Boolean = false

  var gravityX: Float = 0f
    private set
  var gravityY: Float = 0f
    private set
  var gravityZ: Float = 0f
    private set

  fun reset() {
    initialized = false
    gravityX = 0f
    gravityY = 0f
    gravityZ = 0f
  }

  fun filter(
    ax: Float,
    ay: Float,
    az: Float,
  ): LinearAcceleration {
    if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) {
      return ZERO
    }
    if (!initialized) {
      gravityX = ax
      gravityY = ay
      gravityZ = az
      initialized = true
      return ZERO
    }

    val oneMinusAlpha = 1f - clampedAlpha
    gravityX = clampedAlpha * gravityX + oneMinusAlpha * ax
    gravityY = clampedAlpha * gravityY + oneMinusAlpha * ay
    gravityZ = clampedAlpha * gravityZ + oneMinusAlpha * az

    return LinearAcceleration(
      x = ax - gravityX,
      y = ay - gravityY,
      z = az - gravityZ,
    )
  }

  companion object {
    const val DEFAULT_ALPHA = 0.8f
    private const val MAX_ALPHA = 0.999f
    private val ZERO = LinearAcceleration(0f, 0f, 0f)
  }
}
