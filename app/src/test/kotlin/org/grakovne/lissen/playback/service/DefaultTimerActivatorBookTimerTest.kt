package org.grakovne.lissen.playback.service

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class DefaultTimerActivatorBookTimerTest {
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val bedtimeClock = Clock.fixed(Instant.parse("2026-12-14T23:00:00Z"), ZoneOffset.UTC)

  @BeforeEach
  fun setUp() {
    every { preferences.getPerBookTimerOption(any()) } returns null
    every { preferences.getSleepTimerSettings() } returns SleepTimerSettings.Default
    every { preferences.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty
  }

  @Test
  fun `applies the per-book option even when the app default is null`() {
    every { preferences.getPerBookTimerOption("book-1") } returns DurationTimerOption(15)
    every { preferences.getDefaultTimerOption() } returns null
    val activator = DefaultTimerActivator(preferences, bedtimeClock, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied += it }

    assertEquals(1, applied.size)
    assertEquals(15, (applied.single() as DurationTimerOption).duration)
    verify(exactly = 0) { preferences.getDefaultTimerOption() }
  }

  @Test
  fun `a per-book timer applies outside the bedtime window while the default does not`() {
    every { preferences.getPerBookTimerOption("book-1") } returns SmartTimerOption
    every { preferences.getDefaultTimerOption() } returns DurationTimerOption(30)
    val daytimeClock = Clock.fixed(Instant.parse("2026-12-14T14:00:00Z"), ZoneOffset.UTC)

    val perBook = DefaultTimerActivator(preferences, daytimeClock, travelContextProvider)
    val applied = mutableListOf<TimerOption>()
    perBook.onPlaybackStarted("book-1") { applied += it }
    assertEquals(SmartTimerOption, applied.single())

    val defaultOnly = DefaultTimerActivator(preferences, daytimeClock, travelContextProvider)
    val notApplied = mutableListOf<TimerOption>()
    defaultOnly.onPlaybackStarted("book-2") { notApplied += it }
    assertTrue(notApplied.isEmpty())
  }

  @Test
  fun `a new book resolves its own option instead of the previous book's`() {
    every { preferences.getPerBookTimerOption("book-1") } returns SmartTimerOption
    every { preferences.getPerBookTimerOption("book-2") } returns DurationTimerOption(10)
    val activator = DefaultTimerActivator(preferences, bedtimeClock, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied += it }
    activator.onNewBookPrepared()
    activator.onPlaybackStarted("book-2") { applied += it }

    assertEquals(2, applied.size)
    assertEquals(SmartTimerOption, applied[0])
    assertEquals(10, (applied[1] as DurationTimerOption).duration)
  }

  @Test
  fun `stays pending and applies nothing when no effective option exists`() {
    every { preferences.getPerBookTimerOption("book-1") } returns null
    every { preferences.getDefaultTimerOption() } returns null
    val activator = DefaultTimerActivator(preferences, bedtimeClock, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied += it }

    assertTrue(applied.isEmpty())
    assertFalse(activator.isPending())
  }

  @Test
  fun `an expired per-book timer is not re-armed on resume until the book is reopened`() {
    every { preferences.getPerBookTimerOption("book-1") } returns DurationTimerOption(15)
    val activator = DefaultTimerActivator(preferences, bedtimeClock, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied += it }
    activator.onTimerExpired()
    activator.onPlaybackStarted("book-1") { applied += it }
    activator.onPlaybackStarted("book-1") { applied += it }
    activator.onNewBookPrepared()
    activator.onPlaybackStarted("book-1") { applied += it }

    assertEquals(2, applied.size)
  }

  @Test
  fun `a manually set timer is not re-armed after expiry until the book is reopened`() {
    every { preferences.getPerBookTimerOption("book-1") } returns null
    every { preferences.getDefaultTimerOption() } returns null
    val activator = DefaultTimerActivator(preferences, bedtimeClock, travelContextProvider)

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied += it }

    // the user now picks a timer, which the player saves for this book
    every { preferences.getPerBookTimerOption("book-1") } returns DurationTimerOption(15)
    activator.onTimerManuallySet()
    activator.onTimerExpired()
    activator.onPlaybackStarted("book-1") { applied += it }

    assertTrue(applied.isEmpty())
  }
}
