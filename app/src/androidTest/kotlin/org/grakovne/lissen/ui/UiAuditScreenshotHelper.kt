package org.grakovne.lissen.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.ui.theme.LissenTheme
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

internal fun execAuditShell(cmd: String) {
  val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
  val pfd = uiAutomation.executeShellCommand(cmd)
  ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
    val buffer = ByteArray(1024)
    while (stream.read(buffer) != -1) {
      // Drain shell output completely before returning.
    }
  }
}

internal fun setSystemFontScale(scale: Float) {
  execAuditShell("settings put system font_scale $scale")
  val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
  val deadline = System.currentTimeMillis() + 5_000L
  while (System.currentTimeMillis() < deadline) {
    if (abs(targetContext.resources.configuration.fontScale - scale) < 0.05f) {
      return
    }
    Thread.sleep(100L)
  }
  val actual = targetContext.resources.configuration.fontScale
  assertTrue("Expected system font_scale $scale within 5s, got $actual", abs(actual - scale) < 0.05f)
}

internal fun ComposeTestRule.captureUiAuditScreenshot(name: String) {
  waitForIdle()
  Thread.sleep(250L)
  val instrumentation = InstrumentationRegistry.getInstrumentation()
  val bitmap = instrumentation.uiAutomation.takeScreenshot()
  assertNotNull("uiAutomation.takeScreenshot() returned null for $name", bitmap)
  val dir = File(instrumentation.targetContext.getExternalFilesDir("ui-audit"), "screenshots")
  dir.mkdirs()
  val outFile = File(dir, "$name.png")
  FileOutputStream(outFile).use { stream ->
    assertTrue("Failed to compress $name.png", bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
  }
  assertTrue(
    "Screenshot $name.png missing or tiny (${outFile.length()} bytes)",
    outFile.exists() && outFile.length() > 1024L,
  )
}

internal fun ComposeTestRule.withThemedAuditActivity(
  fontScale: Float = 1.0f,
  orientation: Int = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
  initialScheme: ColorScheme = ColorScheme.LIGHT,
  content: @Composable () -> Unit,
  assertions: (MutableState<ColorScheme>) -> Unit,
) {
  setSystemFontScale(fontScale)
  val schemeState = mutableStateOf(initialScheme)
  ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
    val expectedOrientation =
      if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
        Configuration.ORIENTATION_LANDSCAPE
      } else {
        Configuration.ORIENTATION_PORTRAIT
      }
    scenario.onActivity { activity ->
      activity.requestedOrientation = orientation
    }
    var matched = false
    val deadline = System.currentTimeMillis() + 5_000L
    while (System.currentTimeMillis() < deadline) {
      scenario.onActivity { activity ->
        matched = activity.resources.configuration.orientation == expectedOrientation
      }
      if (matched) break
      Thread.sleep(100L)
    }
    assertTrue("Expected orientation $expectedOrientation within 5s", matched)
    scenario.onActivity { activity ->
      activity.setContent {
        LissenTheme(
          colorSchemePreference = schemeState.value,
          materialYouEnabled = false,
        ) {
          Surface(modifier = Modifier.fillMaxSize()) {
            content()
          }
        }
      }
    }
    waitForIdle()
    assertions(schemeState)
  }
}

internal fun ComposeTestRule.switchAuditScheme(
  schemeState: MutableState<ColorScheme>,
  scheme: ColorScheme,
) {
  runOnIdle { schemeState.value = scheme }
  waitForIdle()
}
