package org.grakovne.lissen.playback.service

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.service.PlaybackService.Companion.CHAPTER_START_MS
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResetForManualMarkTest {
  private val scheduler = TestCoroutineScheduler()
  private val player = mockk<ExoPlayer>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>()
  private val sessionPreferences = mockk<SessionPreferences>()
  private val syncState = SyncStateStore()
  private val listener = slot<Player.Listener>()

  private val item = podcast(progress = progress(65.0))

  private var nowElapsedMs = 1_000L
  private var mediaItemIndex = 1
  private var chapterStartMs = 30_000L
  private var positionMs = 35_000L
  private var playWhenReady = false

  private lateinit var service: PlaybackSynchronizationService

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(StandardTestDispatcher(scheduler))
    mockkStatic(SystemClock::class)
    every { SystemClock.elapsedRealtime() } answers { nowElapsedMs }

    val extras = mockk<Bundle>()
    every { extras.getLong(CHAPTER_START_MS, -1) } answers { chapterStartMs }
    val chapterItem =
      MediaItem
        .Builder()
        .setMediaMetadata(MediaMetadata.Builder().setExtras(extras).build())
        .build()

    every { player.addListener(capture(listener)) } just Runs
    every { player.currentMediaItem } returns chapterItem
    every { player.currentMediaItemIndex } answers { mediaItemIndex }
    every { player.currentPosition } answers { positionMs }
    every { player.duration } returns 40_000L
    every { player.playbackState } returns Player.STATE_READY
    every { player.playWhenReady } answers { playWhenReady }
    every { player.isPlaying } answers { playWhenReady }

    every { sessionPreferences.getDeviceId() } returns "device"
    every { mediaProvider.isForceCacheEnabled() } returns false
    every { mediaProvider.isLocalPlaybackPreferred(any(), any()) } returns false
    coEvery { mediaProvider.updateFinished(any()) } returns Unit

    service =
      PlaybackSynchronizationService(player, mediaProvider, sessionPreferences, syncState).apply {
        ioDispatcher = StandardTestDispatcher(scheduler)
      }
    service.startPlaybackSynchronization(item)
  }

  @AfterEach
  fun tearDown() {
    service.cancelSynchronization()
    unmockkStatic(SystemClock::class)
    Dispatchers.resetMain()
  }

  @Test
  fun `suspends sync, clears localSession, and ignores pre-pause events, seek to zero, and foreground refresh`() {
    val localSession = PlaybackSession.local(item.id)
    val remoteSession = PlaybackSession.remote("r1", item.id)
    var startCalls = 0
    coEvery { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) } answers {
      startCalls++
      OperationResult.Success(if (startCalls == 1) remoteSession else localSession)
    }
    coEvery { mediaProvider.syncProgress(remoteSession, any(), any(), any(), any(), any()) } returns
      OperationResult.Error(OperationError.NetworkError)
    coEvery { mediaProvider.syncProgress(localSession, any(), any(), any(), any(), any()) } returns
      OperationResult.Success(Unit)

    // Start playing so a localSession is adopted while playing
    playWhenReady = true
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    assertNotNull(syncState.value.localSession)

    nowElapsedMs = 15_000L
    clearMocks(mediaProvider, answers = false)

    // Manual mark arrives before player.pause() runs
    service.resetForManualMark(item.id)

    assertNull(syncState.value.localSession)
    assertNull(syncState.value.session)
    assertFalse(syncState.value.engaged)
    assertEquals(item.id, syncState.value.item?.id)

    // An intervening non-playWhenReady player event before pause() must not unsuspend sync
    emitEvents(Player.EVENT_MEDIA_ITEM_TRANSITION)
    service.reportChapterEnd(1)

    // Pause + seek to (0, 0) from restartFromBeginning
    playWhenReady = false
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    val from = position(index = 1, posMs = 35_000L)
    mediaItemIndex = 0
    chapterStartMs = 0L
    positionMs = 0L
    listener.captured.onPositionDiscontinuity(from, position(index = 0, posMs = 0L), Player.DISCONTINUITY_REASON_SEEK)

    // Foreground refresh while paused after manual mark must also stay suspended
    coEvery { mediaProvider.fetchBookFromServer(any(), any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 0) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
  }

  @Test
  fun `resumes sync from position zero with a fresh session and clean listening time when played again`() {
    val firstSession = PlaybackSession.remote("s-before", item.id)
    val freshSession = PlaybackSession.remote("s-after", item.id)
    coEvery { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) } returnsMany
      listOf(OperationResult.Success(firstSession), OperationResult.Success(freshSession))
    coEvery { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) } returns OperationResult.Success(Unit)

    playWhenReady = true
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    nowElapsedMs = 11_000L

    service.resetForManualMark(item.id)
    playWhenReady = false
    mediaItemIndex = 0
    chapterStartMs = 0L
    positionMs = 0L
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)
    clearMocks(mediaProvider, answers = false)

    // Sit paused for 60s, then press Play at 0:00 and play for 5s
    nowElapsedMs = 71_000L
    playWhenReady = true
    listener.captured.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)

    nowElapsedMs = 76_000L
    positionMs = 5_000L
    playWhenReady = false
    listener.captured.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    emitEvents(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)

    coVerify(exactly = 1) {
      mediaProvider.startPlayback(
        itemId = item.id,
        chapterId = "c0",
        supportedMimeTypes = any(),
        deviceId = "device",
        libraryType = any(),
        preferLocal = false,
      )
    }
    coVerify(exactly = 1) {
      mediaProvider.syncProgress(
        session = freshSession,
        detailedItem = item,
        chapterIndex = 0,
        progress = PlaybackProgress(currentTotalTime = 5.0, currentChapterTime = 5.0),
        timeListened = 5.0,
        allowZeroListening = false,
      )
    }
  }

  @Test
  fun `marking another book leaves the loaded book session and sync untouched`() {
    val localSession = PlaybackSession.local(item.id)
    syncState.update { it.engage().adopt(localSession, chapterIndex = 1) }
    coEvery { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) } returns
      OperationResult.Success(PlaybackSession.remote("r1", item.id))
    coEvery { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) } returns OperationResult.Success(Unit)

    service.resetForManualMark("other-book")

    assertEquals(localSession, syncState.value.localSession)
    val from = position(index = 1, posMs = 35_000L)
    positionMs = 20_000L
    listener.captured.onPositionDiscontinuity(from, position(index = 1, posMs = 20_000L), Player.DISCONTINUITY_REASON_SEEK)
    scheduler.runCurrent()

    coVerify(exactly = 1) {
      mediaProvider.syncProgress(
        any(),
        item,
        1,
        PlaybackProgress(currentTotalTime = 50.0, currentChapterTime = 20.0),
        any(),
        false,
      )
    }
  }

  private fun emitEvents(vararg activeEvents: Int) {
    val set = activeEvents.toSet()
    val events =
      mockk<Player.Events> {
        every { contains(any()) } answers { firstArg<Int>() in set }
      }
    listener.captured.onEvents(player, events)
    scheduler.runCurrent()
  }

  private fun position(
    index: Int,
    posMs: Long,
  ) = Player.PositionInfo(null, index, null, null, index, posMs, posMs, -1, -1)
}
