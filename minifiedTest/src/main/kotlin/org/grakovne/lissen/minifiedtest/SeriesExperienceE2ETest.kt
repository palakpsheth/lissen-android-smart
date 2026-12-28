package org.grakovne.lissen.minifiedtest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiAutomatorTestScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

// Real-data provenance: live ABS 2.37.1 server parity (audited 2026-12-24) — MediaProgress.js:245
// reverts isFinished when PATCH includes currentTime on an in-progress book, and Mark New clears
// progress via DELETE /api/me/progress/{id} (404 thereafter) rather than leaving stale progress.
@RunWith(AndroidJUnit4::class)
class SeriesExperienceE2ETest {
  @Test
  fun seriesLink_opensSeriesScreenInOrder_andBookAndInfoLinksNavigate() =
    loggedInApp {
      openBook(By.res("bookItem_book-1"))
      waitForElement(By.res("playerSeriesLink_0"))
      clickUntil(By.res("playerSeriesLink_0"), By.res("seriesScreen"))

      waitForElement(By.res("seriesHeader"))
      assertEquals("Midnight Tales", textOf(By.res("seriesHeaderTitle")))

      val book1Bounds = waitForElement(By.res("seriesBook_book-1")).visibleBounds
      val book2Bounds = waitForElement(By.res("seriesBook_book-2")).visibleBounds
      val book4Bounds = waitForElement(By.res("seriesBook_book-4")).visibleBounds
      assertTrue(
        "series books must render in sequence order (book-1 above book-2)",
        book1Bounds.top < book2Bounds.top,
      )
      assertTrue(
        "series books must render in sequence order (book-2 above book-4)",
        book2Bounds.top < book4Bounds.top,
      )
      assertTrue(
        "book-3 belongs to another series and must not appear in Midnight Tales",
        !elementExists(By.res("seriesBook_book-3"), 2_000),
      )

      clickUntil(By.res("seriesBook_book-2"), By.res("playerScreen"))
      waitForElement(By.res("trackControls"), PLAYBACK_TIMEOUT_MS)
      waitForElement(By.text("Zephyr Night Stories"))

      clickUntil(By.res("playerInfoButton"), By.textContains("Author:"))
      clickInfoSheetSeriesLink("Midnight Tales #2")
      waitForElement(By.res("seriesScreen"))
      waitForElement(By.res("seriesBook_book-1"))
      assertAppAlive(" after navigating series links under R8")
    }

  @Test
  fun continueListening_showsSplitBooksAndSeriesSections_andOpensSeriesBook() =
    loggedInApp {
      waitForElement(By.res("libraryGrid"))
      waitForElement(By.res("booksInProgressHeader"))
      assertEquals("Books in progress", textOf(By.res("booksInProgressHeader")))
      waitForElement(By.res("seriesInProgressHeader"))
      assertEquals("Series in progress", textOf(By.res("seriesInProgressHeader")))

      waitForElement(By.res("bookInProgress_book-1"))
      waitForElement(By.res("seriesInProgress_midnight_tales"))
      assertTrue("Midnight Tales series card should be visible", elementExists(By.text("Midnight Tales")))

      longClickUntil(By.res("bookInProgress_book-1"), By.text("Open series"))
      pressBack()
      waitUntilAbsent(By.text("Open series"), 10_000)

      clickUntil(By.res("seriesInProgress_midnight_tales"), By.res("playerScreen"))
      waitForElement(By.res("trackControls"), PLAYBACK_TIMEOUT_MS)
      waitForElement(By.text("A Sleepy Hollow Journey"))
      assertAppAlive(" after opening a book from Series in progress under R8")
    }

