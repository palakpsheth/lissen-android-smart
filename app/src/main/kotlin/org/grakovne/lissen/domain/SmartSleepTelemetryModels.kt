package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
enum class AudioOutputRoute {
  UNKNOWN,
  BUILTIN_SPEAKER,
  BLUETOOTH_EARBUDS_A2DP,
  BLUETOOTH_BLE,
  WIRED_HEADSET,
  USB_AUDIO,
  CAR_AUDIO,
}

@Keep
enum class NetworkTransport {
  NONE,
  WIFI,
  CELLULAR,
  OTHER,
}

@Keep
enum class SmartSleepEventType {
  SESSION_START,
  SESSION_END,
  SURFACE_CLASSIFIED,
  MATTRESS_TOSS_RESET,
  STEP_AWAKE_RESET,
  HARDWARE_STATIONARY,
  HARDWARE_MOTION,
  CANARY_FADE_START,
  CANARY_EXPIRED,
  EARBUD_RESCUE_TAP,
  EARBUD_DOUBLE_TAP_PAUSE,
  SHAKE_RESCUE,
  SCREEN_WAKE_RESCUE,
  VOLUME_RESCUE,
  MANUAL_SEEK,
  AMBIENT_TAIL_START,
  AMBIENT_TAIL_EARLY_STOP,
  MORNING_UNLOCK,
  MORNING_RESUME_SEEK,
}

@Keep
enum class SmartSleepOutcomeType {
  UNLABELED,
  EXACT_HIT,
  OVERRUN_MORNING_REWIND,
  OVER_REWIND_MORNING_SKIP,
  CENSORED_AWAKE_RESCUE,
  DAYTIME_AWAKE_CALIBRATION,
}

data class TelemetryFrame1Hz(
  val elapsedMs: Long,
  val lux: Float?,
  val linearAccelRms1s: Float,
  val linearAccelRms3s: Float,
  val linearAccelP9560s: Float,
  val linearAccelPeak: Float,
  val gyroRms1s: Float?,
  val gyroRms3s: Float?,
  val gravityZ: Float,
  val isFaceDown: Boolean,
  val chargingTypeOrdinal: Int,
  val batteryPercent: Int,
  val batteryTempDeciC: Int,
  val dndActive: Boolean,
  val minutesToNextAlarm: Int?,
  val localMinuteOfDay: Int,
  val dayOfWeek: Int,
  val utcOffsetMinutes: Int,
  val volumeFraction: Float,
  val audioRoute: AudioOutputRoute,
  val screenInteractive: Boolean,
  val deviceLocked: Boolean,
  val screenBrightness: Float?,
  val secondsSinceUnlock: Int,
  val networkTransport: NetworkTransport,
  val airplaneMode: Boolean,
  val pressureHpa: Float?,
  val inCarMode: Boolean,
  val speedKmh: Float?,
  val playbackSpeed: Float,
  val stepCountDelta: Int,
  val readiness: Float,
  val phase: SmartSleepPhase,
  val surface: SmartSleepSurface,
)

data class ImuSample20Hz(
  val dtMs: Int,
  val axMmS2: Short,
  val ayMmS2: Short,
  val azMmS2: Short,
  val wxMradS: Short,
  val wyMradS: Short,
  val wzMradS: Short,
  val gravZMmS2: Short,
  val flags: Short,
)

data class ImuBurstWindow(
  val triggerEvent: SmartSleepEventType,
  val startElapsedMs: Long,
  val samples: List<ImuSample20Hz>,
)

@Keep
@JsonClass(generateAdapter = true)
data class TelemetryDiscreteEvent(
  val elapsedMs: Long,
  val epochMs: Long,
  val type: SmartSleepEventType,
  val valueFloat: Float = 0f,
  val bookPositionSec: Double = 0.0,
)

@Keep
@JsonClass(generateAdapter = true)
data class SessionOutcomeLabel(
  val outcomeType: SmartSleepOutcomeType,
  val inferredTrueSleepElapsedMs: Long? = null,
  val morningUnlockEpochMs: Long? = null,
  val netMorningSeekSeconds: Double? = null,
  val awakeRescueElapsedMsList: List<Long> = emptyList(),
  val closedAtEpochMs: Long = 0L,
)

@Keep
@JsonClass(generateAdapter = true)
data class RecordedSleepSessionManifest(
  val sessionId: String,
  val schemaVersion: Int = 1,
  val startedAtEpochMs: Long,
  val endedAtEpochMs: Long? = null,
  val bookFingerprint: String,
  val smartTimerActive: Boolean,
  val activationSource: TimerActivationSource? = null,
  val smartTimerActivatedElapsedMs: Long? = null,
  val hadUnrescuedExpiry: Boolean = false,
  val appliedExtraRewindMinutes: Int = 0,
  val finalSurface: SmartSleepSurface = SmartSleepSurface.UNKNOWN,
  val outcomeLabel: SessionOutcomeLabel? = null,
)

data class ReplayableSessionRecord(
  val manifest: RecordedSleepSessionManifest,
  val frames1Hz: List<TelemetryFrame1Hz>,
  val bursts20Hz: List<ImuBurstWindow>,
  val events: List<TelemetryDiscreteEvent>,
)

data class TelemetryStorageStats(
  val sessionCount: Int = 0,
  val labeledSessionCount: Int = 0,
  val rawWaveformHours: Float = 0f,
  val usedBytes: Long = 0L,
  val budgetBytes: Long = 250L * 1024L * 1024L,
  val lastOptimizedAtEpochMs: Long? = null,
  val lastReplayLoss: Float? = null,
)
