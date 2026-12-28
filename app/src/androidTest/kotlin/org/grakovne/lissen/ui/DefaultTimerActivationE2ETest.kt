package org.grakovne.lissen.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackEvent
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.SleepTimerFadeService
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.service.PlaybackTimer
import org.grakovne.lissen.playback.smart.AmbientTailController
import org.grakovne.lissen.playback.smart.SmartSleepChimePlayer
import org.grakovne.lissen.playback.smart.SmartSleepTimerService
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
@androidx.annotation.OptIn(UnstableApi::class)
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

  @Inject
  lateinit var smartSleepTimerService: SmartSleepTimerService

  @Inject
  lateinit var smartSleepChimePlayer: SmartSleepChimePlayer

  @Inject
  lateinit var sleepTimerFadeService: SleepTimerFadeService

  @Inject
  lateinit var ambientTailController: AmbientTailController

  @Inject
  lateinit var playbackTimer: PlaybackTimer

  @Inject
  lateinit var exoPlayer: ExoPlayer

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        preferencesReset.clearAll()
        E2ESession.restore()
        runOnMain {
          smartSleepTimerService.onCreate()
          sleepTimerFadeService.onCreate()
          mediaRepository.clearPlayingBook()
        }
      }

      override fun after() {
        runOnMain {
          smartSleepChimePlayer.stop()
          smartSleepTimerService.destroy()
          playbackTimer.stopTimer()
          sleepTimerFadeService.cancelFadeAndRestore()
          ambientTailController.cancelWithoutRestore()
        }
        playbackPreferences.savePerBookTimerOption(BOOK_1_ID, null)
        playbackPreferences.savePerBookTimerOption(BOOK_2_ID, null)
        mediaRepository.playingBook.value
          ?.id
          ?.let { playbackPreferences.savePerBookTimerOption(it, null) }
        playbackPreferences.saveDefaultTimerOption(null)
        playbackPreferences.saveSleepTimerSettings(SleepTimerSettings.Default)
        playbackPreferences.saveSmartSleepLearnedState(SmartSleepLearnedState.Empty)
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

    // pin the app-default path: a restored per-book entry would bypass it
    playbackPreferences.savePerBookTimerOption(BOOK_1_ID, null)
    openBook(BOOK_1_ID, play = false)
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
    openBook(BOOK_1_ID, play = true)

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
    openBook(BOOK_1_ID, play = true)
    assertNull(mediaRepository.timerOption.value)

    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)

    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
  }

  @Test
  fun expiredTimer_rearmsOnTheNextResume() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(DurationTimerOption(60))
    openBook(BOOK_1_ID, play = true)
    // a remembered per-book timer is the case the latch used to disarm
    runOnMain { playbackPreferences.savePerBookTimerOption(BOOK_1_ID, DurationTimerOption(60)) }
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
    openBook(BOOK_1_ID, play = true)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }

    runOnMain { mediaRepository.updateTimer(null) }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == null }

    pauseIfPlaying()
    playIfPaused()
    var eligible = true
    runOnMain { eligible = defaultTimerActivator.isEligible() }
    assertFalse("an explicit cancel must not re-arm on resume", eligible)
    assertNull(mediaRepository.timerOption.value)

    // supersedes clearPreparedItem() + playIfPaused(): real UI back-navigation + paused reopen now resets cancelled Smart Sleep
    pauseIfPlaying()
    navigateBackToLibrary()
    openBook(BOOK_1_ID, play = false)

    composeRule.waitUntil(TIMEOUT_MS) {
      var nowEligible = false
      runOnMain { nowEligible = defaultTimerActivator.isEligible() }
      nowEligible && mediaRepository.timerOption.value == SmartTimerOption
    }
    assertFalse("book should remain paused on reopen", mediaRepository.isPlaying.value)
    assertEquals(SmartTimerOption, mediaRepository.timerOption.value)
    assertNavBarShowsSmartSleepPreview()
  }

  @Test
  fun pausedSmartSleepPreview_unseenBookInheritsAppDefault() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    playbackPreferences.savePerBookTimerOption(BOOK_1_ID, DurationTimerOption(30))
    playbackPreferences.savePerBookTimerOption(BOOK_2_ID, null)

    openBook(BOOK_2_ID, play = false)

    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
    assertFalse("unseen book must stay paused until user taps Play", mediaRepository.isPlaying.value)
    assertEquals(SmartTimerOption, mediaRepository.timerOption.value)
    assertNavBarShowsSmartSleepPreview()
  }

  @Test
  fun smartSleepExpiry_ambientTailOff_rearmsWhilePausedAndStaysArmedOnPlay() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    playbackPreferences.saveSleepTimerSettings(
      SleepTimerSettings.Default.copy(
        ambientSoundMode = AmbientSoundMode.OFF,
        canaryFadeSeconds = LearnableInt(15, learnEnabled = false),
      ),
    )

    openBook(BOOK_1_ID, play = true)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }

    triggerSmartCanaryExpiry(fadeSeconds = 1)

    composeRule.waitUntil(TIMEOUT_MS) {
      !mediaRepository.isPlaying.value &&
        !smartSleepTimerService.isExpiryPending.value &&
        playbackPreferences.getSmartSleepLearnedState().lastUnrescuedExpiry?.bookId == BOOK_1_ID
    }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
    assertFalse("playback must be paused after Smart Sleep expiry", mediaRepository.isPlaying.value)
    assertFalse("ambient tail must remain off", ambientTailController.isAmbientTailPlaying.value)
    assertEquals(SmartTimerOption, mediaRepository.timerOption.value)
    assertNavBarShowsSmartSleepPreview()

    playIfPaused()
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.isPlaying.value &&
        mediaRepository.timerOption.value == SmartTimerOption &&
        smartSleepTimerService.isActive
    }
    assertEquals(SmartTimerOption, mediaRepository.timerOption.value)
    assertNavBarShowsSmartSleepPreview()
  }

  @Test
  fun smartSleepExpiry_ambientTailOn_shakeWakeRearmsAcrossPausePlayAndReopen() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    playbackPreferences.saveSleepTimerSettings(
      SleepTimerSettings.Default.copy(
        ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
        ambientSoundMinutes = 1,
        canaryFadeSeconds = LearnableInt(15, learnEnabled = false),
      ),
    )

    openBook(BOOK_1_ID, play = true)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }

    triggerSmartCanaryExpiry(fadeSeconds = 1)

    composeRule.waitUntil(TIMEOUT_MS) {
      ambientTailController.isAmbientTailPlaying.value && !smartSleepTimerService.isExpiryPending.value
    }
    composeRule.waitUntil(TIMEOUT_MS) {
      var ambientPlaying = false
      runOnMain { ambientPlaying = exoPlayer.isPlaying }
      ambientPlaying
    }
    assertFalse("book playback must appear paused while ambient tail plays", mediaRepository.isPlaying.value)
    assertNull("timer option must be cleared while ambient tail plays", mediaRepository.timerOption.value)

    // Shake-wake path: feed alternating IMU shake samples into ambientWakeListener on main thread.
    val baseElapsedMs = SystemClock.elapsedRealtime() + 1_000L
    runOnMain {
      repeat(4) { index ->
        val ax = if (index % 2 == 0) 7_000.toShort() else (-7_000).toShort()
        val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9_810, 0)
        smartSleepTimerService.feedAmbientWakeImuSampleForTest(baseElapsedMs + index * 250L, sample, 7.0f)
      }
    }

    composeRule.waitUntil(TIMEOUT_MS) {
      !ambientTailController.isAmbientTailPlaying.value &&
        mediaRepository.isPlaying.value &&
        mediaRepository.timerOption.value == SmartTimerOption
    }
    assertNavBarShowsSmartSleepPreview()
    captureScreenshot("smart_sleep_rearmed_after_shake_wake")

    pauseIfPlaying()
    playIfPaused()
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.isPlaying.value && mediaRepository.timerOption.value == SmartTimerOption
    }
    assertNavBarShowsSmartSleepPreview()

    pauseIfPlaying()
    navigateBackToLibrary()
    openBook(BOOK_1_ID, play = false)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }
    assertFalse("book should remain paused on reopen after shake-wake", mediaRepository.isPlaying.value)
    assertNavBarShowsSmartSleepPreview()
  }

  @Test
  fun smartSleepCanaryFadeRescue_withResetChimeEnabled_keepsPlaybackAndSmartTimerActive() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)
    playbackPreferences.saveSleepTimerSettings(
      SleepTimerSettings.Default.copy(
        resetChimeEnabled = true,
        resetChimeSound = ResetChimeSound.SOFT_CHIME,
        resetChimeVolume = 0.35f,
        ambientSoundMode = AmbientSoundMode.OFF,
        canaryFadeSeconds = LearnableInt(15, learnEnabled = false),
      ),
    )

    openBook(BOOK_1_ID, play = true)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.timerOption.value == SmartTimerOption }

    val beforeChimeCount = smartSleepChimePlayer.playStartedCount.get()
    var volumeBeforeFade = 1f
    runOnMain { volumeBeforeFade = exoPlayer.volume }

    triggerSmartCanaryExpiry(fadeSeconds = 3)
    composeRule.waitUntil(TIMEOUT_MS) {
      var currentVolume = volumeBeforeFade
      runOnMain { currentVolume = exoPlayer.volume }
      smartSleepTimerService.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING &&
        sleepTimerFadeService.isFading.value &&
        currentVolume < volumeBeforeFade - 0.05f
    }

    var rescued = false
    runOnMain {
      rescued = smartSleepTimerService.rescueFade(SmartSleepEventType.SHAKE_RESCUE)
    }
    assertTrue("rescueFade during CANARY_FADING must return true", rescued)

    composeRule.waitUntil(TIMEOUT_MS) {
      smartSleepTimerService.smartSleepPhase.value != SmartSleepPhase.CANARY_FADING &&
        !sleepTimerFadeService.isFading.value
    }
    composeRule.waitUntil(5_000L) {
      smartSleepChimePlayer.playStartedCount.get() > beforeChimeCount
    }

    var volumeAfterRescue = 0f
    var suppressionReason = -1
    runOnMain {
      volumeAfterRescue = exoPlayer.volume
      suppressionReason = exoPlayer.playbackSuppressionReason
    }
    assertTrue(
      "Real SmartSleepChimePlayer must start chime playback on Canary Fade rescue",
      smartSleepChimePlayer.playStartedCount.get() > beforeChimeCount,
    )
    assertEquals(
      "Chime playback must not trigger audio-focus suppression on ExoPlayer",
      Player.PLAYBACK_SUPPRESSION_REASON_NONE,
      suppressionReason,
    )
    assertTrue("playback must stay playing after Canary Fade rescue", mediaRepository.isPlaying.value)
    assertEquals(SmartTimerOption, mediaRepository.timerOption.value)
    assertTrue(
      "phase must leave CANARY_FADING after rescue (was ${smartSleepTimerService.smartSleepPhase.value})",
      smartSleepTimerService.smartSleepPhase.value != SmartSleepPhase.CANARY_FADING,
    )
    assertTrue("SmartSleepTimerService must remain active after rescue", smartSleepTimerService.isActive)
    assertEquals("ExoPlayer volume must restore after Canary Fade rescue", volumeBeforeFade, volumeAfterRescue, 0.01f)
    assertNavBarShowsSmartSleepPreview()
  }

  private fun openBook(
    bookId: String,
    play: Boolean,
  ) {
    val matcher = hasTestTag("bookItem_$bookId")
    try {
      composeRule.onNodeWithTag("libraryGrid").performScrollToNode(matcher)
    } catch (_: AssertionError) {
      // Book may already be visible without scrolling or list may still be populating.
    }
    composeRule.waitUntilAtLeastOneExists(matcher, TIMEOUT_MS)
    composeRule.onNodeWithTag("bookItem_$bookId").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value?.id == bookId }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.isPlaybackReady.value }
    composeRule.waitForIdle()
    if (play) {
      playIfPaused()
    }
  }

  private fun navigateBackToLibrary() {
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerBackButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("playerBackButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)
    composeRule.waitUntilBookItemsExist()
  }

  private fun triggerSmartCanaryExpiry(fadeSeconds: Int = 1) {
    composeRule.waitUntil(TIMEOUT_MS) {
      smartSleepTimerService.isActive &&
        smartSleepTimerService.smartSleepPhase.value != SmartSleepPhase.INACTIVE
    }
    runOnMain {
      smartSleepTimerService.triggerCanaryFadeForTest(fadeSeconds)
    }
  }

  private fun assertNavBarShowsSmartSleepPreview() {
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerNavBar"), TIMEOUT_MS)
    val inNavBar = hasAnyAncestor(hasTestTag("playerNavBar"))
    val smartTimerNode = inNavBar and (hasText("Smart") or hasText(":", substring = true))
    composeRule.waitUntilAtLeastOneExists(smartTimerNode, TIMEOUT_MS)
    composeRule.onNode(inNavBar and hasText("Timer")).assertDoesNotExist()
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

  private companion object {
    const val BOOK_1_ID = "book-1"
    const val BOOK_2_ID = "book-2"
  }
}
