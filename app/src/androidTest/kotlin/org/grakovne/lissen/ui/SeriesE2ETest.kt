package org.grakovne.lissen.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.outbox.AccountDataResetter
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.ui.activity.AppActivity
import org.json.JSONObject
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
class SeriesE2ETest {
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

  private fun openBookFromLibrary(bookId: String) {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_$bookId"))
    composeRule.onNodeWithTag("bookItem_$bookId").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.playingBook.value?.id == bookId && mediaRepository.isPlaybackReady.value
    }
  }

  private fun openMidnightTalesSeriesFromPlayer() {
    openBookFromLibrary("book-1")
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerSeriesLink_0"), TIMEOUT_MS)
    composeRule.onNodeWithTag("playerSeriesLink_0").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-1"), TIMEOUT_MS)
  }

  @Test
  fun seriesLinkFromPlayerListsTheWholeSeriesInOrder() {
    openMidnightTalesSeriesFromPlayer()

    composeRule.onNodeWithTag("seriesHeader").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesTopBarTitle").assert(hasText("Midnight Tales")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Midnight Tales")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesHeaderBookCount").assert(hasText("3 books")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-1").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-2").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-4").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-3").assertDoesNotExist()

    val top1 = composeRule.onNodeWithTag("seriesBook_book-1").getUnclippedBoundsInRoot().top
    val top2 = composeRule.onNodeWithTag("seriesBook_book-2").getUnclippedBoundsInRoot().top
    val top4 = composeRule.onNodeWithTag("seriesBook_book-4").getUnclippedBoundsInRoot().top
    assertTrue("Expected book-1 above book-2 ($top1 < $top2)", top1 < top2)
    assertTrue("Expected book-2 above book-4 ($top2 < $top4)", top2 < top4)
  }

  @Test
  fun tappingASeriesBookOpensItInThePlayer() {
    openMidnightTalesSeriesFromPlayer()

    composeRule.onNodeWithTag("seriesBook_book-2").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.playingBook.value?.id == "book-2" &&
        composeRule.onAllNodes(hasText("Zephyr Night Stories")).fetchSemanticsNodes().isNotEmpty()
    }
  }

  @Test
  fun infoSheetSeriesLinkOpensTheSeriesScreen() {
    openBookFromLibrary("book-1")

    composeRule.onNodeWithTag("playerInfoButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("linkedSearchSeries"), TIMEOUT_MS)
    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-1"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Midnight Tales")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-2").assertIsDisplayed()
  }

  @Test
  fun longPressBookMarkCompletedAndMarkNewUpdatesRowAndSyncs() {
    openMidnightTalesSeriesFromPlayer()

    composeRule.onNodeWithTag("seriesBook_book-1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkCompleted").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-1").assert(hasText("Finished"))
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("1 of 3 listened"))
      }.isSuccess
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      fetchMockProgress("book-1")?.optBoolean("isFinished", false) == true
    }

    composeRule.waitUntilDoesNotExist(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesBook_book-1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkNew").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-1").assert(hasText("Not started"))
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("0 of 3 listened"))
      }.isSuccess
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      val progress = fetchMockProgress("book-1")
      progress == null ||
        (!progress.optBoolean("isFinished", true) && progress.optDouble("progress", 1.0) == 0.0)
    }
  }

  @Test
  fun seriesActionsMarkSeriesCompletedRequiresConfirmation() {
    openMidnightTalesSeriesFromPlayer()

    composeRule.onNodeWithTag("seriesActionsButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkSeriesCompleted").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("actionConfirmMarkSeriesCompleted"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionConfirmMarkSeriesCompleted").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("3 of 3 listened"))
        composeRule.onNodeWithTag("seriesBookState_book-1").assert(hasText("Finished"))
        composeRule.onNodeWithTag("seriesBookState_book-2").assert(hasText("Finished"))
        composeRule.onNodeWithTag("seriesBookState_book-4").assert(hasText("Finished"))
      }.isSuccess
    }
  }

  @Test
  fun commaSeriesAndDualSeriesBooksNavigateToExactSeries() {
    openBookFromLibrary("book-6")

    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerSeriesLink_0"), TIMEOUT_MS)
    composeRule
      .onNodeWithTag("playerSeriesLink_0")
      .assert(hasText("Fred, the Vampire Accountant #01"))
      .performClick()

    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-6"), TIMEOUT_MS)
    composeRule
      .onNodeWithTag("seriesHeaderTitle")
      .assert(hasText("Fred, the Vampire Accountant"))
      .assertIsDisplayed()

    composeRule.onNodeWithTag("seriesBackButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerBackButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("playerBackButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)
    composeRule.waitUntilBookItemsExist()

    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_book-7"))
    composeRule.onNodeWithTag("bookItem_book-7").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.playingBook.value?.id == "book-7" && mediaRepository.isPlaybackReady.value
    }

    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerSeriesLink_1"), TIMEOUT_MS)
    composeRule
      .onNodeWithTag("playerSeriesLink_0")
      .assert(hasText("Secret Histories (Eddie Drood) #12"))
      .assertIsDisplayed()
    composeRule
      .onNodeWithTag("playerSeriesLink_1")
      .assert(hasText("Nightside #13"))
      .performClick()

    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-7"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Nightside")).assertIsDisplayed()
  }

  private fun resetMockServer() {
    try {
      val connection =
        URI.create("${E2E_HOST.trimEnd('/')}/__reset").toURL().openConnection() as HttpURLConnection
      try {
        connection.requestMethod = "POST"
        connection.connectTimeout = HTTP_TIMEOUT_MS
        connection.readTimeout = HTTP_TIMEOUT_MS
        connection.doOutput = true
        connection.outputStream.use { it.write("{}".toByteArray()) }
        connection.responseCode
      } finally {
        connection.disconnect()
      }
    } catch (_: Exception) {
      // Ignore reset errors if run against a server without /__reset.
    }
  }

  private fun fetchMockProgress(itemId: String): JSONObject? {
    val connection =
      URI
        .create("${E2E_HOST.trimEnd('/')}/api/me/progress/$itemId")
        .toURL()
        .openConnection() as HttpURLConnection
    return try {
      connection.requestMethod = "GET"
      connection.connectTimeout = HTTP_TIMEOUT_MS
      connection.readTimeout = HTTP_TIMEOUT_MS
      if (connection.responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
        null
      } else if (connection.responseCode in 200..299) {
        val body = connection.inputStream.bufferedReader().use { it.readText() }
        JSONObject(body)
      } else {
        null
      }
    } finally {
      connection.disconnect()
    }
  }

  private companion object {
    const val HTTP_TIMEOUT_MS = 5_000
  }
}
