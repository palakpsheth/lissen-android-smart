package org.grakovne.lissen.playback.service

import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.TravelContextProvider
import java.time.Clock
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DefaultTimerActivator
  @Inject
  constructor(
    private val preferences: PlaybackPreferences,
    private val clock: Clock,
    private val travelContextProvider: TravelContextProvider,
  ) {
    private var pending = true
    private var isNewBook = true

    fun isPending(): Boolean = pending

    fun onPlaybackStarted(
      bookId: String?,
      applyTimer: (TimerOption) -> Unit,
    ) {
      if (!pending) return

      val bookOption = bookId?.let(preferences::getPerBookTimerOption)
      val option =
        when {
          // a remembered per-book timer belongs to opening the book, not to every resume
          bookOption != null && isNewBook -> {
            bookOption
          }

          bookOption != null -> {
            pending = false
            return
          }

          else -> {
            preferences.getDefaultTimerOption() ?: run {
              pending = false
              return
            }
          }
        }

      val learned = preferences.getSmartSleepLearnedState()
      val resolved = preferences.getSleepTimerSettings().resolve(learned)
      val localMinuteNow = ZonedDateTime.now(clock).let { it.hour * MINUTES_PER_HOUR + it.minute }

      // an explicit per-book choice bypasses bedtime gating; the app default keeps it
      if (bookOption == null && resolved.scheduleEnabled && !resolved.isWithinSchedule(localMinuteNow)) {
        return
      }

      if (
        travelContextProvider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = false,
          pressureHpa = null,
          localGroundHpa = learned.localGroundPressureHpa,
        )
      ) {
        return
      }

      pending = false
      isNewBook = false
      applyTimer(option)
    }

    fun onTimerManuallySet() {
      pending = false
      isNewBook = false
    }

    fun onTimerExpired() {
      pending = true
    }

    fun onNewBookPrepared() {
      pending = true
      isNewBook = true
    }

    fun millisUntilScheduleStart(
      now: ZonedDateTime,
      settings: SleepTimerSettings,
      learned: SmartSleepLearnedState = SmartSleepLearnedState.Empty,
    ): Long? {
      val resolved = settings.resolve(learned)
      if (!resolved.scheduleEnabled) return null
      if (resolved.scheduleStartMinutes == resolved.scheduleEndMinutes) return null

      val localMinuteNow = now.hour * MINUTES_PER_HOUR + now.minute
      if (resolved.isWithinSchedule(localMinuteNow)) return null

      val startTime =
        LocalTime.of(
          resolved.scheduleStartMinutes / MINUTES_PER_HOUR,
          resolved.scheduleStartMinutes % MINUTES_PER_HOUR,
        )
      val todayStart = now.toLocalDate().atTime(startTime).atZone(now.zone)
      val nextStart =
        when {
          todayStart.isAfter(now) -> {
            todayStart
          }

          todayStart.withLaterOffsetAtOverlap().isAfter(now) -> {
            todayStart.withLaterOffsetAtOverlap()
          }

          else -> {
            now
              .toLocalDate()
              .plusDays(1)
              .atTime(startTime)
              .atZone(now.zone)
          }
        }
      return Duration.between(now, nextStart).toMillis().coerceAtLeast(1L)
    }

    private companion object {
      private const val MINUTES_PER_HOUR = 60
    }
  }
