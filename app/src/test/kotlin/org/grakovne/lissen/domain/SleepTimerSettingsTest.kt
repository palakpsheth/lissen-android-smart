package org.grakovne.lissen.domain

import org.grakovne.lissen.common.moshi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SleepTimerSettingsTest {
  @Test
  fun `disabled multipliers resolve neutral while thresholds keep resolving learned values`() {
    val settings =
      SleepTimerSettings.Default.copy(
        darkLuxBoost = LearnableFloat(manualValue = 1.30f, learnEnabled = true, enabled = false),
        brightLuxSlowdown = LearnableFloat(manualValue = 0.80f, learnEnabled = true, enabled = false),
        darkLuxThreshold = LearnableFloat(manualValue = 3.0f, learnEnabled = true, enabled = false),
      )
    val learned =
      SmartSleepLearnedState.Empty.copy(
        darkLuxBoost = 1.60f,
        brightLuxSlowdown = 0.70f,
        darkLuxThreshold = 9.0f,
      )

    val resolved = settings.resolve(learned)

    assertEquals(1.0f, resolved.darkLuxBoost, 1e-6f)
    assertEquals(1.0f, resolved.brightLuxSlowdown, 1e-6f)
    assertEquals(9.0f, resolved.darkLuxThreshold, 1e-6f)
  }

  @Test
  fun `enabled multiplier still prefers its learned value`() {
    val settings =
      SleepTimerSettings.Default.copy(
        darkLuxBoost = LearnableFloat(manualValue = 1.30f, learnEnabled = true),
      )

    assertEquals(1.60f, settings.resolve(SmartSleepLearnedState.Empty.copy(darkLuxBoost = 1.60f)).darkLuxBoost, 1e-6f)
  }

  @Test
  fun `re-enabling a signal restores its retained learned value`() {
    val off = SleepTimerSettings.Default.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, false)
    val learned = SmartSleepLearnedState.Empty.copy(dndBoost = 1.40f)

    assertEquals(1.0f, off.resolve(learned).dndBoost, 1e-6f)
    assertEquals(1.40f, off.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, true).resolve(learned).dndBoost, 1e-6f)
  }

  @Test
  fun `isLearnActive requires both enabled and learnEnabled`() {
    assertFalse(LearnableFloat(1f, learnEnabled = true, enabled = false).isLearnActive)
    assertFalse(LearnableFloat(1f, learnEnabled = false, enabled = true).isLearnActive)
    assertTrue(LearnableFloat(1f, learnEnabled = true, enabled = true).isLearnActive)
  }

  @Test
  fun `withThresholdEnabled flips only the named multiplier in both directions`() {
    val off = SleepTimerSettings.Default.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, false)

    assertFalse(off.dndBoost.enabled)
    assertTrue(off.dndBoost.learnEnabled)
    assertTrue(off.chargingBoost.enabled)
    assertTrue(off.darkLuxBoost.enabled)
    assertTrue(off.darkLuxThreshold.enabled)
    assertTrue(off.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, true).dndBoost.enabled)
  }

  @Test
  fun `the projection cap defaults to on at two hours`() {
    assertTrue(SleepTimerSettings.Default.maxProjectionEnabled)
    assertEquals(120, SleepTimerSettings.Default.maxProjectionMinutes)
    assertEquals(120, SleepTimerSettings().resolve().maxProjectionSeconds?.div(60))
  }

  @Test
  fun `the projection cap is clamped and off resolves to no cap`() {
    assertEquals(15, SleepTimerSettings(maxProjectionMinutes = 5).clamped().maxProjectionMinutes)
    assertEquals(480, SleepTimerSettings(maxProjectionMinutes = 10_000).clamped().maxProjectionMinutes)
    assertNull(SleepTimerSettings(maxProjectionEnabled = false).resolve().maxProjectionSeconds)
    assertEquals(7_200, SleepTimerSettings().resolve().maxProjectionSeconds)
  }

  @Test
  fun `a stored setting without the field reads the default`() {
    val legacy = """{"scheduleEnabled":true,"fadeEnabled":false}"""

    val migrated = moshi.adapter(SleepTimerSettings::class.java).fromJson(legacy)!!
    assertTrue(migrated.maxProjectionEnabled)
    assertEquals(120, migrated.maxProjectionMinutes)
  }

  @Test
  fun `an explicit disabled flag is off and keeps the minutes`() {
    val json = """{"maxProjectionEnabled":false,"maxProjectionMinutes":90}"""
    val settings = moshi.adapter(SleepTimerSettings::class.java).fromJson(json)!!

    assertEquals(false, settings.maxProjectionEnabled)
    assertEquals(90, settings.maxProjectionMinutes)
    assertNull(settings.resolve().maxProjectionSeconds)
  }

  @Test
  fun `reset chime defaults to enabled with soft chime at 35 percent volume`() {
    assertEquals(0.05f, SleepTimerSettings.MIN_RESET_CHIME_VOLUME, 1e-6f)
    assertEquals(1.00f, SleepTimerSettings.MAX_RESET_CHIME_VOLUME, 1e-6f)
    assertEquals(0.35f, SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME, 1e-6f)
    assertTrue(SleepTimerSettings.Default.resetChimeEnabled)
    assertEquals(ResetChimeSound.SOFT_CHIME, SleepTimerSettings.Default.resetChimeSound)
    assertEquals(0.35f, SleepTimerSettings.Default.resetChimeVolume, 1e-6f)
  }

  @Test
  fun `reset chime volume clamping handles non-finite and out-of-range values`() {
    val nanClamped = SleepTimerSettings(resetChimeVolume = Float.NaN).clamped()
    assertEquals(SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME, nanClamped.resetChimeVolume, 1e-6f)
    assertTrue(moshi.adapter(SleepTimerSettings::class.java).toJson(nanClamped).contains("\"resetChimeVolume\":0.35"))

    assertEquals(
      SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
      SleepTimerSettings(resetChimeVolume = Float.POSITIVE_INFINITY).clamped().resetChimeVolume,
      1e-6f,
    )
    assertEquals(
      SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
      SleepTimerSettings(resetChimeVolume = Float.NEGATIVE_INFINITY).clamped().resetChimeVolume,
      1e-6f,
    )
    assertEquals(
      SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
      SleepTimerSettings(resetChimeVolume = -1f).clamped().resetChimeVolume,
      1e-6f,
    )
    assertEquals(
      SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
      SleepTimerSettings(resetChimeVolume = 0f).clamped().resetChimeVolume,
      1e-6f,
    )
    assertEquals(
      SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
      SleepTimerSettings(resetChimeVolume = 5f).clamped().resetChimeVolume,
      1e-6f,
    )
    assertEquals(
      0.70f,
      SleepTimerSettings(resetChimeVolume = 0.70f).clamped().resetChimeVolume,
      1e-6f,
    )
  }

  @Test
  fun `legacy json without reset chime fields reads defaults`() {
    val legacy = """{"scheduleEnabled":true,"fadeEnabled":false}"""
    val parsed = moshi.adapter(SleepTimerSettings::class.java).fromJson(legacy)!!

    assertTrue(parsed.resetChimeEnabled)
    assertEquals(ResetChimeSound.SOFT_CHIME, parsed.resetChimeSound)
    assertEquals(0.35f, parsed.resetChimeVolume, 1e-6f)
  }

  @Test
  fun `explicit disabled reset chime flag retains sound and volume`() {
    val json = """{"resetChimeEnabled":false,"resetChimeSound":"WARM_BELL","resetChimeVolume":0.70}"""
    val parsed = moshi.adapter(SleepTimerSettings::class.java).fromJson(json)!!

    assertFalse(parsed.resetChimeEnabled)
    assertEquals(ResetChimeSound.WARM_BELL, parsed.resetChimeSound)
    assertEquals(0.70f, parsed.resetChimeVolume, 1e-6f)

    val resolved = parsed.resolve()
    assertFalse(resolved.resetChimeEnabled)
    assertEquals(ResetChimeSound.WARM_BELL, resolved.resetChimeSound)
    assertEquals(0.70f, resolved.resetChimeVolume, 1e-6f)
  }

  @Test
  fun `resolve propagates reset chime fields and clamps volume`() {
    val defaultResolved = SleepTimerSettings.Default.resolve()
    assertTrue(defaultResolved.resetChimeEnabled)
    assertEquals(ResetChimeSound.SOFT_CHIME, defaultResolved.resetChimeSound)
    assertEquals(0.35f, defaultResolved.resetChimeVolume, 1e-6f)

    val customResolved =
      SleepTimerSettings(
        resetChimeEnabled = false,
        resetChimeSound = ResetChimeSound.WOOD_TAP,
        resetChimeVolume = 5f,
      ).resolve()
    assertFalse(customResolved.resetChimeEnabled)
    assertEquals(ResetChimeSound.WOOD_TAP, customResolved.resetChimeSound)
    assertEquals(SleepTimerSettings.MAX_RESET_CHIME_VOLUME, customResolved.resetChimeVolume, 1e-6f)

    val nanResolved = SleepTimerSettings(resetChimeVolume = Float.NaN).resolve()
    assertEquals(SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME, nanResolved.resetChimeVolume, 1e-6f)
  }
}
