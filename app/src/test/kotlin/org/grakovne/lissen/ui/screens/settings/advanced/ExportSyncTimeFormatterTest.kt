package org.grakovne.lissen.ui.screens.settings.advanced

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ExportSyncTimeFormatterTest {
  private val utc: ZoneId = ZoneId.of("UTC")
  private val now2026Ms: Long =
    ZonedDateTime
      .of(2026, 12, 22, 18, 0, 0, 0, utc)
      .toInstant()
      .toEpochMilli()

  @Test
  fun `zero and negative timestamps return null`() {
    assertNull(
      formatLastSyncedTimestamp(
        epochMs = 0L,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertNull(
      formatLastSyncedTimestamp(
        epochMs = -1L,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertNull(
      formatLastSyncedTimestamp(
        epochMs = Long.MIN_VALUE,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `overflow timestamp beyond four-digit year returns null`() {
    assertNull(
      formatLastSyncedTimestamp(
        epochMs = Long.MAX_VALUE,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `same-year timestamp omits year in both 24-hour and 12-hour formats`() {
    val afternoonMs =
      ZonedDateTime
        .of(2026, 12, 22, 14, 35, 0, 0, utc)
        .toInstant()
        .toEpochMilli()

    assertEquals(
      "Dec 22, 14:35",
      formatLastSyncedTimestamp(
        epochMs = afternoonMs,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Dec 22, 2:35 PM",
      formatLastSyncedTimestamp(
        epochMs = afternoonMs,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `midnight formats as 00_05 in 24-hour mode and 12_05 AM in 12-hour mode`() {
    val midnightMs =
      ZonedDateTime
        .of(2026, 3, 5, 0, 5, 0, 0, utc)
        .toInstant()
        .toEpochMilli()

    assertEquals(
      "Mar 5, 00:05",
      formatLastSyncedTimestamp(
        epochMs = midnightMs,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Mar 5, 12:05 AM",
      formatLastSyncedTimestamp(
        epochMs = midnightMs,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `past-year and future-year timestamps include four-digit year in 24-hour and 12-hour modes`() {
    val pastYearMs =
      ZonedDateTime
        .of(2025, 12, 31, 23, 45, 0, 0, utc)
        .toInstant()
        .toEpochMilli()
    val futureYearMs =
      ZonedDateTime
        .of(2027, 1, 1, 0, 5, 0, 0, utc)
        .toInstant()
        .toEpochMilli()

    assertEquals(
      "Dec 31, 2025, 23:45",
      formatLastSyncedTimestamp(
        epochMs = pastYearMs,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Dec 31, 2025, 11:45 PM",
      formatLastSyncedTimestamp(
        epochMs = pastYearMs,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Jan 1, 2027, 00:05",
      formatLastSyncedTimestamp(
        epochMs = futureYearMs,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Jan 1, 2027, 12:05 AM",
      formatLastSyncedTimestamp(
        epochMs = futureYearMs,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `uses caller zoneId for New Year boundary and formats 12_00 noon accurately`() {
    val laZone = ZoneId.of("America/Los_Angeles")
    // 2027-01-01T02:00:00Z is still 2026-12-31T18:00:00-08:00 in Los Angeles
    val nowUtc2027ButLa2026Ms =
      ZonedDateTime
        .of(2027, 1, 1, 2, 0, 0, 0, utc)
        .toInstant()
        .toEpochMilli()
    // 2026-12-31T12:00:00-08:00 (noon in Los Angeles, 20:00 UTC)
    val noonLaMs =
      ZonedDateTime
        .of(2026, 12, 31, 12, 0, 0, 0, laZone)
        .toInstant()
        .toEpochMilli()

    assertEquals(
      "Dec 31, 12:00 PM",
      formatLastSyncedTimestamp(
        epochMs = noonLaMs,
        is24Hour = false,
        nowEpochMs = nowUtc2027ButLa2026Ms,
        zoneId = laZone,
        locale = Locale.US,
      ),
    )
    assertEquals(
      "Dec 31, 12:00",
      formatLastSyncedTimestamp(
        epochMs = noonLaMs,
        is24Hour = true,
        nowEpochMs = nowUtc2027ButLa2026Ms,
        zoneId = laZone,
        locale = Locale.US,
      ),
    )
    // In UTC, now is 2027 while synced is 2026, so the year 2026 is included
    assertEquals(
      "Dec 31, 2026, 8:00 PM",
      formatLastSyncedTimestamp(
        epochMs = noonLaMs,
        is24Hour = false,
        nowEpochMs = nowUtc2027ButLa2026Ms,
        zoneId = utc,
        locale = Locale.US,
      ),
    )
  }

  @Test
  fun `honors localized patternOverride and patternResolver and falls back cleanly on unsupported ICU symbols`() {
    val dec22Ms =
      ZonedDateTime
        .of(2026, 12, 22, 14, 35, 0, 0, utc)
        .toInstant()
        .toEpochMilli()
    val pastYearMs =
      ZonedDateTime
        .of(2025, 12, 22, 14, 35, 0, 0, utc)
        .toInstant()
        .toEpochMilli()

    assertEquals(
      "22. Dez., 14:35",
      formatLastSyncedTimestamp(
        epochMs = dec22Ms,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.GERMANY,
        patternOverride = "d. MMM, HH:mm",
      ),
    )

    var requestedSkeleton: String? = null
    assertEquals(
      "2025年12月22日 14:35",
      formatLastSyncedTimestamp(
        epochMs = pastYearMs,
        is24Hour = true,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.JAPAN,
        patternResolver = { _, skeleton ->
          requestedSkeleton = skeleton
          "yyyy年M月d日 HH:mm"
        },
      ),
    )
    assertEquals("yMMMdHm", requestedSkeleton)

    // Unsupported DateTimeFormatter pattern letter 'I' falls back gracefully to default pattern
    assertEquals(
      "Dec 22, 2:35 PM",
      formatLastSyncedTimestamp(
        epochMs = dec22Ms,
        is24Hour = false,
        nowEpochMs = now2026Ms,
        zoneId = utc,
        locale = Locale.US,
        patternResolver = { _, _ -> "MMM d, I h:mm" },
      ),
    )
  }
}