  @Test
  fun seriesBook_longPressMarkCompletedAndMarkNew_syncsViaOutbox() {
    val server = SeriesMockClient.login()
    server.primeBookProgress("book-2", currentTime = 50.0, progress = 0.5)
    server.primeBookProgress("book-4", currentTime = 50.0, progress = 0.5)

    try {
      loggedInApp {
        openBook(By.res("bookItem_book-1"))
        clickUntil(By.res("playerSeriesLink_0"), By.res("seriesScreen"))
        waitForElement(By.res("seriesBook_book-2"))
        waitForSeriesRowState("book-2", "50%")
        waitForSeriesRowState("book-4", "50%")

        longClickUntil(By.res("seriesBook_book-2"), By.text("Mark as completed"))
        clickElement(By.text("Mark as completed"))
        waitUntilAbsent(By.text("Mark as completed"), 15_000)
        waitForSeriesRowState("book-2", "Finished")

        waitUntilServerCondition("book-2 should sync as finished via outbox") {
          server.progressOrNull("book-2")?.isFinished == true
        }

        longClickUntil(By.res("seriesBook_book-2"), By.text("Mark as new"))
        clickElement(By.text("Mark as new"))
        waitUntilAbsent(By.text("Mark as new"), 15_000)
        waitForSeriesRowState("book-2", "Not started")

        waitUntilServerCondition("book-2 progress should return 404 after DELETE /api/me/progress/{id}") {
          server.progressOrNull("book-2") == null
        }

        // Also cover Mark New directly on an in-progress book (book-4 at 50%).
        longClickUntil(By.res("seriesBook_book-4"), By.text("Mark as new"))
        clickElement(By.text("Mark as new"))
        waitUntilAbsent(By.text("Mark as new"), 15_000)
        waitForSeriesRowState("book-4", "Not started")

        waitUntilServerCondition("in-progress book-4 should return 404 after DELETE /api/me/progress/{id}") {
          server.progressOrNull("book-4") == null
        }

        assertAppAlive(" after mark completed and mark new outbox round-trip under R8")
      }
    } finally {
      server.resetServer()
    }
  }

  @Test
  fun downloads_pauseResumeAndDelete_workFromPlayerSheet() {
    val server = SeriesMockClient.login()
    try {
      loggedInApp {
        openBook(By.res("bookItem_book-1"))
        server.setDownloadConfig(chunkDelayMs = SLOW_CHUNK_DELAY_MS, chunkSize = DOWNLOAD_CHUNK_SIZE)
        clickUntil(By.text("Downloads"), By.text("Download book"))
        assertTrue(
          "series book downloads sheet should offer Entire series",
          elementExists(By.text("Entire series")),
        )

        clickElement(By.text("Entire book"))
        waitUntilAbsent(By.text("Download book"), 15_000)

        clickUntil(By.text("Downloads"), By.text("Download book"))
        waitForElement(By.text("Pause"), 20_000)

        clickUntil(By.text("Pause"), By.text("Resume"), 20_000)
        waitForElement(By.text("Delete"), 10_000)
        assertTrue(
          "paused status should be visible in the downloads sheet",
          elementExists(By.textContains("Paused"), 10_000),
        )

        clickUntil(By.text("Resume"), By.text("Pause"), 20_000)
        clickUntil(By.text("Pause"), By.text("Delete"), 20_000)
        clickElement(By.text("Delete"))
        waitUntilAbsent(By.text("Download book"), 15_000)

        if (elementExists(By.res("playerScreen"), 3_000)) {
          clickUntil(By.text("Downloads"), By.text("Download book"))
          waitUntilAbsent(By.text("Pause"), 10_000)
          waitUntilAbsent(By.text("Resume"), 10_000)
          waitUntilAbsent(By.text("Delete"), 10_000)
          pressBack()
        } else {
          waitForElement(By.res("libraryScreen"), 15_000)
        }

        assertAppAlive(" after download pause/resume/delete under R8")
      }
    } finally {
      server.resetDownloadConfig()
    }
  }

