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
    every { preferences.getDefaultTimerOption() } returns defaultOption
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
    assertFalse(activator.isPending())
  }

  @Test
  fun `arms only once until the timer expires or a new book is prepared`() {
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted(null) { applied.add(it) }
    activator.onPlaybackStarted(null) { applied.add(it) }
    assertEquals(1, applied.size)

    activator.onTimerExpired()
    activator.onPlaybackStarted(null) { applied.add(it) }
    assertEquals(2, applied.size)

    activator.onNewBookPrepared()
    activator.onPlaybackStarted(null) { applied.add(it) }
    assertEquals(3, applied.size)
  }

  @Test
  fun `CarMode or driving suppression keeps pending true and arms once driving ends`() {
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns true
    val learned = SmartSleepLearnedState(localGroundPressureHpa = 1008f)
    every { preferences.getSmartSleepLearnedState() } returns learned

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isPending())
    verifyDrivingSuppressionQuery(learned)

    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false
    activator.onPlaybackStarted(null) { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
    assertFalse(activator.isPending())
  }

  @Test
  fun `manual timer prevents re-arming`() {
    val applied = mutableListOf<TimerOption>()

    activator.onTimerManuallySet()
    assertFalse(activator.isPending())

    activator.onPlaybackStarted(null) { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertFalse(activator.isPending())
  }

  @Test
  fun `missing default timer clears pending and expiry or new book resets pending`() {
    every { preferences.getDefaultTimerOption() } returns null
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted(null) { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertFalse(activator.isPending())

    activator.onTimerExpired()
    assertTrue(activator.isPending())

    activator.onTimerManuallySet()
    assertFalse(activator.isPending())

    activator.onNewBookPrepared()
    assertTrue(activator.isPending())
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
