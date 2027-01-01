package org.grakovne.lissen.playback.service

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.PlaybackCommand
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackFixtures.chapter
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.service.PlaybackService.Companion.CHAPTER_START_MS
import org.grakovne.lissen.playback.smart.AMBIENT_MEDIA_ID_PREFIX
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundRefreshTest {
  private val scheduler = TestCoroutineScheduler()
  private val player = mockk<ExoPlayer>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>()
  private val sessionPreferences = mockk<SessionPreferences>()
  private val syncState = SyncStateStore()

  private var positionMs = 10_000L
  private var mediaItemIndex = 0
  private var playing = false
  private var playWhenReady = false

  private val listener = slot<Player.Listener>()
  private val events = mockk<Player.Events>()
  private val item = podcast()
  private val session =
    PlaybackSession(sessionId = "s1", itemId = item.id, sessionSource = PlaybackSessionSource.REMOTE)

  private lateinit var service: PlaybackSynchronizationService

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(StandardTestDispatcher(scheduler))
    mockkStatic(SystemClock::class)
    every { SystemClock.elapsedRealtime() } returns 0L

    val extras = mockk<Bundle>()
    every { extras.getLong(CHAPTER_START_MS, -1) } returns 0L
    val chapterItem =
      MediaItem
        .Builder()
        .setMediaMetadata(MediaMetadata.Builder().setExtras(extras).build())
        .build()

    every { player.addListener(capture(listener)) } just Runs
    every { player.currentMediaItem } returns chapterItem
    every { player.currentMediaItemIndex } answers { mediaItemIndex }
    every { player.currentPosition } answers { positionMs }
    every { events.contains(any()) } returns true
    every { player.isPlaying } answers { playing }
    every { player.playWhenReady } answers { playWhenReady }

    every { sessionPreferences.getDeviceId() } returns "device"
    every { mediaProvider.isForceCacheEnabled() } returns false
    every { mediaProvider.isLocalPlaybackPreferred(any(), any()) } returns false
    coEvery { mediaProvider.persistReconciledCachedBook(any()) } returns Unit
    coEvery { mediaProvider.hasPendingLocalSync(any()) } returns false
    coEvery { mediaProvider.updateFinished(any()) } returns Unit
    coEvery { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) } returns OperationResult.Success(Unit)
    coEvery { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) } returns OperationResult.Success(session)

    service =
      PlaybackSynchronizationService(player, mediaProvider, sessionPreferences, syncState).apply {
        ioDispatcher = StandardTestDispatcher(scheduler)
      }
    service.startPlaybackSynchronization(podcast())
  }

  @AfterEach
  fun tearDown() {
    service.cancelSynchronization()
    unmockkStatic(SystemClock::class)
    Dispatchers.resetMain()
  }

  @Test
  fun `a paused book moves to the newer server position`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), preserveLocalFileIds = true) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 1) { player.seekTo(2, 30_000L) }
    assertEquals(
      100.0,
      syncState.value.item
        ?.progress
        ?.currentTime,
    )
  }

  @Test
  fun `the finished mark is refreshed on every return to the foreground`() {
    playing = true

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 1) { mediaProvider.updateFinished(item) }
  }

  @Test
  fun `updateFinished runs sequentially inside foregroundRefreshJob and cancels on onBackground`() {
    val fetchGate = CompletableDeferred<Unit>()
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      fetchGate.await()
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.runCurrent()

    coVerify(exactly = 0) { mediaProvider.updateFinished(any()) }

    service.onBackground()
    fetchGate.complete(Unit)
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.updateFinished(any()) }
  }

  @Test
  fun `going to background cancels an in-flight updateFinished and allows a subsequent foreground refresh`() {
    playing = true
    var started = false
    var cancelled = false
    coEvery { mediaProvider.updateFinished(item) } coAnswers {
      started = true
      try {
        awaitCancellation()
      } catch (e: CancellationException) {
        cancelled = true
        throw e
      }
    }

    service.onForeground()
    service.onForeground()
    scheduler.runCurrent()

    assertTrue(started)
    coVerify(exactly = 1) { mediaProvider.updateFinished(item) }

    service.onBackground()
    scheduler.advanceUntilIdle()

    assertTrue(cancelled)

    coEvery { mediaProvider.updateFinished(item) } returns Unit
    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 2) { mediaProvider.updateFinished(item) }
  }

  @Test
  fun `a playing book is not refreshed`() {
    playing = true

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `a book meant to be played is not refreshed`() {
    playWhenReady = true

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
  }

  @Test
  fun `a position within the threshold does not seek`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(11.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a failed fetch keeps the current position`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Error(OperationError.NetworkError)

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `a book without a server progress does not seek`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = null))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `no queue means nothing to refresh`() {
    service.cancelSynchronization()
    coEvery { mediaProvider.fetchBookFromServer(any(), any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
  }

  @Test
  fun `a seek during the fetch is not overwritten`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      positionMs = 42_000L
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `an item that changed during the fetch is not sought`() {
    val other: DetailedItem = podcast(id = "other")
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      syncState.update { it.start(other) }
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `a second foreground while a refresh is in flight does not fetch twice`() {
    val gate = CompletableDeferred<Unit>()
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      gate.await()
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    service.onForeground()
    scheduler.runCurrent()

    coVerify(exactly = 1) { mediaProvider.fetchBookFromServer(any(), any(), any()) }

    gate.complete(Unit)
    scheduler.advanceUntilIdle()

    verify(exactly = 1) { player.seekTo(2, 30_000L) }
  }

  @Test
  fun `going to the background cancels an in-flight refresh`() {
    val gate = CompletableDeferred<Unit>()
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      gate.await()
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.runCurrent()
    service.onBackground()
    gate.complete(Unit)
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `a refreshed position in an unavailable chapter moves to the nearest available one`() {
    val item =
      podcast(
        chapters =
          listOf(
            chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L),
            chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L, available = false),
            chapter(id = "c2", index = 2, duration = 50.0, publishedAt = 3L),
          ),
      )
    service.startPlaybackSynchronization(item)
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(50.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 1) { player.seekTo(2, 0L) }
  }

  @Test
  fun `a refreshed position is only adopted from a fetch of the same book`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(id = "other", progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a server position behind the player never rewinds it`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(5.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `the seek made by the refresh itself is not synced back`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 1) { player.seekTo(2, 30_000L) }

    discontinuity(toIndex = 2, toMs = 30_000L)
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 0) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun `a seek to another place after the refresh still engages the sync`() {
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    discontinuity(toIndex = 1, toMs = 5_000L)
    scheduler.advanceUntilIdle()

    check(syncState.value.engaged) { "engaged after a user seek: ${syncState.value}" }
    coVerify(exactly = 1) {
      mediaProvider.syncProgress(session, any(), 0, PlaybackProgress(5.0, 5.0), any(), false)
    }
  }

  @Test
  fun `events raised by the refresh seek do not sync it back after listening in this session`() {
    engageByUserSeek()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()
    discontinuity(toIndex = 2, toMs = 30_000L)
    playerEvent()

    coVerify(exactly = 1) { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun `events before the refresh seek lands do not sync the stale position`() {
    engageByUserSeek()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()
    playerEvent()

    coVerify(exactly = 1) { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun `leaving the adopted position resumes syncing`() {
    engageByUserSeek()

    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()
    discontinuity(toIndex = 2, toMs = 30_000L)
    playerEvent()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    mediaItemIndex = 2
    positionMs = 32_000L
    playerEvent()

    coVerify(exactly = 1) {
      mediaProvider.syncProgress(session, any(), 1, PlaybackProgress(32.0, 32.0), any(), false)
    }
  }

  @Test
  fun `an ambient tail active on the player is not refreshed`() {
    val ambientItem =
      MediaItem
        .Builder()
        .setMediaId("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE")
        .build()
    every { player.currentMediaItem } returns ambientItem

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `a suspended sync for expiry seek is not refreshed`() {
    service.suspendSyncForExpirySeek()

    service.onForeground()
    scheduler.advanceUntilIdle()

    coVerify(exactly = 0) { mediaProvider.fetchBookFromServer(any(), any(), any()) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `suspending sync for expiry cancels an in-flight foreground refresh`() {
    val gate = CompletableDeferred<Unit>()
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      gate.await()
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.runCurrent()
    service.suspendSyncForExpirySeek()
    gate.complete(Unit)
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a refreshed position in an unavailable chapter never rewinds backward to an earlier chapter`() {
    val item =
      podcast(
        chapters =
          listOf(
            chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L),
            chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L),
            chapter(id = "c2", index = 2, duration = 50.0, publishedAt = 3L, available = false),
          ),
      )
    service.startPlaybackSynchronization(item)
    mediaItemIndex = 1
    positionMs = 10_000L
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(85.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `flipping to ambient tail during the fetch skips the seek`() {
    val ambientItem =
      MediaItem
        .Builder()
        .setMediaId("${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE")
        .build()
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } coAnswers {
      every { player.currentMediaItem } returns ambientItem
      OperationResult.Success(podcast(progress = progress(100.0)))
    }

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a refresh seek while player is idle does not get stuck suppressing sync`() {
    every { player.playbackState } returns Player.STATE_IDLE
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }

    every { player.playbackState } returns Player.STATE_READY
    playing = true
    playWhenReady = true
    positionMs = 15_000L
    playerEvent()

    coVerify(exactly = 1) {
      mediaProvider.syncProgress(session, any(), 0, PlaybackProgress(15.0, 15.0), any(), false)
    }
  }

  @Test
  fun `a clamped refresh seek at chapter end is still adopted without syncing back`() {
    engageByUserSeek()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    every { player.duration } returns 29_500L
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 1) { player.seekTo(2, 30_000L) }
    discontinuity(toIndex = 2, toMs = 29_500L)
    playerEvent()

    coVerify(exactly = 1) { mediaProvider.startPlayback(any(), any(), any(), any(), any(), any()) }
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun `suspending sync clears pending refreshSeekTarget so resuming playback syncs`() {
    engageByUserSeek()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(podcast(progress = progress(100.0)))
    service.onForeground()
    scheduler.advanceUntilIdle()
    verify(exactly = 1) { player.seekTo(2, 30_000L) }

    service.suspendSyncForExpirySeek()
    playing = true
    playWhenReady = true
    positionMs = 12_000L
    listener.captured.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    playerEvent()

    coVerify(exactly = 1) {
      mediaProvider.syncProgress(session, any(), 0, PlaybackProgress(12.0, 12.0), any(), false)
    }
  }

  @Test
  fun `suspending sync preserves item and banks listening time before resume`() {
    every { SystemClock.elapsedRealtime() } returns 1_000L
    playing = true
    playWhenReady = true
    positionMs = 10_000L
    playerEvent()

    every { SystemClock.elapsedRealtime() } returns 6_000L
    service.suspendSyncForExpirySeek()
    playing = false
    playWhenReady = false
    assertEquals(item.id, syncState.value.item?.id)

    every { SystemClock.elapsedRealtime() } returns 3_606_000L
    playing = true
    playWhenReady = true
    positionMs = 15_000L
    listener.captured.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    playerEvent()

    coVerify(exactly = 1) {
      mediaProvider.syncProgress(session, any(), 0, PlaybackProgress(15.0, 15.0), 5.0, false)
    }
  }

  @Test
  fun `a prepended episode in a newest-first podcast does not seek the stale queue`() {
    val loaded =
      podcast(
        chapters =
          listOf(
            chapter(id = "epB", index = 0, duration = 60.0, publishedAt = 2L),
            chapter(id = "epA", index = 1, duration = 60.0, publishedAt = 1L),
          ),
      )
    val refreshed =
      podcast(
        chapters =
          listOf(
            chapter(id = "epC", index = 0, duration = 100.0, publishedAt = 3L),
            chapter(id = "epB", index = 1, duration = 60.0, publishedAt = 2L),
            chapter(id = "epA", index = 2, duration = 60.0, publishedAt = 1L),
          ),
        progress = progress(110.0),
      )
    service.startPlaybackSynchronization(loaded)
    mediaItemIndex = 0
    positionMs = 10_000L
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns OperationResult.Success(refreshed)

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a server progress in a chapter absent from the loaded queue skips refresh`() {
    val loaded =
      podcast(
        chapters =
          listOf(
            chapter(id = "epB", index = 0, duration = 60.0, publishedAt = 2L),
            chapter(id = "epA", index = 1, duration = 60.0, publishedAt = 1L),
          ),
      )
    val refreshed =
      podcast(
        chapters =
          listOf(
            chapter(id = "epC", index = 0, duration = 100.0, publishedAt = 3L),
            chapter(id = "epB", index = 1, duration = 60.0, publishedAt = 2L),
            chapter(id = "epA", index = 2, duration = 60.0, publishedAt = 1L),
          ),
        progress = progress(50.0),
      )
    service.startPlaybackSynchronization(loaded)
    mediaItemIndex = 0
    positionMs = 10_000L
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns OperationResult.Success(refreshed)

    service.onForeground()
    scheduler.advanceUntilIdle()

    verify(exactly = 0) { player.seekTo(any(), any()) }
    assertNull(syncState.value.item?.progress)
  }

  @Test
  fun `a book finished on another device adopts finished progress and does not sync stale position back`() {
    engageByUserSeek()
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }

    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), any()) } returns
      OperationResult.Success(
        podcast(progress = MediaProgress(currentTime = 10.0, isFinished = true, lastUpdate = 2L)),
      )

    service.onForeground()
    scheduler.advanceUntilIdle()
    playerEvent()

    assertEquals(
      true,
      syncState.value.item
        ?.progress
        ?.isFinished,
    )
    coVerify(exactly = 1) { mediaProvider.syncProgress(any(), any(), any(), any(), any(), any()) }
  }

  @Test
  fun `background refresh runs independently of foregroundRefreshJob so onForeground updateFinished is never dropped`() {
    val bgGate = CompletableDeferred<Unit>()
    val refreshed = podcast(progress = progress(100.0))
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), preserveLocalFileIds = true) } coAnswers {
      bgGate.await()
      OperationResult.Success(refreshed)
    }

    service.requestBackgroundRefresh()
    scheduler.runCurrent()

    // While backgroundRefreshJob is suspended, app enters foreground while playing -> updateFinished must still run!
    playing = true
    service.onForeground()
    scheduler.runCurrent()
    coVerify(exactly = 1) { mediaProvider.updateFinished(item) }

    bgGate.complete(Unit)
    scheduler.advanceUntilIdle()
    coVerify(exactly = 1) { mediaProvider.persistReconciledCachedBook(refreshed) }
    verify(exactly = 0) { player.seekTo(any(), any()) }
  }

  @Test
  fun `requestBackgroundRefresh persists metadata even while IDLE and seeks only when paused unengaged without pending sync`() {
    val refreshed = podcast(progress = progress(100.0))
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), preserveLocalFileIds = true) } returns
      OperationResult.Success(refreshed)

    // 1. STATE_IDLE + refreshFinishedMark = true (e.g. MediaLibrarySessionCallback resumption) still persists & refreshes finished mark
    every { player.playbackState } returns Player.STATE_IDLE
    service.requestBackgroundRefresh(refreshFinishedMark = true)
    scheduler.advanceUntilIdle()
    coVerify(exactly = 1) { mediaProvider.persistReconciledCachedBook(refreshed) }
    coVerify(exactly = 1) { mediaProvider.updateFinished(item) }
    verify(exactly = 0) { player.seekTo(any(), any()) }

    // 2. Ready + paused + suppressSeek = true (chapterId != null open) persists metadata without seeking
    every { player.playbackState } returns Player.STATE_READY
    service.requestBackgroundRefresh(suppressSeek = true)
    scheduler.advanceUntilIdle()
    coVerify(exactly = 2) { mediaProvider.persistReconciledCachedBook(refreshed) }
    verify(exactly = 0) { player.seekTo(any(), any()) }

    // 3. Ready + paused + pending local sync persists metadata without overwriting local position
    coEvery { mediaProvider.hasPendingLocalSync("podcast") } returns true
    service.requestBackgroundRefresh()
    scheduler.advanceUntilIdle()
    coVerify(exactly = 3) { mediaProvider.persistReconciledCachedBook(refreshed) }
    verify(exactly = 0) { player.seekTo(any(), any()) }

    // 4. Ready + paused + un-engaged + no pending sync seeks forward
    coEvery { mediaProvider.hasPendingLocalSync("podcast") } returns false
    service.requestBackgroundRefresh()
    scheduler.advanceUntilIdle()
    coVerify(exactly = 4) { mediaProvider.persistReconciledCachedBook(refreshed) }
    verify(exactly = 1) { player.seekTo(2, 30_000L) }

    // 5. Force Cache enabled skips both requestBackgroundRefresh and onForeground network calls
    every { mediaProvider.isForceCacheEnabled() } returns true
    service.requestBackgroundRefresh(refreshFinishedMark = true)
    service.onForeground()
    scheduler.advanceUntilIdle()
    coVerify(exactly = 4) { mediaProvider.persistReconciledCachedBook(refreshed) }
    coVerify(exactly = 1) { mediaProvider.updateFinished(item) }
  }

  @Test
  fun `requestBackgroundRefresh captures pre-HTTP generation and rebuilds paused queue when files or chapters drifted`() {
    val gate = OutboxGate()
    val playbackPrefs = mockk<PlaybackPreferences>(relaxed = true)
    val bus = PlaybackEventBus()
    val syncedService =
      PlaybackSynchronizationService(
        exoPlayer = player,
        mediaProvider = mediaProvider,
        sharedPreferences = sessionPreferences,
        syncState = syncState,
        outboxGate = gate,
        playbackPreferences = playbackPrefs,
        playbackEventBus = bus,
        mediaRepositoryProvider = null,
      ).apply {
        ioDispatcher = StandardTestDispatcher(scheduler)
      }

    val initial =
      podcast().copy(
        files = listOf(BookFile("old-ino", "book.mp3", 120.0, 1000L, "audio/mpeg")),
      )
    val drifted =
      initial.copy(
        files = listOf(BookFile("new-ino", "book.mp3", 120.0, 1000L, "audio/mpeg")),
        progress = progress(100.0),
      )

    syncedService.startPlaybackSynchronization(initial)
    val preFetchGen = gate.generation()
    coEvery { mediaProvider.persistReconciledCachedBook(any(), any()) } returns Unit
    coEvery { mediaProvider.fetchBookFromServer("podcast", any(), preserveLocalFileIds = true) } answers {
      gate.nextGeneration()
      OperationResult.Success(drifted)
    }

    syncedService.requestBackgroundRefresh()
    scheduler.advanceUntilIdle()

    // 1. Pre-HTTP generation (not post-HTTP bumped generation!) is passed to persistReconciledCachedBook
    coVerify(exactly = 1) { mediaProvider.persistReconciledCachedBook(drifted, preFetchGen) }
    // 2. Saves refreshed item with drifted file IDs to PlaybackPreferences and rebuilds queue with reconcileInBackground = false
    verify(exactly = 1) { playbackPrefs.savePlayingItem(match { it.files.map { f -> f.id } == listOf("new-ino") }) }
    val capturedCommand = runBlocking { withTimeoutOrNull(100L) { bus.commands.first() } }
    assertTrue(capturedCommand is PlaybackCommand.PreparePlayback)
    val prepare = capturedCommand as PlaybackCommand.PreparePlayback
    assertEquals(listOf("new-ino"), prepare.book.files.map { it.id })
    assertEquals(false, prepare.reconcileInBackground)
    assertEquals(100.0, prepare.book.progress?.currentTime)
    syncedService.cancelSynchronization()
  }

  private fun engageByUserSeek() {
    discontinuity(toIndex = 0, toMs = 10_000L)
    scheduler.advanceUntilIdle()
  }

  private fun discontinuity(
    toIndex: Int,
    toMs: Long,
  ) {
    val from = position(index = mediaItemIndex, positionMs = positionMs)
    mediaItemIndex = toIndex
    positionMs = toMs
    listener.captured.onPositionDiscontinuity(from, position(index = toIndex, positionMs = toMs), Player.DISCONTINUITY_REASON_SEEK)
  }

  private fun playerEvent() {
    listener.captured.onEvents(player, events)
    scheduler.runCurrent()
  }

  private fun position(
    index: Int,
    positionMs: Long,
  ) = Player.PositionInfo(null, index, null, null, index, positionMs, positionMs, -1, -1)
}
