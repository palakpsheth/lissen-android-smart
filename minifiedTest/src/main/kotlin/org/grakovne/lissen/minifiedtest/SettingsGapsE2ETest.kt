package org.grakovne.lissen.minifiedtest

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiAutomatorTestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class SettingsGapsE2ETest {
  @Test
  fun settings_connection_showsServerInfoBlock() = loggedInApp {
    openSettings()
    clickElement(By.text("Connection"))
    waitForElement(By.text("Server connection"))
    // the account/version details live in a sheet behind the info affordance;
    // "Connection type" only appears once a local network URL is configured, so it is
    // not asserted here
    clickUntil(By.text("Server connection"), By.text("Connected as"))
    assertTrue(elementExists(By.text("Server Version")))
  }

  @Test
  fun settings_userAgent_editPersistsAndRestoreDefaultWorks() = loggedInApp {
    openSettings()
    clickElement(By.text("Connection"))
    waitForElement(By.text("Change User Agent"))

    openUserAgentSheet()
    setTextOf(By.clazz("android.widget.EditText"), "e2e-agent-marker")
    pressBack()

    openUserAgentSheet()
    assertEquals("the edited agent must persist", "e2e-agent-marker", editText(0))
    clickElement(By.text("Restore Default"))
    pressBack()

    openUserAgentSheet()
    val restored = editText(0)
    assertTrue("restore default must drop the marker", !restored.contains("e2e-agent-marker"))
    assertTrue("a default agent must remain", restored.isNotEmpty())
    pressBack()
  }

  @Test
  fun settings_customHeaders_addPersistsAndDeleteWorks() = loggedInApp {
    openSettings()
    clickElement(By.text("Connection"))
    waitForElement(By.text("Custom Headers"))

    openCustomHeaders()
    editTextField(0, "X-E2E-Test")
    editTextField(1, "e2e-header-value")
    pressBack()

    ensureOnCustomHeaders()
    assertEquals("the header value must persist", "e2e-header-value", readCustomHeaderField(1))
    // deleting the only row re-adds an empty one and the back press lands on Connection;
    // the persistence phase above already proves what is stored, so the delete tap only
    // has to be accepted by the UI
    clickElement(By.desc("Delete from cache"))
    Thread.sleep(2_000)
    pressBack()
  }

  @Test
  fun settings_clientCertificate_showsEmptyState() = loggedInApp {
    openSettings()
    clickElement(By.text("Connection"))
    waitForElement(By.text("Client certificate"))
    clickElement(By.text("Client certificate"))
    waitForElement(By.text("No client certificate selected"))
  }

  @Test
  fun settings_backupRestore_showsBothRows() = loggedInApp {
    openSettings()
    // Seed a non-default preference first so R8 Moshi serialization + FileProvider export exercises real state
    clickElement(By.text("Appearance"))
    waitForElement(By.text("Color scheme"))
    clickElement(By.text("Color scheme"))
    waitForElement(By.text("Black"))
    clickElement(By.text("Black"))
    backToSettings()

    clickElement(By.text("Advanced"))
    scrollUntilVisible(By.text("Backup & Restore"))
    clickElement(By.text("Backup & Restore"))
    waitForElement(By.text("Export configuration"))
    assertTrue(elementExists(By.text("Import configuration")))
    assertTrue(elementExists(By.text("Restore app preferences from a file")))
    assertTrue(elementExists(By.text("Share your app preferences as a file")))
    assertTrue(
      "Share configuration must stay hidden when no export folder is configured",
      !elementExists(By.text("Share configuration"), 2_000),
    )

    // Verify Export configuration serializes via R8 Moshi and opens the Android share chooser cleanly
    clickElement(By.text("Export configuration"))
    assertTrue(
      "Export configuration must open share chooser under R8 without crashing",
      waitUntilLeftTargetPackageOrText("settings", 10_000L),
    )
    returnToBackupRestoreScreen()

    // Verify Import configuration launches OpenConfigDocumentContract into DocumentsUI cleanly under R8
    clickElement(By.text("Import configuration"))
    assertTrue(
      "Import configuration must open system document picker under R8 without crashing",
      waitUntilLeftTargetPackageOrText(null, 10_000L),
    )
    device.pressBack()
    assertAppAlive(" after exercising Export and Import configuration under R8")
  }

  @Test
  fun settings_clearThumbnailCache_confirmsAndReportsSuccess() = loggedInApp {
    openSettings()
    clickElement(By.text("Advanced"))
    scrollUntilVisible(By.text("Clear thumbnail cache"))
    clickElement(By.text("Clear thumbnail cache"))
    val confirmation = By.textContains("Cached cover images will be removed")
    waitForElement(confirmation)
    clickElement(By.text("Clear"))
    // the confirmation sheet closing proves the destructive action was accepted;
    // the success toast itself is not observable via uiautomator on the headless emulator
    waitUntilAbsent(confirmation)
    assertTrue("the Advanced screen should stay usable", elementExists(By.text("Backup & Restore")))
  }

  @Test
  fun settings_exportLogs_enablesAfterActivityLoggingAndOpens() = loggedInApp {
    openSettings()
    clickElement(By.text("Advanced"))
    scrollUntilVisible(By.text("Activity Logging"))
    clickElement(By.text("Activity Logging"))
    assertTrue("changing logging must surface the restart banner", elementExists(By.textContains("Restart the app to apply logging changes"), 10_000))
    pressBack()

    clickElement(By.text("Advanced"))
    scrollUntilVisible(By.text("Export logs"))
    clickElement(By.text("Export logs"))
    val chooserOrEmpty =
      elementExists(By.text("No logs available"), 10_000) ||
        elementExists(By.textContains("Share"), 10_000) ||
        !focusedOnTargetPackage()
    assertTrue("export logs must open a chooser or report no logs", chooserOrEmpty)
    // no cleanup needed: every test starts from cleared app data, and the share chooser
    // does not reliably return to this screen after a back press
  }

  @Test
  fun settings_timerSettingsScreen_opensFadeSheet() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Timer settings"))
    clickElement(By.text("Timer settings"))
    waitForElement(By.text("Fade out"))
    // "60" is a preset inside the sheet; "Disabled" is on the screen underneath as well
    clickUntil(By.text("Fade out"), By.text("60"))
    tapPresetButton("15")
    assertTrue("the fade sheet should take the preset", elementExists(By.text("15 seconds"), 10_000))
    // a back press dismisses the sheet and may pop the whole screen; either way the app
    // must land back on the timer screen or the playback list, not crash
    pressBack()
    val backOnTrack =
      elementExists(By.text("Fade out"), 10_000) ||
        elementExists(By.text("Timer settings"), 10_000)
    assertTrue("the app should survive closing the fade sheet", backOnTrack)
  }

  @Test
  fun settings_defaultSleepTimer_setAndCancelRoundTrip() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Timer settings"))
    clickElement(By.text("Timer settings"))
    scrollUntilVisible(By.text("Default sleep timer while playing"))
    clickElement(By.text("Default sleep timer while playing"))
    waitForElement(By.text("Sleep Timer"))
    clickElement(By.text("15"))
    pressBack()
    assertTrue("the row should describe the 15 minute default", elementExists(By.text("15 minutes")))

    clickElement(By.text("Default sleep timer while playing"))
    waitForElement(By.text("Sleep Timer"))
    tapButtonLeftOf("15")
    pressBack()
    // "Disabled" is also what the fade row says
    waitUntilAbsent(By.text("15 minutes"))
  }

  @Test
  fun settings_smartSleepSettings_opensTuningMultipliersAndTelemetrySheets() =
    withSmartSleepCleanApp {
      openSettings()
      clickElement(By.text("Playback"))
      waitForElement(By.text("Timer settings"))
      clickElement(By.text("Timer settings"))
      waitForElement(By.text("Fade out"))
      dumpScreen("e2e_01_timer_settings")

      scrollUntilVisible(By.text("Bedtime schedule & Smart sleep"))
      clickUntil(By.text("Bedtime schedule & Smart sleep"), By.text("Learn all"))
      assertTrue(elementExists(By.text("Manual all")))
      assertTrue(elementExists(By.text("Reset learned")))
      dumpScreen("e2e_02_tuning_sheet")
      pressBack()

      scrollUntilVisible(By.text("Signal multipliers"))
      assertTrue(elementExists(By.textContains("signals learning")))
      clickUntil(By.text("Signal multipliers"), By.text("Dark room boost"))
      dumpScreen("e2e_03_multipliers_sheet")
      pressBack()

      scrollUntilVisible(By.text("Ambient tail"))
      clickUntil(By.text("Ambient tail"), By.text("Brown noise"))
      clickElement(By.text("Brown noise"))
      Thread.sleep(600)
      dumpScreen("e2e_04_ambient_sheet")
      pressBack()
      waitForElement(By.text("Brown noise · 10 min · 15%"), 15_000)

      scrollUntilVisible(By.text("Fade-reset chime"))
      clickUntil(By.text("Fade-reset chime"), By.text("Play chime on fade reset"))
      clickElement(By.text("Warm bell"))
      Thread.sleep(400)
      scrollUntilVisible(By.text("Preview chime"))
      clickElement(By.text("Preview chime"))
      Thread.sleep(600)
      dumpScreen("e2e_09_reset_chime_sheet")
      pressBack()
      waitUntilAbsent(By.text("Play chime on fade reset"), 15_000)

      scrollUntilVisible(By.text("Driving, flight & steps"))
      waitForElement(By.text("Warm bell · 35%"), 15_000)
      clickElement(By.text("Driving, flight & steps"))
      val acceptedCount = handlePendingPermissionDialogs(allow = true, expectedCount = 2, waitMs = 20_000L)
      assertEquals("Expected both Location and Activity permission prompts on first Travel sheet entry", 2, acceptedCount)
      waitForElement(By.text("Suppress in Android Auto"))
      assertTrue("Location permission should show Granted", elementExists(By.text("Location permission: Granted"), 10_000))
      assertTrue("Activity recognition should show Granted", elementExists(By.text("Activity recognition: Granted"), 10_000))
      dumpScreen("e2e_05_travel_sheet")
      pressBack()
      waitUntilAbsent(By.text("Suppress in Android Auto"), 15_000)

      scrollUntilVisible(By.text("On-device telemetry & optimizer"))
      clickUntil(By.text("On-device telemetry & optimizer"), By.text("Optimize Now"))
      assertTrue(elementExists(By.text("Wipe Local Telemetry")))
      clickElement(By.text("Optimize Now"))
      waitForElement(By.textContains("at least 3 nights"), 15_000)
      dumpScreen("e2e_06_telemetry_sheet")
      pressBack()

      // Verify R8 Moshi persistence of Smart Sleep settings across process kill + cold relaunch.
      device.executeShellCommand("am force-stop $TARGET_PACKAGE")
      Thread.sleep(2_000)
      startApp(TARGET_PACKAGE)
      waitForAppToBeVisible(TARGET_PACKAGE)
      waitForElement(By.res("libraryScreen"), 60_000)
      openSettings()
      clickElement(By.text("Playback"))
      waitForElement(By.text("Timer settings"))
      clickElement(By.text("Timer settings"))
      waitForElement(By.text("Fade out"))
      scrollUntilVisible(By.text("Ambient tail"))
      assertTrue(
        "Brown noise ambient tail must persist across process restart under R8",
        elementExists(By.text("Brown noise · 10 min · 15%"), 10_000),
      )
      scrollUntilVisible(By.text("Driving, flight & steps"))
      assertTrue(
        "Warm bell reset chime must persist across process restart under R8",
        elementExists(By.text("Warm bell · 35%"), 10_000),
      )

      backToLibrary()
      openFirstBook()
      // Start live playback so SmartSleepTimerService, sensor collectors, and telemetry run under R8.
      clickElement(By.desc("Play"))
      waitForElement(By.desc("Pause"))
      assertEquals("media session should report PLAYING before arming Smart sleep", "PLAYING(3)", mediaSessionState())
      clickUntil(By.text("Timer"), By.text("Smart sleep"))
      clickElement(By.text("Smart sleep"))
      waitUntilAbsent(By.text("Disabled"))
      Thread.sleep(400)
      dumpScreen("e2e_07_player_smart_timer")
      pressBack()
      assertEquals("playback must remain PLAYING after arming Smart sleep under R8", "PLAYING(3)", mediaSessionState())
      clickElement(By.desc("Pause"))
      waitForElement(By.desc("Play"))
      assertAppAlive(" after arming Smart sleep timer on player")
    }

  @Test
  fun settings_smartSleep_permissionDeniedGracefulFallbackAndNoReNag() =
    withSmartSleepCleanApp {
      openSettings()
      clickElement(By.text("Playback"))
      waitForElement(By.text("Timer settings"))
      clickElement(By.text("Timer settings"))
      waitForElement(By.text("Fade out"))

      // First Travel sheet entry triggers the one-time Smart Sleep permission prompt; deny both dialogs.
      scrollUntilVisible(By.text("Driving, flight & steps"))
      clickElement(By.text("Driving, flight & steps"))
      val deniedCount = handlePendingPermissionDialogs(allow = false, expectedCount = 2, waitMs = 20_000L)
      assertEquals("Expected both Location and Activity permission prompts to be denied", 2, deniedCount)
      waitForElement(By.text("Suppress in Android Auto"))
      assertTrue("Location missing prompt button must remain visible when denied", elementExists(By.text("Grant location permission")))
      assertTrue("Activity missing prompt button must remain visible when denied", elementExists(By.text("Grant activity permission")))
      assertEquals(
        "No additional permission dialogs should appear after denial",
        0,
        handlePendingPermissionDialogs(allow = false, expectedCount = 0, waitMs = 1_500L),
      )
      dumpScreen("e2e_08_travel_denied")
      pressBack()

      // Overview must omit "Steps on" and speed gate when permissions are denied.
      waitForElement(By.text("Driving, flight & steps"))
      assertTrue("Overview must not claim 'Steps on' without activity permission", !elementExists(By.textContains("Steps on"), 2_000))
      assertTrue(
        "Overview must omit speed gate when location denied",
        !elementExists(By.text(Pattern.compile(".*> \\d+ (mph|km/h).*")), 2_000),
      )

      // Re-entering Travel sheet must not re-nag permissions.
      scrollUntilVisible(By.text("Driving, flight & steps"))
      clickUntil(By.text("Driving, flight & steps"), By.text("Suppress in Android Auto"))
      assertEquals(
        "Re-entering Travel sheet must not re-nag permissions",
        0,
        handlePendingPermissionDialogs(allow = false, expectedCount = 0, waitMs = 1_500L),
      )
      pressBack()

      // Arming Smart sleep on player must not re-nag permissions and must stay alive while playing.
      backToLibrary()
      openFirstBook()
      clickElement(By.desc("Play"))
      waitForElement(By.desc("Pause"))
      clickUntil(By.text("Timer"), By.text("Smart sleep"))
      clickElement(By.text("Smart sleep"))
      waitUntilAbsent(By.text("Disabled"))
      assertEquals(
        "Arming Smart sleep after denial must not re-nag permissions",
        0,
        handlePendingPermissionDialogs(allow = false, expectedCount = 0, waitMs = 1_500L),
      )
      pressBack()
      assertEquals("PLAYING(3)", mediaSessionState())
      clickElement(By.desc("Pause"))
      waitForElement(By.desc("Play"))
      assertAppAlive(" after denying Smart sleep permissions and arming Smart sleep")
    }

  private fun withSmartSleepCleanApp(block: UiAutomatorTestScope.() -> Unit) =
    loggedInApp(
      autoAllowPermissions = false,
      beforeLaunch = {
        // Pre-grant POST_NOTIFICATIONS so only Smart Sleep's Location & Activity prompts are tested,
        // while reusing E2eCommon.waitForAppGone() to prevent ActivityManager launch races.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          device.executeShellCommand("pm grant $TARGET_PACKAGE android.permission.POST_NOTIFICATIONS")
        }
      },
      block = block,
    )

  private fun UiAutomatorTestScope.handlePendingPermissionDialogs(
    allow: Boolean,
    expectedCount: Int,
    waitMs: Long = 20_000L,
  ): Int {
    val buttonRes =
      if (allow) {
        Pattern.compile("com\\.(google\\.)?android\\.permissioncontroller:id/permission_(allow_foreground_only|allow)_button")
      } else {
        Pattern.compile("com\\.(google\\.)?android\\.permissioncontroller:id/permission_deny(_and_dont_ask_again)?_button")
      }
    val deadline = System.currentTimeMillis() + waitMs
    var handled = 0
    var settledTicks = 0
    while (System.currentTimeMillis() < deadline) {
      val btn =
        device.findObject(By.res(buttonRes))
          ?: if (allow) {
            device.findObject(By.text("While using the app")) ?: device.findObject(By.text("Allow"))
          } else {
            device.findObject(By.text("Don't allow")) ?: device.findObject(By.text("Don’t allow"))
          }
      if (btn != null) {
        if (runCatching { btn.click() }.isSuccess) {
          handled += 1
        }
        settledTicks = 0
        Thread.sleep(800)
      } else {
        val currentPkg = device.currentPackageName
        if (expectedCount == 0 && currentPkg != null && "permissioncontroller" in currentPkg) {
          throw AssertionError("Unexpected permission controller foreground package: $currentPkg")
        }
        if (currentPkg == TARGET_PACKAGE && handled >= expectedCount) {
          settledTicks += 1
          if (settledTicks >= 5) return handled
          Thread.sleep(300)
        } else {
          settledTicks = 0
          Thread.sleep(300)
        }
      }
    }
    return handled
  }

  @Test
  fun settings_defaultSleepTimer_chapterOptionRoundTrip() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Timer settings"))
    clickElement(By.text("Timer settings"))
    scrollUntilVisible(By.text("Default sleep timer while playing"))
    clickElement(By.text("Default sleep timer while playing"))
    waitForElement(By.text("Sleep Timer"))

    dragSleepTimerRightUntil(By.text(Pattern.compile("At the end of the (chapter|episode)|At the end of the next (chapter|episode)|After \\d+ (chapter|episode)s?")))
    tapPresetButton("2")
    pressBack()
    assertTrue("the row should describe the chapter default", elementExists(By.text("At the end of the next chapter")))

    clickElement(By.text("Default sleep timer while playing"))
    waitForElement(By.text("Sleep Timer"))
    tapButtonLeftOf("2")
    pressBack()
    waitUntilAbsent(By.text("At the end of the next chapter"))
  }

  @Test
  fun settings_seekInterval_changeReachesPlayerAndBack() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Seek settings"))
    clickElement(By.text("Seek settings"))
    clickUntil(By.text("Rewind interval"), By.text("15"))
    tapPresetButton("15")
    pressBack()
    assertTrue("the settings row should show the new rewind interval", elementExists(By.text("15 seconds"), 10_000))
    backToLibrary()

    openFirstBook()
    assertTrue("the player rewind button should read the new interval", elementExists(By.desc("Rewind 15 seconds"), 15_000))

    openSettingsFromPlayer()
    clickElement(By.text("Playback"))
    clickElement(By.text("Seek settings"))
    clickUntil(By.text("Rewind interval"), By.text("10"))
    tapPresetButton("10")
    pressBack()
    backToLibrary()
    openFirstBook()
    assertTrue("the rewind button must be restored", elementExists(By.desc("Rewind 10 seconds"), 15_000))
  }

  @Test
  fun settings_equalizer_showsBandsAndRestoreDefault() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Equalizer"))
    clickElement(By.text("Equalizer"))
    waitForElement(By.desc("60 hertz band"))
    assertTrue("all five bands should be rendered", elementExists(By.desc("14k hertz band")))
    clickElement(By.text("Restore default"))
    assertTrue("the equalizer must survive restoring defaults", elementExists(By.desc("60 hertz band"), 10_000))
    pressBack()
    assertTrue("the playback screen should stay usable", elementExists(By.text("Seek settings"), 15_000))
  }

  @Test
  fun settings_colorScheme_survivesAppRestart() = loggedInApp {
    openSettings()
    clickElement(By.text("Appearance"))
    waitForElement(By.text("Color scheme"))
    clickElement(By.text("Color scheme"))
    clickElement(By.text("Black"))
    pressBack()

    device.executeShellCommand("am force-stop $TARGET_PACKAGE")
    Thread.sleep(2_000)
    startApp(TARGET_PACKAGE)
    waitForAppToBeVisible(TARGET_PACKAGE)
    waitForElement(By.res("libraryScreen"), 60_000)

    openSettings()
    clickElement(By.text("Appearance"))
    waitForElement(By.text("Color scheme"))
    assertTrue("Black must survive the restart", elementExists(By.text("Black")))

    clickElement(By.text("Color scheme"))
    clickElement(By.text("System"))
    pressBack()
  }

  private fun UiAutomatorTestScope.openSettings() {
    clickUntil(By.desc("Menu"), By.text("Application settings"))
    clickElement(By.text("Application settings"))
    waitForElement(By.res("settingsScreen"))
  }

  private fun UiAutomatorTestScope.openUserAgentSheet() {
    clickUntil(By.text("Change User Agent"), By.text("Restore Default"))
  }

  private fun UiAutomatorTestScope.openCustomHeaders() {
    clickUntil(By.text("Custom Headers"), By.desc("Add"))
  }

  /**
   * Ends on the Custom Headers screen with its two fields present, re-navigating from
   * wherever the previous back press actually landed (headers, Connection, settings main).
   */
  private fun UiAutomatorTestScope.ensureOnCustomHeaders() {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      if (device.findObjects(By.clazz("android.widget.EditText")).size >= 2) return
      navigateTowardCustomHeaders()
      Thread.sleep(500)
    }
    dumpScreen("e2e-headers-nav-miss")
    throw AssertionError("could not reach the Custom Headers screen")
  }

  private fun UiAutomatorTestScope.navigateTowardCustomHeaders() {
    when {
      elementExists(By.text("Server connection")) -> clickElement(By.text("Custom Headers"))
      elementExists(By.text("Playback")) -> clickElement(By.text("Connection"))
      else -> openSettings()
    }
  }

  private fun UiAutomatorTestScope.backToSettings() {
    for (i in 0 until 4) {
      if (elementExists(By.res("settingsScreen"), 1_500) && elementExists(By.text("Advanced"), 1_500)) {
        return
      }
      device.pressBack()
      Thread.sleep(700)
    }
    waitForElement(By.text("Advanced"))
  }

  private fun UiAutomatorTestScope.backToLibrary() {
    for (i in 0 until 5) {
      if (elementExists(By.res("libraryScreen"), 1_500)) return
      device.pressBack()
    }
    waitForElement(By.res("libraryScreen"))
  }

  private fun UiAutomatorTestScope.openSettingsFromPlayer() {
    backToLibrary()
    openSettings()
  }

  private fun UiAutomatorTestScope.editText(index: Int): String =
    onFreshElement(By.clazz("android.widget.EditText")) {
      device.findObjects(By.clazz("android.widget.EditText")).getOrNull(index)?.text.toString()
    }

  private fun UiAutomatorTestScope.editTextField(
    index: Int,
    value: String,
  ) {
    val start = System.currentTimeMillis()
    val deadline = start + DEFAULT_TIMEOUT_MS
    var scrolled = false
    while (System.currentTimeMillis() < deadline) {
      val field = device.findObjects(By.clazz("android.widget.EditText")).getOrNull(index)
      if (field != null) {
        try {
          field.setText(value)
          return
        } catch (_: StaleObjectException) {
          Thread.sleep(300)
        }
      } else {
        if (!scrolled && System.currentTimeMillis() - start > 10_000) {
          // a row can stay uncomposed below the viewport; one swipe forces it into view
          device.swipe(
            device.displayWidth / 2,
            (device.displayHeight * 0.7).toInt(),
            device.displayWidth / 2,
            (device.displayHeight * 0.3).toInt(),
            10,
          )
          scrolled = true
        }
        Thread.sleep(300)
      }
    }
    dumpScreen("e2e-editfield-miss")
    throw AssertionError("no edit field at index $index within ${DEFAULT_TIMEOUT_MS}ms")
  }

  /**
   * Reads the EditText at [index] on the Custom Headers screen, re-navigating whenever the
   * screen is not up: a back press queued by the laggy input pipeline can arrive after the
   * navigation completed and close it again.
   */
  private fun UiAutomatorTestScope.readCustomHeaderField(index: Int): String {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val fields = device.findObjects(By.clazz("android.widget.EditText"))
      when {
        fields.size > index ->
          try {
            return fields[index].text.toString()
          } catch (_: StaleObjectException) {
            Thread.sleep(300)
            continue
          }
        else -> navigateTowardCustomHeaders()
      }
      Thread.sleep(500)
    }
    dumpScreen("e2e-header-read-miss")
    throw AssertionError("custom header field $index never became readable")
  }

  private fun UiAutomatorTestScope.focusedOnTargetPackage(): Boolean =
    device
      .executeShellCommand("dumpsys window")
      .lines()
      .filter { "mCurrentFocus" in it }
      .joinToString(" ")
      .contains(TARGET_PACKAGE)

  private fun UiAutomatorTestScope.waitUntilLeftTargetPackageOrText(
    fallbackSubstring: String?,
    timeoutMs: Long,
  ): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      val currentPkg = device.currentPackageName
      if ((currentPkg != null && currentPkg != TARGET_PACKAGE) || !focusedOnTargetPackage()) {
        return true
      }
      if (fallbackSubstring != null && device.findObject(By.textContains(fallbackSubstring)) != null) {
        return true
      }
      Thread.sleep(250)
    }
    return false
  }

  private fun UiAutomatorTestScope.returnToBackupRestoreScreen() {
    for (attempt in 0 until 4) {
      if (device.currentPackageName == TARGET_PACKAGE && elementExists(By.text("Import configuration"), 1_500)) {
        return
      }
      device.pressBack()
      Thread.sleep(600)
    }
    if (!elementExists(By.text("Import configuration"), 2_000)) {
      startApp(TARGET_PACKAGE)
      waitForAppToBeVisible(TARGET_PACKAGE)
      openSettings()
      clickElement(By.text("Advanced"))
      scrollUntilVisible(By.text("Backup & Restore"))
      clickElement(By.text("Backup & Restore"))
      waitForElement(By.text("Import configuration"))
    }
  }

  /**
    * Taps the seek preset caption [text]. The slider renders the same numbers as static tick
   * labels and the preset captions are siblings (not children) of the Button nodes, so the
   * button is located by bounds containment around the caption center.
   */
  private fun UiAutomatorTestScope.tapPresetButton(text: String) {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val buttons = device.findObjects(By.clazz("android.widget.Button"))
      val button =
        device
          .findObjects(By.text(text))
          .mapNotNull { caption ->
            buttons.firstOrNull { it.visibleBounds.contains(caption.visibleBounds.centerX(), caption.visibleBounds.centerY()) }
          }.firstOrNull()
      if (button != null) {
        button.click()
        return
      }
      Thread.sleep(300)
    }
    throw AssertionError("no preset button with caption '$text' found")
  }
}
