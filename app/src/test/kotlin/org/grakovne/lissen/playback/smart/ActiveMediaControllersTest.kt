package org.grakovne.lissen.playback.smart

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ActiveMediaControllersTest {
  @Test
  fun `clear resets connected Android Auto controllers to false`() {
    val controllers = ActiveMediaControllers()
    controllers.onConnected("com.google.android.projection.gearhead")
    controllers.onConnected("com.google.android.projection.gearhead")
    controllers.onConnected("com.google.android.gms.car")
    assertTrue(controllers.isAndroidAutoConnected())

    controllers.clear()

    assertFalse(controllers.isAndroidAutoConnected())
  }
}
