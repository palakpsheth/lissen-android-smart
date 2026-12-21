package org.grakovne.lissen.playback.service

import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.TravelContextProvider
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DefaultTimerActivator
  @Inject
  constructor(
    private val preferences: PlaybackPreferences,
    private val travelContextProvider: TravelContextProvider,
  ) {
    /**
     * Set by an explicit cancel and cleared by a book open, an expiry or a new manual choice.
     * It is the only memory: whether to arm is otherwise a function of the current state.
     */
    private var explicitlyCancelled = false

    fun isEligible(): Boolean = !explicitlyCancelled

    fun onPlaybackStarted(
      bookId: String?,
      applyTimer: (TimerOption) -> Boolean,
    ): Boolean {
      if (explicitlyCancelled) return false

      val option = preferences.getEffectiveTimerOption(bookId) ?: return false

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
        Timber.d("Default timer arming skipped: driving suppression active (bookId=$bookId)")
        return false
      }

      return applyTimer(option)
    }

    fun onTimerManuallySet(option: TimerOption?) {
      explicitlyCancelled = option == null
    }

    fun onTimerExpired() {
      explicitlyCancelled = false
    }

    fun onNewBookPrepared() {
      explicitlyCancelled = false
    }
  }
