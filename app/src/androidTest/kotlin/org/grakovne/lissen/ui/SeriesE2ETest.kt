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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.grakovne.lissen.content.LissenMediaProvider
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
import java.util.concurrent.TimeUnit
import javax.inject.Inject

// Real-data provenance: live ABS 2.37.1 collection (1,943 books, 265 series; audited 2026-12-24)
// has comma-containing series ("Fred, the Vampire Accountant"), dual-series book ("Night Fall" in
// "Secret Histories (Eddie Drood) #12" and "Nightside #13"), MediaProgress.js:245 reverting
// isFinished when PATCH sends currentTime, and DELETE /api/me/progress/{id} returning 404 after clear.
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
  lateinit var mediaProvider: LissenMediaProvider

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
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-2"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-4"), TIMEOUT_MS)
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
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-2"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Midnight Tales")).assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-2").assertIsDisplayed()
  }

  @Test
  fun longPressBookMarkCompletedAndMarkNewUpdatesRowAndSyncs() {
    // Prime both target books as in-progress (currentTime=50.0, progress=0.5) before opening the
    // series so GET /api/me persists their progressIds and Mark Completed exercises the ABS 2.37.1
    // MediaProgress.js:245 invariant (must omit currentTime) while Mark New proves DELETE /api/me/progress/{id}.
    primeMockProgress("book-2", currentTime = 50.0, progress = 0.5)
    primeMockProgress("book-4", currentTime = 50.0, progress = 0.5)
    runBlocking {
      mediaProvider.invalidateProgressCache()
    }

    openMidnightTalesSeriesFromPlayer()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-2").assert(hasText("50%"))
        composeRule.onNodeWithTag("seriesBookState_book-4").assert(hasText("50%"))
      }.isSuccess
    }

    composeRule.onNodeWithTag("seriesBook_book-2").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("actionMarkCompleted"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkCompleted").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-2").assert(hasText("Finished"))
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("1 of 3 listened"))
      }.isSuccess
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      fetchMockProgress("book-2")?.optBoolean("isFinished", false) == true
    }

    composeRule.waitUntilDoesNotExist(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesBook_book-2").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("actionMarkNew"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkNew").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-2").assert(hasText("Not started"))
        composeRule.onNodeWithTag("seriesHeaderSummary").assert(hasText("0 of 3 listened"))
      }.isSuccess
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      fetchMockProgress("book-2") == null
    }

    // Mark New directly on an in-progress book must also delete server progress (404) without
    // leaving stale progress behind on ABS 2.37.1.
    composeRule.waitUntilDoesNotExist(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesBook_book-4").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("actionMarkNew"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkNew").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      runCatching {
        composeRule.onNodeWithTag("seriesBookState_book-4").assert(hasText("Not started"))
      }.isSuccess
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      fetchMockProgress("book-4") == null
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
      val request =
        Request
          .Builder()
          .url("${E2E_HOST.trimEnd('/')}/__reset")
          .post("{}".toRequestBody(JSON))
          .build()
      httpClient.newCall(request).execute().use { it.body.close() }
    } catch (_: Exception) {
      // Ignore reset errors if run against a server without /__reset.
    }
  }

  private fun primeMockProgress(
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
        .url("${E2E_HOST.trimEnd('/')}/api/me/progress/$itemId")
        .patch(body.toRequestBody(JSON))
        .build()
    httpClient.newCall(request).execute().use { response ->
      val text = response.body.string()
      assertTrue("PATCH ${request.url} failed with ${response.code}: $text", response.isSuccessful)
    }
  }

  private fun fetchMockProgress(itemId: String): JSONObject? {
    val request =
      Request
        .Builder()
        .url("${E2E_HOST.trimEnd('/')}/api/me/progress/$itemId")
        .get()
        .build()
    return httpClient.newCall(request).execute().use { response ->
      if (response.code == 404) {
        null
      } else if (response.isSuccessful) {
        JSONObject(response.body.string())
      } else {
        null
      }
    }
  }

  private companion object {
    val JSON = "application/json".toMediaType()
    val httpClient: OkHttpClient =
      OkHttpClient
        .Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()
  }
}
