package org.grakovne.lissen.persistence.preferences

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass
import org.grakovne.lissen.domain.CurrentEpisodeTimerOption
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerOption

@Keep
@JsonClass(generateAdapter = true)
internal data class TimerOptionDto(
  val type: String,
  val minutes: Int? = null,
)

internal fun TimerOption.toDto(): TimerOptionDto =
  when (this) {
    CurrentEpisodeTimerOption -> TimerOptionDto(type = "episode")
    is DurationTimerOption -> TimerOptionDto(type = "duration", minutes = duration)
    SmartTimerOption -> TimerOptionDto(type = "smart")
  }

internal fun TimerOptionDto.toTimerOption(): TimerOption? =
  when (type) {
    "episode" -> CurrentEpisodeTimerOption
    "duration" -> minutes?.let { DurationTimerOption(it) }
    "smart" -> SmartTimerOption
    else -> null
  }
