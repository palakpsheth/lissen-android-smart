package org.grakovne.lissen.playback.smart

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.MainThread
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.PlayerConnection
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.AutoSkipService
import org.grakovne.lissen.playback.autoskip.PlaybackSteps
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.service.LissenMediaSourceFactory
import org.grakovne.lissen.playback.service.PlaybackService.Companion.CHAPTER_START_MS
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.grakovne.lissen.playback.service.PlaybackTimer
import org.grakovne.lissen.playback.service.SyncStateStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class AmbientTailControllerTest {
  private val scheduler = TestCoroutineScheduler()
  private val testDispatcher = StandardTestDispatcher(scheduler)

  private val context = mockk<Context>(relaxed = true)
  private val exoPlayer = mockk<ExoPlayer>(relaxed = true)
  private val defaultTimerActivator = mockk<DefaultTimerActivator>(relaxed = true)
  private val eventBus = PlaybackEventBus()

  private val listeners = CopyOnWriteArrayList<Player.Listener>()
  private var playerVolume = 1.0f
  private var playWhenReady = false
  private var capturedMediaItem: MediaItem? = null
  private val bookItems =
    listOf(
      MediaItem.Builder().setMediaId("chapter:book-1:0").build(),
      MediaItem.Builder().setMediaId("chapter:book-1:1").build(),
    )

  private lateinit var controller: AmbientTailController

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    every { context.getString(R.string.ambient_tail_title_brown_noise) } returns "Brown noise"
    every { context.getString(R.string.ambient_tail_title_soft_rain) } returns "Soft rain"

    every { exoPlayer.addListener(any()) } answers { listeners.add(firstArg()) }
    every { exoPlayer.removeListener(any()) } answers { listeners.remove(firstArg()) }
    every { exoPlayer.volume } answers { playerVolume }
    every { exoPlayer.volume = any() } answers { playerVolume = firstArg() }
    every { exoPlayer.playWhenReady } answers { playWhenReady }
    every { exoPlayer.playWhenReady = any() } answers { playWhenReady = firstArg() }
    every { exoPlayer.setMediaItem(any()) } answers { capturedMediaItem = firstArg() }

    controller =
      AmbientTailController(context, exoPlayer, defaultTimerActivator, eventBus).apply {
        uriParser = { uriStr ->
          mockk<Uri> {
            every { this@mockk.toString() } returns uriStr
          }
        }
      }
  }

  @AfterEach
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `startAmbientTail builds procedural MediaItem, clamps volume, and plays`() {
    controller.startAmbientTail(
      mode = AmbientSoundMode.BROWN_NOISE,
      durationMinutes = 10,
      volume = 0.90f,
      restoreItems = bookItems,
      restoreIndex = 1,
      restorePositionMs = 25_000L,
      originalVolume = 0.85f,
    )

    assertTrue(controller.isAmbientTailPlaying.value)
    assertEquals(SmartSleepPhase.AMBIENT_TAIL, eventBus.smartSleepProjection.value.phase)
    assertEquals(0.50f, playerVolume, 0.001f)
    assertTrue(playWhenReady)
    assertEquals("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE", capturedMediaItem?.mediaId)
    assertEquals("lissen-ambient://BROWN_NOISE/600", capturedMediaItem?.localConfiguration?.uri?.toString())
    assertEquals("Brown noise", capturedMediaItem?.mediaMetadata?.title?.toString())
    verify { exoPlayer.prepare() }
  }

  @Test
  fun `natural STATE_ENDED restores original volume and paused book queue in silence`() {
    var earlyStopped = false
    controller.startAmbientTail(
      mode = AmbientSoundMode.SOFT_RAIN,
      durationMinutes = 5,
      volume = 0.15f,
      restoreItems = bookItems,
      restoreIndex = 1,
      restorePositionMs = 42_000L,
      originalVolume = 0.8f,
      onEarlyStop = { earlyStopped = true },
    )

    listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_ENDED) }

    assertFalse(controller.isAmbientTailPlaying.value)
    assertFalse(earlyStopped)
    assertEquals(SmartSleepPhase.INACTIVE, eventBus.smartSleepProjection.value.phase)
    assertEquals(0.8f, playerVolume, 0.001f)
    assertFalse(playWhenReady)
    verify { exoPlayer.stop() }
    verify { exoPlayer.setMediaItems(bookItems, 1, 42_000L) }
    verify { defaultTimerActivator.onTimerExpired() }
  }

  @Test
  fun `direct lockscreen pause onPlayWhenReadyChanged false stops ambient tail and restores paused book`() {
    var earlyStopped = false
    controller.startAmbientTail(
      mode = AmbientSoundMode.BROWN_NOISE,
      durationMinutes = 10,
      volume = 0.15f,
      restoreItems = bookItems,
      restoreIndex = 0,
      restorePositionMs = 12_000L,
      originalVolume = 1.0f,
      onEarlyStop = { earlyStopped = true },
    )

    listeners.toList().forEach { it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }

    assertFalse(controller.isAmbientTailPlaying.value)
    assertTrue(earlyStopped)
    assertEquals(1.0f, playerVolume, 0.001f)
    assertFalse(playWhenReady)
    verify { exoPlayer.setMediaItems(bookItems, 0, 12_000L) }
    verify { defaultTimerActivator.onTimerExpired() }
  }

  @Test
  fun `cancelWithoutRestore restores original volume without overwriting new book queue`() {
    controller.startAmbientTail(
      mode = AmbientSoundMode.BROWN_NOISE,
      durationMinutes = 10,
      volume = 0.15f,
      restoreItems = bookItems,
      restoreIndex = 1,
      restorePositionMs = 30_000L,
      originalVolume = 0.75f,
    )

    controller.cancelWithoutRestore()

    assertFalse(controller.isAmbientTailPlaying.value)
    assertEquals(0.75f, playerVolume, 0.001f)
    verify(exactly = 0) { exoPlayer.setMediaItems(any(), any(), any()) }
  }

  @Nested
  inner class PipelineIsolationGuards {
    @Test
    fun `LissenMediaSourceFactory routes AMBIENT_MEDIA_ID_PREFIX to ProgressiveMediaSource bypassing DefaultMediaSourceFactory`() {
      val defaultFactory = mockk<DefaultMediaSourceFactory>(relaxed = true)
      val factory = LissenMediaSourceFactory(defaultFactory)
      val uri = mockk<Uri> { every { this@mockk.toString() } returns "lissen-ambient://BROWN_NOISE/600" }
      val ambientItem =
        MediaItem
          .Builder()
          .setMediaId("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE")
          .setUri(uri)
          .build()

      val source = factory.createMediaSource(ambientItem)

      assertTrue(source is ProgressiveMediaSource)
      verify(exactly = 0) { defaultFactory.createMediaSource(any()) }
    }

    @Test
    fun `MediaRepository ignores ambient item onEnded and updateProgress so book is never marked finished or overwritten`() {
      val prefs = mockk<PlaybackPreferences>(relaxed = true)
      every { prefs.getPlaybackSpeed() } returns 1f
      every { prefs.getSeekTime() } returns SeekTime.Default
      val autoSkipPrefs = mockk<AutoSkipPreferences>(relaxed = true)
      every { autoSkipPrefs.get(any()) } returns AutoSkipConfiguration.disabled

      val fakePlayer =
        object : PlayerConnection {
          lateinit var listener: PlayerConnection.Listener
          override var isConnected = true
          override var isPlaying = true
          override var currentMediaItemIndex = 0
          override var currentPositionMs = 5_000L
          override var currentMediaId: String? = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
          val calls = mutableListOf<String>()

          override fun connect(
            listener: PlayerConnection.Listener,
            onConnected: () -> Unit,
          ) {
            this.listener = listener
            onConnected()
          }

          override fun whenConnected(action: () -> Unit) = action()

          override fun play(speed: Float) = Unit

          override fun pause() {
            calls.add("pause")
          }

          override fun seekTo(
            mediaItemIndex: Int,
            positionMs: Long,
          ) {
            calls.add("seekTo($mediaItemIndex, $positionMs)")
          }

          override fun setPlaybackSpeed(speed: Float) = Unit

          override fun clear() = Unit

          override fun release() = Unit
        }

      val repo =
        MediaRepository(
          preferences = prefs,
          autoSkipPreferences = autoSkipPrefs,
          mediaChannel = mockk(relaxed = true),
          eventBus = eventBus,
          defaultTimerActivator = defaultTimerActivator,
          player = fakePlayer,
          mainThread =
            object : MainThread {
              override fun run(action: () -> Unit) = action()

              override fun postDelayed(
                runnable: Runnable,
                delayMs: Long,
              ) = Unit

              override fun cancel(runnable: Runnable) = Unit
            },
          steps = PlaybackSteps(),
          clock = Clock.systemUTC(),
          smartSleepTimerService = mockk(relaxed = true),
          smartSleepTelemetryRecorder = mockk(relaxed = true),
          ambientTailController = controller,
        )

      val book = podcast(id = "book-1", progress = progress(85.0))
      repo.registerPlayingBook(book)
      assertEquals(85.0, repo.totalPosition.value)

      fakePlayer.listener.onIsPlayingChanged(true)
      fakePlayer.listener.onPositionDiscontinuity(byPlayback = false)
      fakePlayer.listener.onEnded()

      assertNull(repo.finishedBook.value)
      assertEquals(85.0, repo.totalPosition.value)
      assertTrue(fakePlayer.calls.isEmpty())
    }

    @Test
    fun `PlaybackSynchronizationService flushes paused progress before ambient swap and ignores ambient events`() =
      runTest(scheduler) {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        try {
          val player = mockk<ExoPlayer>(relaxed = true)
          val mediaProvider = mockk<LissenMediaProvider>()
          val sessionPreferences = mockk<SessionPreferences>()
          val syncState = SyncStateStore()
          val listenerSlot = slot<Player.Listener>()

          val book = podcast(id = "book-1", progress = progress(45.0))
          val session = PlaybackSession(sessionId = "s1", itemId = book.id, sessionSource = PlaybackSessionSource.REMOTE)

          val extras = mockk<Bundle>()
          every { extras.getLong(CHAPTER_START_MS, -1) } returns 0L
          val ambientItem =
            MediaItem
              .Builder()
              .setMediaId("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE")
              .setMediaMetadata(MediaMetadata.Builder().setExtras(extras).build())
              .build()

          var currentItem: MediaItem? = MediaItem.Builder().setMediaId("chapter:book-1:1").build()
          every { player.addListener(capture(listenerSlot)) } just Runs
          every { player.currentMediaItem } answers { currentItem }
          every { player.playWhenReady } returns true
          every { player.isPlaying } returns true
          every { sessionPreferences.getDeviceId() } returns "dev-1"
          coEvery { mediaProvider.startPlayback(any(), any(), any(), any(), any()) } returns OperationResult.Success(session)
          coEvery { mediaProvider.syncProgress(any(), any(), any(), any(), any()) } returns OperationResult.Success(Unit)

          val syncService =
            PlaybackSynchronizationService(player, mediaProvider, sessionPreferences, syncState).apply {
              ioDispatcher = testDispatcher
            }
          syncService.startPlaybackSynchronization(book)

          // Mandatory flush writes exact rewound paused progress
          syncService.flushPausedProgressAndSuspendSync(book, totalSeconds = 42.0, chapterSeconds = 12.0)

          coVerify(exactly = 1) {
            mediaProvider.syncProgress(
              session = session,
              detailedItem = book,
              chapterIndex = 1,
              progress = PlaybackProgress(currentTotalTime = 42.0, currentChapterTime = 12.0),
              timeListened = any(),
            )
          }

          // After swapping to ambient item, player events & reportChapterEnd MUST be ignored
          currentItem = ambientItem
          val events = mockk<Player.Events> { every { contains(any()) } returns true }
          listenerSlot.captured.onEvents(player, events)
          syncService.reportChapterEnd(0)
          scheduler.advanceUntilIdle()

          coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any()) }
        } finally {
          unmockkStatic(SystemClock::class)
        }
      }

    @Test
    fun `AutoSkipService ignores ambient media items`() {
      mockkStatic(Looper::class)
      every { Looper.getMainLooper() } returns mockk<Looper>()
      try {
        val player = mockk<ExoPlayer>(relaxed = true)
        val autoSkipPrefs = mockk<AutoSkipPreferences>(relaxed = true)
        val syncState = SyncStateStore()
        val timer = mockk<PlaybackTimer>(relaxed = true)
        val sync = mockk<PlaybackSynchronizationService>(relaxed = true)
        val listenerSlot = slot<Player.Listener>()

        val book =
          podcast(
            id = "single-ch",
            chapters =
              listOf(
                org.grakovne.lissen.playback.PlaybackFixtures
                  .chapter("c0", index = 0, duration = 60.0, publishedAt = 1L),
              ),
          )
        syncState.update { it.start(book) }

        every { player.addListener(capture(listenerSlot)) } just Runs
        every { player.mediaItemCount } returns 1
        every { player.currentMediaItem } returns MediaItem.Builder().setMediaId("${AMBIENT_MEDIA_ID_PREFIX}SOFT_RAIN").build()
        every { autoSkipPrefs.get("single-ch") } returns AutoSkipConfiguration(introSeconds = 10, outroSeconds = 10)

        val autoSkip = AutoSkipService(player, autoSkipPrefs, syncState, timer, sync, PlaybackSteps())
        autoSkip.onCreate()
        listenerSlot.captured.onTimelineChanged(mockk(relaxed = true), Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
        scheduler.advanceUntilIdle()

        verify(exactly = 0) { player.createMessage(any()) }
      } finally {
        unmockkStatic(Looper::class)
      }
    }
  }
}
