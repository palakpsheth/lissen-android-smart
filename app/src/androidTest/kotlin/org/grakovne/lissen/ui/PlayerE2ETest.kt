package org.grakovne.lissen.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.ui.activity.AppActivity
import org.grakovne.lissen.ui.navigation.CONTINUE_PLAYBACK
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PlayerE2ETest {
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
  lateinit var libraryPreferences: LibraryPreferences

  @Inject
  lateinit var localCacheRepository: LocalCacheRepository

  @Inject
  lateinit var lissenMediaProvider: LissenMediaProvider

  @Inject
  lateinit var playbackTeardown: PlaybackGraphTeardown

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        preferencesReset.clearAll()
        E2ESession.restore()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
          mediaRepository.clearPlayingBook()
        }
      }

      override fun after() {
        libraryPreferences.disableForceCache()
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  private fun login() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
  }

  private fun loginAndOpenBook() {
    login()

    composeRule.onAllNodes(bookItemMatcher)[0].performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("playerScreen"),
      timeoutMillis = TIMEOUT_MS,
    )
  }

  private fun topVisibleBookTag(): String =
    composeRule
      .onAllNodes(bookItemMatcher)[0]
      .fetchSemanticsNode()
      .config[SemanticsProperties.TestTag]

  @Test
  fun player_showsChapterNumber() {
    loginAndOpenBook()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("playerChapterNumber"),
      timeoutMillis = TIMEOUT_MS,
    )

    composeRule.onNodeWithTag("playerChapterNumber").assertIsDisplayed()
  }

  @Test
  fun player_backButtonNavigatesToLibrary() {
    loginAndOpenBook()

    composeRule.onNodeWithTag("playerBackButton").performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("libraryScreen"),
      timeoutMillis = TIMEOUT_MS,
    )

    composeRule.onNodeWithTag("libraryScreen").assertIsDisplayed()
  }

  private fun continuePlayback(block: () -> Unit) {
    val launchIntent = composeRule.activity.intent

    composeRule.runOnUiThread {
      val activity = composeRule.activity
      activity.startActivity(Intent(activity, AppActivity::class.java).apply { action = CONTINUE_PLAYBACK })
    }

    try {
      block()
    } finally {
      composeRule.runOnUiThread { composeRule.activity.intent = launchIntent }
    }
  }

  private fun waitUntilPlaying(playing: Boolean) {
    composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { mediaRepository.isPlaying.value == playing }
  }

  @Test
  fun player_normalizesInconsistentServerChapters() {
    login()

    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasText("Zzz Pathological Chapters"))
    composeRule.onNodeWithText("Zzz Pathological Chapters").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value?.id == "book-3" }

    val chapters = mediaRepository.playingBook.value!!.chapters
    // raw fixture: 6 marks with an inverted span, an overlap, a zero-length mark, a duplicate
    // id and a last end of 290s on a 300s file -> 4 playable marks ending at 300 plus the
    // preserved zero-length mark
    assertEquals(5, chapters.size)
    val playable = chapters.filter { it.end > it.start }
    assertEquals(playable.map { it.start }.sorted(), playable.map { it.start })
    playable.zipWithNext { first, second -> assertEquals(first.end, second.start, 0.01) }
    chapters.forEach { assertEquals(it.end - it.start, it.duration, 0.01) }
    assertEquals(300.0, playable.last().end, 0.01)

    composeRule.onNodeWithTag("chapterListScroll").performScrollToIndex(2)
    composeRule.onNodeWithText("Middle").performClick()
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.currentChapterIndex.value == 2 }
  }

  @Test
  fun player_continuePlaybackStartsOnceAndKeepsThePauseAcrossSettings() {
    loginAndOpenBook()
    composeRule.onNodeWithTag("playerBackButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)

    continuePlayback {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
      waitUntilPlaying(true)

      composeRule.onNodeWithContentDescription("Pause").performClick()
      waitUntilPlaying(false)

      composeRule.onNodeWithTag("playerSettingsButton").performClick()
      composeRule.onNodeWithText("Application settings").performClick()
      composeRule.waitUntilAtLeastOneExists(hasTestTag("settingsScreen"), TIMEOUT_MS)

      Espresso.pressBack()
      composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)

      composeRule.waitForIdle()
      assertFalse(mediaRepository.isPlaying.value)

      Espresso.pressBack()
      composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)
    }
  }

  @Test
  fun player_backButtonPreservesLibraryScroll() {
    login()

    val firstBook = topVisibleBookTag()

    composeRule.onNodeWithTag("libraryGrid").performScrollToIndex(12)
    composeRule.waitForIdle()

    val topBeforeOpening = topVisibleBookTag()
    assertNotEquals(
      "the test should have scrolled past the first book",
      firstBook,
      topBeforeOpening,
    )

    composeRule.onAllNodes(bookItemMatcher)[0].performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("playerScreen"),
      timeoutMillis = TIMEOUT_MS,
    )

    composeRule.onNodeWithTag("playerBackButton").performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("libraryScreen"),
      timeoutMillis = TIMEOUT_MS,
    )
    composeRule.waitForIdle()

    val topAfterReturning = topVisibleBookTag()
    assertEquals(
      "library scroll position should be preserved after returning from the player",
      topBeforeOpening,
      topAfterReturning,
    )
  }

  @Test
  fun player_playsASelectedChapterAfterDownloadingOnlyTheCurrentOne() {
    loginAndOpenBook()
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaybackReady.value }
    val bookId = mediaRepository.playingBook.value!!.id
    val context = InstrumentationRegistry.getInstrumentation().targetContext

    composeRule
      .onNodeWithContentDescription(context.getString(R.string.player_screen_downloads_navigation), useUnmergedTree = true)
      .performClick()
    composeRule.onNodeWithText(context.getString(R.string.downloads_menu_download_option_current_chapter)).performClick()
    composeRule.waitUntil(TIMEOUT_MS) {
      kotlinx.coroutines.runBlocking { localCacheRepository.fetchBook(bookId) } != null
    }

    // resumption sees the cached item, the state the report was filed from
    libraryPreferences.enableForceCache()
    val cachedResult = kotlinx.coroutines.runBlocking { lissenMediaProvider.fetchBook(bookId) }
    val cached =
      requireNotNull(cachedResult as? OperationResult.Success) {
        "fetchBook($bookId) should succeed but was $cachedResult"
      }
    composeRule.runOnUiThread { mediaRepository.registerPlayingBook(cached.data) }

    // the resumed player must be on the cache-derived item, not the server one
    assertTrue(mediaRepository.playingBook.value!!.localProvided)
    assertTrue(mediaRepository.totalPosition.value < 150.0)
    assertEquals(0, mediaRepository.currentChapterIndex.value)

    captureScreenshot("11_before_tap")
    composeRule.onNodeWithTag("chapterListScroll").performScrollToNode(hasText("2 - Deep Sleep"))
    composeRule.onNodeWithText("2 - Deep Sleep").performClick()
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.currentChapterIndex.value == 1 && mediaRepository.totalPosition.value >= 150.0
    }
    captureScreenshot("11_after_tap")
  }

  private fun captureScreenshot(name: String) {
    composeRule.waitForIdle()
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
    assertTrue("Screenshot $name.png missing or tiny (${outFile.length()} bytes)", outFile.exists() && outFile.length() > 1024L)
  }
}