  @Test
  fun offlineCachedBrowse_preservesLibraryAndSeriesAfterColdRestart() =
    loggedInApp {
      try {
        waitForElement(By.res("libraryGrid"))
        waitForElement(By.res("bookItem_book-1"), 60_000)

        openBook(By.res("bookItem_book-1"))
        clickUntil(By.res("playerSeriesLink_0"), By.res("seriesScreen"))
        waitForElement(By.res("seriesBook_book-4"))

        returnToLibrary()
        clickUntil(By.desc("Menu"), By.text("Grouping"))
        clickElement(By.text("Grouping"))
        clickElement(By.text("By Series"))
        pressBack()
        scrollUntilVisible(By.res("seriesItem_series-1"))
        // Allow background CatalogSyncService (2s startup delay) to commit its snapshot.
        Thread.sleep(CATALOG_SYNC_SETTLE_MS)

        device.executeShellCommand("cmd connectivity airplane-mode enable")
        waitUntilServerUnreachable()

        device.executeShellCommand("am force-stop $TARGET_PACKAGE")
        Thread.sleep(2_000)
        startApp(TARGET_PACKAGE)
        waitForAppToBeVisible(TARGET_PACKAGE)

        waitForElement(By.res("libraryScreen"), 45_000)
        scrollUntilVisible(By.res("seriesItem_series-1"))
        longClickUntil(By.res("seriesItem_series-1"), By.text("Open series"))
        clickUntil(By.text("Open series"), By.res("seriesScreen"))
        waitForElement(By.res("seriesBook_book-1"))
        waitForElement(By.res("seriesBook_book-2"))
        waitForElement(By.res("seriesBook_book-4"))
        assertAppAlive(" during offline cached browse under R8")
      } finally {
        device.executeShellCommand("cmd connectivity airplane-mode disable")
        device.executeShellCommand("svc wifi enable")
        device.executeShellCommand("svc data enable")
        waitUntilServerReachable()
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

  /**
   * Taps the series link inside the open MediaDetailComposable bottom sheet rather than the
   * identically-labeled link on the PlayerScreen behind it. Bottom sheet windows do not inherit
   * TestTagsAsResourceId, so their link node has no "playerSeriesLink_0" resource name.
   */
  private fun UiAutomatorTestScope.clickInfoSheetSeriesLink(label: String) {
    val deadline = System.currentTimeMillis() + DEFAULT_TIMEOUT_MS
    while (System.currentTimeMillis() < deadline) {
      val candidates = device.findObjects(By.text(label))
      val sheetLink =
        candidates.firstOrNull { it.resourceName?.endsWith("playerSeriesLink_0") != true }
          ?: candidates.firstOrNull()
      if (sheetLink != null) {
        try {
          sheetLink.click()
          return
        } catch (_: StaleObjectException) {
          Thread.sleep(300)
          continue
        }
      }
      Thread.sleep(300)
    }
    throw AssertionError("No info-sheet series link '$label' found within ${DEFAULT_TIMEOUT_MS}ms")
  }

  private fun UiAutomatorTestScope.waitForSeriesRowState(
    bookId: String,
    expectedState: String,
    timeoutMs: Long = 20_000L,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    val stateSelector = By.res("seriesBookState_$bookId")
    val rowSelector = By.res("seriesBook_$bookId")
    while (System.currentTimeMillis() < deadline) {
      val stateText = runCatching { device.findObject(stateSelector)?.text }.getOrNull()
      if (stateText == expectedState) return
      val rowBounds = runCatching { device.findObject(rowSelector)?.visibleBounds }.getOrNull()
      if (
        rowBounds != null &&
        textNodesWithin(rowBounds, 1_500L).any { text ->
          text == expectedState || text.lines().any { line -> line.trim() == expectedState }
        }
      ) {
        return
      }
      Thread.sleep(300)
    }
    throw AssertionError("Series row $bookId did not reach state '$expectedState' within ${timeoutMs}ms")
  }

  private fun UiAutomatorTestScope.returnToLibrary() {
    repeat(5) {
      if (elementExists(By.res("libraryScreen"), 1_500)) return
      pressBack()
    }
    waitForElement(By.res("libraryScreen"))
  }

  private fun waitUntilServerCondition(
    message: String,
    timeoutMs: Long = 20_000L,
    predicate: () -> Boolean,
  ) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (runCatching(predicate).getOrDefault(false)) return
      Thread.sleep(400)
    }
    throw AssertionError("$message (timed out after ${timeoutMs}ms)")
  }

