package org.grakovne.lissen.persistence.preferences

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PlaybackPreferencesBookTimerTest {
  private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
  private val sharedPreferences = mockk<SharedPreferences>(relaxed = true)
  private val context = mockk<Context>(relaxed = true)
  private lateinit var preferences: PlaybackPreferences

  @BeforeEach
  fun setup() {
    every { context.getSharedPreferences(any(), any()) } returns sharedPreferences
    every { sharedPreferences.edit() } returns editor
    every { editor.remove(any()) } returns editor
    every { editor.commit() } returns true
    preferences = PlaybackPreferences(SecurePreferenceStore(context), LibraryPreferences(SecurePreferenceStore(context)))
  }

  @Test
  fun `reads a duration option per book`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns
      """{"book-1":{"type":"duration","minutes":30}}"""

    assertEquals(30, (preferences.getPerBookTimerOption("book-1") as DurationTimerOption).duration)
    assertNull(preferences.getPerBookTimerOption("book-2"))
  }

  @Test
  fun `saves and reads back a non-null option`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns null

    preferences.savePerBookTimerOption("book-1", SmartTimerOption)

    verify { editor.putString("book_sleep_timer", """{"book-1":{"type":"smart"}}""") }
  }

  @Test
  fun `effective option prefers the book entry over the app default`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns """{"book-1":{"type":"smart"}}"""
    every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"duration","minutes":60}"""

    assertEquals(SmartTimerOption, preferences.getEffectiveTimerOption("book-1"))
  }

  @Test
  fun `effective option falls back to the app default when the book has none`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns null
    every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"duration","minutes":60}"""

    assertEquals(
      DurationTimerOption(60).duration,
      (preferences.getEffectiveTimerOption("book-1") as DurationTimerOption).duration,
    )
    assertEquals(
      DurationTimerOption(60).duration,
      (preferences.getEffectiveTimerOption(null) as DurationTimerOption).duration,
    )
  }

  @Test
  fun `saving null removes only that book entry`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns
      """{"book-1":{"type":"smart"},"book-2":{"type":"duration","minutes":10}}"""

    preferences.savePerBookTimerOption("book-1", null)

    verify { editor.putString("book_sleep_timer", match { it.contains("book-2") && !it.contains("book-1") }) }
  }

  @Test
  fun `unknown timer type reads as null but keeps other books`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns
      """{"book-1":{"type":"bogus"},"book-2":{"type":"duration","minutes":10}}"""

    assertNull(preferences.getPerBookTimerOption("book-1"))
    assertEquals(10, (preferences.getPerBookTimerOption("book-2") as DurationTimerOption).duration)
  }

  @Test
  fun `malformed raw JSON falls back to the app default`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns "not json"
    every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"smart"}"""

    assertEquals(SmartTimerOption, preferences.getEffectiveTimerOption("book-1"))
  }

  @Test
  fun `unknown book type falls back to the app default`() {
    every { sharedPreferences.getString("book_sleep_timer", null) } returns """{"book-1":{"type":"bogus"}}"""
    every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"duration","minutes":60}"""

    assertEquals(
      60,
      (preferences.getEffectiveTimerOption("book-1") as DurationTimerOption).duration,
    )
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `default timer flow emits the new option when the preference changes`() =
    runTest {
      val fake = FakeSharedPreferences()
      every { context.getSharedPreferences(any(), any()) } returns fake
      val local = PlaybackPreferences(SecurePreferenceStore(context), LibraryPreferences(SecurePreferenceStore(context)))

      val values = mutableListOf<TimerOption?>()
      val job =
        launch(UnconfinedTestDispatcher(testScheduler)) {
          local.defaultTimerOptionFlow.collect { values += it }
        }

      local.saveDefaultTimerOption(SmartTimerOption)
      runCurrent()
      job.cancel()

      assertEquals(listOf<TimerOption?>(null, SmartTimerOption), values)
    }
}
