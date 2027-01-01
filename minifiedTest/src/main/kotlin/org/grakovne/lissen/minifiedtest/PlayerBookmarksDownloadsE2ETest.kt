package org.grakovne.lissen.minifiedtest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiAutomatorTestScope
import androidx.test.uiautomator.UiObject2
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class PlayerBookmarksDownloadsE2ETest {
  @Test
  fun player_bookmark_createThenDeleteRoundTrip() = loggedInApp {
    openFirstBook()
    clickUntil(By.res("playerBookmarksButton"), By.text("Bookmarks"))
    deleteLeftoverBookmarks()

    // The demo server is shared by every run: a name of its own keeps this run's bookmark apart.
    val name = "E2E bookmark ${System.currentTimeMillis()}"

    clickElement(By.text("Create bookmark"))
    setTextOf(By.clazz("android.widget.EditText"), name)
    // the row submits through its trailing add-icon; the IME action would work too but is not
    // reliably reachable from uiautomator
    rightmostButtonOnRowOf(By.text("Create bookmark")).click()

    assertTrue(
      "the created bookmark should appear in the sheet",
      elementExists(By.text(name), 15_000),
    )

    rightmostButtonOnRowOf(By.text(name)).click()

    waitUntilAbsent(By.text(name))
  }

  @Test
  fun player_downloads_currentChapterRoundTrip() = loggedInApp {
    openFirstBook()
    clickUntil(By.text("Downloads"), By.text("Download book"))
    clickElement(By.text("Current chapter"))
    // the option dismisses the sheet, so nothing can be observed until it is reopened

    // a tiny chapter may finish before the sheet is reopened, so either the stop action (still
    // downloading) or the clear action (finished) proves the request took effect
    clickUntil(By.text("Downloads"), By.text("Download book"))
    val outcome = waitForAnyTextInSheet("Stop downloading", "Clear downloaded chapters")
    scrollUntilVisible(By.text(outcome))
    clickElement(By.text(outcome))

    // Clear downloaded chapters calls clearPlayingBook() and navigates back to Library.
    if (outcome == "Clear downloaded chapters") {
      waitForElement(By.res("libraryScreen"), 15_000)
      openFirstBook()
    }

    // reopened on purpose: the option must be gone from an OPEN sheet, otherwise its absence
    // would only prove the sheet closed
    clickUntil(By.text("Downloads"), By.text("Download book"))
    waitUntilAbsent(By.text(outcome))
  }

  @Test
  fun player_downloads_chapterCountStepperRoundTrip() = loggedInApp {
    openFirstBook()
    clickUntil(By.text("Downloads"), By.text("Download book"))
    scrollUntilVisible(By.desc("Increase count"))

    // either direction proves the stepper moves the count; which one is enabled depends on how
    // many chapters the book has left, so try up first and fall back to down
    val before = stepperCount()
    clickElement(By.desc("Increase count"))
    val afterUp = stepperCount()

    if (afterUp == before + 1) {
      clickElement(By.desc("Decrease count"))
    } else {
      assertEquals("increase should move the count by one, or be disabled at the maximum", before, afterUp)
      clickElement(By.desc("Decrease count"))
      assertEquals("the stepper should show one fewer chapter", before - 1, stepperCount())
      clickElement(By.desc("Increase count"))
    }

    assertEquals("the stepper should be back at the original count", before, stepperCount())
  }

  @Test
  fun settings_volumeBoost_presetRoundTrip() = loggedInApp {
    openSettings()
    clickElement(By.text("Playback"))
    waitForElement(By.text("Boosted volume"))
    assertEquals(
      "the boost row should say disabled by default",
      "Disabled",
      subtitleUnder("Boosted volume"),
    )

    clickUntil(By.text("Boosted volume"), By.text("6"))
    tapPresetButton("6")
    pressBack()
    assertEquals("the row should show the chosen boost", "6 dB", subtitleUnder("Boosted volume"))

    clickUntil(By.text("Boosted volume"), By.text("0"))
    tapPresetButton("0")
    pressBack()
    assertEquals("the row should be disabled again", "Disabled", subtitleUnder("Boosted volume"))
  }

  @Test
  fun player_downloads_offlinePlaybackOfCachedBook() {
    // Only skip on remote non-local ABS servers (e.g. demo.lissenapp.org) returning 404.
    val configProbe = mockControlGet("/__download_config")
    val hostName = runCatching { URI(E2E_HOST).host }.getOrNull()
    val isLocalHost = hostName in setOf("10.0.2.2", "127.0.0.1", "localhost")
    if (!isLocalHost && configProbe.code == 404) {
      assumeTrue("mock server /__download_config control endpoint is required for offline 503 verification", false)
    }
    assertEquals("GET /__download_config failed against $E2E_HOST: ${configProbe.code}", 200, configProbe.code)

    loggedInApp {
      var testFailure: Throwable? = null
      try {
        waitForElement(By.res("bookItem_book-1"), 60_000)

        // Download from Library BookActionSheet BEFORE ever opening the player so SimpleCache stays empty.
        longClickUntil(By.res("bookItem_book-1"), By.text("Download book"))
        clickElement(By.text("Download book"))
        waitUntilAbsent(By.text("Download book"), 15_000)

        waitForLibraryDownloadComplete("bookItem_book-1")

        // Fail all subsequent HTTP GET audio fetches for book-1 and reset the request log.
        val failPayload = JSONObject().put("failItemIds", JSONObject().put("book-1", 503)).toString()
        mockControlPost("/__download_config", failPayload)
        mockControlPost("/__reset_requests")

        openBook(By.res("bookItem_book-1"))
        clickElement(By.desc("Play"))
        waitForElement(By.desc("Pause"))

        val playingDeadline = System.currentTimeMillis() + 3_000L
        var state = mediaSessionState()
        while (state != "PLAYING(3)" && System.currentTimeMillis() < playingDeadline) {
          Thread.sleep(200)
          state = mediaSessionState()
        }
        assertEquals("cached book must play with HTTP 503 on audio files", "PLAYING(3)", state)

        val posBefore = mediaSessionPositionMs()
        assertTrue("expected readable initial playback position, got $posBefore", posBefore >= 0L)
        // dumpsys media_session snapshots position at state transitions (not continuously while
        // playing), so pause after playing 2.5s to force a fresh published position.
        Thread.sleep(2_500L)
        clickElement(By.desc("Pause"))
        waitForElement(By.desc("Play"))
        val posAfter = mediaSessionPositionMs()
        assertTrue("playback position must advance from local cache (before=$posBefore, after=$posAfter)", posAfter > posBefore)

        val requestsProbe = mockControlGet("/__requests")
        assertEquals("GET /__requests failed: ${requestsProbe.code}", 200, requestsProbe.code)
        val recorded = JSONArray(requestsProbe.body)
        val fileRequests =
          (0 until recorded.length())
            .map { recorded.getJSONObject(it).optString("path") }
            .filter { it.startsWith("/api/items/book-1/file/") }
        assertTrue("expected zero /file/ requests while playing cached book-1, got $fileRequests", fileRequests.isEmpty())

        clickUntil(By.text("Downloads"), By.text("Download book"))
        val clear = waitForAnyTextInSheet("Clear downloaded chapters")
        scrollUntilVisible(By.text(clear))
        clickElement(By.text(clear))

        // Clear downloaded chapters navigates back to Library; verify via BookActionSheet without
        // reopening the player while HTTP 503 fault injection is still active.
        waitForElement(By.res("libraryScreen"), 15_000)
        longClickUntil(By.res("bookItem_book-1"), By.text("Download book"))
        waitUntilAbsent(By.text("Remove download"), 10_000)
      } catch (t: Throwable) {
        testFailure = t
        throw t
      } finally {
        try {
          resetMockServerOrThrow()
        } catch (resetError: Throwable) {
          if (testFailure != null) {
            testFailure.addSuppressed(resetError)
          } else {
            throw resetError
          }
        }
      }
    }
  }

  private fun UiAutomatorTestScope.longClickUntil(
    trigger: BySelector,
    expected: BySelector,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    settleMs: Long = 8_000L,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      if (device.findObject(expected) != null) return
      onFreshElement(trigger, timeoutMs) { it.longClick() }
      if (elementExists(expected, settleMs)) return
      if (System.currentTimeMillis() >= deadline) {
        throw AssertionError("Long-clicking $trigger never brought up $expected within ${timeoutMs}ms")
      }
    }
  }

  private fun UiAutomatorTestScope.waitForLibraryDownloadComplete(
    bookTag: String,
    timeoutMs: Long = 60_000L,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (device.findObject(By.text("Remove download")) != null) {
        pressBack()
        waitUntilAbsent(By.text("Remove download"), 10_000)
        return
      }
      if (device.findObject(By.text("Retry download")) != null) {
        throw AssertionError("$bookTag download entered error state ('Retry download' visible)")
      }
      // Open the sheet only when it is not already visible (modal windows lack testTagsAsResourceId).
      if (device.findObject(By.text("Mark as completed")) == null &&
        device.findObject(By.text("Mark as new")) == null
      ) {
        try {
          device.findObject(By.res(bookTag))?.longClick()
        } catch (_: StaleObjectException) {
          // Ignore transient UiObject2 staleness while the library refreshes.
        }
        if (elementExists(By.text("Remove download"), 2_000)) {
          pressBack()
          waitUntilAbsent(By.text("Remove download"), 10_000)
          return
        }
      }
      Thread.sleep(500)
    }
    throw AssertionError("$bookTag did not show 'Remove download' within ${timeoutMs}ms")
  }

  /**
   * Buttons that vertically overlap the first [reference] node, i.e. sit on its row. Overlap
   * rather than a fixed pixel tolerance: it holds at any display density and cannot bleed into
   * the neighbouring row.
   */
  private fun UiAutomatorTestScope.buttonsOnRowOf(reference: BySelector): List<UiObject2> {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val node = device.findObjects(reference).firstOrNull()
      if (node != null) {
        val band = node.visibleBounds
        val row =
          device
            .findObjects(By.clazz("android.widget.Button"))
            .filter { it.visibleBounds.top < band.bottom && band.top < it.visibleBounds.bottom }
        if (row.isNotEmpty()) return row
      }
      Thread.sleep(300)
    }
    throw AssertionError("no button on the row of $reference appeared within ${DEFAULT_TIMEOUT_MS}ms")
  }

  /** Bookmarks of runs aborted between creating and deleting them, so they do not pile up on the demo server. */
  private fun UiAutomatorTestScope.deleteLeftoverBookmarks() {
    val leftover = By.text(Pattern.compile("E2E bookmark( \\d+)?"))
    repeat(MAX_LEFTOVER_BOOKMARKS) {
      if (!elementExists(leftover)) return
      val before = device.findObjects(leftover).size
      rightmostButtonOnRowOf(leftover).click()
      val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
      while (device.findObjects(leftover).size >= before && System.currentTimeMillis() < deadline) {
        Thread.sleep(300)
      }
    }
  }

  private fun UiAutomatorTestScope.rightmostButtonOnRowOf(reference: BySelector) =
    buttonsOnRowOf(reference).maxByOrNull { it.visibleBounds.centerX() }
      ?: throw AssertionError("no button on the row of $reference")

  private fun UiAutomatorTestScope.stepperCount(): Int {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val row = device.findObjects(By.text("Next chapters")).firstOrNull()
      if (row != null) {
        val band = row.visibleBounds
        // the count is a plain Text node between the two stepper buttons (it only becomes an
        // EditText while being typed into); the row label is text too, so keep only what parses
        val numbers =
          device
            .findObjects(By.clazz("android.widget.TextView"))
            .filter { it.visibleBounds.top < band.bottom && band.top < it.visibleBounds.bottom }
            .mapNotNull { it.text?.trim()?.toIntOrNull() }
        if (numbers.isNotEmpty()) return numbers.first()
      }
      Thread.sleep(300)
    }
    throw AssertionError("the Next chapters row never showed a numeric count")
  }

  /** The text of the line directly under the row titled [title], matched by its left edge. */
  private fun UiAutomatorTestScope.subtitleUnder(title: String): String {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val heading = device.findObjects(By.text(title)).firstOrNull()
      if (heading != null) {
        val head = heading.visibleBounds
        // the supporting line shares the heading's left padding, so match on that and take the
        // closest line below it rather than any text that happens to sit lower on screen
        val leftTolerance = (head.height() / 4).coerceAtLeast(8)
        val below =
          device
            .findObjects(By.text(Pattern.compile(".+")))
            .filter { kotlin.math.abs(it.visibleBounds.left - head.left) <= leftTolerance }
            .filter { it.visibleBounds.top >= head.bottom - 4 }
            .minByOrNull { it.visibleBounds.top }
        if (below != null) return below.text.toString()
      }
      Thread.sleep(300)
    }
    throw AssertionError("no subtitle line found under '$title'")
  }

  /**
   * Waits for one of [texts] while the sheet is open. The download option dismisses the sheet,
   * so the caller must reopen it first; a text that never appears stays a failure rather than
   * silently passing.
   */
  private fun UiAutomatorTestScope.waitForAnyTextInSheet(vararg texts: String): String {
    val deadline = System.currentTimeMillis() + 60_000
    while (System.currentTimeMillis() < deadline) {
      texts.firstOrNull { elementExists(By.text(it), 1_000) }?.let { return it }
      if (!elementExists(By.text("Download book"), 1_000)) {
        throw AssertionError("the downloads sheet closed while waiting for ${texts.toList()}")
      }
    }
    throw AssertionError("none of ${texts.toList()} appeared within 60s")
  }

  private fun UiAutomatorTestScope.openSettings() {
    clickUntil(By.desc("Menu"), By.text("Application settings"))
    clickElement(By.text("Application settings"))
    waitForElement(By.res("settingsScreen"))
  }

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

  private data class HttpResponse(
    val code: Int,
    val body: String,
  )

  private fun mockControlGet(path: String): HttpResponse {
    val host = E2E_HOST.trimEnd('/')
    val request = Request.Builder().url("$host$path").build()
    mockClient.newCall(request).execute().use { response ->
      return HttpResponse(response.code, response.body.string())
    }
  }

  private fun mockControlPost(
    path: String,
    jsonBody: String = "{}",
  ) {
    val host = E2E_HOST.trimEnd('/')
    val request =
      Request
        .Builder()
        .url("$host$path")
        .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
        .build()
    mockClient.newCall(request).execute().use { response ->
      val text = response.body.string()
      if (!response.isSuccessful) throw AssertionError("POST ${request.url} failed with ${response.code}: $text")
    }
  }

  private fun resetMockServerOrThrow() {
    var lastError: Throwable? = null
    repeat(3) { attempt ->
      try {
        mockControlPost("/__reset")
        return
      } catch (ex: Exception) {
        lastError = ex
        if (attempt < 2) Thread.sleep(500)
      } catch (err: AssertionError) {
        lastError = err
        if (attempt < 2) Thread.sleep(500)
      }
    }
    throw AssertionError("Failed to reset mock ABS server after 3 attempts; subsequent tests could see stale failItemIds", lastError)
  }

  private companion object {
    const val MAX_LEFTOVER_BOOKMARKS = 10
    val JSON_MEDIA_TYPE = "application/json".toMediaType()
    val mockClient: OkHttpClient =
      OkHttpClient
        .Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
  }
}