  private fun waitUntilServerUnreachable(timeoutMs: Long = 10_000L) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (!SeriesMockClient.isReachable()) return
      Thread.sleep(400)
    }
  }

  private fun waitUntilServerReachable(timeoutMs: Long = 30_000L) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (SeriesMockClient.isReachable()) return
      Thread.sleep(500)
    }
  }

  private class SeriesMockClient private constructor(
    private val host: String,
    private val token: String,
  ) {
    fun progressOrNull(itemId: String): ServerProgress? {
      val request =
        Request
          .Builder()
          .url("$host/api/me/progress/$itemId")
          .header("Authorization", "Bearer $token")
          .build()
      client.newCall(request).execute().use { response ->
        if (response.code == 404) return null
        val body = response.body.string()
        if (!response.isSuccessful) throw AssertionError("GET ${request.url} failed with ${response.code}: $body")
        val json = JSONObject(body)
        return ServerProgress(
          isFinished = json.getBoolean("isFinished"),
          currentTime = json.getDouble("currentTime"),
          lastUpdate = json.getLong("lastUpdate"),
          finishedAt = json.optLong("finishedAt").takeIf { it > 0 },
        )
      }
    }

    fun primeBookProgress(
      itemId: String,
      currentTime: Double,
      progress: Double,
    ) {
      val body =
        JSONObject()
          .put("currentTime", currentTime)
          .put("progress", progress)
          .toString()
      val request =
        Request
          .Builder()
          .url("$host/api/me/progress/$itemId")
          .header("Authorization", "Bearer $token")
          .patch(body.toRequestBody(JSON))
          .build()
      client.newCall(request).execute().use { response ->
        val text = response.body.string()
        if (!response.isSuccessful) throw AssertionError("PATCH ${request.url} failed with ${response.code}: $text")
      }
    }

    fun resetServer() {
      val request =
        Request
          .Builder()
          .url("$host/__reset")
          .post("{}".toRequestBody(JSON))
          .build()
      try {
        client.newCall(request).execute().use { it.body.close() }
      } catch (_: Exception) {
        // Best-effort cleanup so subsequent tests inherit clean mock progress state.
      }
    }

    fun setDownloadConfig(
      chunkDelayMs: Int,
      chunkSize: Int,
    ) {
      val body =
        JSONObject()
          .put("chunkDelayMs", chunkDelayMs)
          .put("chunkSize", chunkSize)
          .toString()
      val request =
        Request
          .Builder()
          .url("$host/__download_config")
          .post(body.toRequestBody(JSON))
          .build()
      client.newCall(request).execute().use { response ->
        val text = response.body.string()
        if (!response.isSuccessful) throw AssertionError("POST ${request.url} failed with ${response.code}: $text")
      }
    }

    fun resetDownloadConfig() {
      val body =
        JSONObject()
          .put("chunkDelayMs", 0)
          .put("chunkSize", DOWNLOAD_CHUNK_SIZE)
          .put("failItemIds", JSONObject())
          .put("failAfterBytes", JSONObject.NULL)
          .toString()
      val request =
        Request
          .Builder()
          .url("$host/__download_config")
          .post(body.toRequestBody(JSON))
          .build()
      try {
        client.newCall(request).execute().use { it.body.close() }
      } catch (_: Exception) {
        // Best-effort cleanup so subsequent tests inherit fast chunk streaming.
      }
    }

    companion object {
      private val JSON = "application/json".toMediaType()
      private val client =
        OkHttpClient
          .Builder()
          .connectTimeout(5, TimeUnit.SECONDS)
          .readTimeout(10, TimeUnit.SECONDS)
          .build()

      fun isReachable(): Boolean {
        val host = E2E_HOST.trimEnd('/')
        val request = Request.Builder().url("$host/status").build()
        return runCatching {
          client.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
      }

      fun login(): SeriesMockClient {
        val host = E2E_HOST.trimEnd('/')
        val body =
          JSONObject()
            .put("username", E2E_USERNAME)
            .put("password", E2E_PASSWORD)
            .toString()
        val request = Request.Builder().url("$host/login").post(body.toRequestBody(JSON)).build()
        client.newCall(request).execute().use { response ->
          val text = response.body.string()
          if (!response.isSuccessful) throw AssertionError("POST ${request.url} failed with ${response.code}: $text")
          val json = JSONObject(text)
          return SeriesMockClient(
            host = host,
            token = json.getJSONObject("user").getString("accessToken"),
          )
        }
      }
    }
  }

  private companion object {
    const val PLAYBACK_TIMEOUT_MS = 120_000L
    const val SLOW_CHUNK_DELAY_MS = 250
    const val DOWNLOAD_CHUNK_SIZE = 65_536
    const val CATALOG_SYNC_SETTLE_MS = 3_000L
  }
}
