package org.grakovne.lissen.domain

import androidx.annotation.Keep

@Keep
enum class AmbientSoundMode {
  OFF,
  BROWN_NOISE,
  SOFT_RAIN,
}

@Keep
enum class ResetChimeSound {
  SOFT_CHIME,
  WARM_BELL,
  WOOD_TAP,
}

@Keep
enum class SmartSleepSurface {
  UNKNOWN,
  NIGHTSTAND,
  MATTRESS,
}

@Keep
enum class SmartSleepPhase {
  INACTIVE,
  CALIBRATING,
  HANDHELD_ACTIVE,
  DRIVING_SUPPRESSED,
  ARMED_NIGHTSTAND,
  ARMED_MATTRESS,
  CANARY_FADING,
  AMBIENT_TAIL,
}
