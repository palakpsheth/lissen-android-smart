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
import io.mockk.verifyOrder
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
import org.junit.jupiter.api.Assertions.assertEquals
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
  private var pendingEarbudRescue = false
  private var elapsedMs = 10_000L

  private lateinit var callback: MediaLibrarySessionCallback

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(testDispatcher)

    pendingEarbudRescue = false
    every { session.player } returns sessionPlayer
    every { sessionPlayer.pause() } answers { pendingEarbudRescue = false }
    every { controller.packageName } returns "com.google.android.projection.gearhead"
    every { smartSleepTimerService.smartSleepPhase } returns smartSleepPhaseFlow
    every { smartSleepTimerService.hasPendingEarbudRescue } answers { pendingEarbudRescue }
    every { ambientTailController.isAmbientTailPlaying } returns isAmbientFlow
    every { smartSleepTimerService.rescueFade(any(), any()) } answers {
      smartSleepPhaseFlow.value = SmartSleepPhase.ARMED_NIGHTSTAND
      pendingEarbudRescue = !secondArg<Boolean>()
      true
    }
    every { smartSleepTimerService.commitDeferredEarbudRescue() } answers {
      pendingEarbudRescue = false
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
        assertTrue(pendingEarbudRescue)
        verify(exactly = 0) { sessionPlayer.pause() }

        // Before 700 ms deferred commit has NOT fired yet for this tap
        advanceTimeBy(500L)
        runCurrent()
        verify(exactly = idx) { smartSleepTimerService.commitDeferredEarbudRescue() }

        // After 700 ms deferred commit fires
        advanceTimeBy(250L)
        runCurrent()
        verify(exactly = idx + 1) { smartSleepTimerService.commitDeferredEarbudRescue() }
        assertFalse(pendingEarbudRescue)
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

      verifyOrder {
        smartSleepTimerService.stopResetChime()
        sessionPlayer.pause()
      }
      verify(exactly = 1) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }

      // Advance well past 700 ms -> deferred learner commit MUST remain cancelled!
      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
    }

  @Test
  fun `stale double-tap window is ignored and cancelled when hasPendingEarbudRescue is false`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING

      // 1st tap rescues fade and arms pending rescue window
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertTrue(pendingEarbudRescue)

      // External non-media-button pause/stop invalidates pending rescue in SmartSleepTimerService
      pendingEarbudRescue = false
      elapsedMs += 300L
      advanceTimeBy(300L)
      runCurrent()

      // Tap within 600 ms must pass through as a normal tap (NOT double-tap pause) and cancel deferred commit job
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      verify(exactly = 0) { sessionPlayer.pause() }
      verify(exactly = 0) { smartSleepTimerService.stopResetChime() }
      verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }

      // Even if pendingEarbudRescue became true before 600 ms elapsed from the 1st tap, lastRescueTapElapsedMs was cleared
      pendingEarbudRescue = true
      elapsedMs += 100L
      advanceTimeBy(100L)
      runCurrent()
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

      // Deferred learner commit from the invalidated 1st tap was also cancelled
      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
      verify(exactly = 0) { sessionPlayer.pause() }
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

  @Test
  fun `discrete KEYCODE_MEDIA_PLAY during canary fade rescues immediately without arming double-tap pause`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING

      val downHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
      val upHandled = callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY))

      assertTrue(downHandled, "ACTION_DOWN for KEYCODE_MEDIA_PLAY must be intercepted during Canary Fade")
      assertTrue(upHandled, "Paired ACTION_UP for KEYCODE_MEDIA_PLAY must be consumed")
      verify(exactly = 1) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, true) }
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
      verify(exactly = 0) { sessionPlayer.pause() }

      // Follow-up taps within 600 ms must NOT trigger double-tap pause
      elapsedMs += 250L
      advanceTimeBy(250L)
      runCurrent()

      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

      advanceTimeBy(1_000L)
      runCurrent()
      verify(exactly = 0) { sessionPlayer.pause() }
      verify(exactly = 0) { smartSleepTimerService.stopResetChime() }
      verify(exactly = 0) { smartSleepTimerService.commitDeferredEarbudRescue() }
      verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }
    }

  @Test
  fun `discrete KEYCODE_MEDIA_PLAY repeat events are consumed while fading or while down was consumed`() =
    runTest(scheduler) {
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING

      // Repeat event before initial down is consumed while fading without calling rescueFade
      assertTrue(
        callback.onMediaButtonEvent(
          session,
          controller,
          keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, repeatCount = 1),
        ),
      )
      verify(exactly = 0) { smartSleepTimerService.rescueFade(any(), any()) }

      // Initial ACTION_DOWN rescues and transitions phase out of CANARY_FADING while key is still held
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertEquals(SmartSleepPhase.ARMED_NIGHTSTAND, smartSleepPhaseFlow.value)

      // Repeat while held (consumedDownKeyCode == KEYCODE_MEDIA_PLAY) is still consumed
      assertTrue(
        callback.onMediaButtonEvent(
          session,
          controller,
          keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, repeatCount = 2),
        ),
      )
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))
      verify(exactly = 1) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, true) }

      // Repeat while non-fading and not consumed passes through
      assertFalse(
        callback.onMediaButtonEvent(
          session,
          controller,
          keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, repeatCount = 1),
        ),
      )
    }

  @Test
  fun `discrete KEYCODE_MEDIA_PLAY passes through when rescueFade returns false or outside canary fade and during ambient tail`() =
    runTest(scheduler) {
      // 1. rescueFade == false during CANARY_FADING
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
      every { smartSleepTimerService.rescueFade(any(), any()) } returns false

      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))
      verify(exactly = 1) { smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, true) }

      // 2. Non-fading states (INACTIVE, ARMED_NIGHTSTAND)
      listOf(SmartSleepPhase.INACTIVE, SmartSleepPhase.ARMED_NIGHTSTAND).forEach { phase ->
        smartSleepPhaseFlow.value = phase
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))
      }

      // 3. AMBIENT_TAIL state passes through without stopping ambient tail or rescuing
      smartSleepPhaseFlow.value = SmartSleepPhase.AMBIENT_TAIL
      isAmbientFlow.value = true
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))

      verify(exactly = 1) { smartSleepTimerService.rescueFade(any(), any()) }
      verify(exactly = 0) { ambientTailController.stopAndRestorePausedBook(any()) }
    }

  @Test
  fun `stale consumedDownKeyCode from dropped ACTION_UP is cleared on subsequent pass-through ACTION_DOWN`() =
    runTest(scheduler) {
      // 1. KEYCODE_MEDIA_PLAY consumed during CANARY_FADING, but Bluetooth drops ACTION_UP
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertEquals(SmartSleepPhase.ARMED_NIGHTSTAND, smartSleepPhaseFlow.value)

      // Later non-fading KEYCODE_MEDIA_PLAY ACTION_DOWN passes through and clears stale consumedDownKeyCode so ACTION_UP also passes through
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))

      // 2. KEYCODE_MEDIA_PAUSE consumed during AMBIENT_TAIL, but Bluetooth drops ACTION_UP
      isAmbientFlow.value = true
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      isAmbientFlow.value = false
      smartSleepPhaseFlow.value = SmartSleepPhase.INACTIVE

      // Later non-fading KEYCODE_MEDIA_PAUSE ACTION_DOWN passes through and clears stale consumedDownKeyCode so ACTION_UP also passes through
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
    }

  @Test
  fun `interleaved pass-through KEYCODE_MEDIA_PLAY does not wipe held KEYCODE_MEDIA_PAUSE consumedDownKeyCode`() =
    runTest(scheduler) {
      // 1. Hold KEYCODE_MEDIA_PAUSE during CANARY_FADING -> rescues fade and leaves phase in ARMED_NIGHTSTAND
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertEquals(SmartSleepPhase.ARMED_NIGHTSTAND, smartSleepPhaseFlow.value)

      // 2. Interleaved pass-through KEYCODE_MEDIA_PLAY arrives while KEYCODE_MEDIA_PAUSE is still held
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))

      // 3. Held KEYCODE_MEDIA_PAUSE repeat and paired ACTION_UP must still be consumed
      assertTrue(
        callback.onMediaButtonEvent(
          session,
          controller,
          keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, repeatCount = 1),
        ),
      )
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

      // 4. Symmetric check: held KEYCODE_MEDIA_PLAY is not wiped by interleaved pass-through KEYCODE_MEDIA_PAUSE
      advanceTimeBy(1_000L)
      runCurrent()
      smartSleepPhaseFlow.value = SmartSleepPhase.CANARY_FADING
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
      assertEquals(SmartSleepPhase.ARMED_NIGHTSTAND, smartSleepPhaseFlow.value)

      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
      assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))
    }
}

@Suppress("DEPRECATION")
internal fun keyIntent(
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
