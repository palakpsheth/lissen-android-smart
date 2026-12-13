package org.grakovne.lissen.playback.smart

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.PowerManager
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.MainThread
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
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

    every { preferences.getSleepTimerSettings() } answers { currentSettings }
    every { preferences.getSmartSleepLearnedState() } answers { currentLearned }
    every { preferences.saveSmartSleepLearnedState(any()) } answers { currentLearned = firstArg() }
    every { autoSkipPreferences.get(any()) } returns AutoSkipConfiguration.disabled

    every { signalCollector.addListener(any()) } answers { signalListeners.add(firstArg()) }
    every { signalCollector.removeListener(any()) } answers { signalListeners.remove(firstArg()) }
    every { signalCollector.collectSignals(any(), any(), any()) } answers {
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
      AmbientTailController(context, exoPlayer, defaultTimerActivator, eventBus).apply {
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
        coEvery { mediaProvider.provideBookmarks("book-1") } returns emptyList()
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
          syncService.flushPausedProgressAndSuspendSync(book, 15.0, 15.0)
          exoPlayer.setMediaItem(match { it.mediaId == "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE" })
        }

        // Old Last Awake at 60s dropped; new Last Awake offset +1s to 16.0s to avoid clobbering manual bookmark at 15.0s!
        coVerify(exactly = 1) { mediaProvider.dropBookmark(match { it.title == "Last Awake · 22:15" }) }
        coVerify(exactly = 1) { mediaProvider.createBookmark("Last Awake · 23:30", "book-1", 16.0) }

        // Sensors & wake lock released; ambient tail playing at 0.15f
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

        coEvery { mediaProvider.provideBookmarks("book-2") } returns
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
        // Same-second Last Awake match -> MUST skip dropBookmark and overwrite in place via createBookmark!
        coVerify(exactly = 0) { mediaProvider.dropBookmark(any()) }
        coVerify(exactly = 1) { mediaProvider.createBookmark("Last Awake · 23:30", "book-2", 110.0) }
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
  }

  @Nested
  inner class ScheduleBoundaryAndBusIsolation {
    @Test
    fun `21_45 playback crosses 22_00 schedule boundary and arms SmartTimerOption as SCHEDULED without evicting PlaybackReady`() =
      runTest(scheduler) {
        val start2145 = ZonedDateTime.of(2026, 12, 13, 21, 45, 0, 0, utcZone).toInstant()
        val boundaryClock =
          object : Clock() {
            override fun getZone(): ZoneId = utcZone

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = start2145.plusMillis(scheduler.currentTime)
          }

        val repoPrefs = mockk<PlaybackPreferences>(relaxed = true)
        every { repoPrefs.getPlaybackSpeed() } returns 1f
        every { repoPrefs.getSeekTime() } returns SeekTime.Default
        every { repoPrefs.getDefaultTimerOption() } returns SmartTimerOption
        every { repoPrefs.getSleepTimerSettings() } returns
          SleepTimerSettings(
            scheduleEnabled = true,
            scheduleStartMinutes = LearnableInt(22 * 60, learnEnabled = false),
            scheduleEndMinutes = LearnableInt(6 * 60, learnEnabled = false),
          )
        every { repoPrefs.getSmartSleepLearnedState() } returns SmartSleepLearnedState.Empty

        val travelProvider = mockk<TravelContextProvider>(relaxed = true)
        every { travelProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns false

        val activator = DefaultTimerActivator(repoPrefs, boundaryClock, travelProvider)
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
            clock = boundaryClock,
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

        // At 21:45, timer is NOT armed yet
        assertNull(repo.timerOption.value)

        // Advance 15 minutes to 22:00 -> boundary coroutine fires and arms SmartTimerOption as SCHEDULED!
        advanceTimeBy(15L * 60_000L)
        runCurrent()

        assertEquals(SmartTimerOption, repo.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), bus.commands.first())
        assertEquals(900L, repo.timerRemaining.value)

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
      thermalStatus = 0,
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
