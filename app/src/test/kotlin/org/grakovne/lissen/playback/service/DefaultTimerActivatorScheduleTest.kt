package org.grakovne.lissen.playback.service

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.ZonedDateTime

class DefaultTimerActivatorScheduleTest {
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val defaultOption = DurationTimerOption(30)

  private lateinit var activator: DefaultTimerActivator

  @BeforeEach
  fun setUp() {
    every { preferences.getEffectiveTimerOption(any()) } returns defaultOption
    every { preferences.getSleepTimerSettings() } returns SleepTimerSettings.Default
    every { preferences.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false

    activator = DefaultTimerActivator(preferences, travelContextProvider)
  }

  @Test
  fun `arms the default timer when the bedtime schedule is enabled`() {
    val nowMinute = ZonedDateTime.now().let { it.hour * 60 + it.minute }
    every { preferences.getSleepTimerSettings() } returns
      SleepTimerSettings.Default.copy(
        scheduleEnabled = true,
        // a window that excludes the current time, so a reintroduced gate would fail this test
        scheduleStartMinutes = LearnableInt((nowMinute + 120) % 1440, learnEnabled = false),
        scheduleEndMinutes = LearnableInt((nowMinute + 180) % 1440, learnEnabled = false),
      )

    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted(null) { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
  }

  @Test
  fun `resolves on every call and leaves single-arming to the repository`() {
    // supersedes `arms only once until the timer expires or a new book is prepared`:
    // the old pending latch made the second call a no-op; MediaRepository now arms only
    // while _timerOption == null, so the activator itself must stay stateless.
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted(null) { applied.add(it) }
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertEquals(2, applied.size)
  }

  @Test
  fun `driving suppression applies nothing and arms once driving ends`() {
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns true
    val learned = SmartSleepLearnedState(localGroundPressureHpa = 1008f)
    every { preferences.getSmartSleepLearnedState() } returns learned

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isEligible())
    verifyDrivingSuppressionQuery(learned)

    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
  }

  @Test
  fun `a manual cancel prevents arming until an expiry or a new book`() {
    val applied = mutableListOf<TimerOption>()

    activator.onTimerManuallySet(null)
    assertFalse(activator.isEligible())

    activator.onPlaybackStarted(null) { applied.add(it) }
    assertTrue(applied.isEmpty())

    activator.onTimerExpired()
    activator.onPlaybackStarted(null) { applied.add(it) }
    assertEquals(1, applied.size)
  }

  @Test
  fun `a manual non-null set keeps the resolver eligible`() {
    activator.onTimerManuallySet(DurationTimerOption(10))

    assertTrue(activator.isEligible())
  }

  @Test
  fun `a missing option applies nothing and stays eligible for a later one`() {
    // supersedes `missing default timer clears pending and expiry or new book resets pending`:
    // a missing default is not a user decision, so it must not suppress a later one.
    every { preferences.getEffectiveTimerOption(any()) } returns null
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted(null) { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isEligible())

    every { preferences.getEffectiveTimerOption(any()) } returns defaultOption
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
  }

  private fun verifyDrivingSuppressionQuery(learned: SmartSleepLearnedState) {
    verify {
      travelContextProvider.isDrivingSuppressed(
        resolved = SleepTimerSettings.Default.resolve(learned),
        onCellular = false,
        pressureHpa = null,
        localGroundHpa = 1008f,
        speedKmh = null,
      )
    }
  }
}
