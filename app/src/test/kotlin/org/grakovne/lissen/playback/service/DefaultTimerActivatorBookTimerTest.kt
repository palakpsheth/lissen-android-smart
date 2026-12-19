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

class DefaultTimerActivatorBookTimerTest {
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)

  @BeforeEach
  fun setUp() {
    every { preferences.getEffectiveTimerOption(any()) } returns null
    every { preferences.getSleepTimerSettings() } returns SleepTimerSettings.Default
    every { preferences.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false
  }

  @Test
  fun `applies the effective option for the book`() {
    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(1, applied.size)
    assertEquals(15, (applied.single() as DurationTimerOption).duration)
    verify { preferences.getEffectiveTimerOption("book-1") }
  }

  @Test
  fun `the bedtime schedule does not gate arming`() {
    val nowMinute = ZonedDateTime.now().let { it.hour * 60 + it.minute }
    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)
    every { preferences.getSleepTimerSettings() } returns
      SleepTimerSettings.Default.copy(
        scheduleEnabled = true,
        scheduleStartMinutes = LearnableInt((nowMinute + 120) % 1440, learnEnabled = false),
        scheduleEndMinutes = LearnableInt((nowMinute + 180) % 1440, learnEnabled = false),
      )
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(1, applied.size)
  }

  @Test
  fun `an expired timer re-arms on the next playback start`() {
    // supersedes `an expired per-book timer is not re-armed on resume until the book is reopened`
    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }
    activator.onTimerExpired()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(2, applied.size)
  }

  @Test
  fun `a manual cancel suppresses arming until the book is reopened`() {
    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onTimerManuallySet(null)
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())

    activator.onNewBookPrepared()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(1, applied.size)
  }

  @Test
  fun `a manual timer set stays eligible across an expiry`() {
    // supersedes `a manually set timer is not re-armed after expiry until the book is reopened`
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    activator.onTimerManuallySet(DurationTimerOption(20))
    assertTrue(activator.isEligible())

    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(20)
    activator.onTimerExpired()

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(20, (applied.single() as DurationTimerOption).duration)
  }

  @Test
  fun `a failed apply keeps the activator eligible`() {
    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = activator.onPlaybackStarted("book-1") { false }

    assertFalse(applied)
    assertTrue(activator.isEligible())
  }

  @Test
  fun `a missing option applies nothing and stays eligible for a later one`() {
    // supersedes `missing default timer clears pending and expiry or new book resets pending`
    val activator = DefaultTimerActivator(preferences, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isEligible())

    every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(10)
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(1, applied.size)
  }
}
