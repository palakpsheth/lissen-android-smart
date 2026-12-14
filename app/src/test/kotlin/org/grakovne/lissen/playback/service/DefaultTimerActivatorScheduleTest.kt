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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class DefaultTimerActivatorScheduleTest {
  private val clockZone = ZoneId.of("UTC")
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val defaultOption = DurationTimerOption(30)

  private var currentTime: ZonedDateTime = ZonedDateTime.of(2026, 6, 15, 21, 45, 0, 0, clockZone)

  private val mutableClock =
    object : Clock() {
      override fun getZone(): ZoneId = clockZone

      override fun withZone(zone: ZoneId): Clock = this

      override fun instant(): Instant = currentTime.toInstant()
    }

  private lateinit var activator: DefaultTimerActivator

  @BeforeEach
  fun setUp() {
    every { preferences.getDefaultTimerOption() } returns defaultOption
    every { preferences.getPerBookTimerOption(any()) } returns null
    every { preferences.getSleepTimerSettings() } returns SleepTimerSettings.Default
    every { preferences.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false

    activator = DefaultTimerActivator(preferences, mutableClock, travelContextProvider)
  }

  @Test
  fun `outside bedtime window keeps pending true and computes exact 15-minute delay to 22_00`() {
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isPending())
    assertEquals(
      15 * 60_000L,
      activator.millisUntilScheduleStart(
        now = currentTime,
        settings = SleepTimerSettings.Default,
        learned = SmartSleepLearnedState.Empty,
      ),
    )
  }

  @Test
  fun `crossing into 22_00 arms timer once and clears pending`() {
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted("book-1") { applied.add(it) }
    assertTrue(applied.isEmpty())
    assertTrue(activator.isPending())

    currentTime = ZonedDateTime.of(2026, 6, 15, 22, 0, 0, 0, clockZone)
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
    assertFalse(activator.isPending())
    assertNull(
      activator.millisUntilScheduleStart(
        now = currentTime,
        settings = SleepTimerSettings.Default,
        learned = SmartSleepLearnedState.Empty,
      ),
    )

    activator.onPlaybackStarted("book-1") { applied.add(it) }
    assertEquals(1, applied.size)
  }

  @Test
  fun `millisUntilScheduleStart returns null when disabled, equal start and end, or already inside schedule`() {
    val disabled = SleepTimerSettings.Default.copy(scheduleEnabled = false)
    assertNull(activator.millisUntilScheduleStart(currentTime, disabled, SmartSleepLearnedState.Empty))

    val fullDay =
      SleepTimerSettings.Default.copy(
        scheduleStartMinutes = LearnableInt(1320),
        scheduleEndMinutes = LearnableInt(1320),
      )
    assertNull(activator.millisUntilScheduleStart(currentTime, fullDay, SmartSleepLearnedState.Empty))

    val learnedInside = SmartSleepLearnedState(scheduleStartMinutes = 21 * 60)
    assertNull(activator.millisUntilScheduleStart(currentTime, SleepTimerSettings.Default, learnedInside))

    val subMillisecondBeforeStart = ZonedDateTime.of(2026, 6, 15, 21, 59, 59, 999_999_999, clockZone)
    assertEquals(
      1L,
      activator.millisUntilScheduleStart(subMillisecondBeforeStart, SleepTimerSettings.Default, SmartSleepLearnedState.Empty),
    )

    val eveningAfterSameDayWindow = ZonedDateTime.of(2026, 6, 15, 18, 0, 0, 0, clockZone)
    val sameDaySettings =
      SleepTimerSettings.Default.copy(
        scheduleStartMinutes = LearnableInt(9 * 60),
        scheduleEndMinutes = LearnableInt(17 * 60),
      )
    assertEquals(
      15 * 3_600_000L,
      activator.millisUntilScheduleStart(eveningAfterSameDayWindow, sameDaySettings, SmartSleepLearnedState.Empty),
    )
  }

  @Test
  fun `CarMode or driving suppression keeps pending true and arms once driving ends`() {
    currentTime = ZonedDateTime.of(2026, 6, 15, 22, 30, 0, 0, clockZone)
    val learned = SmartSleepLearnedState(localGroundPressureHpa = 1008f)
    every { preferences.getSmartSleepLearnedState() } returns learned
    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns true

    val applied = mutableListOf<TimerOption>()
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertTrue(activator.isPending())
    verify {
      travelContextProvider.isDrivingSuppressed(
        resolved = SleepTimerSettings.Default.resolve(learned),
        onCellular = false,
        pressureHpa = null,
        localGroundHpa = 1008f,
        speedKmh = null,
      )
    }

    every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
    assertFalse(activator.isPending())
  }

  @Test
  fun `manual timer prevents re-arming when bedtime boundary arrives`() {
    val applied = mutableListOf<TimerOption>()

    activator.onTimerManuallySet()
    assertFalse(activator.isPending())

    currentTime = ZonedDateTime.of(2026, 6, 15, 22, 0, 0, 0, clockZone)
    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertFalse(activator.isPending())
  }

  @Test
  fun `missing default timer clears pending and expiry or new book resets pending`() {
    every { preferences.getDefaultTimerOption() } returns null
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertTrue(applied.isEmpty())
    assertFalse(activator.isPending())

    activator.onTimerExpired()
    assertTrue(activator.isPending())

    activator.onTimerManuallySet()
    assertFalse(activator.isPending())

    activator.onNewBookPrepared()
    assertTrue(activator.isPending())
  }

  @Test
  fun `disabled schedule arms timer immediately during daytime unless driving`() {
    currentTime = ZonedDateTime.of(2026, 6, 15, 14, 0, 0, 0, clockZone)
    every { preferences.getSleepTimerSettings() } returns SleepTimerSettings.Default.copy(scheduleEnabled = false)
    val applied = mutableListOf<TimerOption>()

    activator.onPlaybackStarted("book-1") { applied.add(it) }

    assertEquals(listOf<TimerOption>(defaultOption), applied)
    assertFalse(activator.isPending())
  }
}
