package org.grakovne.lissen.playback.smart

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.PowerManager
import android.view.KeyEvent
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.MainThread
import org.grakovne.lissen.playback.MediaLibrarySessionCallback
import org.grakovne.lissen.playback.MediaLibraryTree
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackCommand
import org.grakovne.lissen.playback.PlaybackEvent
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackFixtures.bookmark
import org.grakovne.lissen.playback.PlaybackFixtures.chapter
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.PlayerConnection
import org.grakovne.lissen.playback.RewindOnPauseService
import org.grakovne.lissen.playback.SleepTimerFadeService
import org.grakovne.lissen.playback.SmartSleepProjectionState
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.PlaybackSteps
import org.grakovne.lissen.playback.service.Countdown
import org.grakovne.lissen.playback.service.CountdownFactory
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.grakovne.lissen.playback.service.PlaybackTimer
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.smart.telemetry.SmartSleepTelemetryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class SmartSleepInteractionTest {
  private val scheduler = TestCoroutineScheduler()
  private val testDispatcher = StandardTestDispatcher(scheduler)

  private val context = mockk<Context>(relaxed = true)
  private val powerManager = mockk<PowerManager>(relaxed = true)
  private val wakeLock = mockk<PowerManager.WakeLock>(relaxed = true)
  private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val autoSkipPreferences = mockk<AutoSkipPreferences>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val syncService = mockk<PlaybackSynchronizationService>(relaxed = true)
  private val signalCollector = mockk<SmartSleepSignalCollector>(relaxed = true)
  private val telemetryRecorder = mockk<SmartSleepTelemetryRecorder>(relaxed = true)
  private val defaultTimerActivator = mockk<DefaultTimerActivator>(relaxed = true)
  private val chimePlayer = mockk<SmartSleepChimePlayer>(relaxed = true)
  private val syncState = SyncStateStore()
  private val eventBus = PlaybackEventBus()
  private val onlineLearner = SmartSleepOnlineLearner()

  private val playerListeners = CopyOnWriteArrayList<Player.Listener>()
  private val signalListeners = CopyOnWriteArrayList<SmartSleepSignalCollector.SignalListener>()
  private val countdowns = mutableListOf<ManualCountdown>()

  private lateinit var playbackTimer: PlaybackTimer
  private lateinit var ambientTailController: AmbientTailController
  private lateinit var fadeService: SleepTimerFadeService
  private lateinit var service: SmartSleepTimerService

  private var playerVolume = 0.8f
  private var playerIsPlaying = true
  private var playerPlayWhenReady = true
  private var playerIndex = 1
  private var playerPosMs = 20_000L
  private var playerMediaItems = listOf(MediaItem.Builder().setMediaId("ch0").build(), MediaItem.Builder().setMediaId("ch1").build())
  private var currentElapsedMs = 1_000L
  private var currentSettings =
    SleepTimerSettings(
      fadeEnabled = false,
      canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
      nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
      extraPreFadeRewindMinutes = LearnableInt(0, learnEnabled = false),
      ambientSoundMode = AmbientSoundMode.OFF,
      createLastAwakeBookmark = true,
    )
  private var currentLearned = SmartSleepLearnedState.Empty
  private var currentSignals = stillNightSignals(elapsedMs = 1_000L)

  private val utcZone = ZoneId.of("UTC")
  private var clockInstant = ZonedDateTime.of(2026, 12, 13, 23, 30, 0, 0, utcZone).toInstant()
  private val mutableClock =
    object : Clock() {
      override fun getZone(): ZoneId = utcZone

      override fun withZone(zone: ZoneId): Clock = this

      override fun instant(): Instant = clockInstant
    }

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(testDispatcher)

    every { context.getSystemService(Context.POWER_SERVICE) } returns powerManager
    every { powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, any()) } returns wakeLock
    every { wakeLock.isHeld } returns true

    every { exoPlayer.addListener(any()) } answers { playerListeners.add(firstArg()) }
    every { exoPlayer.removeListener(any()) } answers { playerListeners.remove(firstArg()) }
    every { exoPlayer.volume } answers { playerVolume }
    every { exoPlayer.volume = any() } answers { playerVolume = firstArg() }
    every { exoPlayer.isPlaying } answers { playerIsPlaying }
    every { exoPlayer.playWhenReady } answers { playerPlayWhenReady }
    every { exoPlayer.playWhenReady = any() } answers { playerPlayWhenReady = firstArg() }
    every { exoPlayer.currentMediaItemIndex } answers { playerIndex }
    every { exoPlayer.currentPosition } answers { playerPosMs }
    every { exoPlayer.mediaItemCount } answers { playerMediaItems.size }
    every { exoPlayer.getMediaItemAt(any()) } answers { playerMediaItems[firstArg()] }
    every { exoPlayer.currentMediaItem } answers { playerMediaItems.getOrNull(playerIndex) }
    every { exoPlayer.pause() } answers {
      playerPlayWhenReady = false
      playerIsPlaying = false
      playerListeners.forEach {
        it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        it.onIsPlayingChanged(false)
      }
    }
    every { exoPlayer.seekTo(any<Int>(), any<Long>()) } answers {
      playerIndex = firstArg()
      playerPosMs = secondArg()
    }

    every { preferences.getPlaybackSpeed() } returns 1.5f
    every { preferences.getSleepTimerSettings() } answers { currentSettings }
    every { preferences.getSmartSleepLearnedState() } answers { currentLearned }
    every { preferences.saveSmartSleepLearnedState(any()) } answers { currentLearned = firstArg() }
    every { preferences.updateSmartSleepLearnedState(any()) } answers {
      val transform = firstArg<(SmartSleepLearnedState) -> SmartSleepLearnedState>()
      currentLearned = transform(currentLearned).clamped()
      currentLearned
    }
    every { autoSkipPreferences.get(any()) } returns AutoSkipConfiguration.disabled

    every { signalCollector.addListener(any()) } answers { signalListeners.add(firstArg()) }
    every { signalCollector.removeListener(any()) } answers { signalListeners.remove(firstArg()) }
    every { signalCollector.collectSignals(any(), any(), any(), any()) } answers {
      currentSignals.copy(snapshot = currentSignals.snapshot.copy(elapsedRealtimeMs = firstArg()))
    }

    coEvery { mediaProvider.provideBookmarks(any()) } returns emptyList()
    coEvery { mediaProvider.updateAndProvideBookmarks(any()) } returns emptyList()
    coEvery { mediaProvider.createBookmark(any(), any(), any()) } answers {
      bookmark(position = thirdArg(), title = firstArg())
    }
    coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } just Runs

    playbackTimer =
      PlaybackTimer(eventBus, exoPlayer).apply {
        countdownFactory =
          CountdownFactory { total, _, _, onFinished ->
            ManualCountdown(total, onFinished).also { countdowns += it }
          }
      }

    ambientTailController =
      AmbientTailController(context, exoPlayer, defaultTimerActivator, eventBus, preferences).apply {
        uriParser = { uriStr ->
          mockk<Uri> {
            every { this@mockk.toString() } returns uriStr
          }
        }
      }

    fadeService = SleepTimerFadeService(exoPlayer, eventBus, preferences, playbackTimer, ambientTailController)
    fadeService.onCreate()

    service =
      SmartSleepTimerService(
        context = context,
        exoPlayer = exoPlayer,
        preferences = preferences,
        autoSkipPreferences = autoSkipPreferences,
        syncState = syncState,
        playbackEventBus = eventBus,
        playbackTimer = playbackTimer,
        sleepTimerFadeService = fadeService,
        playbackSynchronizationService = syncService,
        ambientTailController = ambientTailController,
        signalCollector = signalCollector,
        telemetryRecorder = telemetryRecorder,
        onlineLearner = onlineLearner,
        mediaProvider = mediaProvider,
        clock = mutableClock,
        chimePlayer = chimePlayer,
      ).apply {
        mainDispatcher = testDispatcher
        ioDispatcher = testDispatcher
        elapsedRealtimeProvider = { currentElapsedMs }
      }
    service.onCreate()
    scheduler.runCurrent()
  }

  @AfterEach
  fun tearDown() {
    service.destroy()
    Dispatchers.resetMain()
  }

  @Nested
  inner class RewindGuardAndFadeOwnership {
    @Test
    fun `smart timer expiry sets isSmartTimerExpiring before pause so RewindOnPauseService does not double rewind`() {
      val book = podcast(progress = progress(50.0))
      syncState.update { it.start(book) }
      every { preferences.getRewindOnPause() } returns RewindOnPauseSettings(enabled = true, seconds = 15)

      val rewindService =
        RewindOnPauseService(
          player = exoPlayer,
          preferences = preferences,
          autoSkipPreferences = autoSkipPreferences,
          syncState = syncState,
          playbackTimer = playbackTimer,
          ambientTailController = ambientTailController,
        )
      rewindService.onCreate()

      playerListeners.forEach {
        it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        it.onIsPlayingChanged(true)
      }

      playbackTimer.startTimer(45.0, SmartTimerOption)
      assertTrue(playbackTimer.isSmartTimerRunning)

      countdowns.single().finish()

      assertTrue(playbackTimer.isSmartTimerExpiring)
      assertFalse(playbackTimer.isSmartTimerRunning)
      verify(exactly = 0) { exoPlayer.seekTo(any<Long>()) }

      val events = mockk<Player.Events> { every { contains(any()) } answers { firstArg<Int>() == Player.EVENT_PLAY_WHEN_READY_CHANGED } }
      playerListeners.toList().forEach { it.onEvents(exoPlayer, events) }
      assertFalse(playbackTimer.isSmartTimerExpiring)
    }

    @Test
    fun `canary fade ignores fadeEnabled false and MAX_FADE_SECONDS 60 and ignores TimerTick while smart timer runs`() =
      runTest(scheduler) {
        currentSettings = currentSettings.copy(fadeEnabled = false, fadeSeconds = 10)
        playerVolume = 1.0f

        fadeService.startCanaryFade(fadeSeconds = 90)
        playbackTimer.startTimer(90.0, SmartTimerOption)

        assertTrue(fadeService.isFading.value)

        advanceTimeBy(45_000L)
        runCurrent()
        assertEquals(0.5f, playerVolume, 0.05f)

        // Emitting a fixed-timer tick while SmartTimerOption runs must NOT re-trigger or reset fade
        eventBus.emit(PlaybackEvent.TimerTick(5L))
        runCurrent()
        assertTrue(playerVolume in 0.45f..0.55f)

        assertTrue(fadeService.cancelFadeAndRestore())
        assertFalse(fadeService.isFading.value)
        assertEquals(1.0f, playerVolume, 0.001f)
      }

    @Test
    fun `fade service suppresses restoreVolume when ambient tail is already playing`() =
      runTest(scheduler) {
        playerVolume = 1.0f
        fadeService.startCanaryFade(fadeSeconds = 10)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(0f, playerVolume, 0.001f)

        // Expire while player still reports isPlaying = true so restore is deferred
        playerIsPlaying = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        runCurrent()
        assertEquals(0f, playerVolume, 0.001f)

        // Start ambient tail at 0.15f before player finishes stopping
        ambientTailController.startAmbientTail(
          mode = AmbientSoundMode.BROWN_NOISE,
          durationMinutes = 10,
          volume = 0.15f,
          restoreItems = playerMediaItems,
          restoreIndex = 0,
          restorePositionMs = 5_000L,
          originalVolume = 1.0f,
        )
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(0.15f, playerVolume, 0.001f)

        // Late onIsPlayingChanged(false) must NOT blast 1.0f over 0.15f ambient audio
        playerListeners.toList().forEach { it.onIsPlayingChanged(false) }
        assertEquals(0.15f, playerVolume, 0.001f)
      }
  }

  @Nested
  inner class CanaryFadeRewindBookmarkAndAmbientExpiry {
    @Test
    fun `unrescued canary expiry rewinds cross-chapter with introEndMs floor, flushes sync, upserts bookmark, and starts ambient tail`() =
      runTest(scheduler) {
        val book =
          podcast(
            id = "book-1",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 120.0, publishedAt = 2L),
              ),
            progress = progress(130.0),
          )
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-1") } returns AutoSkipConfiguration(introSeconds = 15, outroSeconds = 20)

        // Start in chapter 1 at 10s (total 130s). With 2 min extra rewind -> rawTarget = 10s into ch0 (< 15s introEndMs -> clamped to 15s!).
        playerIndex = 1
        playerPosMs = 10_000L
        playerVolume = 0.9f
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(2, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            ambientSoundMinutes = 10,
            ambientSoundVolume = 0.15f,
            createLastAwakeBookmark = true,
          )

        // Simulate empty cache, server has a manual bookmark at 15s AND an old Last Awake at 60s
        coEvery { mediaProvider.updateAndProvideBookmarks("book-1") } returns
          listOf(
            bookmark(position = 15.0, itemId = "book-1", title = "User Note"),
            bookmark(position = 60.0, itemId = "book-1", title = "Last Awake · 22:15"),
          )

        service.startSmartTimer(TimerActivationSource.MANUAL)

        // Advance monotonic 1s ticks until Canary Fade triggers
        var fadeCmd: PlaybackCommand.StartCanaryFade? = null
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
          if (service.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING && fadeCmd == null) {
            fadeCmd = eventBus.commands.first() as? PlaybackCommand.StartCanaryFade
          }
        }

        assertNotNull(fadeCmd, "Canary fade command should have been emitted")
        assertEquals(30, fadeCmd!!.fadeSeconds)
        verify { wakeLock.acquire(45_000L) }
        verify { signalCollector.setHighRateShakeMode(true) }

        // Wire PlaybackService's handling of StartCanaryFade
        val startedFade = requireNotNull(fadeCmd)
        fadeService.startCanaryFade(startedFade.fadeSeconds)
        playbackTimer.startTimer(startedFade.fadeSeconds.toDouble(), SmartTimerOption)

        // Simulate book advancing during fade (must still rewind from fade-start snapshot 130s, not 160s!)
        playerPosMs = 40_000L

        // Unrescued expiry fires
        countdowns.single().finish()
        advanceUntilIdle()

        // Cross-chapter rewind landed at chapter 0, 10_000ms -> floored to introEndMs = 15_000ms!
        verify { exoPlayer.seekTo(0, 15_000L) }

        // Mandatory paused progress flush occurred BEFORE ambient tail took over
        coVerifyOrder {
          syncService.suspendSyncForExpirySeek()
          exoPlayer.seekTo(0, 15_000L)
          syncService.flushPausedProgressAndSuspendSync(book, 15.0, 15.0)
          exoPlayer.setMediaItem(match { it.mediaId == "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE" })
        }

        // Old Last Awake at 60s dropped; new Last Awake offset +1s to 16.0s to avoid clobbering manual bookmark at 15.0s!
        coVerify(exactly = 1) { mediaProvider.dropBookmark(match { it.title == "Last Awake · 22:15" }) }
        coVerify(exactly = 1) { mediaProvider.createBookmark("Last Awake · 23:30", "book-1", 16.0) }

        // Sensors & wake lock released; ambient tail playing at 0.15f
        verify(exactly = 1) {
          telemetryRecorder.recordDiscreteEvent(
            type = SmartSleepEventType.CANARY_EXPIRED,
            valueFloat = 2f,
            bookPositionSec = 15.0,
          )
        }
        verify { signalCollector.stop(any()) }
        verify { wakeLock.release() }
        assertTrue(ambientTailController.isAmbientTailPlaying.value)
        assertEquals(0.15f, playerVolume, 0.001f)
      }

    @Test
    fun `rewind landing inside previous chapter outro is never forward-clamped on outroStartMs and skips drop on same-second Last Awake`() =
      runTest(scheduler) {
        val book =
          podcast(
            id = "book-2",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 120.0, publishedAt = 2L),
              ),
            progress = progress(170.0),
          )
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-2") } returns AutoSkipConfiguration(introSeconds = 10, outroSeconds = 20)

        // Start in ch1 at 50s (total 170s). Rewind 1 min -> 110s = ch0 @ 110s (inside ch0's 100..120s outro!).
        // Must stay at 110_000ms, never forward-clamped!
        playerIndex = 1
        playerPosMs = 50_000L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(1, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )

        coEvery { mediaProvider.updateAndProvideBookmarks("book-2") } returns
          listOf(bookmark(position = 110.0, itemId = "book-2", title = "Last Awake · 23:00"))

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(30), eventBus.commands.first())

        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        verify { exoPlayer.seekTo(0, 110_000L) }
        verify(exactly = 1) {
          telemetryRecorder.recordDiscreteEvent(
            type = SmartSleepEventType.CANARY_EXPIRED,
            valueFloat = 1f,
            bookPositionSec = 110.0,
          )
        }
        // Same-second Last Awake match -> MUST skip dropBookmark and overwrite in place via createBookmark!
        coVerify(exactly = 0) { mediaProvider.dropBookmark(any()) }
        coVerify(exactly = 1) { mediaProvider.createBookmark("Last Awake · 23:30", "book-2", 110.0) }
      }

    @Test
    fun `collision offset walks down instead of leaving the chapter`() =
      runTest(scheduler) {
        // default fixture: c0 0..30, c1 30..70, c2 70..120; wake at 89.5, rewind 60 -> 29.5
        val book = podcast(id = "book-5", progress = progress(89.5))
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-5") } returns AutoSkipConfiguration.disabled
        playerIndex = 2
        playerPosMs = 19_500L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(1, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-5") } returns
          listOf(bookmark(position = 29.0, itemId = "book-5", title = "manual"))

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        coVerify(exactly = 1) { mediaProvider.createBookmark(any(), "book-5", 28.0) }
      }

    @Test
    fun `a manual bookmark in a sub-second chapter is never clobbered`() =
      runTest(scheduler) {
        // c0 is shorter than one second, so 0 is its only whole second. Wake at 59.8 s into
        // c1 (total 60.2), rewind 60 s -> target 0.2 s, inside c0, colliding with the manual 0.0.
        val book =
          podcast(
            id = "book-7",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 0.4, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 120.0, publishedAt = 2L),
              ),
            progress = progress(60.2),
          )
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-7") } returns AutoSkipConfiguration.disabled
        playerIndex = 1
        playerPosMs = 59_800L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(1, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-7") } returns
          listOf(
            bookmark(position = 0.0, itemId = "book-7", title = "manual"),
            bookmark(position = 20.0, itemId = "book-7", title = "Last Awake · 22:15"),
          )

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        coVerify(exactly = 0) { mediaProvider.createBookmark(any(), any(), any()) }
        coVerify(exactly = 0) { mediaProvider.dropBookmark(any()) }
      }

    @Test
    fun `a bookmark target in a sub-second chapter is never moved into a neighbour`() =
      runTest(scheduler) {
        // c1 is shorter than one second: 10.7 s floors to the stored second 10.0, which lies in c0.
        val book =
          podcast(
            id = "book-8",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 10.5, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 0.4, publishedAt = 2L),
                chapter(id = "c2", index = 2, duration = 109.1, publishedAt = 3L),
              ),
            progress = progress(10.7),
          )
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-8") } returns AutoSkipConfiguration.disabled
        playerIndex = 1
        playerPosMs = 200L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(0, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-8") } returns
          listOf(
            bookmark(position = 10.0, itemId = "book-8", title = "manual"),
            bookmark(position = 20.0, itemId = "book-8", title = "Last Awake · 22:15"),
          )

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        coVerify(exactly = 0) { mediaProvider.createBookmark(any(), any(), any()) }
        coVerify(exactly = 0) { mediaProvider.dropBookmark(any()) }
      }

    @Test
    fun `a prior last awake missing from the cache is still dropped`() =
      runTest(scheduler) {
        val book = podcast(id = "book-6")
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-6") } returns AutoSkipConfiguration.disabled
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(1, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-6") } returns
          listOf(
            bookmark(position = 5.0, itemId = "book-6", title = "manual"),
            bookmark(position = 20.0, itemId = "book-6", title = "Last Awake · 22:15"),
          )

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        coVerify(exactly = 1) { mediaProvider.dropBookmark(match { it.title == "Last Awake · 22:15" }) }
      }

    @Test
    fun `last awake bookmark records the rewound chapter even when it is not on the device`() =
      runTest(scheduler) {
        val book =
          podcast(
            id = "book-4",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L, available = false),
                chapter(id = "c1", index = 1, duration = 120.0, publishedAt = 2L),
              ),
            progress = progress(170.0),
          )
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-4") } returns AutoSkipConfiguration.disabled
        playerIndex = 1
        playerPosMs = 50_000L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(1, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-4") } returns emptyList()

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)

        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        // playback cannot enter c0 offline and stays in c1 ...
        verify { exoPlayer.seekTo(1, 0L) }
        // ... but the bookmark records where the listener was: 110 s into c0
        coVerify(exactly = 1) { mediaProvider.createBookmark(any(), "book-4", 110.0) }
      }

    @Test
    fun `an intro floor in a gapped book stores the chapter start, not the cumulative file timeline`() =
      runTest(scheduler) {
        // c0 0..10, c1 12..20: the file timeline (durations) says c1 starts at 10
        val book =
          podcast(
            id = "book-gap",
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 10.0, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 8.0, publishedAt = 2L),
              ),
            progress = progress(15.0),
          ).let {
            it.copy(
              chapters =
                listOf(
                  it.chapters[0].copy(start = 0.0, end = 10.0),
                  it.chapters[1].copy(start = 12.0, end = 20.0),
                ),
            )
          }
        syncState.update { it.start(book) }
        every { autoSkipPreferences.get("book-gap") } returns AutoSkipConfiguration(introSeconds = 5, outroSeconds = 0)
        playerIndex = 1
        playerPosMs = 5_000L
        currentSettings =
          currentSettings.copy(
            nightstandBaseMinutes = LearnableInt(5, learnEnabled = false),
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            extraPreFadeRewindMinutes = LearnableInt(0, learnEnabled = false),
            ambientSoundMode = AmbientSoundMode.OFF,
            createLastAwakeBookmark = true,
          )
        coEvery { mediaProvider.updateAndProvideBookmarks("book-gap") } returns emptyList()

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)

        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        // the seek target is 15 s on the file timeline, floored to 5 s into c1: 12 + 5 = 17 s
        coVerify(exactly = 1) { mediaProvider.createBookmark(any(), "book-gap", 17.0) }
      }

    @Test
    fun `shake rescue cancels canary fade, restores volume, resets readiness, and releases wake lock`() =
      runTest(scheduler) {
        val book = podcast(id = "book-3", progress = progress(40.0))
        syncState.update { it.start(book) }
        playerVolume = 0.85f
        currentSettings = currentSettings.copy(canaryFadeSeconds = LearnableInt(45, learnEnabled = false))

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(45), eventBus.commands.first())

        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(playerVolume < 0.85f)

        // Two shake peaks within 600 ms on raw IMU callback
        val sample = ImuSample20Hz(50, 7000, 0, 0, 0, 0, 0, 9800, 0)
        signalListeners.forEach {
          it.onRawImuSample(currentElapsedMs + 100L, sample, 7.0f)
          it.onRawImuSample(currentElapsedMs + 350L, sample, 7.0f)
        }
        runCurrent()

        assertFalse(fadeService.isFading.value)
        assertFalse(playbackTimer.isSmartTimerRunning)
        assertEquals(0.85f, playerVolume, 0.001f)
        assertTrue(service.smartSleepPhase.value != SmartSleepPhase.CANARY_FADING)
        verify { wakeLock.release() }
        verify { telemetryRecorder.recordAwakeRescue(SmartSleepEventType.SHAKE_RESCUE, any()) }
        service.stopSmartTimer()
      }

    @Test
    fun `driving suppression during canary fade cancels fade, restores volume, and stops PlaybackTimer without pausing or rewinding`() =
      runTest(scheduler) {
        val book = podcast(id = "book-drive-cancel", progress = progress(80.0))
        syncState.update { it.start(book) }
        playerVolume = 0.85f
        currentSettings = currentSettings.copy(canaryFadeSeconds = LearnableInt(45, learnEnabled = false))

        service.startSmartTimer(TimerActivationSource.SCHEDULED)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(45), eventBus.commands.first())

        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(playerVolume < 0.85f)
        assertTrue(playbackTimer.isSmartTimerRunning)

        // Driving suppression kicks in mid-fade -> must cancel fade, restore volume, stop PlaybackTimer, and never pause/rewind
        currentSignals =
          currentSignals.copy(
            snapshot = currentSignals.snapshot.copy(inCarMode = true),
          )
        currentElapsedMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, service.smartSleepPhase.value)
        assertFalse(fadeService.isFading.value)
        assertFalse(playbackTimer.isSmartTimerRunning)
        assertEquals(0.85f, playerVolume, 0.001f)
        verify { signalCollector.setHighRateShakeMode(false) }
        verify { wakeLock.release() }
        verify(exactly = 0) { exoPlayer.pause() }
        verify(exactly = 0) { exoPlayer.seekTo(any<Int>(), any<Long>()) }
        verify(exactly = 0) { telemetryRecorder.recordAwakeRescue(any(), any()) }
        verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.CANARY_EXPIRED, any(), any(), any()) }

        // Even if a stale TimerExpired arrived later, awaitingCanaryExpiry was cleared so expiry never runs
        eventBus.emit(PlaybackEvent.TimerExpired)
        runCurrent()
        verify(exactly = 0) { exoPlayer.seekTo(any<Int>(), any<Long>()) }
        verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.CANARY_EXPIRED, any(), any(), any()) }

        service.stopSmartTimer()
      }
  }

  @Nested
  inner class ScheduleBoundaryAndBusIsolation {
    @Test
    fun `playback arms SmartTimerOption as SCHEDULED without evicting PlaybackReady`() =
      runTest(scheduler) {
        val repoPrefs = mockk<PlaybackPreferences>(relaxed = true)
        every { repoPrefs.getPlaybackSpeed() } returns 1f
        every { repoPrefs.getSeekTime() } returns SeekTime.Default
        every { repoPrefs.getPerBookTimerOption(any()) } returns null
        every { repoPrefs.getDefaultTimerOption() } returns SmartTimerOption
        every { repoPrefs.getEffectiveTimerOption(any()) } returns SmartTimerOption
        every { repoPrefs.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty

        val travelProvider = mockk<TravelContextProvider>(relaxed = true)
        every { travelProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false

        val activator = DefaultTimerActivator(repoPrefs, travelProvider)
        val bus = PlaybackEventBus()
        val fakePlayer = SimpleFakePlayer()
        val repo =
          MediaRepository(
            preferences = repoPrefs,
            autoSkipPreferences = autoSkipPreferences,
            mediaChannel = mediaProvider,
            eventBus = bus,
            defaultTimerActivator = activator,
            player = fakePlayer,
            mainThread = InlineMainThread(),
            steps = PlaybackSteps(),
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
            ambientTailController = ambientTailController,
          ).apply { ioDispatcher = testDispatcher }

        // PlaybackReady must never be evicted by smart timer projections
        bus.emit(PlaybackEvent.PlaybackReady("book-1"))
        bus.updateSmartSleepProjection(
          SmartSleepProjectionState(
            projectedRemainingSeconds = 900L,
            phase = SmartSleepPhase.ARMED_NIGHTSTAND,
            surface = SmartSleepSurface.NIGHTSTAND,
            readiness = 0.25f,
          ),
        )
        assertEquals(PlaybackEvent.PlaybackReady("book-1"), bus.events.first())

        val book = podcast(id = "book-1", progress = progress(10.0))
        repo.registerPlayingBook(book)
        fakePlayer.isPlaying = true
        fakePlayer.listener.onIsPlayingChanged(true)
        runCurrent()

        // The bedtime schedule no longer gates arming: the default applies immediately.
        assertEquals(SmartTimerOption, repo.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), bus.commands.first())
        assertEquals(900L, repo.timerRemaining.value)

        repo.release()
      }

    @Test
    fun `playback while driving retries periodically and auto-arms once parked`() =
      runTest(scheduler) {
        val repoPrefs = mockk<PlaybackPreferences>(relaxed = true)
        every { repoPrefs.getPlaybackSpeed() } returns 1f
        every { repoPrefs.getSeekTime() } returns SeekTime.Default
        every { repoPrefs.getPerBookTimerOption(any()) } returns null
        every { repoPrefs.getDefaultTimerOption() } returns SmartTimerOption
        every { repoPrefs.getEffectiveTimerOption(any()) } returns SmartTimerOption
        every { repoPrefs.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty

        var driving = true
        val travelProvider = mockk<TravelContextProvider>(relaxed = true)
        every { travelProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } answers { driving }

        val activator = DefaultTimerActivator(repoPrefs, travelProvider)
        val bus = PlaybackEventBus()
        val fakePlayer = SimpleFakePlayer()
        val repo =
          MediaRepository(
            preferences = repoPrefs,
            autoSkipPreferences = autoSkipPreferences,
            mediaChannel = mediaProvider,
            eventBus = bus,
            defaultTimerActivator = activator,
            player = fakePlayer,
            mainThread = InlineMainThread(),
            steps = PlaybackSteps(),
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
            ambientTailController = ambientTailController,
          ).apply { ioDispatcher = testDispatcher }

        val book = podcast(id = "book-driving-window", progress = progress(10.0))
        repo.registerPlayingBook(book)
        fakePlayer.isPlaying = true
        fakePlayer.listener.onIsPlayingChanged(true)
        runCurrent()

        // Started while driving -> blocked and still pending
        assertNull(repo.timerOption.value)
        assertTrue(activator.isEligible())

        // Still driving 30s later -> stays unarmed
        advanceTimeBy(30_000L)
        runCurrent()
        assertNull(repo.timerOption.value)
        assertTrue(activator.isEligible())

        // User parks -> next retry tick auto-arms SmartTimerOption as SCHEDULED
        driving = false
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(SmartTimerOption, repo.timerOption.value)
        // arming stops the retry loop through _timerOption, not by consuming eligibility
        assertTrue(activator.isEligible())
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), bus.commands.first())

        repo.release()
      }

    @Test
    fun `driving suppression retries until parked and cancels retry cleanly on pause`() =
      runTest(scheduler) {
        val repoPrefs = mockk<PlaybackPreferences>(relaxed = true)
        every { repoPrefs.getPlaybackSpeed() } returns 1f
        every { repoPrefs.getSeekTime() } returns SeekTime.Default
        every { repoPrefs.getPerBookTimerOption(any()) } returns null
        every { repoPrefs.getDefaultTimerOption() } returns SmartTimerOption
        every { repoPrefs.getEffectiveTimerOption(any()) } returns SmartTimerOption
        every { repoPrefs.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty

        var driving = true
        val travelProvider = mockk<TravelContextProvider>(relaxed = true)
        every { travelProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } answers { driving }

        val activator = DefaultTimerActivator(repoPrefs, travelProvider)
        val bus = PlaybackEventBus()
        val fakePlayer = SimpleFakePlayer()
        val repo =
          MediaRepository(
            preferences = repoPrefs,
            autoSkipPreferences = autoSkipPreferences,
            mediaChannel = mediaProvider,
            eventBus = bus,
            defaultTimerActivator = activator,
            player = fakePlayer,
            mainThread = InlineMainThread(),
            steps = PlaybackSteps(),
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
            ambientTailController = ambientTailController,
          ).apply { ioDispatcher = testDispatcher }

        val book = podcast(id = "book-driving-boundary", progress = progress(10.0))
        repo.registerPlayingBook(book)
        fakePlayer.isPlaying = true
        fakePlayer.listener.onIsPlayingChanged(true)
        runCurrent()

        // Driving keeps the default blocked and pending across retry ticks
        advanceTimeBy(15L * 60_000L)
        runCurrent()
        assertNull(repo.timerOption.value)
        assertTrue(activator.isEligible())

        advanceTimeBy(30_000L)
        runCurrent()
        assertNull(repo.timerOption.value)

        // Park -> retry loop arms SmartTimerOption as SCHEDULED
        driving = false
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(SmartTimerOption, repo.timerOption.value)
        // arming stops the retry loop through _timerOption, not by consuming eligibility
        assertTrue(activator.isEligible())
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), bus.commands.first())

        // Reset pending via TimerExpired and verify pause cancels the retry loop cleanly
        // supersedes post-expiry driving = true: Smart Sleep now re-arms immediately on expiry when not driving
        driving = true
        bus.emit(PlaybackEvent.TimerExpired)
        runCurrent()
        assertNull(repo.timerOption.value)
        assertTrue(activator.isEligible())

        fakePlayer.isPlaying = true
        fakePlayer.listener.onIsPlayingChanged(true)
        runCurrent()
        assertNull(repo.timerOption.value)

        // Pause before driving ends -> retry loop must cancel and NOT arm later when parked
        fakePlayer.isPlaying = false
        fakePlayer.listener.onIsPlayingChanged(false)
        runCurrent()

        driving = false
        advanceTimeBy(90_000L)
        runCurrent()
        assertNull(repo.timerOption.value)
        assertTrue(activator.isEligible())

        repo.release()
      }

    @Test
    fun `screen brightness normalization guards 255, 1023, and 4095 OEM scales`() {
      assertEquals(0.5f, SmartSleepSignalCollector.normalizeScreenBrightness(128, 255)!!, 0.01f)
      assertEquals(0.5f, SmartSleepSignalCollector.normalizeScreenBrightness(512, 1023)!!, 0.01f)
      assertEquals(0.5f, SmartSleepSignalCollector.normalizeScreenBrightness(2048, 4095)!!, 0.01f)
      assertEquals(0.5f, SmartSleepSignalCollector.normalizeScreenBrightness(2048, 255)!!, 0.01f)
      assertNull(SmartSleepSignalCollector.normalizeScreenBrightness(-1, 255))
    }

    @Test
    fun `signal collector handles null sensors, denied step permission, and SecurityException while unregistering cleanly on stop`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val sensorManager = mockk<SensorManager>(relaxed = true)
      val stepSensor = mockk<Sensor>(relaxed = true)
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)

      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { sensorManager.getDefaultSensor(any()) } returns null
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } returns stepSensor
      every { travelProvider.hasActivityRecognitionPermission() } returns true
      every {
        sensorManager.registerListener(any<SensorEventListener>(), eq(stepSensor), any<Int>(), any<Int>())
      } throws SecurityException("OEM revoked step sensor")

      val collector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { 5_000L }
          isAppInForegroundProvider = { false }
        }

      collector.start("client-a")
      assertTrue(collector.isRunning)

      val collected =
        collector.collectSignals(
          elapsedRealtimeMs = 5_000L,
          resolved = SleepTimerSettings.Default.resolve(),
          nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 0, 0, utcZone),
        )
      assertNull(collected.snapshot.lux)
      assertNull(collected.snapshot.gyroRms3sRadS)
      assertNull(collected.snapshot.speedKmh)

      collector.stop("client-a")
      assertFalse(collector.isRunning)
      verify(atLeast = 1) { sensorManager.unregisterListener(any<SensorEventListener>()) }
    }

    @Test
    fun `signal collector skips step sensors when ACTIVITY_RECOGNITION is denied`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val sensorManager = mockk<SensorManager>(relaxed = true)
      val stepDetector = mockk<Sensor>(relaxed = true)
      val stepCounter = mockk<Sensor>(relaxed = true)
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)

      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { sensorManager.getDefaultSensor(any()) } returns null
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } returns stepDetector
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) } returns stepCounter
      every { travelProvider.hasActivityRecognitionPermission() } returns false

      val collector = SmartSleepSignalCollector(collectorContext, travelProvider)
      collector.start("client-denied")

      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(stepDetector), any<Int>(), any<Int>()) }
      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(stepDetector), any<Int>()) }
      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(stepCounter), any<Int>(), any<Int>()) }
      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(stepCounter), any<Int>()) }

      collector.stop("client-denied")
    }

    @Test
    fun `signal collector gates passive GPS speed strictly on foreground state`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)
      var inForeground = false

      every { travelProvider.hasLocationPermission() } returns true
      every { travelProvider.readPassiveSpeedKmh() } returns 75f

      val collector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { 5_000L }
          isAppInForegroundProvider = { inForeground }
        }

      val backgroundSignals =
        collector.collectSignals(
          elapsedRealtimeMs = 5_000L,
          resolved = SleepTimerSettings.Default.resolve(),
          nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 0, 0, utcZone),
        )
      assertNull(backgroundSignals.snapshot.speedKmh)
      verify(exactly = 0) { travelProvider.readPassiveSpeedKmh() }

      inForeground = true
      val foregroundSignals =
        collector.collectSignals(
          elapsedRealtimeMs = 6_000L,
          resolved = SleepTimerSettings.Default.resolve(),
          nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 1, 0, utcZone),
        )
      assertEquals(75f, foregroundSignals.snapshot.speedKmh!!, 0.01f)
      verify(exactly = 1) { travelProvider.readPassiveSpeedKmh() }
    }

    @Test
    fun `signal collector skips raw accelerometer when linear and gravity exist and falls back when linear is null`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val sensorManager = mockk<SensorManager>(relaxed = true)
      val linearSensor = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_LINEAR_ACCELERATION }
      val gravitySensor = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_GRAVITY }
      val accelSensor = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_ACCELEROMETER }
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)

      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { sensorManager.getDefaultSensor(any()) } returns null
      every { sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) } returns linearSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) } returns gravitySensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } returns accelSensor
      every {
        sensorManager.registerListener(any<SensorEventListener>(), eq(linearSensor), any<Int>(), any<Int>())
      } returns true

      val collector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { 10_000L }
        }
      collector.start("client-hw")

      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(accelSensor), any<Int>(), any<Int>()) }
      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(accelSensor), any<Int>()) }
      verify(exactly = 1) {
        sensorManager.registerListener(
          any<SensorEventListener>(),
          eq(linearSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          SmartSleepSignalCollector.BATCH_LATENCY_US,
        )
      }

      collector.setHighRateShakeMode(true)
      verify(exactly = 1) {
        sensorManager.registerListener(
          any<SensorEventListener>(),
          eq(linearSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          0,
        )
      }
      verify(exactly = 0) { sensorManager.registerListener(any<SensorEventListener>(), eq(accelSensor), any<Int>(), any<Int>()) }
      collector.stop("client-hw")

      // Now simulate device without TYPE_LINEAR_ACCELERATION -> must fall back to TYPE_ACCELEROMETER high-pass filter
      val fallbackManager = mockk<SensorManager>(relaxed = true)
      val listenerSlot = slot<SensorEventListener>()
      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns fallbackManager
      every { fallbackManager.getDefaultSensor(any()) } returns null
      every { fallbackManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) } returns accelSensor
      every {
        fallbackManager.registerListener(
          capture(listenerSlot),
          eq(accelSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          SmartSleepSignalCollector.BATCH_LATENCY_US,
        )
      } returns true

      var nowMs = 20_000L
      val fallbackCollector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { nowMs }
        }
      fallbackCollector.start("client-fallback")
      verify(exactly = 1) {
        fallbackManager.registerListener(
          any<SensorEventListener>(),
          eq(accelSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          SmartSleepSignalCollector.BATCH_LATENCY_US,
        )
      }

      // First sample initializes gravity (~9.81 m/s^2 on -Z), second sample introduces lateral acceleration
      listenerSlot.captured.onSensorChanged(fakeSensorEvent(accelSensor, floatArrayOf(0f, 0f, -9.81f), timestampNs = nowMs * 1_000_000L))
      nowMs += 50L
      listenerSlot.captured.onSensorChanged(fakeSensorEvent(accelSensor, floatArrayOf(2.5f, 0f, -9.81f), timestampNs = nowMs * 1_000_000L))

      val collected =
        fallbackCollector.collectSignals(
          elapsedRealtimeMs = nowMs,
          resolved = SleepTimerSettings.Default.resolve(),
          nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 0, 0, utcZone),
        )
      assertTrue(collected.snapshot.isFaceDown)
      assertTrue(collected.snapshot.linearAccelPeak > 0.5f)

      fallbackCollector.setHighRateShakeMode(true)
      verify(exactly = 1) {
        fallbackManager.registerListener(
          any<SensorEventListener>(),
          eq(accelSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          0,
        )
      }
      fallbackCollector.stop("client-fallback")
    }

    @Test
    fun `signal collector preserves hardware SensorEvent timestamps for 500ms batched 20Hz IMU events and falls back on zero timestamp`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val sensorManager = mockk<SensorManager>(relaxed = true)
      val linearSensor = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_LINEAR_ACCELERATION }
      val gravitySensor = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_GRAVITY }
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)
      val listenerSlot = slot<SensorEventListener>()

      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { sensorManager.getDefaultSensor(any()) } returns null
      every { sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) } returns linearSensor
      every { sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) } returns gravitySensor
      every {
        sensorManager.registerListener(
          capture(listenerSlot),
          eq(linearSensor),
          SmartSleepSignalCollector.SAMPLING_PERIOD_20HZ_US,
          SmartSleepSignalCollector.BATCH_LATENCY_US,
        )
      } returns true

      var wallElapsedMs = 25_000L
      val collector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { wallElapsedMs }
        }
      val recordedElapsedMs = mutableListOf<Long>()
      val recordedDtMs = mutableListOf<Int>()
      collector.addListener(
        object : SmartSleepSignalCollector.SignalListener {
          override fun onRawImuSample(
            elapsedMs: Long,
            sample: ImuSample20Hz,
            linearAccelMag: Float,
          ) {
            recordedElapsedMs.add(elapsedMs)
            recordedDtMs.add(sample.dtMs)
          }
        },
      )

      collector.start("client-batch")

      // Deliver 10 hardware-batched 20Hz samples all arriving at wallElapsedMs = 25_000ms
      val expectedBatchMs = (0 until 10).map { 24_550L + it * 50L }
      expectedBatchMs.forEach { sampleMs ->
        listenerSlot.captured.onSensorChanged(
          fakeSensorEvent(
            sensor = linearSensor,
            values = floatArrayOf(0.2f, 0f, 0f),
            timestampNs = sampleMs * 1_000_000L,
          ),
        )
      }

      assertEquals(expectedBatchMs, recordedElapsedMs)
      assertEquals(List(10) { 50 }, recordedDtMs)

      // Zero timestamp falls back to elapsedRealtimeProvider()
      wallElapsedMs = 25_050L
      listenerSlot.captured.onSensorChanged(
        fakeSensorEvent(
          sensor = linearSensor,
          values = floatArrayOf(0.2f, 0f, 0f),
          timestampNs = 0L,
        ),
      )
      assertEquals(25_050L, recordedElapsedMs.last())
      assertEquals(50, recordedDtMs.last())

      // A stale batched spike older than 1s (by hardware timestamp) must not contaminate the 1s peak window
      listenerSlot.captured.onSensorChanged(
        fakeSensorEvent(
          sensor = linearSensor,
          values = floatArrayOf(9.0f, 0f, 0f),
          timestampNs = (wallElapsedMs - 1_500L) * 1_000_000L,
        ),
      )
      val collected =
        collector.collectSignals(
          elapsedRealtimeMs = wallElapsedMs,
          resolved = SleepTimerSettings.Default.resolve(),
          nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 0, 0, utcZone),
        )
      assertTrue(collected.snapshot.linearAccelPeak < 1.0f)

      collector.stop("client-batch")
    }

    @Test
    fun `starting smart timer while paused registers zero sensors and pauses sensors on onIsPlayingChanged false`() =
      runTest(scheduler) {
        playerIsPlaying = false
        playerPlayWhenReady = false

        service.startSmartTimer(TimerActivationSource.MANUAL)
        advanceTimeBy(5_000L)
        runCurrent()

        verify(exactly = 0) { signalCollector.start(any(), any()) }
        verify(exactly = 0) { signalCollector.addListener(any()) }

        // Resume playback -> sensors start and ticks begin
        playerIsPlaying = true
        playerPlayWhenReady = true
        playerListeners.toList().forEach { it.onIsPlayingChanged(true) }
        advanceTimeBy(2_000L)
        runCurrent()

        verify(exactly = 1) { signalCollector.start(any(), any()) }

        // Pause playback -> sensors stop and tick loop cancels
        playerIsPlaying = false
        playerPlayWhenReady = false
        playerListeners.toList().forEach { it.onIsPlayingChanged(false) }
        advanceTimeBy(5_000L)
        runCurrent()

        verify(atLeast = 1) { signalCollector.stop(any()) }
        verify(atMost = 3) { signalCollector.collectSignals(any(), any(), any(), any()) }
        service.stopSmartTimer()
      }

    @Test
    fun `dual consumers on SmartSleepSignalCollector read independent step deltas without starving each other`() {
      val collectorContext = mockk<Context>(relaxed = true)
      val sensorManager = mockk<SensorManager>(relaxed = true)
      val stepDetector = mockk<Sensor>(relaxed = true) { every { type } returns Sensor.TYPE_STEP_DETECTOR }
      val travelProvider = mockk<TravelContextProvider>(relaxed = true)
      val listenerSlot = slot<SensorEventListener>()

      every { collectorContext.getSystemService(Context.SENSOR_SERVICE) } returns sensorManager
      every { sensorManager.getDefaultSensor(any()) } returns null
      every { sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) } returns stepDetector
      every { travelProvider.hasActivityRecognitionPermission() } returns true
      every {
        sensorManager.registerListener(capture(listenerSlot), eq(stepDetector), any<Int>(), any<Int>())
      } returns true

      var nowMs = 1_000L
      val collector =
        SmartSleepSignalCollector(collectorContext, travelProvider).apply {
          elapsedRealtimeProvider = { nowMs }
        }
      collector.start("smart_sleep_timer")
      collector.start("telemetry_recorder")

      repeat(3) {
        nowMs += 500L
        listenerSlot.captured.onSensorChanged(fakeSensorEvent(stepDetector, floatArrayOf(1f), timestampNs = nowMs * 1_000_000L))
      }

      val resolved = SleepTimerSettings.Default.resolve()
      val nowZoned = ZonedDateTime.of(2026, 12, 13, 23, 0, 0, 0, utcZone)
      val timerRead1 = collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "smart_sleep_timer")
      val recorderRead1 = collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "telemetry_recorder")
      assertEquals(3, timerRead1.stepCountDelta)
      assertEquals(3, recorderRead1.stepCountDelta)

      // Late-joining consumer initializes cursor at current totalStepsObserved
      collector.start("late_client")
      assertEquals(0, collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "late_client").stepCountDelta)

      // One additional step is observed independently by all three consumers
      nowMs += 500L
      listenerSlot.captured.onSensorChanged(fakeSensorEvent(stepDetector, floatArrayOf(1f), timestampNs = nowMs * 1_000_000L))
      assertEquals(1, collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "smart_sleep_timer").stepCountDelta)
      assertEquals(1, collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "telemetry_recorder").stepCountDelta)
      assertEquals(1, collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "late_client").stepCountDelta)
      assertEquals(0, collector.collectSignals(nowMs, resolved, nowZoned, consumerId = "smart_sleep_timer").stepCountDelta)

      collector.stop("smart_sleep_timer")
      collector.stop("telemetry_recorder")
      collector.stop("late_client")
      assertFalse(collector.isRunning)
    }

    @Test
    fun `expiryJob skips ambient tail when active book changed during paused progress flush`() =
      runTest(scheduler) {
        val book =
          podcast(
            id = "book-orig",
            chapters = listOf(chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L)),
            progress = progress(60.0),
          )
        val otherBook =
          podcast(
            id = "book-other",
            chapters = listOf(chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L)),
            progress = progress(10.0),
          )
        syncState.update { it.start(book) }
        playerIndex = 0
        playerPosMs = 60_000L
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            ambientSoundMinutes = 10,
            createLastAwakeBookmark = false,
          )

        val flushStarted = CompletableDeferred<Unit>()
        val allowFlushToFinish = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          allowFlushToFinish.await()
        }

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(45), eventBus.commands.first())

        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        countdowns.single().finish()
        runCurrent()
        assertTrue(flushStarted.isCompleted)

        // Another book became active while flush was in flight -> ambient tail must NOT overwrite it
        syncState.update { it.start(otherBook) }
        allowFlushToFinish.complete(Unit)
        advanceUntilIdle()

        assertFalse(ambientTailController.isAmbientTailPlaying.value)
        assertEquals(SmartSleepPhase.INACTIVE, service.smartSleepPhase.value)
      }

    @Test
    fun `rescueFade returns false when smart timer is inactive even while standard fadeService is fading`() =
      runTest(scheduler) {
        fadeService.startCanaryFade(fadeSeconds = 10)
        assertTrue(fadeService.isFading.value)
        assertFalse(service.isActive)

        assertFalse(service.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP))
        assertTrue(fadeService.isFading.value)
        fadeService.cancelFadeAndRestore()
      }

    @Test
    fun `Z-axis shake rescue selects dominant axis for onlineLearner and propagates latest pressure context`() =
      runTest(scheduler) {
        val book = podcast(id = "book-z-shake", progress = progress(40.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
            shakeThresholdMs2 = LearnableFloat(6.0f, learnEnabled = true),
          )
        currentSignals =
          stillNightSignals(elapsedMs = currentElapsedMs).let { base ->
            base.copy(
              snapshot =
                base.snapshot.copy(
                  pressureHpa = 1012.5f,
                  networkTransport = NetworkTransport.WIFI,
                  airplaneMode = false,
                  speedKmh = 0f,
                ),
            )
          }

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(45), eventBus.commands.first())

        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)

        // Oscillating shake strictly along Z axis (ax=0, ay=0)
        val zPattern = listOf(4.0f, -4.5f, 5.0f, -6.5f, 7.0f)
        zPattern.forEachIndexed { idx, az ->
          val sample = ImuSample20Hz(50, 0, 0, (az * 1000f).toInt().toShort(), 0, 0, 0, 9800, 0)
          signalListeners.forEach {
            it.onRawImuSample(currentElapsedMs + (idx + 1) * 100L, sample, kotlin.math.abs(az))
          }
        }
        runCurrent()

        assertNotNull(currentLearned.shakeThresholdMs2, "Dominant Z-axis oscillatory shake must train shakeThresholdMs2")
        assertEquals(1012.5f, currentLearned.localGroundPressureHpa!!, 0.1f)
        service.stopSmartTimer()
      }

    @Test
    fun `stopping smart timer or resuming non-ambient playback cancels in-flight expiryJob before ambient tail starts`() =
      runTest(scheduler) {
        val book =
          podcast(
            id = "book-cancel-expiry",
            chapters = listOf(chapter(id = "c0", index = 0, duration = 120.0, publishedAt = 1L)),
            progress = progress(60.0),
          )
        syncState.update { it.start(book) }
        playerIndex = 0
        playerPosMs = 60_000L
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            ambientSoundMinutes = 10,
            createLastAwakeBookmark = false,
          )

        val flushStarted = CompletableDeferred<Unit>()
        val allowFlushToFinish = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          allowFlushToFinish.await()
        }

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        assertEquals(PlaybackCommand.StartCanaryFade(45), eventBus.commands.first())

        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        countdowns.single().finish()
        runCurrent()
        assertTrue(flushStarted.isCompleted)

        // User resumes playback while expiry flush is still in flight -> must cancel expiryJob!
        playerIsPlaying = true
        playerPlayWhenReady = true
        playerListeners.toList().forEach { it.onIsPlayingChanged(true) }
        allowFlushToFinish.complete(Unit)
        advanceUntilIdle()

        assertFalse(ambientTailController.isAmbientTailPlaying.value)
      }

    @Test
    fun `telemetry recorder persists AMBIENT_TAIL_START and AMBIENT_TAIL_EARLY_STOP on expired closed session`(
      @TempDir tempDir: File,
    ) = runTest(scheduler) {
      val recPlayer = mockk<ExoPlayer>(relaxed = true)
      val recPlayerListeners = CopyOnWriteArrayList<Player.Listener>()
      every { recPlayer.addListener(any()) } answers { recPlayerListeners.add(firstArg()) }
      every { recPlayer.removeListener(any()) } answers { recPlayerListeners.remove(firstArg()) }
      every { recPlayer.playbackParameters } returns PlaybackParameters.DEFAULT
      every { recPlayer.currentMediaItem } returns MediaItem.Builder().setMediaId("chapter:book-ambient:0").build()
      every { recPlayer.isPlaying } returns true

      val recPrefs = mockk<PlaybackPreferences>(relaxed = true)
      every { recPrefs.getSleepTimerSettings() } returns
        SleepTimerSettings(localTelemetryEnabled = true, autoReplayOptimizationEnabled = false)
      every { recPrefs.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty

      val recSyncState = SyncStateStore().apply { update { it.start(podcast(id = "book-ambient")) } }
      val store = SmartSleepTelemetryStore(tempDir) { 10L * 1024L * 1024L * 1024L }
      val recorder =
        SmartSleepTelemetryRecorder(
          context = context,
          exoPlayer = recPlayer,
          preferences = recPrefs,
          syncState = recSyncState,
          signalCollector = signalCollector,
          telemetryStore = store,
          replayOptimizer = mockk(relaxed = true),
          clock = mutableClock,
        ).apply {
          mainDispatcher = testDispatcher
          ioDispatcher = testDispatcher
          defaultDispatcher = testDispatcher
          elapsedRealtimeProvider = { currentElapsedMs }
        }
      recorder.onCreate()
      runCurrent()

      recPlayerListeners.forEach { it.onIsPlayingChanged(true) }
      advanceTimeBy(1_000L)
      currentElapsedMs += 1_000L
      runCurrent()

      // Playback stops on canary expiry (closes active session)
      every { recPlayer.isPlaying } returns false
      recPlayerListeners.forEach { it.onIsPlayingChanged(false) }
      runCurrent()

      // SmartSleepTimerService records AMBIENT_TAIL_START and later AMBIENT_TAIL_EARLY_STOP after session closed
      recorder.recordDiscreteEvent(SmartSleepEventType.AMBIENT_TAIL_START, bookPositionSec = 42.0)
      recorder.recordDiscreteEvent(SmartSleepEventType.AMBIENT_TAIL_EARLY_STOP, bookPositionSec = 42.0)
      advanceUntilIdle()
      recorder.flushPendingWrites()

      val events =
        store
          .loadReplayableSessions()
          .single()
          .events
          .map { it.type }
      assertTrue(SmartSleepEventType.AMBIENT_TAIL_START in events, "AMBIENT_TAIL_START must attach to expired session")
      assertTrue(SmartSleepEventType.AMBIENT_TAIL_EARLY_STOP in events, "AMBIENT_TAIL_EARLY_STOP must attach to expired session")
      recorder.destroy()
    }
  }

  @Nested
  inner class SmartCountdown {
    @Test
    fun `starting the smart timer seeds the countdown before the first signal tick`() {
      service.startSmartTimer(TimerActivationSource.MANUAL)

      val expected = currentSettings.resolve(currentLearned).nightstandBaseMinutes * 60L
      assertEquals(expected, eventBus.smartSleepProjection.value.projectedRemainingSeconds)
      assertEquals(SmartSleepPhase.CALIBRATING, eventBus.smartSleepProjection.value.phase)
    }

    @Test
    fun `the startup seed never exceeds the projection cap`() {
      currentSettings =
        currentSettings.copy(
          maxProjectionEnabled = true,
          maxProjectionMinutes = 15,
          nightstandBaseMinutes = LearnableInt(90, learnEnabled = false),
        )

      service.startSmartTimer(TimerActivationSource.MANUAL)

      assertEquals(15L * 60L, eventBus.smartSleepProjection.value.projectedRemainingSeconds)
    }
  }

  @Nested
  inner class AmbientWake {
    // supersedes "shake during the ambient tail stops the noise, restores the book, resumes once, and does not rearm the timer"
    @Test
    fun `shake during the ambient tail stops the noise, restores the book, resumes once, and marks timer expired for rearm`() =
      runTest(scheduler) {
        val book = podcast(id = "book-ambient-wake", progress = progress(40.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        every { exoPlayer.play() } answers {
          playerPlayWhenReady = true
          playerIsPlaying = true
        }

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()
        assertTrue(ambientTailController.isAmbientTailPlaying.value)

        repeat(4) { index ->
          val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
          val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
          signalListeners.forEach {
            it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
          }
        }
        runCurrent()

        assertFalse(ambientTailController.isAmbientTailPlaying.value)
        assertTrue(playerPlayWhenReady)
        verify(exactly = 1) { exoPlayer.play() }
        verify(exactly = 1) {
          signalCollector.start(
            SmartSleepTimerService.AMBIENT_WAKE_CLIENT_ID,
            SmartSleepSignalCollector.CollectionMode.ACCEL_ONLY,
          )
        }
        verify(exactly = 1) { signalCollector.stop(SmartSleepTimerService.AMBIENT_WAKE_CLIENT_ID) }
        verify(exactly = 1) { defaultTimerActivator.onTimerExpired() }
        verify(exactly = 0) { defaultTimerActivator.onTimerManuallySet(any()) }
      }

    @Test
    fun `a queued wake does not resume playback when the tail already stopped`() =
      runTest(scheduler) {
        val book = podcast(id = "book-ambient-race", progress = progress(40.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )

        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()
        assertTrue(ambientTailController.isAmbientTailPlaying.value)

        val sample = ImuSample20Hz(50, 7000, 0, 0, 0, 0, 0, 9800, 0)
        signalListeners.forEach {
          it.onRawImuSample(currentElapsedMs + 100L, sample, 7.0f)
          it.onRawImuSample(currentElapsedMs + 350L, sample, 7.0f)
        }

        // the tail ends before the queued wake coroutine runs
        ambientTailController.stopAndRestorePausedBook(earlyStop = false)
        runCurrent()

        verify(exactly = 0) { exoPlayer.play() }
      }

    @Test
    fun `starting smart timer while paused defers sessionStartMinuteOfDay until playback monitoring begins`() =
      runTest(scheduler) {
        val book = podcast(id = "book-paused-clock", progress = progress(40.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            scheduleStartMinutes = LearnableInt(22 * 60, learnEnabled = true),
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )

        // Armed while paused in the afternoon (14:00 is outside nocturnal window)
        clockInstant = ZonedDateTime.of(2026, 12, 13, 14, 0, 0, 0, utcZone).toInstant()
        playerIsPlaying = false
        playerPlayWhenReady = false
        service.startSmartTimer(TimerActivationSource.SCHEDULED)
        verify(exactly = 0) { signalCollector.start(any(), any()) }

        // Listener actually presses Play at 23:30 (nocturnal window)
        clockInstant = ZonedDateTime.of(2026, 12, 13, 23, 30, 0, 0, utcZone).toInstant()
        playerIsPlaying = true
        playerPlayWhenReady = true
        playerListeners.forEach { it.onIsPlayingChanged(true) }
        runCurrent()

        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        fadeService.startCanaryFade(45)
        playbackTimer.startTimer(45.0, SmartTimerOption)
        countdowns.single().finish()
        advanceUntilIdle()

        assertNotNull(
          currentLearned.scheduleStartMinutes,
          "sessionStartMinuteOfDay must capture actual 23:30 playback start rather than 14:00 paused arm",
        )
      }
  }

  @Nested
  inner class FullCollaboratorRearm {
    private inner class CollaboratorHarness(
      defaultTimer: TimerOption? = SmartTimerOption,
    ) {
      val bus = PlaybackEventBus()
      val activeClients = linkedSetOf<String>()
      val startHistory = mutableListOf<String>()
      val collabCountdowns = mutableListOf<ManualCountdown>()

      var bridgeListener: PlayerConnection.Listener? = null
      val bridgePlayer: PlayerConnection =
        object : PlayerConnection {
          override var isConnected = true
          override val isPlaying: Boolean get() = playerIsPlaying
          override val currentMediaItemIndex: Int get() = playerIndex
          override val currentPositionMs: Long get() = playerPosMs
          override val currentMediaId: String? get() = playerMediaItems.getOrNull(playerIndex)?.mediaId

          override fun connect(
            listener: PlayerConnection.Listener,
            onConnected: () -> Unit,
          ) {
            bridgeListener = listener
            onConnected()
          }

          override fun whenConnected(action: () -> Unit) = action()

          override fun play(speed: Float) {
            exoPlayer.play()
          }

          override fun pause() {
            exoPlayer.pause()
          }

          override fun seekTo(
            mediaItemIndex: Int,
            positionMs: Long,
          ) {
            exoPlayer.seekTo(mediaItemIndex, positionMs)
          }

          override fun setPlaybackSpeed(speed: Float) = Unit

          override fun clear() {
            exoPlayer.clearMediaItems()
          }

          override fun release() = Unit
        }

      val collabPrefs =
        mockk<PlaybackPreferences>(relaxed = true) {
          every { getPlaybackSpeed() } returns 1.5f
          every { getSeekTime() } returns SeekTime.Default
          every { getDefaultTimerOption() } returns defaultTimer
          every { getPerBookTimerOption(any()) } returns null
          every { getEffectiveTimerOption(any()) } returns defaultTimer
          every { defaultTimerOptionFlow } returns MutableSharedFlow(replay = 1, extraBufferCapacity = 1)
          every { getSleepTimerSettings() } answers { currentSettings }
          every { getSmartSleepLearnedState() } answers { currentLearned }
          every { saveSmartSleepLearnedState(any()) } answers { currentLearned = firstArg() }
          every { updateSmartSleepLearnedState(any()) } answers {
            val transform = firstArg<(SmartSleepLearnedState) -> SmartSleepLearnedState>()
            currentLearned = transform(currentLearned).clamped()
            currentLearned
          }
        }

      val travelProvider =
        mockk<TravelContextProvider>(relaxed = true) {
          every { isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false
        }

      val realActivator = DefaultTimerActivator(collabPrefs, travelProvider)

      val collabTimer =
        PlaybackTimer(bus, exoPlayer).apply {
          countdownFactory =
            CountdownFactory { total, _, _, onFinished ->
              ManualCountdown(total, onFinished).also { collabCountdowns += it }
            }
        }

      val collabTail =
        AmbientTailController(context, exoPlayer, realActivator, bus, collabPrefs).apply {
          uriParser = { uriStr ->
            mockk<Uri> {
              every { this@mockk.toString() } returns uriStr
            }
          }
        }

      val collabFade =
        SleepTimerFadeService(exoPlayer, bus, collabPrefs, collabTimer, collabTail).also {
          it.onCreate()
        }

      val collabService =
        SmartSleepTimerService(
          context = context,
          exoPlayer = exoPlayer,
          preferences = collabPrefs,
          autoSkipPreferences = autoSkipPreferences,
          syncState = syncState,
          playbackEventBus = bus,
          playbackTimer = collabTimer,
          sleepTimerFadeService = collabFade,
          playbackSynchronizationService = syncService,
          ambientTailController = collabTail,
          signalCollector = signalCollector,
          telemetryRecorder = telemetryRecorder,
          onlineLearner = onlineLearner,
          mediaProvider = mediaProvider,
          clock = mutableClock,
          chimePlayer = chimePlayer,
        ).apply {
          mainDispatcher = testDispatcher
          ioDispatcher = testDispatcher
          elapsedRealtimeProvider = { currentElapsedMs }
        }

      lateinit var repo: MediaRepository

      init {
        service.destroy()
        fadeService.cancelFadeAndRestore()

        every { signalCollector.start(any(), any()) } answers {
          val client = firstArg<String>()
          activeClients += client
          startHistory += client
        }
        every { signalCollector.stop(any()) } answers {
          activeClients -= firstArg<String>()
        }

        every { exoPlayer.play() } answers {
          val changed = !playerIsPlaying
          playerPlayWhenReady = true
          playerIsPlaying = true
          playerListeners.toList().forEach {
            it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            if (changed) it.onIsPlayingChanged(true)
          }
          if (changed) bridgeListener?.onIsPlayingChanged(true)
        }
        every { exoPlayer.pause() } answers {
          val changed = playerIsPlaying
          playerPlayWhenReady = false
          playerIsPlaying = false
          playerListeners.toList().forEach {
            it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            if (changed) it.onIsPlayingChanged(false)
          }
          if (changed) bridgeListener?.onIsPlayingChanged(false)
        }
        every { exoPlayer.stop() } answers {
          val changed = playerIsPlaying
          playerIsPlaying = false
          if (changed) {
            playerListeners.toList().forEach { it.onIsPlayingChanged(false) }
            bridgeListener?.onIsPlayingChanged(false)
          }
        }
        every { exoPlayer.playWhenReady = any() } answers {
          val target = firstArg<Boolean>()
          val nextPlaying = target && playerMediaItems.isNotEmpty()
          val changed = playerIsPlaying != nextPlaying
          playerPlayWhenReady = target
          playerIsPlaying = nextPlaying
          playerListeners.toList().forEach {
            it.onPlayWhenReadyChanged(target, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            if (changed) it.onIsPlayingChanged(nextPlaying)
          }
          if (changed) bridgeListener?.onIsPlayingChanged(nextPlaying)
        }
        every { exoPlayer.setMediaItem(any()) } answers {
          val item = firstArg<MediaItem>()
          playerMediaItems = listOf(item)
          playerIndex = 0
          playerPosMs = 0L
          playerListeners.toList().forEach {
            it.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
          }
          bridgeListener?.onMediaItemTransition()
        }
        every { exoPlayer.setMediaItems(any(), any(), any()) } answers {
          val items = firstArg<List<MediaItem>>()
          val idx = secondArg<Int>()
          val pos = thirdArg<Long>()
          playerMediaItems = items
          playerIndex = idx
          playerPosMs = pos
          val item = items.getOrNull(idx)
          playerListeners.toList().forEach {
            it.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
          }
          bridgeListener?.onMediaItemTransition()
        }
        every { exoPlayer.clearMediaItems() } answers {
          playerMediaItems = emptyList()
          playerIndex = 0
          playerPosMs = 0L
          playerListeners.toList().forEach {
            it.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
          }
          bridgeListener?.onMediaItemTransition()
        }

        collabService.onCreate()
        repo =
          MediaRepository(
            preferences = collabPrefs,
            autoSkipPreferences = autoSkipPreferences,
            mediaChannel = mediaProvider,
            eventBus = bus,
            defaultTimerActivator = realActivator,
            player = bridgePlayer,
            mainThread = InlineMainThread(),
            steps = PlaybackSteps(),
            smartSleepTimerService = collabService,
            smartSleepTelemetryRecorder = telemetryRecorder,
            ambientTailController = collabTail,
          ).apply { ioDispatcher = testDispatcher }
      }

      fun routeCommandsIn(scope: CoroutineScope) =
        scope.launch(testDispatcher) {
          bus.commands.collect { cmd ->
            when (cmd) {
              is PlaybackCommand.StartSmartTimer -> {
                collabTimer.stopTimer()
                collabService.startSmartTimer(cmd.source)
              }

              PlaybackCommand.StopSmartTimer -> {
                collabService.stopSmartTimer()
              }

              is PlaybackCommand.StartCanaryFade -> {
                if (collabService.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING) {
                  collabFade.startCanaryFade(cmd.fadeSeconds)
                  collabTimer.startTimer(cmd.fadeSeconds.toDouble(), SmartTimerOption)
                }
              }

              PlaybackCommand.AmbientTailStopRequested -> {
                collabTail.stopAndRestorePausedBook(earlyStop = true)
              }

              is PlaybackCommand.SetTimer -> {
                collabService.stopSmartTimer()
                collabTimer.startTimer(cmd.delay, cmd.option)
              }

              PlaybackCommand.CancelTimer -> {
                collabService.stopSmartTimer()
                collabTimer.stopTimer()
              }

              is PlaybackCommand.PreparePlayback -> {}
            }
          }
        }

      fun close() {
        repo.release()
        collabService.destroy()
        collabFade.cancelFadeAndRestore()
      }
    }

    @Test
    fun `paused Smart Sleep previews sensor-free, monitors on play, and rearms paused sensor-free after tail-off expiry`() =
      runTest(scheduler) {
        playerIsPlaying = false
        playerPlayWhenReady = false
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.OFF,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        val book = podcast(id = "book-collab-tail-off", progress = progress(40.0))
        syncState.update { it.start(book) }

        val flushStarted = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          releaseFlush.await()
        }

        val harness = CollaboratorHarness()
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()

          // 1. Paused book registration immediately arms Smart Sleep with 0 sensor starts
          harness.repo.registerPlayingBook(book)
          runCurrent()
          assertFalse(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.collabService.isActive)
          assertEquals(SmartSleepPhase.CALIBRATING, harness.collabService.smartSleepPhase.value)
          assertTrue(harness.startHistory.isEmpty())
          assertTrue(harness.activeClients.isEmpty())

          // 2. Play starts sensor monitoring
          exoPlayer.play()
          runCurrent()
          assertTrue(harness.repo.isPlaying.value)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)

          // 3. Advance into Canary Fade and trigger unrescued expiry (Tail OFF)
          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          harness.collabCountdowns.last().finish()
          runCurrent()
          assertTrue(flushStarted.isCompleted)
          assertTrue(harness.collabService.isExpiryPending.value)
          assertNull(harness.repo.timerOption.value)

          // 4. Flush completes -> isExpiryPending clears -> Smart Sleep re-arms paused with 0 active sensors
          releaseFlush.complete(Unit)
          runCurrent()
          assertFalse(harness.collabService.isExpiryPending.value)
          assertFalse(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.collabService.isActive)
          assertEquals(SmartSleepPhase.CALIBRATING, harness.collabService.smartSleepPhase.value)
          assertTrue(harness.activeClients.isEmpty())

          // 5. Next Play resumes monitoring cleanly
          exoPlayer.play()
          runCurrent()
          assertTrue(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }

    @Test
    fun `tail-on shake-wake resumes book playing with Smart Sleep rearmed and survives subsequent pause and play`() =
      runTest(scheduler) {
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        val book = podcast(id = "book-collab-tail-on", progress = progress(40.0))
        syncState.update { it.start(book) }

        val harness = CollaboratorHarness()
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()

          harness.repo.registerPlayingBook(book)
          runCurrent()
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)

          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          harness.collabCountdowns.last().finish()
          runCurrent()
          advanceTimeBy(3_000L)
          runCurrent()
          assertTrue(harness.collabTail.isAmbientTailPlaying.value)
          assertFalse(harness.repo.isPlaying.value)
          assertNull(harness.repo.timerOption.value)
          assertEquals(setOf(SmartSleepTimerService.AMBIENT_WAKE_CLIENT_ID), harness.activeClients)

          // Shake-wake restores book, resumes playback, and re-arms Smart Sleep
          repeat(4) { index ->
            val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
            val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
            signalListeners.toList().forEach {
              it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
            }
          }
          runCurrent()

          assertFalse(harness.collabTail.isAmbientTailPlaying.value)
          assertTrue(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.collabService.isActive)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)

          // Subsequent Pause + Play keeps Smart Sleep armed
          exoPlayer.pause()
          runCurrent()
          assertFalse(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.activeClients.isEmpty())

          exoPlayer.play()
          runCurrent()
          assertTrue(harness.repo.isPlaying.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }

    @Test
    fun `B1 race resuming playback and rearming mid-flush prevents stale expiryJob finally from stopping new session hardware`() =
      runTest(scheduler) {
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.OFF,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        val book = podcast(id = "book-collab-b1-race", progress = progress(40.0))
        syncState.update { it.start(book) }

        val flushStarted = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          withContext(NonCancellable) {
            releaseFlush.await()
          }
        }

        val harness = CollaboratorHarness()
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()

          harness.repo.registerPlayingBook(book)
          runCurrent()

          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          harness.collabCountdowns.last().finish()
          runCurrent()
          assertTrue(flushStarted.isCompleted)
          assertTrue(harness.collabService.isExpiryPending.value)

          // Listener resumes playback before in-flight NonCancellable flush unwinds -> new Smart Sleep session arms & monitors
          exoPlayer.play()
          runCurrent()
          assertFalse(harness.collabService.isExpiryPending.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.collabService.isActive)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)
          assertEquals(SmartSleepPhase.CALIBRATING, harness.bus.smartSleepProjection.value.phase)
          assertNotNull(harness.bus.smartSleepProjection.value.projectedRemainingSeconds)

          // Old expiryJob unwinds its finally block -> MUST NOT tear down new session's hardware or projection
          releaseFlush.complete(Unit)
          runCurrent()

          assertTrue(harness.collabService.isActive)
          assertEquals(setOf("smart_sleep_timer"), harness.activeClients)
          assertNotEquals(SmartSleepPhase.INACTIVE, harness.bus.smartSleepProjection.value.phase)
          assertNotNull(harness.bus.smartSleepProjection.value.projectedRemainingSeconds)
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }

    @Test
    fun `B1 projection cleanup resuming playback mid-flush while inactive resets CANARY_FADING to INACTIVE and clears isExpiryPending`() =
      runTest(scheduler) {
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.OFF,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        val book = podcast(id = "book-collab-b1-cleanup", progress = progress(40.0))
        syncState.update { it.start(book) }

        val flushStarted = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          withContext(NonCancellable) {
            releaseFlush.await()
          }
        }

        // Default timer is null so resuming playback leaves SmartSleepTimerService inactive after manual session expires
        val harness = CollaboratorHarness(defaultTimer = null)
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()

          harness.repo.registerPlayingBook(book)
          harness.repo.updateTimer(SmartTimerOption)
          runCurrent()
          assertTrue(harness.collabService.isActive)

          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          harness.collabCountdowns.last().finish()
          runCurrent()
          assertTrue(flushStarted.isCompleted)
          assertFalse(harness.collabService.isActive)
          assertTrue(harness.collabService.isExpiryPending.value)
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          // Resume playback mid-flush while isActive == false -> cancelPendingExpiry resets projection to INACTIVE immediately
          exoPlayer.play()
          runCurrent()

          assertFalse(harness.collabService.isActive)
          assertFalse(harness.collabService.isExpiryPending.value)
          assertEquals(SmartSleepPhase.INACTIVE, harness.collabService.smartSleepPhase.value)
          assertEquals(SmartSleepPhase.INACTIVE, harness.bus.smartSleepProjection.value.phase)
          assertNull(harness.bus.smartSleepProjection.value.projectedRemainingSeconds)

          releaseFlush.complete(Unit)
          runCurrent()
          assertEquals(SmartSleepPhase.INACTIVE, harness.collabService.smartSleepPhase.value)
          assertFalse(harness.collabService.isExpiryPending.value)
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }

    @Test
    fun `onPlayWhenReadyChanged true while buffering cancels pending expiry immediately before isPlaying turns true`() =
      runTest(scheduler) {
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.OFF,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
          )
        val book = podcast(id = "book-collab-buffering-play", progress = progress(40.0))
        syncState.update { it.start(book) }

        val flushStarted = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        coEvery { syncService.flushPausedProgressAndSuspendSync(any(), any(), any()) } coAnswers {
          flushStarted.complete(Unit)
          withContext(NonCancellable) {
            releaseFlush.await()
          }
        }

        val harness = CollaboratorHarness()
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()

          harness.repo.registerPlayingBook(book)
          runCurrent()

          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          harness.collabCountdowns.last().finish()
          runCurrent()
          assertTrue(flushStarted.isCompleted)
          assertTrue(harness.collabService.isExpiryPending.value)
          assertNull(harness.repo.timerOption.value)

          // Listener presses Play while ExoPlayer is in STATE_BUFFERING (playWhenReady = true, isPlaying = false)
          playerPlayWhenReady = true
          playerIsPlaying = false
          playerListeners.toList().forEach {
            it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
          }
          runCurrent()

          assertFalse(harness.collabService.isExpiryPending.value)
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)
          assertTrue(harness.collabService.isActive)

          releaseFlush.complete(Unit)
          runCurrent()
          assertNull(currentLearned.lastUnrescuedExpiry)
          assertTrue(harness.collabService.isActive)
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }

    @Test
    fun `ambient-tail shake wake plays reset chime after play and survives DurationTimerOption stopSmartTimer`() =
      runTest(scheduler) {
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = false),
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.WARM_BELL,
            resetChimeVolume = 0.45f,
          )
        val book = podcast(id = "book-collab-duration-chime", progress = progress(40.0))
        syncState.update { it.start(book) }

        val defaultDuration = DurationTimerOption(15)
        val harness = CollaboratorHarness(defaultTimer = defaultDuration)
        val cmdJob = harness.routeCommandsIn(backgroundScope)
        try {
          runCurrent()
          clearMocks(chimePlayer, answers = false)

          harness.repo.registerPlayingBook(book)
          harness.repo.updateTimer(SmartTimerOption)
          runCurrent()
          assertEquals(SmartTimerOption, harness.repo.timerOption.value)

          repeat(350) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
          assertEquals(SmartSleepPhase.CANARY_FADING, harness.collabService.smartSleepPhase.value)

          // Unrescued expiry enters ambient tail silently
          harness.collabCountdowns.last().finish()
          runCurrent()
          advanceTimeBy(3_000L)
          runCurrent()
          assertTrue(harness.collabTail.isAmbientTailPlaying.value)
          verify(exactly = 0) { chimePlayer.play(any(), any()) }
          clearMocks(chimePlayer, answers = false)

          // Shake wake restores paused book -> calls exoPlayer.play() -> plays reset chime -> DurationTimerOption SetTimer calls stopSmartTimer() while inactive
          repeat(4) { index ->
            val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
            val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
            signalListeners.toList().forEach {
              it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
            }
          }
          runCurrent()

          assertFalse(harness.collabTail.isAmbientTailPlaying.value)
          assertTrue(harness.repo.isPlaying.value)
          assertEquals(15, (harness.repo.timerOption.value as? DurationTimerOption)?.duration)
          verifyOrder {
            exoPlayer.play()
            chimePlayer.play(ResetChimeSound.WARM_BELL, 0.45f)
          }
          verify(exactly = 0) { chimePlayer.stop() }
        } finally {
          cmdJob.cancel()
          harness.close()
        }
      }
  }

  @Nested
  inner class ResetChimeMatrix {
    private fun enterEngineCanaryFade(fadeSeconds: Int = 30) {
      service.startSmartTimer(TimerActivationSource.MANUAL)
      repeat(350) {
        currentElapsedMs += 1_000L
        scheduler.advanceTimeBy(1_000L)
        scheduler.runCurrent()
      }
      assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
      fadeService.startCanaryFade(fadeSeconds)
      playbackTimer.startTimer(fadeSeconds.toDouble(), SmartTimerOption)
    }

    private fun enterActiveCanaryFade(fadeSeconds: Int = 30) {
      service.startSmartTimer(TimerActivationSource.MANUAL)
      service.triggerCanaryFadeForTest(fadeSeconds)
      fadeService.startCanaryFade(fadeSeconds)
      playbackTimer.startTimer(fadeSeconds.toDouble(), SmartTimerOption)
      assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
    }

    @Test
    fun `all canary fade rescue paths play configured clamped reset chime after restoring volume`() =
      runTest(scheduler) {
        val book = podcast(id = "book-chime-play-matrix", progress = progress(60.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.WOOD_TAP,
            resetChimeVolume = 1.8f, // clamps to 1.0f
          )

        // 0. Raw IMU SHAKE_RESCUE through SmartSleepScoreEngine
        clearMocks(exoPlayer, chimePlayer, answers = false)
        playerVolume = 0.9f
        enterEngineCanaryFade(30)
        advanceTimeBy(5_000L)
        currentElapsedMs += 5_000L
        runCurrent()
        assertTrue(playerVolume < 0.9f)
        clearMocks(exoPlayer, chimePlayer, answers = false)
        val shakeSample = ImuSample20Hz(50, 7000, 0, 0, 0, 0, 0, 9800, 0)
        signalListeners.toList().forEach {
          it.onRawImuSample(currentElapsedMs + 100L, shakeSample, 7.0f)
          it.onRawImuSample(currentElapsedMs + 350L, shakeSample, 7.0f)
        }
        runCurrent()
        assertFalse(fadeService.isFading.value)
        assertEquals(0.9f, playerVolume, 0.001f)
        verifyOrder {
          exoPlayer.volume = 0.9f
          chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f)
        }
        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f) }
        service.stopSmartTimer()

        // 1. Direct / discrete / interaction rescue reasons
        val directActions: List<Pair<String, () -> Unit>> =
          listOf(
            "EARBUD_RESCUE_TAP" to {
              assertTrue(service.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, recordLearner = false))
            },
            "VOLUME_RESCUE" to {
              signalListeners.toList().forEach {
                it.onDiscreteSignal(SmartSleepEventType.VOLUME_RESCUE, 0.5f)
              }
            },
            "SCREEN_WAKE_RESCUE" to {
              signalListeners.toList().forEach {
                it.onDiscreteSignal(SmartSleepEventType.SCREEN_WAKE_RESCUE, 1f)
              }
            },
            "HARDWARE_MOTION" to {
              signalListeners.toList().forEach {
                it.onDiscreteSignal(SmartSleepEventType.HARDWARE_MOTION, 1f)
              }
            },
            "MANUAL_SEEK" to {
              service.onUserInteraction(SmartSleepEventType.MANUAL_SEEK)
            },
            "onUserInteraction(null)" to {
              service.onUserInteraction()
            },
          )

        directActions.forEach { (label, trigger) ->
          playerVolume = 0.9f
          enterActiveCanaryFade(30)
          advanceTimeBy(5_000L)
          currentElapsedMs += 5_000L
          runCurrent()
          assertTrue(playerVolume < 0.9f, "Volume should be fading before $label")
          clearMocks(exoPlayer, chimePlayer, answers = false)

          trigger()
          runCurrent()

          assertFalse(fadeService.isFading.value, "Fade should be cancelled on $label")
          assertEquals(0.9f, playerVolume, 0.001f, "Volume should be restored on $label")
          verifyOrder {
            exoPlayer.volume = 0.9f
            chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f)
          }
          verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f) }
          service.stopSmartTimer()
        }

        // 2. Engine-driven STEP_AWAKE_RESET during Canary Fade
        clearMocks(chimePlayer, answers = false)
        currentSignals = stillNightSignals(elapsedMs = currentElapsedMs)
        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)

        currentSignals =
          currentSignals.copy(
            snapshot = currentSignals.snapshot.copy(stepsInLast10s = 5),
          )
        currentElapsedMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()

        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f) }
        verify { telemetryRecorder.recordAwakeRescue(SmartSleepEventType.STEP_AWAKE_RESET, any()) }
        service.stopSmartTimer()

        // 3. Engine-driven MATTRESS_TOSS_RESET during Canary Fade
        clearMocks(chimePlayer, answers = false)
        currentSignals =
          stillNightSignals(elapsedMs = currentElapsedMs).let { base ->
            base.copy(snapshot = base.snapshot.copy(mattressTossSustained = true))
          }
        service.startSmartTimer(TimerActivationSource.MANUAL)
        // Settle 25s with mattressTossSustained = true to classify MATTRESS surface, then quiet down to enter fade
        repeat(25) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        currentSignals =
          currentSignals.copy(
            snapshot = currentSignals.snapshot.copy(mattressTossSustained = false),
          )
        repeat(1_200) {
          if (service.smartSleepPhase.value != SmartSleepPhase.CANARY_FADING) {
            currentElapsedMs += 1_000L
            advanceTimeBy(1_000L)
            runCurrent()
          }
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)

        currentSignals =
          currentSignals.copy(
            snapshot = currentSignals.snapshot.copy(mattressTossSustained = true),
          )
        currentElapsedMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()

        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WOOD_TAP, 1.0f) }
        verify { telemetryRecorder.recordAwakeRescue(SmartSleepEventType.MATTRESS_TOSS_RESET, any()) }
        service.stopSmartTimer()
      }

    @Test
    fun `silent paths never play reset chime`() =
      runTest(scheduler) {
        val book = podcast(id = "book-chime-silent", progress = progress(60.0))
        syncState.update { it.start(book) }

        // 1. resetChimeEnabled = false on fade rescue and ambient wake
        currentSettings =
          currentSettings.copy(
            resetChimeEnabled = false,
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
          )
        clearMocks(chimePlayer, answers = false)
        enterActiveCanaryFade(30)
        assertTrue(service.rescueFade(SmartSleepEventType.SHAKE_RESCUE))
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        service.stopSmartTimer()

        // Ambient wake with resetChimeEnabled = false
        clearMocks(chimePlayer, answers = false)
        every { exoPlayer.play() } answers {
          playerPlayWhenReady = true
          playerIsPlaying = true
        }
        val playWhenReadyEvents =
          mockk<Player.Events> {
            every { contains(any()) } answers { firstArg<Int>() == Player.EVENT_PLAY_WHEN_READY_CHANGED }
          }
        service.startSmartTimer(TimerActivationSource.MANUAL)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        countdowns.last().finish()
        playerListeners.toList().forEach { it.onEvents(exoPlayer, playWhenReadyEvents) }
        advanceUntilIdle()
        assertTrue(ambientTailController.isAmbientTailPlaying.value)
        repeat(4) { index ->
          val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
          val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
          signalListeners.toList().forEach {
            it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
          }
        }
        runCurrent()
        assertTrue(playerPlayWhenReady)
        verify(exactly = 0) { chimePlayer.play(any(), any()) }

        // Re-enable chime for all remaining silent path checks
        currentSettings = currentSettings.copy(resetChimeEnabled = true, resetChimeSound = ResetChimeSound.SOFT_CHIME)

        // 2. Manual pause during fade (cancelCanaryFadeStateOnly)
        clearMocks(chimePlayer, answers = false)
        playerIsPlaying = true
        playerPlayWhenReady = true
        enterActiveCanaryFade(30)
        exoPlayer.pause()
        runCurrent()
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        verify(atLeast = 1) { chimePlayer.stop() }
        playerIsPlaying = true
        playerPlayWhenReady = true
        service.stopSmartTimer()

        // 3. stopSmartTimer while active/fading stops chime without playing; while inactive does not call stop
        clearMocks(chimePlayer, answers = false)
        enterActiveCanaryFade(30)
        service.stopSmartTimer()
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        verify(exactly = 1) { chimePlayer.stop() }
        clearMocks(chimePlayer, answers = false)
        service.stopSmartTimer()
        verify(exactly = 0) { chimePlayer.stop() }

        // 4. Driving suppression CancelCanaryFade
        clearMocks(chimePlayer, answers = false)
        currentSignals = stillNightSignals(elapsedMs = currentElapsedMs)
        service.startSmartTimer(TimerActivationSource.SCHEDULED)
        repeat(350) {
          currentElapsedMs += 1_000L
          advanceTimeBy(1_000L)
          runCurrent()
        }
        assertEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        fadeService.startCanaryFade(30)
        playbackTimer.startTimer(30.0, SmartTimerOption)
        currentSignals = currentSignals.copy(snapshot = currentSignals.snapshot.copy(inCarMode = true))
        currentElapsedMs += 1_000L
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(SmartSleepPhase.DRIVING_SUPPRESSED, service.smartSleepPhase.value)
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        verify(exactly = 1) { chimePlayer.stop() }
        currentSignals = stillNightSignals(elapsedMs = currentElapsedMs)
        service.stopSmartTimer()

        // 5. Earbud tap stopping ambient tail
        clearMocks(chimePlayer, answers = false)
        val callback =
          MediaLibrarySessionCallback(
            context = context,
            preferences = preferences,
            mediaRepository = mockk<MediaRepository>(relaxed = true),
            lissenMediaProvider = mediaProvider,
            libraryTree = mockk<MediaLibraryTree>(relaxed = true),
            playbackSynchronizationService = syncService,
            activeMediaControllers = ActiveMediaControllers(),
            ambientTailController = ambientTailController,
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
          )
        ambientTailController.startAmbientTail(
          mode = AmbientSoundMode.BROWN_NOISE,
          durationMinutes = 10,
          volume = 0.15f,
          restoreItems = playerMediaItems,
          restoreIndex = 0,
          restorePositionMs = 5_000L,
          originalVolume = 0.8f,
        )
        assertTrue(ambientTailController.isAmbientTailPlaying.value)
        val session = mockk<MediaSession>(relaxed = true) { every { player } returns exoPlayer }
        val controller = mockk<MediaSession.ControllerInfo>(relaxed = true)
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK)))
        assertFalse(ambientTailController.isAmbientTailPlaying.value)
        verify(exactly = 0) { chimePlayer.play(any(), any()) }

        // 6. Standard non-Smart timer fade cancel
        clearMocks(chimePlayer, answers = false)
        playerIsPlaying = true
        playerPlayWhenReady = true
        currentSettings = currentSettings.copy(fadeEnabled = true, fadeSeconds = 15)
        playbackTimer.startTimer(15.0, DurationTimerOption(1))
        eventBus.emit(PlaybackEvent.TimerTick(10L))
        runCurrent()
        assertTrue(fadeService.isFading.value)
        playbackTimer.stopTimer()
        fadeService.cancelFadeAndRestore()
        runCurrent()
        verify(exactly = 0) { chimePlayer.play(any(), any()) }

        // 7. Racing rescueFade while playbackTimer.isSmartTimerExpiring == true
        clearMocks(chimePlayer, answers = false)
        playerIsPlaying = true
        playerPlayWhenReady = true
        enterActiveCanaryFade(30)
        // Finish countdown without running busJob yet so isActive/inCanaryFade are still true while isSmartTimerExpiring == true
        countdowns.last().finish()
        assertTrue(playbackTimer.isSmartTimerExpiring)
        assertFalse(service.rescueFade(SmartSleepEventType.SHAKE_RESCUE))
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        verify(exactly = 0) { chimePlayer.stop() }
        val events = mockk<Player.Events> { every { contains(any()) } answers { firstArg<Int>() == Player.EVENT_PLAY_WHEN_READY_CHANGED } }
        playerListeners.toList().forEach { it.onEvents(exoPlayer, events) }
        advanceUntilIdle()
      }

    @Test
    fun `cutoff paths stop chime on double-tap before pause, manual pause, and destroy, but not on transient buffering`() =
      runTest(scheduler) {
        val book = podcast(id = "book-chime-cutoff", progress = progress(60.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.SOFT_CHIME,
            resetChimeVolume = 0.35f,
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
          )

        val callback =
          MediaLibrarySessionCallback(
            context = context,
            preferences = preferences,
            mediaRepository = mockk<MediaRepository>(relaxed = true),
            lissenMediaProvider = mediaProvider,
            libraryTree = mockk<MediaLibraryTree>(relaxed = true),
            playbackSynchronizationService = syncService,
            activeMediaControllers = ActiveMediaControllers(),
            ambientTailController = ambientTailController,
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
          ).apply {
            elapsedRealtimeProvider = { currentElapsedMs }
          }
        val session = mockk<MediaSession>(relaxed = true) { every { player } returns exoPlayer }
        val controller = mockk<MediaSession.ControllerInfo>(relaxed = true)

        // 1. BT double-tap within 600 ms calls stopResetChime() before exoPlayer.pause()
        clearMocks(chimePlayer, answers = false)
        enterActiveCanaryFade(30)
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.35f) }

        currentElapsedMs += 350L
        advanceTimeBy(350L)
        runCurrent()
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

        verifyOrder {
          chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.35f)
          chimePlayer.stop()
          exoPlayer.pause()
        }
        service.stopSmartTimer()

        // 2. Transient buffering (onIsPlayingChanged(false) while playWhenReady = true) does NOT stop chime; manual pause DOES stop chime
        playerIsPlaying = true
        playerPlayWhenReady = true
        clearMocks(chimePlayer, answers = false)
        enterActiveCanaryFade(30)
        assertTrue(service.rescueFade(SmartSleepEventType.SHAKE_RESCUE))
        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.SOFT_CHIME, 0.35f) }
        clearMocks(chimePlayer, answers = false)

        // Transient buffering: isPlaying -> false while playWhenReady stays true
        playerIsPlaying = false
        playerPlayWhenReady = true
        playerListeners.toList().forEach { it.onIsPlayingChanged(false) }
        runCurrent()
        verify(exactly = 0) { chimePlayer.stop() }

        // Manual pause: playWhenReady -> false stops chime immediately
        playerPlayWhenReady = false
        playerListeners.toList().forEach {
          it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        }
        runCurrent()
        verify(exactly = 1) { chimePlayer.stop() }

        // 3. destroy() stops chime even when service is already inactive
        service.stopSmartTimer()
        assertFalse(service.isActive)
        clearMocks(chimePlayer, answers = false)
        service.destroy()
        verify(exactly = 1) { chimePlayer.stop() }
      }

    @Test
    fun `real callback and SmartSleepTimerService handle KEYCODE_MEDIA_PLAY rescue with chime and immediate learner commit`() =
      runTest(scheduler) {
        val book = podcast(id = "book-real-media-play", progress = progress(60.0))
        syncState.update { it.start(book) }
        playerVolume = 0.85f
        currentSettings =
          currentSettings.copy(
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.WARM_BELL,
            resetChimeVolume = 0.5f,
            canaryFadeSeconds = LearnableInt(45, learnEnabled = true),
          )

        val callback =
          MediaLibrarySessionCallback(
            context = context,
            preferences = preferences,
            mediaRepository = mockk<MediaRepository>(relaxed = true),
            lissenMediaProvider = mediaProvider,
            libraryTree = mockk<MediaLibraryTree>(relaxed = true),
            playbackSynchronizationService = syncService,
            activeMediaControllers = ActiveMediaControllers(),
            ambientTailController = ambientTailController,
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
          ).apply {
            elapsedRealtimeProvider = { currentElapsedMs }
          }
        val session = mockk<MediaSession>(relaxed = true) { every { player } returns exoPlayer }
        val controller = mockk<MediaSession.ControllerInfo>(relaxed = true)

        clearMocks(chimePlayer, telemetryRecorder, answers = false)
        enterActiveCanaryFade(45)
        advanceTimeBy(10_000L)
        currentElapsedMs += 10_000L
        runCurrent()
        assertTrue(playerVolume < 0.85f)

        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)))

        // Rescued immediately: volume restored, chime played, learner & telemetry committed at t=0 without waiting 700 ms
        assertFalse(fadeService.isFading.value)
        assertEquals(0.85f, playerVolume, 0.001f)
        assertNotEquals(SmartSleepPhase.CANARY_FADING, service.smartSleepPhase.value)
        verify(exactly = 1) { chimePlayer.play(ResetChimeSound.WARM_BELL, 0.5f) }
        verify(exactly = 1) { telemetryRecorder.recordAwakeRescue(SmartSleepEventType.EARBUD_RESCUE_TAP, any()) }
        assertNotNull(currentLearned.canaryFadeSeconds)

        // Follow-up tap within 600 ms does NOT arm double-tap pause or cut off chime
        currentElapsedMs += 250L
        advanceTimeBy(250L)
        runCurrent()
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        verify(exactly = 0) { chimePlayer.stop() }
        verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }
      }

    @Test
    fun `rescueFade rejects late rescue when onEvents clears expiring flag before TimerExpired`() =
      runTest(scheduler) {
        val book = podcast(id = "book-sync-on-events-expiry", progress = progress(60.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.SOFT_CHIME,
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
          )

        val pauseEvents =
          mockk<Player.Events> {
            every { contains(any()) } answers { firstArg<Int>() == Player.EVENT_PLAY_WHEN_READY_CHANGED }
          }
        every { exoPlayer.pause() } answers {
          playerPlayWhenReady = false
          playerIsPlaying = false
          playerListeners.toList().forEach {
            it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            it.onIsPlayingChanged(false)
          }
          playerListeners.toList().forEach {
            it.onEvents(exoPlayer, pauseEvents)
          }
        }

        clearMocks(chimePlayer, telemetryRecorder, answers = false)
        enterActiveCanaryFade(30)

        // Finish countdown without running busJob yet: real ExoPlayer.pause() already fired onEvents and cleared isSmartTimerExpiring!
        countdowns.last().finish()
        assertFalse(playbackTimer.isSmartTimerExpiring)
        assertFalse(exoPlayer.playWhenReady)
        assertTrue(service.isActive)

        // Racing rescue in the post-pause / pre-TimerExpired window must be rejected silently
        assertFalse(service.rescueFade(SmartSleepEventType.SHAKE_RESCUE))
        assertFalse(service.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, recordLearner = false))
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
        verify(exactly = 0) { telemetryRecorder.recordAwakeRescue(any(), any()) }

        // Now busJob collects TimerExpired and completes unrescued expiry normally
        advanceUntilIdle()
        assertFalse(service.isActive)
        verify(exactly = 1) {
          telemetryRecorder.recordDiscreteEvent(
            type = SmartSleepEventType.CANARY_EXPIRED,
            valueFloat = any(),
            bookPositionSec = any(),
          )
        }
      }

    @Test
    fun `non-media-button pause or timer stop invalidates pending earbud rescue session before deferred commit or stale double-tap`() =
      runTest(scheduler) {
        val book = podcast(id = "book-pending-earbud-invalidation", progress = progress(60.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.SOFT_CHIME,
            canaryFadeSeconds = LearnableInt(30, learnEnabled = true),
          )

        val callback =
          MediaLibrarySessionCallback(
            context = context,
            preferences = preferences,
            mediaRepository = mockk<MediaRepository>(relaxed = true),
            lissenMediaProvider = mediaProvider,
            libraryTree = mockk<MediaLibraryTree>(relaxed = true),
            playbackSynchronizationService = syncService,
            activeMediaControllers = ActiveMediaControllers(),
            ambientTailController = ambientTailController,
            smartSleepTimerService = service,
            smartSleepTelemetryRecorder = telemetryRecorder,
          ).apply {
            elapsedRealtimeProvider = { currentElapsedMs }
          }
        val session = mockk<MediaSession>(relaxed = true) { every { player } returns exoPlayer }
        val controller = mockk<MediaSession.ControllerInfo>(relaxed = true)

        // 1. UI pause + resume within 600 ms invalidates pendingEarbudRescueSessionId, hasPendingEarbudRescue, and commitDeferredEarbudRescue()
        clearMocks(chimePlayer, telemetryRecorder, answers = false)
        currentLearned = SmartSleepLearnedState.Empty
        enterActiveCanaryFade(30)
        assertFalse(service.hasPendingEarbudRescue)

        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(service.hasPendingEarbudRescue)

        currentElapsedMs += 200L
        advanceTimeBy(200L)
        runCurrent()
        exoPlayer.pause()
        assertFalse(service.hasPendingEarbudRescue)

        // Resume via UI while still inside original 600 ms window
        playerPlayWhenReady = true
        playerIsPlaying = true
        playerListeners.toList().forEach {
          it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
          it.onIsPlayingChanged(true)
        }
        assertFalse(service.hasPendingEarbudRescue)
        service.commitDeferredEarbudRescue()
        verify(exactly = 0) { telemetryRecorder.recordAwakeRescue(any(), any()) }

        // Earbud tap at +350 ms passes through instead of firing EARBUD_DOUBLE_TAP_PAUSE
        currentElapsedMs += 150L
        advanceTimeBy(150L)
        runCurrent()
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }

        advanceTimeBy(600L)
        runCurrent()
        verify(exactly = 0) { telemetryRecorder.recordAwakeRescue(any(), any()) }
        assertNull(currentLearned.canaryFadeSeconds)
        service.stopSmartTimer()

        // 2. stopSmartTimer (and subsequent startSmartTimer) invalidates pendingEarbudRescueSessionId
        clearMocks(chimePlayer, telemetryRecorder, answers = false)
        enterActiveCanaryFade(30)
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(service.hasPendingEarbudRescue)

        currentElapsedMs += 150L
        advanceTimeBy(150L)
        runCurrent()
        service.stopSmartTimer()
        assertFalse(service.hasPendingEarbudRescue)

        service.startSmartTimer(TimerActivationSource.MANUAL)
        assertFalse(service.hasPendingEarbudRescue)
        service.commitDeferredEarbudRescue()
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertFalse(callback.onMediaButtonEvent(session, controller, keyIntent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))

        advanceTimeBy(800L)
        runCurrent()
        verify(exactly = 0) { telemetryRecorder.recordAwakeRescue(any(), any()) }
        verify(exactly = 0) { telemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE) }
        assertNull(currentLearned.canaryFadeSeconds)
        service.stopSmartTimer()
      }

    @Test
    fun `wakeFromAmbientTail stays silent when restored playlist is empty or audio focus rejects play`() =
      runTest(scheduler) {
        val book = podcast(id = "book-ambient-wake-guards", progress = progress(40.0))
        syncState.update { it.start(book) }
        currentSettings =
          currentSettings.copy(
            ambientSoundMode = AmbientSoundMode.BROWN_NOISE,
            canaryFadeSeconds = LearnableInt(30, learnEnabled = false),
            resetChimeEnabled = true,
            resetChimeSound = ResetChimeSound.WARM_BELL,
          )
        val playWhenReadyEvents =
          mockk<Player.Events> {
            every { contains(any()) } answers { firstArg<Int>() == Player.EVENT_PLAY_WHEN_READY_CHANGED }
          }

        // 1. mediaItemCount == 0 after stopAndRestorePausedBook -> neither exoPlayer.play() nor chimePlayer.play() is called
        every { exoPlayer.setMediaItems(any(), any(), any()) } answers {
          playerMediaItems = emptyList()
        }
        clearMocks(exoPlayer, chimePlayer, answers = false)
        enterEngineCanaryFade(30)
        countdowns.last().finish()
        playerListeners.toList().forEach { it.onEvents(exoPlayer, playWhenReadyEvents) }
        advanceUntilIdle()
        assertTrue(ambientTailController.isAmbientTailPlaying.value)
        clearMocks(exoPlayer, chimePlayer, answers = false)

        repeat(4) { index ->
          val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
          val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
          signalListeners.toList().forEach {
            it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
          }
        }
        runCurrent()

        assertFalse(ambientTailController.isAmbientTailPlaying.value)
        assertEquals(0, exoPlayer.mediaItemCount)
        verify(exactly = 0) { exoPlayer.play() }
        verify(exactly = 0) { chimePlayer.play(any(), any()) }

        // 2. mediaItemCount > 0, but audio focus rejection leaves playWhenReady == false -> exoPlayer.play() called, chime stays silent
        playerMediaItems = listOf(MediaItem.Builder().setMediaId("ch0").build(), MediaItem.Builder().setMediaId("ch1").build())
        playerIsPlaying = true
        playerPlayWhenReady = true
        every { exoPlayer.setMediaItems(any(), any(), any()) } answers {
          playerMediaItems = firstArg()
          playerIndex = secondArg()
          playerPosMs = thirdArg()
        }
        every { exoPlayer.play() } answers {
          playerPlayWhenReady = false
          playerIsPlaying = false
        }

        enterEngineCanaryFade(30)
        countdowns.last().finish()
        playerListeners.toList().forEach { it.onEvents(exoPlayer, playWhenReadyEvents) }
        advanceUntilIdle()
        assertTrue(ambientTailController.isAmbientTailPlaying.value)
        clearMocks(exoPlayer, chimePlayer, answers = false)

        currentElapsedMs += 5_000L
        repeat(4) { index ->
          val ax = if (index % 2 == 0) 7000.toShort() else (-7000).toShort()
          val sample = ImuSample20Hz(50, ax, 0, 0, 0, 0, 0, 9810, 0)
          signalListeners.toList().forEach {
            it.onRawImuSample(currentElapsedMs + 100L + index * 250L, sample, 7.0f)
          }
        }
        runCurrent()

        assertFalse(ambientTailController.isAmbientTailPlaying.value)
        verify(exactly = 1) { exoPlayer.play() }
        assertFalse(exoPlayer.playWhenReady)
        verify(exactly = 0) { chimePlayer.play(any(), any()) }
      }
  }

  private fun fakeSensorEvent(
    sensor: Sensor,
    values: FloatArray,
    timestampNs: Long = 0L,
  ): SensorEvent =
    mockk<SensorEvent>(relaxed = true).also { event ->
      event.sensor = sensor
      event.timestamp = timestampNs
      val field = SensorEvent::class.java.getField("values")
      field.isAccessible = true
      field.set(event, values)
    }

  private fun stillNightSignals(elapsedMs: Long): SmartSleepSignalCollector.CollectedSignals =
    SmartSleepSignalCollector.CollectedSignals(
      snapshot =
        SmartSleepSignalSnapshot(
          elapsedRealtimeMs = elapsedMs,
          localMinuteOfDay = 23 * 60 + 30,
          screenInteractive = false,
          linearAccelRms3s = 0.01f,
          linearAccelP9560s = 0.02f,
          linearAccelPeak = 0.02f,
          mattressTossSustained = false,
          gyroRms3sRadS = 0.001f,
          lux = 0.5f,
          chargingType = ChargingType.AC,
          isDndActive = true,
          hoursUntilNextWakeAlarm = 7.0f,
          isFaceDown = true,
          volumeFraction = 0.2f,
          screenBrightness = 0.05f,
          minutesSinceLastUnlock = 20f,
        ),
      linearAccelRms1s = 0.01f,
      gyroRms1sRadS = 0.001f,
      gravityZ = -9.8f,
      batteryPercent = 85,
      batteryTempDeciC = 280,
      deviceLocked = true,
      secondsSinceUnlock = 1200,
      minutesToNextAlarm = 420,
      stepCountDelta = 0,
      isPowerSaveMode = false,
    )

  private class ManualCountdown(
    private val remainingMillis: Long,
    private val onFinished: () -> Unit,
  ) : Countdown {
    fun finish() = onFinished()

    override fun stop() = Unit

    override fun pause(): Long = remainingMillis

    override fun resume(): Countdown = this
  }

  private class SimpleFakePlayer : PlayerConnection {
    lateinit var listener: PlayerConnection.Listener
    override var isConnected = true
    override var isPlaying = false
    override var currentMediaItemIndex = 0
    override var currentPositionMs = 0L
    override var currentMediaId: String? = "chapter:book-1:0"

    override fun connect(
      listener: PlayerConnection.Listener,
      onConnected: () -> Unit,
    ) {
      this.listener = listener
      onConnected()
    }

    override fun whenConnected(action: () -> Unit) = action()

    override fun play(speed: Float) = Unit

    override fun pause() = Unit

    override fun seekTo(
      mediaItemIndex: Int,
      positionMs: Long,
    ) {
      currentMediaItemIndex = mediaItemIndex
      currentPositionMs = positionMs
    }

    override fun setPlaybackSpeed(speed: Float) = Unit

    override fun clear() = Unit

    override fun release() = Unit
  }

  private class InlineMainThread : MainThread {
    override fun run(action: () -> Unit) = action()

    override fun postDelayed(
      runnable: Runnable,
      delayMs: Long,
    ) = Unit

    override fun cancel(runnable: Runnable) = Unit
  }
}
