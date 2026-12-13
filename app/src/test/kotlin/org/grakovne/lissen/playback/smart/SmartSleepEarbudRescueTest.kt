package org.grakovne.lissen.playback.smart

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.MediaLibrarySessionCallback
import org.grakovne.lissen.playback.MediaLibraryTree
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
class SmartSleepEarbudRescueTest {
  private val scheduler = TestCoroutineScheduler()
  private val testDispatcher = StandardTestDispatcher(scheduler)

  private val context = mockk<Context>(relaxed = true)
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val mediaRepository = mockk<MediaRepository>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val libraryTree = mockk<MediaLibraryTree>(relaxed = true)
  private val syncService = mockk<PlaybackSynchronizationService>(relaxed = true)
  private val activeMediaControllers = ActiveMediaControllers()
  private val ambientTailController = mockk<AmbientTailController>(relaxed = true)
  private val smartSleepTimerService = mockk<SmartSleepTimerService>(relaxed = true)
  private val telemetryRecorder = mockk<SmartSleepTelemetryRecorder>(relaxed = true)

  private val session = mockk<MediaSession>(relaxed = true)
  private val sessionPlayer = mockk<Player>(relaxed = true)
  private val controller = mockk<MediaSession.ControllerInfo>(relaxed = true)

  private val smartSleepPhaseFlow = MutableStateFlow(SmartSleepPhase.INACTIVE)
  private val isAmbientFlow = MutableStateFlow(false)
  private var elapsedMs = 10_000L

  private lateinit var callback: MediaLibrarySessionCallback

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(testDispatcher)

    every { session.player } returns sessionPlayer
    every { controller.packageName } returns "com.google.android.projection.gearhead"
    every { smartSleepTimerService.smartSleepPhase } returns smartSleepPhaseFlow
    every { ambientTailController.isAmbientTailPlaying } returns isAmbientFlow
    every { smartSleepTimerService.rescueFade(any(), any()) } answers {
      smartSleepPhaseFlow.value = SmartSleepPhase.ARMED_NIGHTSTAND
      true
    }
    every { ambientTailController.stopAndRestorePausedBook(any()) } just Runs

    callback =
      MediaLibrarySessionCallback(
        context = context,
        preferences = preferences,
        mediaRepository = mediaRepository,
        lissenMediaProvider = mediaProvider,
        libraryTree = libraryTree,
        playbackSynchronizationService = syncService,
        activeMediaControllers = activeMediaControllers,
        ambientTailController = ambientTailController,
        smartSleepTimerService = smartSleepTimerService,
        smartSleepTelemetryRecorder = telemetryRecorder,
      ).apply {
        elapsedRealtimeProvider = { elapsedMs }
      }
  }

  @AfterEach
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `onConnect and onDisconnected track Android Auto controllers with ref-counting`() {
    assertFalse(activeMediaControllers.isAndroidAutoConnected())

    callback.onDisconnected(session, controller)
    assertFalse(activeMediaControllers.isAndroidAutoConnected())

    // Simulate two concurrent controllers from the same Android Auto package
    activeMediaControllers.onConnected("com.google.android.projection.gearhead")
    activeMediaControllers.onConnected("com.google.android.projection.gearhead")
    assertTrue(activeMediaControllers.isAndroidAutoConnected())

    callback.onDisconnected(session, controller)
    assertTrue(activeMediaControllers.isAndroidAutoConnected())

    callback.onDisconnected(session, controller)
    assertFalse(activeMediaControllers.isAndroidAutoConnected())
  }

  @Test
  fun `single earbud tap during canary fade rescues seamlessly and commits learner update after 700ms`() =
    runTest(scheduler) {
      listOf(
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
      ).forEachIndexed { idx, keyCode ->
        smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
        elapsedMs += 5_000L

        val downHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, keyCode))
        val upHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, keyCode))

        assertTrue(downHandled, "ACTION_DOWN for keyCode=$keyCode must be intercepted during fade")
        assertTrue(upHandled, "Paired ACTION_UP for keyCode=$keyCode must be consumed")
        verify(exactly = 0) { sessionPlayer.pause() }

        // Before 700 ms deferred commit has NOT fired yet for this tap
        advanceTimeBy(500L)
        runCurrent()
        verify(exactly = idx) { smartSleepTimerService.commitDeferredEarbudRescue() }

        // After 700 ms deferred commit fires
        advanceTimeBy(250L)
        runCurrent()
        verify(exactly = idx + 1) { smartSleepTimerService.commitDeferredEarbudRescue() }
      }

      verify(exactly = 3) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, false) }
    }

  @Test
  fun `second earbud tap within 600ms cancels deferred learner commit and pauses playback`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING

      // 1st tap rescues fade seamlessly
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      verify(exactly = 1) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, false) }
      verify(exactly = 0) { sessionPlayer.pause() }

      // 2nd tap arrives 400 ms later (<= 600 ms window)
      elapsedMs += 400L
      advanceTimeBy(400L)
      runCurrent()

      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

      verify(exactly = 1) { sessionPlayer.pause() }
      verify(exactly = 1) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }

      // Advance well past 700 ms -> deferred learner commit MUST remain cancelled!
      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
    }

  @Test
  fun `key repeat events with repeatCount greater than 0 do not rescue or double-tap pause`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING

      val handled =
        callback.onMediaButtonEvent(
          session,
          controller,
          keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, repeatCount = 1),
        )

      assertTrue(handled)
      verify(exactly = 0) { smartSleepTimerService.rescueFade(any(), any()) }
      verify(exactly = 0) { sessionPlayer.pause() }
    }

  @Test
  fun `first earbud tap during ambient tail stops ambient tail and restores paused book in silence`() =
    runTest(scheduler) {
      isAmbientFlow.value = true

      val downHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK))
      val upHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK))

      assertTrue(downHandled)
      assertTrue(upHandled)
      verify(exactly = 1) { ambientTailController.stopAndRestorePausedBook(true) }
      verify(exactly = 0) { sessionPlayer.play() }
      verify(exactly = 0) { smartSleepTimerService.rescueFade(any(), any()) }
    }

  @Test
  fun `standard sleep timer fade is not hijacked by earbud rescue`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.INACTIVE

      listOf(
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
      ).forEach { keyCode ->
        val downHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, keyCode))
        val upHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, keyCode))

        assertFalse(downHandled, "Standard timer fade must not intercept keyCode=$keyCode")
        assertFalse(upHandled)
      }

      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 0) { smartSleepTimerService.rescueFade(any(), any()) }
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
    }

  @Test
  fun `earbud tap does not schedule deferred commit when rescueFade returns false`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
      every { smartSleepTimerService.rescueFade(any(), any()) } returns false

      val downHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))

      assertFalse(downHandled)
      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 1) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, false) }
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
    }

  @Suppress("DEPRECATION")
  private fun keyIntent(
    action: Int,
    keyCode: Int,
    repeatCount: Int = 0,
  ): Intent {
    val event =
      mockk<KeyEvent> {
        every { this@mockk.action } returns action
        every { this@mockk.keyCode } returns keyCode
        every { this@mockk.repeatCount } returns repeatCount
      }
    return mockk<Intent> {
      every { getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) } returns event
    }
  }
}
