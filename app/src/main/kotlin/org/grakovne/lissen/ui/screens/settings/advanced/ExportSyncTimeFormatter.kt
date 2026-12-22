package org.grakovne.lissen.ui.screens.settings.advanced

import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun formatLastSyncedTimestamp(
  epochMs: Long,
  is24Hour: Boolean,
  nowEpochMs: Long = System.currentTimeMillis(),
  zoneId: ZoneId = ZoneId.systemDefault(),
  locale: Locale = Locale.getDefault(),
): String? {
  if (epochMs <= 0L) return null
  return try {
    val syncedDateTime = Instant.ofEpochMilli(epochMs).atZone(zoneId)
    if (syncedDateTime.year > MAX_FOUR_DIGIT_YEAR) return null
    val currentYear = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).year
    val sameYear = syncedDateTime.year == currentYear
    val pattern =
      when {
        sameYear && is24Hour -> "MMM d, HH:mm"
        sameYear && !is24Hour -> "MMM d, h:mm a"
        is24Hour -> "MMM d, yyyy, HH:mm"
        else -> "MMM d, yyyy, h:mm a"
      }
    DateTimeFormatter.ofPattern(pattern, locale).format(syncedDateTime)
  } catch (_: DateTimeException) {
    null
  }
}

private const val MAX_FOUR_DIGIT_YEAR = 9999
