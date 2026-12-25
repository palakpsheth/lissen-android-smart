package org.grakovne.lissen.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.R
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.outbox.AccountDataResetter
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.ui.activity.AppActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URI
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DownloadControlE2ETest {
  @get:Rule(order = 0)
  val grantPermissionsRule: GrantPermissionRule =
    GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

  @get:Rule(order = 1)
  val hiltRule = HiltAndroidRule(this)

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var mediaRepository: MediaRepository

  @Inject
  lateinit var accountDataResetter: AccountDataResetter

  @Inject
  lateinit var pendingActionProcessor: PendingActionProcessor

  @Inject
  lateinit var downloadCoordinator: DownloadCoordinator

  @Inject
  lateinit var downloadQueueRepository: DownloadQueueRepository

  @Inject
  lateinit var contentCachingManager: ContentCachingManager

  @Inject
  lateinit var localCacheRepository: LocalCacheRepository

  @Inject
  lateinit var playbackTeardown: PlaybackGraphTeardown

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        runBlocking {
          downloadCoordinator.clearAllAndDropCache()
          accountDataResetter.reset()
        }
        resetMockServer()
        preferencesReset.clearAll()
        E2ESession.restore()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
          mediaRepository.clearPlayingBook()
        }
        pendingActionProcessor.onCreate()
      }

      override fun after() {
        resetMockServer()
        runBlocking {
          pendingActionProcessor.cancelDrain()
          downloadCoordinator.clearAllAndDropCache()
          accountDataResetter.reset()
        }
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  private val targetContext
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private fun openBookOneInPlayer() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_book-1"))
    composeRule.onNodeWithTag("bookItem_book-1").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.playingBook.value?.id == "book-1" && mediaRepository.isPlaybackReady.value
    }
  }

  private fun openDownloadsSheet() {
    val downloadsLabel = targetContext.getString(R.string.player_screen_downloads_navigation)
    composeRule.onNodeWithText(downloadsLabel, useUnmergedTree = true).performClick()
    composeRule.waitUntilAtLeastOneExists(
      hasText(targetContext.getString(R.string.downloads_menu_download_book)),
      TIMEOUT_MS,
    )
  }

  @Test
  fun downloadPauseResumeDeleteFromPlayerSheet() {
    openBookOneInPlayer()
    configureMockDownload("""{"chunkDelayMs":200,"chunkSize":65536}""")

    openDownloadsSheet()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadOptionEntireSeries"), TIMEOUT_MS)
    composeRule
      .onNodeWithText(targetContext.getString(R.string.downloads_menu_download_option_entire_book))
      .performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      downloadCoordinator.statusOf("book-1").status is CacheStatus.Caching
    }

    openDownloadsSheet()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadProgressText"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadPauseButton"), TIMEOUT_MS)

    composeRule.onNodeWithTag("downloadPauseButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadResumeButton"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadDeleteButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadProgressText").assertTextContains("Paused", substring = true)

    composeRule.onNodeWithTag("downloadResumeButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadPauseButton"), TIMEOUT_MS)

    composeRule.onNodeWithTag("downloadPauseButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadDeleteButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadDeleteButton").performClick()

    composeRule.waitUntilDoesNotExist(hasTestTag("downloadDeleteButton"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      downloadCoordinator.statusOf("book-1").status is CacheStatus.Idle &&
        contentCachingManager.partialFiles("book-1").isEmpty() &&
        runBlocking { downloadQueueRepository.fetchById("book-1") == null }
    }
  }

  @Test
  fun downloadErrorShowsRetryAndCompletesAfterRecovery() {
    openBookOneInPlayer()
    configureMockDownload("""{"failItemIds":{"book-1":404},"chunkDelayMs":0}""")

    openDownloadsSheet()
    composeRule
      .onNodeWithText(targetContext.getString(R.string.downloads_menu_download_option_entire_book))
      .performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      downloadCoordinator.statusOf("book-1").status is CacheStatus.Error
    }

    openDownloadsSheet()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadRetryButton"), TIMEOUT_MS)
    composeRule
      .onNodeWithTag("downloadProgressText")
      .assertIsDisplayed()
      .assertTextContains("Server error (404)", substring = true)
    composeRule.onNodeWithTag("downloadDeleteButton").assertIsDisplayed()

    configureMockDownload("""{"failItemIds":{},"chunkDelayMs":0}""")
    composeRule.onNodeWithTag("downloadRetryButton").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      downloadCoordinator.statusOf("book-1").status is CacheStatus.Completed &&
        runBlocking { localCacheRepository.fetchBook("book-1") != null }
    }
  }

  @Test
  fun entireSeriesDownloadEnqueuesAllUnfinishedSeriesBooks() {
    openBookOneInPlayer()
    configureMockDownload("""{"chunkDelayMs":200,"chunkSize":65536}""")

    openDownloadsSheet()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadOptionEntireSeries"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadOptionEntireSeries").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      val queued = runBlocking { downloadQueueRepository.fetchBySeries("series-1") }
      queued.map { it.itemId }.toSet() == setOf("book-1", "book-2", "book-4")
    }

    val queuedSeriesIds = runBlocking { downloadQueueRepository.fetchBySeries("series-1").map { it.itemId } }
    assertEquals(listOf("book-1", "book-2", "book-4"), queuedSeriesIds)

    runBlocking { downloadCoordinator.stopSeries("series-1") }
    composeRule.waitUntil(TIMEOUT_MS) {
      runBlocking { downloadQueueRepository.fetchBySeries("series-1").isEmpty() } &&
        contentCachingManager.partialFiles("book-1").isEmpty()
    }
  }

  private fun configureMockDownload(jsonBody: String) {
    val statusCode = postMockEndpoint("/__download_config", jsonBody)
    assertTrue("Expected 200 from /__download_config, got $statusCode", statusCode in 200..299)
  }

  private fun resetMockServer() {
    try {
      postMockEndpoint("/__reset", "{}")
    } catch (_: Exception) {
      // Ignore reset errors if run against a server without /__reset.
    }
  }

  private fun postMockEndpoint(
    path: String,
    jsonBody: String,
  ): Int {
    val connection =
      URI.create("${E2E_HOST.trimEnd('/')}$path").toURL().openConnection() as HttpURLConnection
    return try {
      connection.requestMethod = "POST"
      connection.connectTimeout = HTTP_TIMEOUT_MS
      connection.readTimeout = HTTP_TIMEOUT_MS
      connection.setRequestProperty("Content-Type", "application/json")
      connection.doOutput = true
      connection.outputStream.use { it.write(jsonBody.toByteArray()) }
      connection.responseCode
    } finally {
      connection.disconnect()
    }
  }

  private companion object {
    const val HTTP_TIMEOUT_MS = 5_000
  }
}
