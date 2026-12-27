package org.grakovne.lissen.persistence.preferences

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.SmartTimerOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PlaybackPreferencesSleepTimerSettingsTest {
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

  @Nested
  inner class GetSleepTimerSettings {
    @Test
    fun `returns Default when no preference stored`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns null
      assertEquals(SleepTimerSettings.Default, preferences.getSleepTimerSettings())
    }

    @Test
    fun `returns parsed value for legacy 2-field json format`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":45}"""
      assertEquals(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45), preferences.getSleepTimerSettings())
    }

    @Test
    fun `applies kotlin defaults for absent fields`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeSeconds":20}"""
      assertEquals(SleepTimerSettings(fadeEnabled = false, fadeSeconds = 20), preferences.getSleepTimerSettings())
    }

    @Test
    fun `falls back to AmbientSoundMode OFF for unknown enum value without resetting settings`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":35,"ambientSoundMode":"FUTURE_OCEAN"}"""

      val result = preferences.getSleepTimerSettings()

      assertEquals(true, result.fadeEnabled)
      assertEquals(35, result.fadeSeconds)
      assertEquals(AmbientSoundMode.OFF, result.ambientSoundMode)
      verify(exactly = 0) { editor.remove("sleep_timer_settings") }
    }

    @Test
    fun `returns reset chime defaults for legacy 2-field 30s fade json`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":30}"""

      val result = preferences.getSleepTimerSettings()

      assertEquals(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 30), result)
      assertTrue(result.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, result.resetChimeSound)
      assertEquals(0.35f, result.resetChimeVolume, 1e-6f)
      verify(exactly = 0) { editor.remove("sleep_timer_settings") }
    }

    @Test
    fun `returns reset chime defaults for pre-chime smart sleep json`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":25,"maxProjectionEnabled":false,"maxProjectionMinutes":180,"scheduleEnabled":true,"shakeToExtendInFade":true,"ambientSoundMode":"BROWN_NOISE","ambientSoundMinutes":15,"ambientSoundVolume":0.25}"""

      val result = preferences.getSleepTimerSettings()

      assertTrue(result.fadeEnabled)
      assertEquals(25, result.fadeSeconds)
      assertFalse(result.maxProjectionEnabled)
      assertEquals(180, result.maxProjectionMinutes)
      assertEquals(AmbientSoundMode.BROWN_NOISE, result.ambientSoundMode)
      assertTrue(result.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, result.resetChimeSound)
      assertEquals(0.35f, result.resetChimeVolume, 1e-6f)
      verify(exactly = 0) { editor.remove("sleep_timer_settings") }
    }

    @Test
    fun `falls back to ResetChimeSound SOFT_CHIME for unknown enum value without clearing prefs`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":35,"resetChimeEnabled":false,"resetChimeSound":"FUTURE_GONG","resetChimeVolume":0.6}"""

      val result = preferences.getSleepTimerSettings()

      assertTrue(result.fadeEnabled)
      assertEquals(35, result.fadeSeconds)
      assertFalse(result.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, result.resetChimeSound)
      assertEquals(0.6f, result.resetChimeVolume, 1e-6f)
      verify(exactly = 0) { editor.remove("sleep_timer_settings") }
    }

    @Test
    fun `clamps fade seconds to the allowed range`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":999}"""
      assertEquals(SleepTimerSettings.MAX_FADE_SECONDS, preferences.getSleepTimerSettings().fadeSeconds)

      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":0}"""
      assertEquals(SleepTimerSettings.MIN_FADE_SECONDS, preferences.getSleepTimerSettings().fadeSeconds)
    }

    @Test
    fun `returns Default and clears preference for malformed json`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeSeconds":"many"}"""

      assertEquals(SleepTimerSettings.Default, preferences.getSleepTimerSettings())
      verify { editor.remove("sleep_timer_settings") }
      verify { editor.commit() }
    }

    @Test
    fun `returns Default and clears preference for truncated corrupt json`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":tru"""

      assertEquals(SleepTimerSettings.Default, preferences.getSleepTimerSettings())
      verify { editor.remove("sleep_timer_settings") }
      verify { editor.commit() }
    }
  }

  @Test
  fun `legacy json without enabled fields loads every signal as enabled`() {
    val adapter = moshi.adapter(SleepTimerSettings::class.java)
    val fullJson = adapter.toJson(SleepTimerSettings.Default)
    val legacyJson = fullJson.replace(",\"enabled\":true", "")

    assertFalse(legacyJson.contains("\"enabled\""), "Fixture still contains enabled fields: $legacyJson")
    val parsed = adapter.fromJson(legacyJson)!!

    assertTrue(parsed.darkLuxBoost.enabled)
    assertTrue(parsed.speakerLoudSlowdown.enabled)
  }

  @Nested
  inner class SaveSleepTimerSettings {
    @Test
    fun `writes json and commits`() {
      val jsonSlot = slot<String>()
      val expected = SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45)

      preferences.saveSleepTimerSettings(expected)

      verify { editor.putString("sleep_timer_settings", capture(jsonSlot)) }
      verify { editor.commit() }
      assertEquals(expected, moshi.adapter(SleepTimerSettings::class.java).fromJson(jsonSlot.captured))
    }

    @Test
    fun `clamps fade seconds before writing`() {
      val jsonSlot = slot<String>()

      preferences.saveSleepTimerSettings(SleepTimerSettings(fadeEnabled = false, fadeSeconds = 999))

      verify { editor.putString("sleep_timer_settings", capture(jsonSlot)) }
      val written = moshi.adapter(SleepTimerSettings::class.java).fromJson(jsonSlot.captured)
      assertEquals(SleepTimerSettings(fadeEnabled = false, fadeSeconds = 60), written)
    }

    @Test
    fun `round-trips reset chime settings and clamps volume on save`() {
      val fakePrefs = FakeSharedPreferences()
      val fakeContext = mockk<Context>(relaxed = true)
      every { fakeContext.getSharedPreferences(any(), any()) } returns fakePrefs
      val store = SecurePreferenceStore(fakeContext)
      val prefs = PlaybackPreferences(store, LibraryPreferences(store))

      val custom =
        SleepTimerSettings(
          resetChimeEnabled = false,
          resetChimeSound = ResetChimeSound.WARM_BELL,
          resetChimeVolume = 0.65f,
        )
      prefs.saveSleepTimerSettings(custom)
      val loaded = prefs.getSleepTimerSettings()

      assertEquals(custom, loaded)
      assertFalse(loaded.resetChimeEnabled)
      assertEquals(ResetChimeSound.WARM_BELL, loaded.resetChimeSound)
      assertEquals(0.65f, loaded.resetChimeVolume, 1e-6f)

      prefs.saveSleepTimerSettings(custom.copy(resetChimeVolume = Float.NaN))
      assertEquals(
        SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
        prefs.getSleepTimerSettings().resetChimeVolume,
        1e-6f,
      )
    }
  }

  @Nested
  inner class SmartSleepPreferencesAndLearnedState {
    @Test
    fun `round-trips SmartTimerOption via default timer preference`() {
      val fakePrefs = FakeSharedPreferences()
      val fakeContext = mockk<Context>(relaxed = true)
      every { fakeContext.getSharedPreferences(any(), any()) } returns fakePrefs
      val store = SecurePreferenceStore(fakeContext)
      val prefs = PlaybackPreferences(store, LibraryPreferences(store))

      prefs.saveDefaultTimerOption(SmartTimerOption)

      assertEquals(SmartTimerOption, prefs.getDefaultTimerOption())
      assertEquals("""{"type":"smart"}""", fakePrefs.getString("default_sleep_timer", null))
    }

    @Test
    fun `round-trips and resets learned thresholds and emits flows`() =
      runTest {
        val fakePrefs = FakeSharedPreferences()
        val fakeContext = mockk<Context>(relaxed = true)
        every { fakeContext.getSharedPreferences(any(), any()) } returns fakePrefs
        val store = SecurePreferenceStore(fakeContext)
        val prefs = PlaybackPreferences(store, LibraryPreferences(store))

        assertEquals(SleepTimerSettings.Default, prefs.sleepTimerSettingsFlow.first())
        assertEquals(SmartSleepLearnedState.Empty, prefs.smartSleepLearnedStateFlow.first())

        prefs.saveSmartSleepLearnedState(
          SmartSleepLearnedState(
            nightstandBaseMinutes = 200,
            canaryFadeSeconds = 60,
            darkLuxBoost = 1.40f,
          ),
        )

        val saved = prefs.getSmartSleepLearnedState()
        assertEquals(90, saved.nightstandBaseMinutes)
        assertEquals(60, saved.canaryFadeSeconds)
        assertEquals(1.40f, saved.darkLuxBoost)

        prefs.resetLearnedThreshold(SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES)
        val afterSingleReset = prefs.getSmartSleepLearnedState()
        assertNull(afterSingleReset.nightstandBaseMinutes)
        assertEquals(60, afterSingleReset.canaryFadeSeconds)

        prefs.resetAllLearnedThresholds()
        assertEquals(SmartSleepLearnedState.Empty, prefs.getSmartSleepLearnedState())
      }

    @Test
    fun `recovers from corrupted learned state json`() {
      every { sharedPreferences.getString("smart_sleep_learned_state", null) } returns """{corrupt"""

      assertEquals(SmartSleepLearnedState.Empty, preferences.getSmartSleepLearnedState())
      verify { editor.remove("smart_sleep_learned_state") }
      verify { editor.commit() }
    }

    @Test
    fun `tracks smart sleep permissions prompted flag`() {
      val fakePrefs = FakeSharedPreferences()
      val fakeContext = mockk<Context>(relaxed = true)
      every { fakeContext.getSharedPreferences(any(), any()) } returns fakePrefs
      val store = SecurePreferenceStore(fakeContext)
      val prefs = PlaybackPreferences(store, LibraryPreferences(store))

      assertFalse(prefs.wasSmartSleepPermissionsPromptedOnce())
      prefs.setSmartSleepPermissionsPromptedOnce(true)
      assertTrue(prefs.wasSmartSleepPermissionsPromptedOnce())
    }
  }
}
