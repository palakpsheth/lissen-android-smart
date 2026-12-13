package org.grakovne.lissen.playback.smart

import java.util.Locale
import kotlin.math.roundToInt

enum class SpeedUnit {
  MPH,
  KMH,
}

object SpeedUnitFormatter {
  private const val KMH_PER_MPH = 1.609344f
  private val IMPERIAL_COUNTRIES = setOf("US", "GB", "LR", "MM")

  fun unitForLocale(locale: Locale = Locale.getDefault()): SpeedUnit {
    when (locale.getUnicodeLocaleType("ms")?.lowercase(Locale.ROOT)) {
      "metric" -> return SpeedUnit.KMH
      "ussystem", "uksystem" -> return SpeedUnit.MPH
    }

    return if (locale.country.uppercase(Locale.ROOT) in IMPERIAL_COUNTRIES) {
      SpeedUnit.MPH
    } else {
      SpeedUnit.KMH
    }
  }

  fun kmhToDisplay(
    kmh: Float,
    unit: SpeedUnit,
  ): Float =
    when (unit) {
      SpeedUnit.MPH -> kmh / KMH_PER_MPH
      SpeedUnit.KMH -> kmh
    }

  fun displayToKmh(
    value: Float,
    unit: SpeedUnit,
  ): Float =
    when (unit) {
      SpeedUnit.MPH -> value * KMH_PER_MPH
      SpeedUnit.KMH -> value
    }

  fun formatThreshold(
    kmh: Float,
    locale: Locale = Locale.getDefault(),
  ): String {
    val unit = unitForLocale(locale)
    val display = kmhToDisplay(kmh, unit)
    val rounded = if (display.isFinite()) display.roundToInt() else 0
    return when (unit) {
      SpeedUnit.MPH -> "$rounded mph"
      SpeedUnit.KMH -> "$rounded km/h"
    }
  }
}
