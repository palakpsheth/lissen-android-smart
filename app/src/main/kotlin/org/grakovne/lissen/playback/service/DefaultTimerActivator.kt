package org.grakovne.lissen.playback.service

import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.TravelContextProvider
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DefaultTimerActivator
  @Inject
  constructor(
    private val preferences: PlaybackPreferences,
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
  }
