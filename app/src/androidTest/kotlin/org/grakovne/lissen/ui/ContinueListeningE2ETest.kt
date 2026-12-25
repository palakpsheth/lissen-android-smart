package org.grakovne.lissen.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
class ContinueListeningE2ETest {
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

  @Test
  fun continueListeningShowsBooksAndSeriesSections() {
    composeRule.loginToLibrary()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("booksInProgressHeader"), TIMEOUT_MS)

    composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesInProgressHeader").assertIsDisplayed()
    composeRule.onNodeWithText("Expeditionary Force").assertDoesNotExist()
    composeRule
      .onNodeWithTag("bookInProgress_book-1")
      .assertIsDisplayed()
      .assert(hasText("A Sleepy Hollow Journey"))
    composeRule
      .onNodeWithTag("bookInProgress_book-5")
      .assertIsDisplayed()
      .assert(hasText("Solo Drift Chronicles"))
    composeRule
      .onNodeWithTag("seriesInProgress_midnight_tales")
      .assertIsDisplayed()
      .assert(hasText("Midnight Tales"))
    composeRule
      .onNodeWithTag("seriesInProgress_series-2")
      .assertIsDisplayed()
      .assert(hasText("Midnight Tales II"))

    val booksHeaderBottom = composeRule.onNodeWithTag("booksInProgressHeader").getUnclippedBoundsInRoot().bottom
    val seriesHeaderTop = composeRule.onNodeWithTag("seriesInProgressHeader").getUnclippedBoundsInRoot().top
    val book5Bounds = composeRule.onNodeWithTag("bookInProgress_book-5").getUnclippedBoundsInRoot()
    assertTrue("Standalone book-5 must render under booksInProgressHeader", book5Bounds.top >= booksHeaderBottom)
    assertTrue("Standalone book-5 must render above seriesInProgressHeader", book5Bounds.bottom <= seriesHeaderTop)

    composeRule.onNodeWithTag("seriesInProgress_book-5").assertDoesNotExist()
    val seriesCardNodes =
      composeRule
        .onAllNodes(
          SemanticsMatcher("seriesInProgress card") { node ->
            node.config
              .getOrNull(SemanticsProperties.TestTag)
              ?.startsWith("seriesInProgress_") == true
          },
        ).fetchSemanticsNodes()
    assertEquals(2, seriesCardNodes.size)
    assertTrue(
      "Standalone book-5 must not render under seriesInProgressHeader",
      seriesCardNodes.none { node ->
        node.config
          .getOrNull(SemanticsProperties.Text)
          ?.any { it.text.contains("Solo Drift Chronicles") } == true
      },
    )
  }

  @Test
  fun tappingASeriesCardOpensItsBookDirectly() {
    composeRule.loginToLibrary()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesInProgress_midnight_tales"), TIMEOUT_MS)

    composeRule.onNodeWithTag("seriesInProgress_midnight_tales").performClick()

    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value?.id == "book-1" }
  }

  @Test
  fun tappingNextSeriesCardOpensNextBookDirectly() {
    composeRule.loginToLibrary()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesInProgress_series-2"), TIMEOUT_MS)

    composeRule.onNodeWithTag("seriesInProgress_series-2").performClick()

    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value?.id == "book-3" }
  }

  @Test
  fun longPressOnABookCardOpensBookActionSheet() {
    composeRule.loginToLibrary()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookInProgress_book-1"), TIMEOUT_MS)

    composeRule.onNodeWithTag("bookInProgress_book-1").performTouchInput { longClick() }

    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkCompleted").assertIsDisplayed()
    composeRule.onNodeWithTag("actionDownload").assertIsDisplayed()
  }

  @Test
  fun longPressOnASeriesCardOpensSeriesActionSheetAndSeriesScreen() {
    composeRule.loginToLibrary()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesInProgress_series-2"), TIMEOUT_MS)

    composeRule.onNodeWithTag("seriesInProgress_series-2").performTouchInput { longClick() }

    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionOpenSeries").assertIsDisplayed()
    composeRule.onNodeWithTag("actionDownloadSeries").assertIsDisplayed()
    composeRule.onNodeWithTag("actionOpenSeries").performClick()

    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBook_book-3"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesHeaderTitle").assert(hasText("Midnight Tales II")).assertIsDisplayed()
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

  private companion object {
    const val HTTP_TIMEOUT_MS = 5_000
  }
}
