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
}
