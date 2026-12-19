package org.grakovne.lissen.ui

import android.Manifest
import android.graphics.Bitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackEvent
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.ui.activity.AppActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.time.ZonedDateTime
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DefaultTimerActivationE2ETest {
  @get:Rule(order = 0)
  val grantPermissionsRule: GrantPermissionRule =
    GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

  @get:Rule(order = 1)
  val hiltRule = HiltAndroidRule(this)

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var mediaRepository: MediaRepository

  @Inject
  lateinit var playbackPreferences: PlaybackPreferences

  @Inject
  lateinit var playbackTeardown: PlaybackGraphTeardown

  @Inject
  lateinit var eventBus: PlaybackEventBus

  @Inject
  lateinit var defaultTimerActivator: DefaultTimerActivator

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
        mediaRepository.playingBook.value
          ?.id
          ?.let { playbackPreferences.savePerBookTimerOption(it, null) }
        playbackPreferences.saveDefaultTimerOption(null)
        playbackPreferences.saveSleepTimerSettings(SleepTimerSettings.Default)
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  @Test
  fun defaultSmartTimer_isAppliedOutsideTheBedtimeSchedule() {
    // log in before writing preferences: E2ESession snapshots secure prefs on first login
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()

    val now = ZonedDateTime.now()
    val nowMinute = now.hour * 60 + now.minute
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)

    // Explicitly outside the schedule window, independent of the wall clock at test time.
    playbackPreferences.saveSleepTimerSettings(
      SleepTimerSettings.Default.copy(
        scheduleEnabled = true,
        scheduleStartMinutes = LearnableInt((nowMinute + 120) % 1440, learnEnabled = false),
        scheduleEndMinutes = LearnableInt((nowMinute + 180) % 1440, learnEnabled = false),
      ),
    )

    composeRule.onAllNodes(bookItemMatcher)[0].performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value != null }
    // pin the app-default path: a restored per-book entry would bypass it
    val bookId = mediaRepository.playingBook.value?.id
    if (bookId != null) playbackPreferences.savePerBookTimerOption(bookId, null)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaybackReady.value }
    composeRule.waitForIdle()
    if (!mediaRepository.isPlaying.value) {
      composeRule.waitUntilAtLeastOneExists(hasContentDescription("Play"), TIMEOUT_MS)
      composeRule.onNodeWithContentDescription("Play").performClick()
    }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaying.value }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value != null }
    captureScreenshot("timer_default_after_play")

    val timerOption = mediaRepository.timerOption.value
    assertEquals(
      "the default timer must arm outside the bedtime schedule",
      SmartTimerOption,
      timerOption,
    )
  }

  @Test
  fun perBookTimer_winsOverTheAppDefault() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    val bookId = openFirstBookAndPlay()

    runOnMain { mediaRepository.updateTimer(DurationTimerOption(15)) }
    pauseIfPlaying()
    runOnMain { mediaRepository.clearPreparedItem() }
    playIfPaused()

    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value != null }
    assertEquals(
      "the remembered per-book timer must win over the app default",
      15,
      (mediaRepository.timerOption.value as DurationTimerOption).duration,
    )
  }

  @Test
  fun changedDefault_appliesWhileAlreadyPlaying() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(null)
    openFirstBookAndPlay()
    assertNull(mediaRepository.timerOption.value)

    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)

    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
  }

  @Test
  fun expiredTimer_rearmsOnTheNextResume() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(DurationTimerOption(60))
    val bookId = openFirstBookAndPlay()
    // a remembered per-book timer is the case the latch used to disarm
    runOnMain { playbackPreferences.savePerBookTimerOption(bookId, DurationTimerOption(60)) }
    pauseIfPlaying()
    runOnMain { mediaRepository.clearPreparedItem() }
    playIfPaused()
    composeRule.waitUntil(TIMEOUT_MS) { (mediaRepository.timerOption.value as? DurationTimerOption)?.duration == 60 }

    runOnMain { eventBus.emit(PlaybackEvent.TimerExpired) }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == null }

    pauseIfPlaying()
    playIfPaused()

    composeRule.waitUntil(TIMEOUT_MS) { (mediaRepository.timerOption.value as? DurationTimerOption)?.duration == 60 }
  }

  @Test
  fun cancelledTimer_staysOffUntilTheBookIsReopened() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    openFirstBookAndPlay()
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }

    runOnMain { mediaRepository.updateTimer(null) }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == null }

    pauseIfPlaying()
    playIfPaused()
    var eligible = true
    runOnMain { eligible = defaultTimerActivator.isEligible() }
    assertFalse("an explicit cancel must not re-arm on resume", eligible)
    assertNull(mediaRepository.timerOption.value)

    pauseIfPlaying()
    runOnMain { mediaRepository.clearPreparedItem() }
    playIfPaused()

    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
  }

  private fun openFirstBookAndPlay(): String {
    composeRule.onAllNodes(bookItemMatcher)[0].performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value != null }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaybackReady.value }
    composeRule.waitForIdle()
    playIfPaused()
    return mediaRepository.playingBook.value!!.id
  }

  private fun playIfPaused() {
    if (mediaRepository.isPlaying.value) return
    runOnMain { mediaRepository.togglePlayPause() }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaying.value }
  }

  private fun pauseIfPlaying() {
    if (mediaRepository.isPlaying.value.not()) return
    runOnMain { mediaRepository.togglePlayPause() }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaying.value.not() }
  }

  private fun runOnMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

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
