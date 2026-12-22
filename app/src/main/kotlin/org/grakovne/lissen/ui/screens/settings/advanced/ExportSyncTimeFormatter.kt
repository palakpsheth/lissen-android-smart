package org.grakovne.lissen.ui.screens.settings.advanced

import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun lastSyncedDateSkeleton(
  sameYear: Boolean,
  is24Hour: Boolean,
): String =
  when {
    sameYear && is24Hour -> "MMMdHm"
    sameYear && !is24Hour -> "MMMdhm"
    is24Hour -> "yMMMdHm"
    else -> "yMMMdhm"
  }

internal fun formatLastSyncedTimestamp(
  epochMs: Long,
  is24Hour: Boolean,
  nowEpochMs: Long = System.currentTimeMillis(),
  zoneId: ZoneId = ZoneId.systemDefault(),
  locale: Locale = Locale.getDefault(),
  patternOverride: String? = null,
  patternResolver: ((Locale, String) -> String?)? = null,
): String? {
  if (epochMs <= 0L) return null
  return try {
    val syncedDateTime = Instant.ofEpochMilli(epochMs).atZone(zoneId)
    if (syncedDateTime.year > MAX_FOUR_DIGIT_YEAR) return null
    val currentYear = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).year
    val sameYear = syncedDateTime.year == currentYear
    val defaultPattern =
      when {
        sameYear && is24Hour -> "MMM d, HH:mm"
        sameYear && !is24Hour -> "MMM d, h:mm a"
        is24Hour -> "MMM d, yyyy, HH:mm"
        else -> "MMM d, yyyy, h:mm a"
      }
    val customPattern =
      (
        patternOverride
          ?: patternResolver?.let { resolve ->
            runCatching { resolve(locale, lastSyncedDateSkeleton(sameYear = sameYear, is24Hour = is24Hour)) }.getOrNull()
          }
      )?.takeIf { it.isNotBlank() }

    if (customPattern != null) {
      runCatching { DateTimeFormatter.ofPattern(customPattern, locale).format(syncedDateTime) }
        .getOrElse { DateTimeFormatter.ofPattern(defaultPattern, locale).format(syncedDateTime) }
    } else {
      DateTimeFormatter.ofPattern(defaultPattern, locale).format(syncedDateTime)
    }
  } catch (_: DateTimeException) {
    null
  } catch (_: IllegalArgumentException) {
    null
  }
}

private const val MAX_FOUR_DIGIT_YEAR = 9999
