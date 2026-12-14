package org.grakovne.lissen.ui.screens.settings.composable

import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SmartSleepMultiplierCatalogTest {
  @Test
  fun `defaults report every signal learning and none learned`() {
    assertEquals(
      MultiplierSummary(total = 14, learning = 14, learned = 0),
      multiplierSummary(SleepTimerSettings.Default, SmartSleepLearnedState.Empty),
    )
  }

  @Test
  fun `turning a signal off drops it from the learning count`() {
    val settings = SleepTimerSettings.Default.withThresholdEnabled(SmartSleepThresholdKey.DND_BOOST, false)

    assertEquals(
      MultiplierSummary(total = 14, learning = 13, learned = 0),
      multiplierSummary(settings, SmartSleepLearnedState.Empty),
    )
  }

  @Test
  fun `pausing learning keeps the signal on but stops counting it as learning`() {
    val settings =
      SleepTimerSettings.Default.copy(
        darkLuxBoost = LearnableFloat(manualValue = 1.15f, learnEnabled = false),
      )

    assertEquals(
      MultiplierSummary(total = 14, learning = 13, learned = 0),
      multiplierSummary(settings, SmartSleepLearnedState.Empty),
    )
  }

  @Test
  fun `learned values are counted separately from learning signals`() {
    val learned = SmartSleepLearnedState.Empty.copy(darkLuxBoost = 1.30f, chargingBoost = 1.10f)

    assertEquals(
      MultiplierSummary(total = 14, learning = 14, learned = 2),
      multiplierSummary(SleepTimerSettings.Default, learned),
    )
  }

  @Test
  fun `every catalog key can be turned off individually`() {
    MULTIPLIER_DESCRIPTORS.forEach { descriptor ->
      val settings = SleepTimerSettings.Default.withThresholdEnabled(descriptor.key, false)

      assertEquals(
        listOf(descriptor.key),
        MULTIPLIER_DESCRIPTORS.filter { !it.param(settings).enabled }.map { it.key },
      )
    }
  }
}
