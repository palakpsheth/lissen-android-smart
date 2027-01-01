package org.grakovne.lissen.ui.screens.settings.composable

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LicenseFooterFormatTest {
  @Test
  fun `debug app name and debug version name deduplicate suffix`() {
    assertEquals(
      "Lissen Smart 1.14.4-smart.3 (DEBUG)",
      formatAppVersionLine("Lissen Smart (DEBUG)", "1.14.4-smart.3 (DEBUG)"),
    )
  }

  @Test
  fun `release app name and version name join with single space`() {
    assertEquals(
      "Lissen Smart 1.14.4-smart.3",
      formatAppVersionLine("Lissen Smart", "1.14.4-smart.3"),
    )
  }

  @Test
  fun `minified test version suffix is preserved`() {
    assertEquals(
      "Lissen Smart 1.14.4-smart.3 (MINIFIED TEST)",
      formatAppVersionLine("Lissen Smart", "1.14.4-smart.3 (MINIFIED TEST)"),
    )
  }

  @Test
  fun `debug app name without debug version suffix keeps app name`() {
    assertEquals(
      "Lissen Smart (DEBUG) 1.14.4-smart.3",
      formatAppVersionLine("Lissen Smart (DEBUG)", "1.14.4-smart.3"),
    )
  }
}
