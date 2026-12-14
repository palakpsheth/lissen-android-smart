package org.grakovne.lissen.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
}
