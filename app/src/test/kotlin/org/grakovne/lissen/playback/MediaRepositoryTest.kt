package org.grakovne.lissen.playback

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.ChaptersTimerOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.PlaybackFixtures.bookmark
import org.grakovne.lissen.playback.PlaybackFixtures.chapter
import org.grakovne.lissen.playback.PlaybackFixtures.descending
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.PlaybackSteps
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.smart.AMBIENT_MEDIA_ID_PREFIX
import org.grakovne.lissen.playback.smart.AmbientTailController
import org.grakovne.lissen.playback.smart.SmartSleepTelemetryRecorder
import org.grakovne.lissen.playback.smart.SmartSleepTimerService
import org.grakovne.lissen.playback.smart.TravelContextProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaRepositoryTest {
  private class FakePlayer : PlayerConnection {
    val calls = mutableListOf<String>()
    lateinit var listener: PlayerConnection.Listener

    override var isConnected = true
    override var isPlaying = false
    override var currentMediaItemIndex = 0
    override var currentPositionMs = 0L
    override var currentMediaId: String? = null

    override fun connect(
      listener: PlayerConnection.Listener,
      onConnected: () -> Unit,
    ) {
      this.listener = listener
      onConnected()
    }

    override fun whenConnected(action: () -> Unit) = action()

    override fun play(speed: Float) {
      calls.add("play")
    }

    override fun pause() {
      calls.add("pause")
    }

    override fun seekTo(
      mediaItemIndex: Int,
      positionMs: Long,
    ) {
      calls.add("seekTo($mediaItemIndex, $positionMs)")

      if (mediaItemIndex == currentMediaItemIndex && positionMs == currentPositionMs) return
      currentMediaItemIndex = mediaItemIndex
      currentPositionMs = positionMs
      listener.onPositionDiscontinuity(byPlayback = false)
    }

    override fun setPlaybackSpeed(speed: Float) {
      calls.add("speed($speed)")
    }

    override fun clear() {
      calls.add("clear")
    }

    override fun release() {
      calls.add("release")
    }
  }

  private class InlineMainThread : MainThread {
    val scheduled = mutableListOf<Runnable>()

    override fun run(action: () -> Unit) = action()

    override fun postDelayed(
      runnable: Runnable,
      delayMs: Long,
    ) {
      scheduled.add(runnable)
    }

    override fun cancel(runnable: Runnable) {
      scheduled.remove(runnable)
    }

    val polling: Boolean get() = scheduled.isNotEmpty()
  }

  private val player = FakePlayer()
  private val mainThread = InlineMainThread()
  private val eventBus = PlaybackEventBus()
  private val preferences = mockk<PlaybackPreferences>(relaxed = true)
  private val autoSkipPreferences = mockk<AutoSkipPreferences>(relaxed = true)
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val steps = PlaybackSteps()
  private val isAmbientTailPlaying = MutableStateFlow(false)
  private val isExpiryPending = MutableStateFlow(false)
  private val ambientTailController =
    mockk<AmbientTailController>(relaxed = true) {
      every { isAmbientTailPlaying } returns this@MediaRepositoryTest.isAmbientTailPlaying
    }
  private val smartSleepTimerService =
    mockk<SmartSleepTimerService>(relaxed = true) {
      every { smartSleepPhase } returns MutableStateFlow(SmartSleepPhase.INACTIVE)
      every { isExpiryPending } returns this@MediaRepositoryTest.isExpiryPending
    }
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val defaultTimerOptionFlow = MutableSharedFlow<TimerOption?>(replay = 1, extraBufferCapacity = 1)

  private lateinit var activator: DefaultTimerActivator
  private lateinit var repository: MediaRepository

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())

    isAmbientTailPlaying.value = false
    isExpiryPending.value = false
    player.currentMediaId = null

    every { preferences.getPlaybackSpeed() } returns 1f
    every { preferences.getSeekTime() } returns SeekTime.Default
    every { preferences.getEffectiveTimerOption(any()) } returns null
    every { preferences.getDefaultTimerOption() } returns null
    every { preferences.getPerBookTimerOption(any()) } returns null
    every { preferences.getPlayingItem() } returns null
    every { preferences.defaultTimerOptionFlow } returns defaultTimerOptionFlow
    every { autoSkipPreferences.get(any()) } returns AutoSkipConfiguration.disabled
    every { mediaChannel.finishedFlow(any()) } returns flowOf(false)
    coEvery { mediaChannel.updateFinished(any()) } returns Unit
    coEvery { mediaChannel.setFinished(any(), any(), any()) } returns Unit

    activator = spyk(DefaultTimerActivator(preferences, travelContextProvider))
    repository = buildRepository()
  }

  private fun buildRepository(): MediaRepository {
    val smartSleepTelemetryRecorder = mockk<SmartSleepTelemetryRecorder>(relaxed = true)

    return MediaRepository(
      preferences,
      autoSkipPreferences,
      mediaChannel,
      eventBus,
      activator,
      player,
      mainThread,
      steps,
      smartSleepTimerService,
      smartSleepTelemetryRecorder,
      ambientTailController,
    ).apply { ioDispatcher = UnconfinedTestDispatcher() }
  }

  @AfterEach
  fun tearDown() {
    Dispatchers.resetMain()
  }

  private fun position(
    mediaItemIndex: Int,
    positionMs: Long,
  ) = Player.PositionInfo(null, mediaItemIndex, null, null, mediaItemIndex, positionMs, positionMs, -1, -1)

  private fun fourChapterBook(at: Double?) =
    podcast(
      progress = at?.let { progress(it) },
      chapters =
        listOf(
          chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L),
          chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L),
          chapter(id = "c2", index = 2, duration = 50.0, publishedAt = 3L),
          chapter(id = "c3", index = 3, duration = 60.0, publishedAt = 4L),
        ),
    )

  private fun playing(
    book: DetailedItem,
    playing: Boolean = false,
  ) {
    every { preferences.getPlayingItem() } returns book
    repository.registerPlayingBook(book)

    val progress = PlaybackGeometry.chapterProgress(book, book.progress?.currentTime ?: 0.0)
    player.currentMediaItemIndex = progress.index
    player.currentPositionMs = (progress.position * 1000).toLong()
    player.isPlaying = playing
    player.listener.onIsPlayingChanged(playing)
    player.calls.clear()
  }

  @Nested
  inner class ReorderPlayingItem {
    @Test
    fun `reorder keeps the listener on the same chapter and offset and rebuilds the queue`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        assertTrue(repository.reorderPlayingItem("podcast", descending()))

        val rebuilt = repository.playingBook.value!!
        assertEquals(listOf("c2", "c1", "c0"), rebuilt.chapters.map { it.id })
        assertEquals(listOf("file-c2", "file-c1", "file-c0"), rebuilt.files.map { it.id })
        assertEquals(55.0, rebuilt.progress?.currentTime)
        assertEquals(55.0, repository.totalPosition.value)
        assertEquals(1, repository.currentChapterIndex.value)
        assertEquals(5.0, repository.currentChapterPosition.value)
        assertEquals(listOf("pause"), player.calls)
        assertFalse(repository.isPlaybackReady.value)
        verify { preferences.savePlayingItem(rebuilt) }
        assertEquals(PlaybackCommand.PreparePlayback(rebuilt), eventBus.commands.first())
      }

    @Test
    fun `restored position never lands in the restart guard window`() =
      runTest {
        playing(podcast(progress = progress(28.0)))

        repository.reorderPlayingItem("podcast", descending())

        assertEquals(
          115.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )
        assertEquals(115.0, repository.totalPosition.value)
      }

    @Test
    fun `a second tap while the queue is rebuilding is ignored`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.reorderPlayingItem("podcast", descending())
        player.calls.clear()

        assertFalse(repository.reorderPlayingItem("podcast", null))

        assertTrue(player.calls.isEmpty())
        assertEquals(55.0, repository.totalPosition.value)
      }

    @Test
    fun `the default ordering over the canonical item does not touch playback`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)

        assertTrue(repository.reorderPlayingItem("podcast", null))

        assertTrue(player.calls.isEmpty())
        assertEquals(35.0, repository.totalPosition.value)
        assertTrue(repository.isPlaybackReady.value)
        assertTrue(repository.isPlaying.value)
      }

    @Test
    fun `reorder of another item than the one playing does nothing`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        assertFalse(repository.reorderPlayingItem("other", descending()))

        assertTrue(player.calls.isEmpty())
      }

    @Test
    fun `reorder does not depend on the item stored for the preferred library`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        every { preferences.getPlayingItem() } returns podcast(id = "preferred-library-item")

        assertTrue(repository.canReorderPlayingItem("podcast"))
        assertTrue(repository.reorderPlayingItem("podcast", descending()))
      }

    @Test
    fun `reorder resumes playback once the rebuilt queue is ready when it was playing`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        repository.reorderPlayingItem("podcast", descending())
        every { preferences.getPlayingItem() } returns repository.playingBook.value

        eventBus.emit(PlaybackEvent.PlaybackReady("podcast"))

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(listOf("pause", "play"), player.calls)

        assertEquals(55.0, repository.totalPosition.value)
      }

    @Test
    fun `reorder stays paused once the rebuilt queue is ready when it was paused`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.reorderPlayingItem("podcast", descending())
        every { preferences.getPlayingItem() } returns repository.playingBook.value

        eventBus.emit(PlaybackEvent.PlaybackReady("podcast"))

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(listOf("pause"), player.calls)
      }

    @Test
    fun `seeks are ignored while the queue is rebuilding`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.reorderPlayingItem("podcast", descending())
        player.calls.clear()

        repository.forward()

        assertTrue(player.calls.isEmpty())
        assertEquals(55.0, repository.totalPosition.value)
      }

    @Test
    fun `bookmarks move with the chapters they point at`() =
      runTest {
        coEvery { mediaChannel.updateAndProvideBookmarks("podcast") } returns listOf(bookmark(position = 28.0))
        coEvery { mediaChannel.provideBookmarks("podcast") } returns listOf(bookmark(position = 28.0))
        playing(podcast(progress = progress(35.0)))
        assertEquals(listOf(28.0), repository.bookmarks.first { it.isNotEmpty() }.map { it.totalPosition })

        repository.reorderPlayingItem("podcast", descending())

        assertEquals(listOf(118.0), repository.bookmarks.value.map { it.totalPosition })
        assertEquals(listOf(118.0), repository.bookmarks.first { it.isNotEmpty() }.map { it.totalPosition })
      }
  }

  @Nested
  inner class PlaybackReadiness {
    @Test
    fun `failed fetch reports that preparation did not start`() =
      runTest {
        coEvery { mediaChannel.fetchBook("missing", null) } returns OperationResult.Error(OperationError.NetworkError)

        assertFalse(repository.preparePlayback("missing"))
        assertTrue(repository.mediaPreparingError.value)
      }

    private fun openedPosition() =
      repository.playingBook.value
        ?.progress
        ?.currentTime

    @Test
    fun `a requested chapter opens the item at that chapter's start`() =
      runTest {
        coEvery { mediaChannel.fetchBook("podcast", null) } returns OperationResult.Success(podcast(progress = progress(100.0)))

        assertTrue(repository.preparePlayback("podcast", chapterId = "c1"))

        assertEquals(
          30.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )
      }

    @Test
    fun `an unknown chapter leaves the saved position alone`() =
      runTest {
        coEvery { mediaChannel.fetchBook("podcast", null) } returns OperationResult.Success(podcast(progress = progress(100.0)))

        assertTrue(repository.preparePlayback("podcast", chapterId = "gone"))

        assertEquals(
          100.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )
      }

    @Test
    fun `ready event applies to the book named by the service`() =
      runTest {
        playing(podcast())
        repository.clearPreparedItem()

        eventBus.emit(PlaybackEvent.PlaybackReady("another-book"))
        assertFalse(repository.isPlaybackReady.value)

        eventBus.emit(PlaybackEvent.PlaybackReady("podcast"))
        assertTrue(repository.isPlaybackReady.value)
      }

    @Test
    fun `a book whose queue is still being built waits for the service`() =
      runTest {
        playing(podcast())
        repository.clearPreparedItem()
        repository.prepareAndPlay(podcast(id = "next"))

        repository.prepareAndPlay(repository.playingBook.value!!)

        assertFalse(repository.isPlaybackReady.value)
        assertTrue(player.calls.isEmpty())

        eventBus.emit(PlaybackEvent.PlaybackReady("next"))

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(listOf("play"), player.calls)
      }

    @Test
    fun `a book whose queue is already built is ready at once`() =
      runTest {
        playing(podcast())
        repository.clearPreparedItem()

        repository.prepareAndPlay(repository.playingBook.value!!)

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(listOf("play"), player.calls)

        eventBus.emit(PlaybackEvent.PlaybackReady("podcast"))

        assertEquals(listOf("play"), player.calls)
      }
  }

  @Nested
  inner class PlayerErrors {
    @Test
    fun `a player error flags the preparation and stops everything in flight`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        repository.clearPreparedItem()
        repository.prepareAndPlay(podcast(id = "next"))
        assertTrue(player.calls.isEmpty())

        player.listener.onError(mockk<PlaybackException>(relaxed = true))

        assertTrue(repository.mediaPreparingError.value)
        assertFalse(repository.isPlaying.value)
        assertFalse(mainThread.polling)

        every { preferences.getPlayingItem() } returns repository.playingBook.value
        eventBus.emit(PlaybackEvent.PlaybackReady("next"))
        assertFalse(player.calls.contains("play"))
      }

    @Test
    fun `clearing the prepared item drops the deferred autoplay and the error`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.clearPreparedItem()
        repository.prepareAndPlay(podcast(id = "next"))
        player.listener.onError(mockk<PlaybackException>(relaxed = true))

        repository.clearPreparedItem()

        assertFalse(repository.mediaPreparingError.value)
        assertFalse(repository.isPlaybackReady.value)
      }
  }

  @Nested
  inner class PlayingBookCleanup {
    @Test
    fun `clearing the playing book clears preparation and timer state`() =
      runTest {
        val book = podcast(progress = progress(35.0))
        val next = podcast(id = "next")
        playing(book, playing = true)
        repository.clearPreparedItem()
        repository.prepareAndPlay(next)
        assertEquals(PlaybackCommand.PreparePlayback(next), eventBus.commands.first())
        player.listener.onError(mockk<PlaybackException>(relaxed = true))

        val timer = DurationTimerOption(5)
        repository.updateTimer(timer)
        assertEquals(PlaybackCommand.SetTimer(300.0, timer), eventBus.commands.first())

        repository.clearPlayingBook()

        assertEquals(null, repository.playingBook.value)
        assertEquals(null, repository.timerOption.value)
        assertFalse(repository.mediaPreparingError.value)
        assertFalse(repository.isPlaybackReady.value)
        assertFalse(repository.isPlaying.value)
        assertEquals(listOf("clear"), player.calls)
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())
        verify { preferences.clearPlayingItem(next.id) }
      }
  }

  @Nested
  inner class ProgressPolling {
    @Test
    fun `progress is polled only while playing`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        assertFalse(mainThread.polling)

        player.listener.onIsPlayingChanged(true)
        assertTrue(mainThread.polling)

        player.listener.onIsPlayingChanged(false)
        assertFalse(mainThread.polling)
      }

    @Test
    fun `repeated play events keep a single poll`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repeat(3) { player.listener.onIsPlayingChanged(true) }

        assertEquals(1, mainThread.scheduled.size)
      }

    @Test
    fun `a poll reads the position back from the player`() =
      runTest {
        playing(podcast(progress = progress(0.0)))
        player.currentMediaItemIndex = 2
        player.currentPositionMs = 5_000L

        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(75.0, repository.totalPosition.value)
        assertEquals(2, repository.currentChapterIndex.value)
        assertEquals(5.0, repository.currentChapterPosition.value)
        assertEquals(50.0, repository.currentChapterDuration.value)
      }

    @Test
    fun `an ended item is rewound and paused`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)

        player.listener.onEnded()

        assertEquals(listOf("seekTo(0, 0)", "pause"), player.calls)
      }
  }

  @Nested
  inner class Seeking {
    @Test
    fun `forward seeks by the preferred step inside the chapter`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.forward()

        assertEquals(listOf("seekTo(1, 35000)"), player.calls)
      }

    @Test
    fun `a chapter is entered at its start`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.setChapter(2)

        assertEquals(listOf("seekTo(2, 0)"), player.calls)
      }

    @Test
    fun `a chapter that does not exist is not entered`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.setChapter(7)

        assertTrue(player.calls.isEmpty())
      }

    @Test
    fun `an episode timer follows the seek`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(1))
        assertEquals(PlaybackCommand.SetTimer(35.0, ChaptersTimerOption(1)), eventBus.commands.first())

        repository.setTotalPosition(60.0)

        assertEquals(PlaybackCommand.SetTimer(10.0, ChaptersTimerOption(1)), eventBus.commands.first())
      }

    @Test
    fun `an episode timer ends where the auto-skipped outro begins`() =
      runTest {
        every { autoSkipPreferences.get("podcast") } returns AutoSkipConfiguration(introSeconds = 0, outroSeconds = 10)
        playing(podcast(progress = progress(35.0)))

        repository.updateTimer(ChaptersTimerOption(1))

        assertEquals(PlaybackCommand.SetTimer(25.0, ChaptersTimerOption(1)), eventBus.commands.first())
      }

    @Test
    fun `the forward step marks its seek as the player's own, a scrub does not`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.forward()
        assertTrue(steps.take(position(1, 35_000L)))

        repository.setChapterPosition(20.0)
        assertFalse(steps.take(position(1, 20_000L)))

        repository.rewind()
        assertFalse(steps.take(position(0, 0L)))
      }

    @Test
    fun `a seek discontinuity re-arms an episode timer from the new position`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(1))
        assertEquals(PlaybackCommand.SetTimer(35.0, ChaptersTimerOption(1)), eventBus.commands.first())

        player.currentMediaItemIndex = 2
        player.currentPositionMs = 5_000L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(PlaybackCommand.SetTimer(45.0, ChaptersTimerOption(1)), eventBus.commands.first())
      }

    @Test
    fun `playback running on into the next chapter leaves the episode timer to expire there`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(1))
        assertEquals(PlaybackCommand.SetTimer(35.0, ChaptersTimerOption(1)), eventBus.commands.first())

        player.currentMediaItemIndex = 2
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = true)

        assertEquals(2, repository.currentChapterIndex.value)
        val minutes = DurationTimerOption(5)
        repository.updateTimer(minutes)
        assertEquals(PlaybackCommand.SetTimer(300.0, minutes), eventBus.commands.first(), "no count over all of c2 was sent")
      }

    @Test
    fun `a refresh without an episode timer sends nothing`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        val minutes = DurationTimerOption(5)
        repository.refreshTimer()
        repository.updateTimer(minutes)

        assertEquals(PlaybackCommand.SetTimer(300.0, minutes), eventBus.commands.first())
      }

    @Test
    fun `changing the outro re-arms an episode timer`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(1))
        assertEquals(PlaybackCommand.SetTimer(35.0, ChaptersTimerOption(1)), eventBus.commands.first())

        every { autoSkipPreferences.get("podcast") } returns AutoSkipConfiguration(introSeconds = 0, outroSeconds = 15)
        repository.refreshTimer()

        assertEquals(PlaybackCommand.SetTimer(20.0, ChaptersTimerOption(1)), eventBus.commands.first())
      }

    @Test
    fun `a two-chapter timer waits through the rest of the current chapter and the next one`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.updateTimer(ChaptersTimerOption(2))

        assertEquals(PlaybackCommand.SetTimer(85.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `a chapter count past the chapters left waits until the end of the book`() =
      runTest {
        playing(podcast(progress = progress(35.0)))

        repository.updateTimer(ChaptersTimerOption(5))

        assertEquals(PlaybackCommand.SetTimer(85.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `a two-chapter timer follows the seek`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(2))
        assertEquals(PlaybackCommand.SetTimer(85.0, ChaptersTimerOption(2)), eventBus.commands.first())

        repository.setTotalPosition(60.0)

        assertEquals(PlaybackCommand.SetTimer(60.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `a three-chapter timer keeps its target when the speed changes`() =
      runTest {
        playing(fourChapterBook(at = 35.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(145.0, ChaptersTimerOption(3)), eventBus.commands.first())

        every { preferences.getPlaybackSpeed() } returns 2f
        repository.setPlaybackSpeed(2f)

        assertEquals(PlaybackCommand.SetTimer(72.5, ChaptersTimerOption(3)), eventBus.commands.first())
      }

    @Test
    fun `a chapter timer re-armed from a later chapter waits only for the chapters left to its target`() =
      runTest {
        playing(fourChapterBook(at = 35.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(145.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // playback crosses into chapter c2 (index 2), 5 s in
        player.currentMediaItemIndex = 2
        player.currentPositionMs = 5_000L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        // 45 s left of c2 plus all of c3, one boundary to go
        assertEquals(PlaybackCommand.SetTimer(105.0, ChaptersTimerOption(2)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value, "the visible option shrinks to the chapters left")
      }

    @Test
    fun `picking the last chapter clamps a chapter timer to one`() =
      runTest {
        playing(fourChapterBook(at = 35.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(145.0, ChaptersTimerOption(3)), eventBus.commands.first())

        repository.setChapter(3)

        assertEquals(PlaybackCommand.SetTimer(60.0, ChaptersTimerOption(1)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
      }

    @Test
    fun `reordering the book counts a chapter timer again from the current position`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(ChaptersTimerOption(2))
        assertEquals(PlaybackCommand.SetTimer(85.0, ChaptersTimerOption(2)), eventBus.commands.first())

        assertTrue(repository.reorderPlayingItem("podcast", descending()))

        // the rebuilt queue is prepared first, then the timer is counted from the new position
        assertEquals(PlaybackCommand.PreparePlayback(repository.playingBook.value!!), eventBus.commands.first())
        assertEquals(PlaybackCommand.SetTimer(65.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `a chapter that plays through shrinks the visible option without re-arming`() =
      runTest {
        playing(fourChapterBook(at = 35.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(145.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // playback crosses into chapter c2 on its own
        player.currentMediaItemIndex = 2
        player.currentPositionMs = 5_000L
        player.listener.onPositionDiscontinuity(byPlayback = true)

        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
        assertEquals(null, withTimeoutOrNull(100L) { eventBus.commands.first() }, "the countdown is not restarted")
      }

    @Test
    fun `arming a count past the chapters left clamps it to the chapters left`() =
      runTest {
        playing(podcast(progress = progress(90.0)))

        repository.updateTimer(ChaptersTimerOption(3))

        assertEquals(PlaybackCommand.SetTimer(30.0, ChaptersTimerOption(1)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
      }

    @Test
    fun `picking a chapter retargets a chapter timer from the picked chapter`() =
      runTest {
        playing(fourChapterBook(at = 35.0))
        repository.updateTimer(ChaptersTimerOption(2))
        assertEquals(PlaybackCommand.SetTimer(85.0, ChaptersTimerOption(2)), eventBus.commands.first())

        repository.setChapter(0)

        // two chapters from the start of c0, not the old target c2
        assertEquals(PlaybackCommand.SetTimer(70.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `changing the outro re-arms a two-chapter timer`() =
      runTest {
        every { autoSkipPreferences.get("podcast") } returns AutoSkipConfiguration(introSeconds = 0, outroSeconds = 10)
        playing(podcast(progress = progress(35.0)))

        repository.updateTimer(ChaptersTimerOption(2))

        assertEquals(PlaybackCommand.SetTimer(65.0, ChaptersTimerOption(2)), eventBus.commands.first())
      }

    @Test
    fun `timer expiry clears pending chapter retarget state`() =
      runTest {
        playing(fourChapterBook(at = 0.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // seeking to the already-current position leaves retargetChaptersTimer armed until a discontinuity
        repository.setChapter(0)
        eventBus.emit(PlaybackEvent.TimerExpired)

        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        // must shrink toward the original target c2 (c1 + c2 = 90s), not retarget for 3 more chapters (150s)
        assertEquals(PlaybackCommand.SetTimer(90.0, ChaptersTimerOption(2)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
      }

    @Test
    fun `switching books clears pending chapter retarget state`() =
      runTest {
        playing(fourChapterBook(at = 0.0).copy(id = "book-1"))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        repository.setChapter(0)
        repository.registerPlayingBook(fourChapterBook(at = 0.0).copy(id = "book-2"))
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())

        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(PlaybackCommand.SetTimer(90.0, ChaptersTimerOption(2)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
      }

    @Test
    fun `applying a new timer clears pending chapter retarget state`() =
      runTest {
        playing(fourChapterBook(at = 0.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        repository.setChapter(0)
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(PlaybackCommand.SetTimer(90.0, ChaptersTimerOption(2)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
      }

    @Test
    fun `natural chapter transition does not consume pending chapter retarget state`() =
      runTest {
        playing(fourChapterBook(at = 0.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // same-position chapter pick queues retargetChaptersTimer; an auto-transition arriving first must not consume it
        repository.setChapter(0)
        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = true)
        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(PlaybackCommand.SetTimer(150.0, ChaptersTimerOption(3)), eventBus.commands.first())
        assertEquals(ChaptersTimerOption(3), repository.timerOption.value)
      }

    @Test
    fun `registering same book with unchanged chapter order keeps chapter timer target`() =
      runTest {
        playing(fourChapterBook(at = 0.0))
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // advance to c1 and re-register same book with changed metadata only
        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        val updated = fourChapterBook(at = 30.0).copy(title = "Updated title")
        repository.registerPlayingBook(updated)

        assertEquals(null, withTimeoutOrNull(100L) { eventBus.commands.first() })
        assertEquals(ChaptersTimerOption(3), repository.timerOption.value)
      }
  }

  @Nested
  inner class AmbientSeekGuard {
    @Test
    fun `a seek during the ambient tail is ignored`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        isAmbientTailPlaying.value = true

        repository.setTotalPosition(10.0)

        assertTrue(player.calls.isEmpty())
      }
  }

  @Nested
  inner class TimerResolution {
    @Test
    fun `playback start resolves the timer for the playing book`() =
      runTest {
        playing(podcast(id = "book-42", progress = progress(10.0)), playing = true)

        verify { preferences.getEffectiveTimerOption("book-42") }
      }

    @Test
    fun `registering a different book clears the previous timer and re-arms activation`() =
      runTest {
        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        repository.updateTimer(DurationTimerOption(5))
        eventBus.commands.first() // drain the SetTimer

        repository.registerPlayingBook(podcast(id = "book-2", progress = progress(10.0)))

        assertNull(repository.timerOption.value)
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())

        player.listener.onIsPlayingChanged(true)
        verify { preferences.getEffectiveTimerOption("book-2") }
      }
  }

  @Nested
  inner class DefaultTimerReconciliation {
    @Test
    fun `ready re-checks arming without a new isPlaying event`() =
      runTest {
        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        assertNull(repository.timerOption.value)

        every { preferences.getEffectiveTimerOption(any()) } returns DurationTimerOption(5)
        eventBus.emit(PlaybackEvent.PlaybackReady("book-1"))

        assertEquals(5, (repository.timerOption.value as DurationTimerOption).duration)
      }

    @Test
    fun `a failed apply does not publish a timer option`() =
      runTest {
        repository.updateTimer(ChaptersTimerOption(1))

        assertNull(repository.timerOption.value)
      }

    @Test
    fun `a failed manual option is retried when playback starts`() =
      runTest {
        repository.updateTimer(ChaptersTimerOption(1))
        assertNull(repository.timerOption.value)

        playing(podcast(progress = progress(10.0)), playing = true)

        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
      }

    @Test
    fun `a seek adjustment does not count as a manual timer decision`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        repository.updateTimer(ChaptersTimerOption(1))

        repository.setTotalPosition(50.0)

        // exactly one: the explicit update above. The seek-driven re-arm must not call it.
        verify(exactly = 1) { activator.onTimerManuallySet(any()) }
      }

    @Test
    fun `registering a book in an already playing session arms the timer`() =
      runTest {
        every { preferences.getEffectiveTimerOption(null) } returns DurationTimerOption(5)
        every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(7)
        player.isPlaying = true
        val alreadyPlaying = buildRepository()

        alreadyPlaying.registerPlayingBook(podcast(id = "book-1", progress = progress(10.0)))

        assertEquals(7, (alreadyPlaying.timerOption.value as DurationTimerOption).duration)
      }

    @Test
    fun `a changed default timer arms while playing`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = true)
        assertNull(repository.timerOption.value)

        every { preferences.getEffectiveTimerOption(any()) } returns DurationTimerOption(5)
        defaultTimerOptionFlow.tryEmit(DurationTimerOption(5))

        assertEquals(5, (repository.timerOption.value as DurationTimerOption).duration)
      }

    @Test
    fun `a changed default timer does not restart a running timer`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = true)
        repository.updateTimer(DurationTimerOption(5))

        every { preferences.getEffectiveTimerOption(any()) } returns DurationTimerOption(10)
        defaultTimerOptionFlow.tryEmit(DurationTimerOption(10))

        assertEquals(5, (repository.timerOption.value as DurationTimerOption).duration)
      }

    @Test
    fun `an expiry followed by a resume re-arms the default`() =
      runTest {
        every { preferences.getEffectiveTimerOption(any()) } returns DurationTimerOption(5)
        playing(podcast(progress = progress(10.0)), playing = true)
        assertEquals(5, (repository.timerOption.value as DurationTimerOption).duration)

        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)

        player.listener.onIsPlayingChanged(true)

        assertEquals(5, (repository.timerOption.value as DurationTimerOption).duration)
      }

    @Test
    fun `a zero remaining episode timer expires instead of leaving a phantom`() =
      runTest {
        // inconsistent bounds: duration smaller than the span, so the remaining time is zero
        val inconsistent =
          podcast(progress = progress(50.0)).let { book ->
            book.copy(chapters = book.chapters.map { it.copy(duration = 1.0) })
          }
        playing(inconsistent, playing = true)

        repository.updateTimer(ChaptersTimerOption(1))

        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
        assertEquals(PlaybackCommand.SetTimer(0.0, ChaptersTimerOption(1)), eventBus.commands.first())
      }

    @Test
    fun `a deferred manual option is scoped to its book`() =
      runTest {
        playing(podcast(id = "book-1", chapters = emptyList()), playing = true)
        repository.updateTimer(ChaptersTimerOption(1))
        assertNull(repository.timerOption.value)

        playing(podcast(id = "book-2", progress = progress(10.0)), playing = true)

        assertNull(repository.timerOption.value)
      }
  }

  @Nested
  inner class TimerPersistence {
    @Test
    fun `updateTimer persists the option for the playing book`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = true)
        val option = DurationTimerOption(5)

        repository.updateTimer(option)

        verify { preferences.savePerBookTimerOption("podcast", option) }
      }

    @Test
    fun `no book playing persists nothing`() =
      runTest {
        repository.updateTimer(DurationTimerOption(5))

        verify(exactly = 0) { preferences.savePerBookTimerOption(any(), any()) }
      }

    @Test
    fun `cancelling removes the book entry`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = true)

        repository.updateTimer(null)

        verify { preferences.savePerBookTimerOption("podcast", null) }
      }

    @Test
    fun `a seek does not rewrite the book entry`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        repository.updateTimer(ChaptersTimerOption(1))

        repository.setTotalPosition(50.0)

        verify(exactly = 1) { preferences.savePerBookTimerOption("podcast", any()) }
      }
  }

  @Nested
  inner class SmartCountdownRetention {
    @Test
    fun `keeps the last projection while handheld and clears for ended phases`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = true)
        repository.updateTimer(SmartTimerOption)

        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(900L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.2f),
        )
        assertEquals(900L, repository.timerRemaining.value)

        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(null, SmartSleepPhase.HANDHELD_ACTIVE, SmartSleepSurface.UNKNOWN, 0f),
        )
        assertEquals(900L, repository.timerRemaining.value)

        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(600L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.4f),
        )
        assertEquals(600L, repository.timerRemaining.value)

        listOf(SmartSleepPhase.DRIVING_SUPPRESSED, SmartSleepPhase.AMBIENT_TAIL, SmartSleepPhase.INACTIVE).forEach { phase ->
          eventBus.updateSmartSleepProjection(SmartSleepProjectionState(null, phase, SmartSleepSurface.UNKNOWN, 0f))
          assertNull(repository.timerRemaining.value, "phase $phase must clear the countdown")
          eventBus.updateSmartSleepProjection(
            SmartSleepProjectionState(900L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.2f),
          )
        }
      }

    @Test
    fun `clears the countdown when the playing book changes`() =
      runTest {
        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        repository.updateTimer(SmartTimerOption)
        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(900L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.2f),
        )

        playing(podcast(id = "book-2", progress = progress(10.0)), playing = true)

        assertNull(repository.timerRemaining.value)
      }
  }

  @Nested
  inner class SmartSleepPausedPreviewAndRearm {
    @Test
    fun `paused open immediately arms SmartTimerOption while keeping duration and episode timers play-gated`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-smart") } returns SmartTimerOption

        playing(podcast(id = "book-smart", progress = progress(10.0)), playing = false)

        assertFalse(repository.isPlaying.value)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())

        repository.release()
        repository = buildRepository()
        clearMocks(activator, travelContextProvider, answers = false)
        every { preferences.getEffectiveTimerOption("book-dur") } returns DurationTimerOption(15)

        playing(podcast(id = "book-dur", progress = progress(10.0)), playing = false)
        assertNull(repository.timerOption.value)
        verify(exactly = 0) { activator.onPlaybackStarted("book-dur", any()) }
        verify(exactly = 0) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }

        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        assertEquals(15, (repository.timerOption.value as DurationTimerOption).duration)
        eventBus.commands.first()

        repository.release()
        player.isPlaying = false
        repository = buildRepository()
        clearMocks(activator, travelContextProvider, answers = false)
        every { preferences.getEffectiveTimerOption("book-ep") } returns ChaptersTimerOption(1)

        playing(podcast(id = "book-ep", progress = progress(10.0)), playing = false)
        assertNull(repository.timerOption.value)
        verify(exactly = 0) { activator.onPlaybackStarted("book-ep", any()) }
        verify(exactly = 0) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }

        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
      }

    @Test
    fun `non-smart deferredTimer stays deferred while paused instead of falling through to default SmartTimerOption`() =
      runTest {
        every { preferences.getEffectiveTimerOption(any()) } returns SmartTimerOption

        repository.updateTimer(ChaptersTimerOption(1))
        assertNull(repository.timerOption.value)

        playing(podcast(id = "book-deferred", progress = progress(10.0)), playing = false)
        assertNull(repository.timerOption.value)

        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        assertEquals(ChaptersTimerOption(1), repository.timerOption.value)
      }

    @Test
    fun `unseen book B inherits default sleep timer rather than book A per-book override`() =
      runTest {
        val perBook = mutableMapOf<String, TimerOption>()
        every { preferences.savePerBookTimerOption(any(), any()) } answers {
          val id = firstArg<String>()
          val opt = secondArg<TimerOption?>()
          if (opt == null) perBook.remove(id) else perBook[id] = opt
        }
        every { preferences.getPerBookTimerOption(any()) } answers { perBook[firstArg()] }
        every { preferences.getDefaultTimerOption() } returns SmartTimerOption
        every { preferences.getEffectiveTimerOption(any()) } answers {
          val id = firstArg<String?>()
          id?.let(perBook::get) ?: SmartTimerOption
        }

        playing(podcast(id = "book-a", progress = progress(10.0)), playing = true)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
        repository.updateTimer(DurationTimerOption(10))
        assertTrue(eventBus.commands.first() is PlaybackCommand.SetTimer)
        assertEquals(PlaybackCommand.StopSmartTimer, eventBus.commands.first())
        assertEquals(10, (repository.timerOption.value as DurationTimerOption).duration)
        verify(exactly = 0) { preferences.saveDefaultTimerOption(any()) }

        playing(podcast(id = "book-b", progress = progress(5.0)), playing = false)

        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
      }

    @Test
    fun `explicit cancel stays off across pause and play until paused onBookOpened resets and rearms`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        eventBus.commands.first()

        repository.updateTimer(null)
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())
        assertEquals(PlaybackCommand.StopSmartTimer, eventBus.commands.first())

        // Pause + Play keeps cancelled state OFF
        player.isPlaying = false
        player.listener.onIsPlayingChanged(false)
        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())

        // onBookOpened while actively playing does NOT reset explicit cancel
        repository.onBookOpened("book-1")
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())

        // onBookOpened while paused during ambient tail does NOT reset explicit cancel
        player.isPlaying = false
        player.listener.onIsPlayingChanged(false)
        isAmbientTailPlaying.value = true
        repository.onBookOpened("book-1")
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())

        // Exit ambient tail (still cancelled) and verify mismatched bookId does NOT reset
        isAmbientTailPlaying.value = false
        assertNull(repository.timerOption.value)
        repository.onBookOpened("other-book")
        assertFalse(activator.isEligible())

        // Re-opening paused book resets eligibility and immediately re-arms Smart Sleep
        repository.onBookOpened("book-1")
        assertTrue(activator.isEligible())
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
      }

    @Test
    fun `registerPlayingBook while paused resets cancelled eligibility and rearms Smart Sleep for same and updated instances`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        val book = podcast(id = "book-1", progress = progress(10.0))

        playing(book, playing = false)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        eventBus.commands.first()

        // Explicit cancel -> registerPlayingBook with identical book (sameBook == true) while paused
        repository.updateTimer(null)
        eventBus.commands.first()
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())

        repository.registerPlayingBook(book)
        assertTrue(activator.isEligible())
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())

        // Explicit cancel -> registerPlayingBook with different representation (sameBook == false && same id) while paused
        repository.updateTimer(null)
        eventBus.commands.first()
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())

        repository.registerPlayingBook(book.copy(localProvided = !book.localProvided, progress = progress(50.0)))
        assertTrue(activator.isEligible())
        assertEquals(50.0, repository.totalPosition.value)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
      }

    @Test
    fun `smart TimerExpired waits for isExpiryPending and ambient tail exit before rearming`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        eventBus.commands.first()

        // Expiry begins with pending async work -> must wait while isExpiryPending == true
        isExpiryPending.value = true
        player.isPlaying = false
        player.listener.onIsPlayingChanged(false)
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)

        // Ambient tail starts before expiry pending clears -> must remain unarmed during ambient tail
        isAmbientTailPlaying.value = true
        isExpiryPending.value = false
        assertNull(repository.timerOption.value)

        // Ambient tail exits -> immediately re-arms Smart Sleep while paused
        isAmbientTailPlaying.value = false
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())

        // Tail-OFF expiry: isExpiryPending true -> false without ambient tail re-arms immediately on clear
        isExpiryPending.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)

        isExpiryPending.value = false
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
      }

    @Test
    fun `Binder IPC lag defers rearm and playing sync until onMediaItemTransition swaps off ambient mediaId`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        eventBus.commands.first()

        player.currentMediaId = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
        isAmbientTailPlaying.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)
        assertFalse(repository.isPlaying.value)

        // Service stops tail and resumes book in-process, but MediaController still reports ambient mediaId
        player.isPlaying = true
        isAmbientTailPlaying.value = false
        assertNull(repository.timerOption.value)
        assertFalse(repository.isPlaying.value)

        // MediaController IPC catches up and fires onMediaItemTransition with book chapter mediaId
        player.currentMediaId = "chapter:book-1:0"
        player.listener.onMediaItemTransition()

        assertTrue(repository.isPlaying.value)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())
      }

    @Test
    fun `updateTimer null during ambient tail stops tail without rearming flicker`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        val observedOptions = mutableListOf<TimerOption?>()
        every { ambientTailController.stopAndRestorePausedBook(any()) } answers {
          activator.onTimerExpired()
          isAmbientTailPlaying.value = false
          observedOptions += repository.timerOption.value
        }

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        eventBus.commands.first()

        isAmbientTailPlaying.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)

        repository.updateTimer(null)

        verify(exactly = 1) { ambientTailController.stopAndRestorePausedBook(true) }
        assertFalse(isAmbientTailPlaying.value)
        assertFalse(activator.isEligible())
        assertNull(repository.timerOption.value)
        assertEquals(listOf<TimerOption?>(null), observedOptions)
      }

    @Test
    fun `prepareAndPlay during ambient tail stops tail only when ready and clearPlayingBook cancels pending expiry and tail`() =
      runTest {
        every { ambientTailController.stopAndRestorePausedBook(any()) } answers {
          isAmbientTailPlaying.value = false
        }
        val book = podcast(id = "book-1", progress = progress(10.0))
        playing(book, playing = false)
        isAmbientTailPlaying.value = true

        // Resuming already-ready book stops ambient tail first before playing
        assertTrue(repository.isPlaybackReady.value)
        repository.prepareAndPlay(book)

        verify(exactly = 1) { ambientTailController.stopAndRestorePausedBook(true) }
        assertEquals(listOf("play"), player.calls)

        // Switching to an unprepared new book during ambient tail must NOT restore old book queue
        player.calls.clear()
        isAmbientTailPlaying.value = true
        val book2 = podcast(id = "book-2", progress = progress(5.0))
        coEvery { mediaChannel.fetchBook("book-2", null) } returns OperationResult.Success(book2)
        repository.clearPreparedItem()
        assertTrue(repository.preparePlayback("book-2"))
        assertEquals(PlaybackCommand.PreparePlayback(book2), eventBus.commands.first())
        assertFalse(repository.isPlaybackReady.value)

        repository.prepareAndPlay(book2)

        verify(exactly = 1) { ambientTailController.stopAndRestorePausedBook(any()) }
        assertTrue(player.calls.isEmpty())

        repository.clearPlayingBook()

        verify(exactly = 1) { smartSleepTimerService.cancelPendingExpiry() }
        verify(exactly = 1) { ambientTailController.cancelWithoutRestore() }
      }

    @Test
    fun `ambient tail exit and onMediaItemTransition reconcile default timer only once when playing`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns true

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = false)
        clearMocks(travelContextProvider, answers = false)

        // Case 1: isAmbientTailPlaying transitions true -> false while playing (no IPC lag)
        isAmbientTailPlaying.value = true
        player.isPlaying = true
        player.currentMediaId = "chapter:book-1:0"
        isAmbientTailPlaying.value = false

        verify(exactly = 1) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }
        clearMocks(travelContextProvider, answers = false)

        // Case 2: Binder IPC lag — onMediaItemTransition exits ambient tail while playing
        player.currentMediaId = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
        isAmbientTailPlaying.value = true
        isAmbientTailPlaying.value = false
        verify(exactly = 0) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }

        player.currentMediaId = "chapter:book-1:0"
        player.listener.onMediaItemTransition()

        verify(exactly = 1) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }
      }

    @Test
    fun `updateTimer null during ambient tail with Binder IPC lag preserves suppression until transition and confines MainThread`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        every { ambientTailController.stopAndRestorePausedBook(any()) } answers {
          activator.onTimerExpired()
          isAmbientTailPlaying.value = false
        }

        val queuedActions = ArrayDeque<() -> Unit>()
        var queueing = false
        val queueableMainThread =
          object : MainThread {
            override fun run(action: () -> Unit) {
              if (queueing) queuedActions.addLast(action) else action()
            }

            override fun postDelayed(
              runnable: Runnable,
              delayMs: Long,
            ) = Unit

            override fun cancel(runnable: Runnable) = Unit
          }

        repository.release()
        repository =
          MediaRepository(
            preferences,
            autoSkipPreferences,
            mediaChannel,
            eventBus,
            activator,
            player,
            queueableMainThread,
            steps,
            smartSleepTimerService,
            mockk(relaxed = true),
            ambientTailController,
          ).apply { ioDispatcher = UnconfinedTestDispatcher() }

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        eventBus.commands.first()

        // Enter ambient tail with ambient mediaId on MediaController
        player.currentMediaId = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
        isAmbientTailPlaying.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)
        assertFalse(repository.isPlaying.value)

        // Queue mainThread.run to simulate off-Main call + Binder IPC lag (currentMediaId stays ambient)
        queueing = true
        repository.updateTimer(null)
        while (queuedActions.isNotEmpty()) {
          queuedActions.removeFirst().invoke()
        }
        queueing = false

        assertFalse(activator.isEligible(), "onTimerManuallySet(null) must run after stopAndRestorePausedBook's onTimerExpired()")
        assertNull(repository.timerOption.value)

        // MediaController coalesces Play + restored book timeline into onMediaItemTransition
        player.isPlaying = true
        player.currentMediaId = "chapter:book-1:0"
        player.listener.onMediaItemTransition()

        assertTrue(
          repository.isPlaying.value,
          "suppressedByAmbientTail must remain set across IPC lag so onMediaItemTransition syncs playing state",
        )
        assertNull(repository.timerOption.value)

        // clearPlayingBook must confine player.clear() to mainThread.run
        player.calls.clear()
        queueing = true
        repository.clearPlayingBook()
        assertTrue(player.calls.isEmpty(), "player.clear() must wait for mainThread.run")
        while (queuedActions.isNotEmpty()) {
          queuedActions.removeFirst().invoke()
        }
        assertEquals(listOf("clear"), player.calls)
      }

    @Test
    fun `prepareAndPlay sameBook with isPlaybackReady false during ambient tail stops tail before play without polling tail`() =
      runTest {
        val book = podcast(id = "book-1", progress = progress(10.0))
        playing(book, playing = false)

        player.isPlaying = true
        player.currentMediaId = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
        isAmbientTailPlaying.value = true
        every { ambientTailController.stopAndRestorePausedBook(true) } answers {
          player.calls.add("stopAndRestorePausedBook")
          isAmbientTailPlaying.value = false
        }

        repository.clearPreparedItem()
        assertFalse(repository.isPlaybackReady.value)
        player.calls.clear()

        repository.prepareAndPlay(book)

        assertTrue(repository.isPlaybackReady.value)
        assertFalse(mainThread.polling, "progressPoller must not start while ambient tail owns the player")
        assertEquals(listOf("stopAndRestorePausedBook", "play"), player.calls)
      }

    @Test
    fun `prepareAndPlay otherBook while already ready clears previous prepared item and prepares new book instead of playing old book`() =
      runTest {
        val book1 = podcast(id = "book-1", progress = progress(10.0))
        val book2 = podcast(id = "book-2", progress = progress(25.0))
        val timer = DurationTimerOption(15)
        playing(book1, playing = false)
        repository.updateTimer(timer)
        assertEquals(PlaybackCommand.SetTimer(900.0, timer), eventBus.commands.first())
        assertTrue(repository.isPlaybackReady.value)
        player.calls.clear()

        repository.prepareAndPlay(book2)

        assertEquals(book2, repository.playingBook.value)
        assertNull(repository.timerOption.value, "switching books via prepareAndPlay must clear old book active timer")
        assertFalse(repository.isPlaybackReady.value, "readiness must reset until book-2 queue finishes building")
        assertTrue(player.calls.isEmpty(), "must not call play() on old book-1 queue before book-2 is prepared")
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())
        assertEquals(PlaybackCommand.PreparePlayback(book2), eventBus.commands.first())

        eventBus.emit(PlaybackEvent.PlaybackReady("book-2"))

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(listOf("play"), player.calls)
      }

    @Test
    fun `off-Main updateTimer and onBookOpened defer all mutations atomically until mainThread flushes`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        every { ambientTailController.stopAndRestorePausedBook(true) } answers {
          eventBus.updateSmartSleepProjection(
            SmartSleepProjectionState(null, SmartSleepPhase.INACTIVE, SmartSleepSurface.UNKNOWN, 0f),
          )
          activator.onTimerExpired()
          isAmbientTailPlaying.value = false
        }

        val queuedActions = ArrayDeque<() -> Unit>()
        var deferring = false
        var flushing = false
        val recordingMainThread =
          object : MainThread {
            override fun run(action: () -> Unit) {
              if (deferring && !flushing) {
                queuedActions.addLast(action)
              } else {
                action()
              }
            }

            override fun postDelayed(
              runnable: Runnable,
              delayMs: Long,
            ) = Unit

            override fun cancel(runnable: Runnable) = Unit
          }

        fun flushMain() {
          flushing = true
          try {
            while (queuedActions.isNotEmpty()) {
              queuedActions.removeFirst().invoke()
            }
          } finally {
            flushing = false
          }
        }

        repository.release()
        repository =
          MediaRepository(
            preferences,
            autoSkipPreferences,
            mediaChannel,
            eventBus,
            activator,
            player,
            recordingMainThread,
            steps,
            smartSleepTimerService,
            mockk(relaxed = true),
            ambientTailController,
          ).apply { ioDispatcher = UnconfinedTestDispatcher() }

        playing(podcast(id = "book-1", progress = progress(10.0)), playing = true)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        eventBus.commands.first()

        // 1. Off-Main updateTimer(null): nothing mutates before flushMain(), preventing intervening Main re-arm
        deferring = true
        repository.updateTimer(null)
        assertEquals(SmartTimerOption, repository.timerOption.value, "must not clear _timerOption before Main runs")
        assertTrue(activator.isEligible(), "must not mutate eligibility before Main runs")
        verify(exactly = 0) { preferences.savePerBookTimerOption("book-1", null) }
        defaultTimerOptionFlow.tryEmit(SmartTimerOption)

        flushMain()
        assertNull(repository.timerOption.value)
        assertFalse(activator.isEligible())
        assertEquals(PlaybackCommand.StopSmartTimer, eventBus.commands.first())
        verify(exactly = 1) { preferences.savePerBookTimerOption("book-1", null) }

        // 2. Off-Main onBookOpened: nothing mutates before flushMain()
        player.isPlaying = false
        player.listener.onIsPlayingChanged(false)
        repository.onBookOpened("book-1")
        assertFalse(activator.isEligible(), "onBookOpened must not reset eligibility before Main runs")
        assertNull(repository.timerOption.value)

        flushMain()
        assertTrue(activator.isEligible())
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.SCHEDULED), eventBus.commands.first())

        // 3. Off-Main updateTimer(SmartTimerOption) during ambient tail: runs applyTimer after stopAndRestorePausedBook
        deferring = false
        isAmbientTailPlaying.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)
        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(720L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.3f),
        )

        deferring = true
        repository.updateTimer(SmartTimerOption)
        assertNull(repository.timerOption.value, "must not set SmartTimerOption before Main runs")
        assertTrue(isAmbientTailPlaying.value, "must not stop ambient tail before Main runs")
        verify(exactly = 0) { preferences.savePerBookTimerOption("book-1", SmartTimerOption) }

        flushMain()
        assertFalse(isAmbientTailPlaying.value)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.MANUAL), eventBus.commands.first())
        verify(exactly = 1) { preferences.savePerBookTimerOption("book-1", SmartTimerOption) }
      }

    @Test
    fun `queued isAmbientTailPlaying exit after onIsPlayingChanged true does not invoke duplicate reconcileDefaultTimer`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        every { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) } returns true

        repository.release()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        repository = buildRepository()
        runCurrent()

        repository.registerPlayingBook(podcast(id = "book-1", progress = progress(10.0)))
        player.currentMediaId = "${AMBIENT_MEDIA_ID_PREFIX}BROWN_NOISE"
        isAmbientTailPlaying.value = true
        runCurrent()
        clearMocks(travelContextProvider, answers = false)

        // Real queued Dispatchers.Main order: tail stops and MediaController delivers onIsPlayingChanged(true)
        // before the queued isAmbientTailPlaying.collect(false) continuation resumes.
        isAmbientTailPlaying.value = false
        player.currentMediaId = "chapter:book-1:0"
        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        runCurrent()

        verify(exactly = 1) { travelContextProvider.isDrivingSuppressed(any(), any(), any(), any(), any()) }
        repository.release()
      }

    @Test
    fun `isExpiryPending clearing while openBook fetchBook is suspended does not leak book A Smart timer onto book B`() =
      runTest {
        val bookA = podcast(id = "book-A", progress = progress(10.0))
        val bookB = podcast(id = "book-B", progress = progress(5.0))
        every { preferences.getEffectiveTimerOption("book-A") } returns SmartTimerOption
        every { preferences.getEffectiveTimerOption("book-B") } returns null

        val fetchB = CompletableDeferred<OperationResult<DetailedItem>>()
        coEvery { mediaChannel.fetchBook("book-B", any()) } coAnswers { fetchB.await() }

        val commands = mutableListOf<PlaybackCommand>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) { eventBus.commands.collect { commands.add(it) } }

        playing(bookA, playing = false)
        assertEquals(SmartTimerOption, repository.timerOption.value)
        commands.clear()

        // Book A's expiry begins flushing; user switches to book B and fetchBook suspends.
        isExpiryPending.value = true
        repository.clearPreparedItem()
        assertFalse(repository.isPlaybackReady.value)
        assertNull(repository.timerOption.value)
        commands.clear()

        val prepareJob = launch { repository.preparePlayback("book-B") }
        runCurrent()

        // A's expiry flush finishes while B's fetchBook is still suspended.
        isExpiryPending.value = false
        runCurrent()

        assertNull(repository.timerOption.value, "must not re-arm book A Smart timer while switching to book B")
        assertTrue(commands.none { it is PlaybackCommand.StartSmartTimer })

        // Complete B's fetch and prepare ready: B has null effective option and must stay unarmed.
        fetchB.complete(OperationResult.Success(bookB))
        prepareJob.join()
        eventBus.emit(PlaybackEvent.PlaybackReady("book-B"))
        runCurrent()

        assertEquals("book-B", repository.playingBook.value?.id)
        assertNull(repository.timerOption.value, "book B must not inherit book A Smart Sleep")
        assertTrue(commands.none { it is PlaybackCommand.StartSmartTimer })

        collectJob.cancel()
      }

    @Test
    fun `onServiceDestroyed clears timer and readiness without queuing cancel commands and same-book registration re-arms`() =
      runTest {
        val book = podcast(id = "book-1", progress = progress(10.0))
        every { preferences.getEffectiveTimerOption("book-1") } returns DurationTimerOption(15)

        val commands = mutableListOf<PlaybackCommand>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) { eventBus.commands.collect { commands.add(it) } }

        playing(book, playing = true)
        assertEquals(15, (repository.timerOption.value as DurationTimerOption).duration)
        commands.clear()

        repository.onServiceDestroyed()
        runCurrent()

        assertNull(repository.timerOption.value)
        assertNull(repository.timerRemaining.value)
        assertFalse(repository.isPlaybackReady.value)
        assertFalse(repository.isPlaying.value)
        assertTrue(commands.isEmpty(), "service teardown must not queue stale cancel commands: $commands")

        // Same-book resumption after service recreation restores readiness and arms a fresh countdown on play.
        player.isPlaying = true
        repository.registerPlayingBook(book)
        player.listener.onIsPlayingChanged(true)
        runCurrent()

        assertTrue(repository.isPlaybackReady.value)
        assertEquals(15, (repository.timerOption.value as DurationTimerOption).duration)
        assertTrue(commands.any { it is PlaybackCommand.SetTimer })

        collectJob.cancel()
      }

    @Test
    fun `playing book A arming during suspended fetchBook B is cleared when book B starts preparing`() =
      runTest {
        val bookA = podcast(id = "book-A", progress = progress(10.0))
        val bookB = podcast(id = "book-B", progress = progress(5.0))
        every { preferences.getEffectiveTimerOption("book-A") } returns SmartTimerOption
        every { preferences.getEffectiveTimerOption("book-B") } returns null

        val fetchB = CompletableDeferred<OperationResult<DetailedItem>>()
        coEvery { mediaChannel.fetchBook("book-B", any()) } coAnswers { fetchB.await() }

        val commands = mutableListOf<PlaybackCommand>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) { eventBus.commands.collect { commands.add(it) } }

        playing(bookA, playing = false)
        assertEquals(SmartTimerOption, repository.timerOption.value)

        repository.clearPreparedItem()
        assertFalse(repository.isPlaybackReady.value)
        assertNull(repository.timerOption.value)
        commands.clear()

        val prepareJob = launch { repository.preparePlayback("book-B") }
        runCurrent()

        // User resumes book A while book B's fetch is still suspended.
        player.isPlaying = true
        player.listener.onIsPlayingChanged(true)
        runCurrent()
        assertEquals(SmartTimerOption, repository.timerOption.value)
        commands.clear()

        // Once book B starts preparing, book A's Smart timer must be cleared (StopSmartTimer sent).
        fetchB.complete(OperationResult.Success(bookB))
        prepareJob.join()
        assertEquals("book-B", repository.playingBook.value?.id)
        assertNull(repository.timerOption.value)
        assertTrue(commands.any { it == PlaybackCommand.StopSmartTimer }, "expected StopSmartTimer when switching to book B: $commands")

        eventBus.emit(PlaybackEvent.PlaybackReady("book-B"))
        runCurrent()
        assertNull(repository.timerOption.value, "book B must not inherit book A Smart Sleep")

        collectJob.cancel()
      }
  }

  @Nested
  inner class RestartFromBeginning {
    @Test
    fun `pauses and seeks to the first chapter start`() =
      runTest {
        playing(podcast(progress = progress(65.0)), playing = true)
        player.calls.clear()

        repository.restartFromBeginning(isFinished = true)

        assertEquals(listOf("pause", "seekTo(0, 0)"), player.calls)
        assertEquals(0.0, repository.totalPosition.value)
        assertEquals(0, repository.currentChapterIndex.value)
        assertEquals(0.0, repository.currentChapterPosition.value)
        assertEquals(30.0, repository.currentChapterDuration.value)
        assertFalse(repository.isPlaying.value)
        assertFalse(mainThread.polling)
      }

    @Test
    fun `updates the loaded book progress to the start`() =
      runTest {
        playing(podcast(progress = progress(65.0)))
        player.listener.onEnded()
        player.calls.clear()

        repository.restartFromBeginning(isFinished = true)

        assertEquals(
          0.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )
        assertEquals(
          true,
          repository.playingBook.value
            ?.progress
            ?.isFinished,
        )
        assertNull(repository.finishedBook.value)
        verify {
          preferences.savePlayingItem(
            match { it.id == "podcast" && it.progress?.currentTime == 0.0 && it.progress.isFinished },
          )
        }

        repository.restartFromBeginning(isFinished = false)

        assertEquals(
          0.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )
        assertEquals(
          false,
          repository.playingBook.value
            ?.progress
            ?.isFinished,
        )
      }

    @Test
    fun `falls back to first file duration for zero-chapter books`() =
      runTest {
        val zeroChapterBook =
          podcast(chapters = emptyList()).copy(
            files =
              listOf(
                BookFile(
                  id = "file-0",
                  name = "SingleFile.m4b",
                  duration = 1_845.0,
                  size = 10_000L,
                  mimeType = "audio/mp4",
                ),
              ),
            progress = progress(300.0),
          )
        playing(zeroChapterBook)

        repository.restartFromBeginning(isFinished = false)

        assertEquals(0.0, repository.totalPosition.value)
        assertEquals(0, repository.currentChapterIndex.value)
        assertEquals(0.0, repository.currentChapterPosition.value)
        assertEquals(1_845.0, repository.currentChapterDuration.value)

        playing(zeroChapterBook.copy(files = emptyList()))
        repository.restartFromBeginning(isFinished = true)

        assertEquals(0.0, repository.currentChapterDuration.value)
      }

    @Test
    fun `clears active ChaptersTimerOption and SmartTimerOption state without re-arming on seek`() =
      runTest {
        playing(fourChapterBook(at = 35.0), playing = true)
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(145.0, ChaptersTimerOption(3)), eventBus.commands.first())

        // Arm pending retargetChaptersTimer on same-position chapter pick (seek from 35s to c1 start 30s moves, then pick c1 again)
        repository.setChapter(1)
        eventBus.commands.first()
        repository.setChapter(1)

        repository.restartFromBeginning(isFinished = true)

        assertNull(repository.timerOption.value)
        assertNull(repository.timerRemaining.value)
        assertEquals(PlaybackCommand.CancelTimer, eventBus.commands.first())
        assertNull(withTimeoutOrNull(50L) { eventBus.commands.first() })

        // Re-arming a 3-chapter timer at 0.0 and crossing to c1 must shrink toward c2 (not retarget for 3 more chapters)
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())
        player.currentMediaItemIndex = 1
        player.currentPositionMs = 0L
        player.listener.onPositionDiscontinuity(byPlayback = false)
        assertEquals(PlaybackCommand.SetTimer(90.0, ChaptersTimerOption(2)), eventBus.commands.first())

        // SmartTimerOption is also stopped and cleared
        repository.updateTimer(SmartTimerOption)
        assertEquals(PlaybackCommand.StartSmartTimer(TimerActivationSource.MANUAL), eventBus.commands.first())
        eventBus.updateSmartSleepProjection(
          SmartSleepProjectionState(600L, SmartSleepPhase.ARMED_NIGHTSTAND, SmartSleepSurface.NIGHTSTAND, 0.4f),
        )
        assertEquals(600L, repository.timerRemaining.value)

        repository.restartFromBeginning(isFinished = false)

        assertNull(repository.timerOption.value)
        assertNull(repository.timerRemaining.value)
        assertEquals(PlaybackCommand.StopSmartTimer, eventBus.commands.first())
      }

    @Test
    fun `stops active ambient tail before pausing and seeking without rearming flicker`() =
      runTest {
        every { preferences.getEffectiveTimerOption("book-1") } returns SmartTimerOption
        every { ambientTailController.stopAndRestorePausedBook(true) } answers {
          player.calls.add("stopAndRestorePausedBook")
          activator.onTimerExpired()
          isAmbientTailPlaying.value = false
        }

        playing(podcast(id = "book-1", progress = progress(65.0)), playing = true)
        eventBus.commands.first()

        isAmbientTailPlaying.value = true
        eventBus.emit(PlaybackEvent.TimerExpired)
        assertNull(repository.timerOption.value)
        player.calls.clear()

        repository.restartFromBeginning(isFinished = true)

        assertEquals(listOf("stopAndRestorePausedBook", "pause", "seekTo(0, 0)"), player.calls)
        verify(exactly = 1) { smartSleepTimerService.cancelPendingExpiry() }
        assertNull(repository.timerOption.value)
        assertEquals(0.0, repository.totalPosition.value)
      }

    @Test
    fun `does nothing when no book is loaded`() =
      runTest {
        repository.restartFromBeginning(isFinished = true)

        assertTrue(player.calls.isEmpty())
        assertNull(repository.playingBook.value)
      }
  }

  @Nested
  inner class Finished {
    @Test
    fun `the mark follows the playing item`() =
      runTest {
        every { mediaChannel.finishedFlow("podcast") } returns flowOf(true)
        assertFalse(repository.markedFinished.first())

        playing(podcast())

        assertTrue(repository.markedFinished.first())
      }

    @Test
    fun `a prepared item takes over the server state`() =
      runTest {
        val item = podcast()
        playing(item)

        coVerify(timeout = 1_000) { mediaChannel.updateFinished(item) }
      }

    @Test
    fun `preparePlayback refreshes the finished state on success`() =
      runTest {
        val item = podcast()
        coEvery { mediaChannel.fetchBook("podcast", null) } returns OperationResult.Success(item)

        assertTrue(repository.preparePlayback("podcast"))

        coVerify(timeout = 1_000) { mediaChannel.updateFinished(item) }
      }

    @Test
    fun `preparePlayback uses downloaded book or stored lastPlayingItem audiobook immediately and reconciles in background`() =
      runTest {
        val commands = mutableListOf<PlaybackCommand>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) { eventBus.commands.collect { commands.add(it) } }
        every { mediaChannel.isForceCacheEnabled() } returns false

        // 1. Non-downloaded audiobook matching lastPlayingItem prepares immediately in 0 ms without calling fetchBook
        val storedAudiobook =
          podcast(id = "audiobook-1", progress = progress(42.0)).copy(
            libraryType = org.grakovne.lissen.domain.LibraryType.LIBRARY,
            localProvided = true,
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L, available = true),
                chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L, available = false),
              ),
          )
        every { preferences.getLastPlayingItem() } returns storedAudiobook
        coEvery { mediaChannel.fetchCachedBookPrepared("audiobook-1") } returns null
        coEvery { mediaChannel.withLatestProgress(any()) } answers { firstArg() }

        assertTrue(repository.preparePlayback("audiobook-1", org.grakovne.lissen.domain.LibraryType.LIBRARY, chapterId = "c1"))
        coVerify(exactly = 0) { mediaChannel.fetchBook("audiobook-1", any()) }
        val preparedBook = repository.playingBook.value!!
        assertFalse(preparedBook.localProvided)
        assertTrue(preparedBook.chapters.all { it.available })
        assertTrue(
          commands.any {
            it is PlaybackCommand.PreparePlayback &&
              it.book.id == "audiobook-1" &&
              it.reconcileInBackground &&
              it.suppressBackgroundSeek
          },
        )

        // 2. Same-book re-prepare triggers background refresh command when not in Force Cache
        commands.clear()
        eventBus.emit(PlaybackEvent.PlaybackReady("audiobook-1"))
        assertTrue(repository.preparePlayback("audiobook-1", org.grakovne.lissen.domain.LibraryType.LIBRARY))
        assertTrue(
          commands.any {
            it is PlaybackCommand.PreparePlayback &&
              it.book.id == "audiobook-1" &&
              it.reconcileInBackground &&
              it.refreshOnly &&
              !it.suppressBackgroundSeek
          },
        )

        // 3. Non-downloaded podcast stays network-first online even if stored in lastPlayingItem
        val storedPodcast = podcast(id = "pod-online", progress = progress(10.0))
        val freshPodcast = podcast(id = "pod-online", progress = progress(50.0))
        every { preferences.getLastPlayingItem() } returns storedPodcast
        coEvery { mediaChannel.fetchCachedBookPrepared("pod-online") } returns null
        coEvery { mediaChannel.fetchBook("pod-online", org.grakovne.lissen.domain.LibraryType.PODCAST) } returns
          OperationResult.Success(freshPodcast)

        assertTrue(repository.preparePlayback("pod-online", org.grakovne.lissen.domain.LibraryType.PODCAST))
        coVerify(exactly = 1) { mediaChannel.fetchBook("pod-online", org.grakovne.lissen.domain.LibraryType.PODCAST) }
        assertEquals(
          50.0,
          repository.playingBook.value
            ?.progress
            ?.currentTime,
        )

        // 4. Downloaded podcast also bypasses fetchCachedBookPrepared when online (!forceCache && !isOffline), but uses cache when offline
        val cachedDownloadedPodcast =
          podcast(
            id = "pod-cached",
            chapters = listOf(chapter(id = "ep1", index = 0, duration = 60.0, publishedAt = 1L)),
          ).copy(localProvided = true)
        val serverPodcastWithNewEpisode =
          podcast(
            id = "pod-cached",
            chapters =
              listOf(
                chapter(id = "ep1", index = 0, duration = 60.0, publishedAt = 1L),
                chapter(id = "ep2", index = 1, duration = 60.0, publishedAt = 2L),
              ),
          )
        every { mediaChannel.isOffline() } returns false
        coEvery { mediaChannel.fetchCachedBookPrepared("pod-cached") } returns cachedDownloadedPodcast
        coEvery { mediaChannel.fetchBook("pod-cached", org.grakovne.lissen.domain.LibraryType.PODCAST) } returns
          OperationResult.Success(serverPodcastWithNewEpisode)

        assertTrue(repository.preparePlayback("pod-cached", org.grakovne.lissen.domain.LibraryType.PODCAST))
        coVerify(exactly = 1) { mediaChannel.fetchBook("pod-cached", org.grakovne.lissen.domain.LibraryType.PODCAST) }
        assertEquals(
          listOf("ep1", "ep2"),
          repository.playingBook.value
            ?.chapters
            ?.map { it.id },
        )

        every { mediaChannel.isOffline() } returns true
        assertTrue(repository.preparePlayback("pod-cached", org.grakovne.lissen.domain.LibraryType.PODCAST))
        coVerify(exactly = 1) { mediaChannel.fetchBook("pod-cached", org.grakovne.lissen.domain.LibraryType.PODCAST) }
        assertEquals(
          listOf("ep1"),
          repository.playingBook.value
            ?.chapters
            ?.map { it.id },
        )

        collectJob.cancel()
      }

    @Test
    fun `the mark is set at the playing position and does not touch playback`() =
      runTest {
        val item = podcast(progress = progress(35.0))
        playing(item)
        player.calls.clear()

        repository.setFinished(true)

        coVerify(exactly = 1) { mediaChannel.setFinished(item, true, 35.0) }
        assertTrue(player.calls.isEmpty())
      }

    @Test
    fun `nothing is marked without a playing item`() =
      runTest {
        repository.setFinished(true)
        repository.updateFinished()

        coVerify(exactly = 0) { mediaChannel.setFinished(any(), any(), any()) }
        coVerify(exactly = 0) { mediaChannel.updateFinished(any()) }
      }
  }

  @Nested
  inner class BackgroundReconciliation {
    @Test
    fun `reconciled paused book updates metadata without readiness flicker and preserves position across PlaybackReady for paused seeks`() =
      runTest {
        playing(podcast(progress = progress(10.0)), playing = false)
        clearMocks(preferences, answers = false)

        val reconciled =
          podcast(
            progress = progress(85.0),
            chapters =
              listOf(
                chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L),
                chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L),
                chapter(id = "c2", index = 2, duration = 50.0, publishedAt = 3L),
                chapter(id = "c3", index = 3, duration = 60.0, publishedAt = 4L),
              ),
          )

        repository.applyBackgroundReconciledBook(reconciled)

        assertEquals(reconciled, repository.playingBook.value)
        assertEquals(85.0, repository.totalPosition.value)
        assertEquals(2, repository.currentChapterIndex.value)
        assertEquals(15.0, repository.currentChapterPosition.value)
        assertEquals(50.0, repository.currentChapterDuration.value)
        assertTrue(repository.isPlaybackReady.value)
        verify(exactly = 1) { preferences.savePlayingItem(reconciled) }
        assertEquals(
          PlaybackCommand.PreparePlayback(
            book = reconciled,
            reconcileInBackground = false,
            suppressBackgroundSeek = true,
          ),
          eventBus.commands.first(),
        )

        eventBus.emit(PlaybackEvent.PlaybackReady("podcast"))

        assertTrue(repository.isPlaybackReady.value)
        assertFalse(repository.isPlaying.value)
        assertEquals(85.0, repository.totalPosition.value)
        assertEquals(2, repository.currentChapterIndex.value)

        repository.forward()
        assertEquals(listOf("seekTo(2, 45000)"), player.calls)
        assertEquals(115.0, repository.totalPosition.value)

        player.calls.clear()
        repository.nextTrack()
        assertEquals(listOf("seekTo(3, 0)"), player.calls)
        assertEquals(120.0, repository.totalPosition.value)
        assertEquals(3, repository.currentChapterIndex.value)
      }

    @Test
    fun `reconciled paused book retargets ChaptersTimerOption when chapter IDs change`() =
      runTest {
        playing(fourChapterBook(at = 0.0), playing = false)
        repository.updateTimer(ChaptersTimerOption(2))
        assertEquals(PlaybackCommand.SetTimer(70.0, ChaptersTimerOption(2)), eventBus.commands.first())

        val rechaptered =
          podcast(
            progress = progress(5.0),
            chapters =
              listOf(
                chapter(id = "n0", index = 0, duration = 20.0, publishedAt = 1L),
                chapter(id = "n1", index = 1, duration = 30.0, publishedAt = 2L),
                chapter(id = "n2", index = 2, duration = 40.0, publishedAt = 3L),
              ),
          )

        repository.applyBackgroundReconciledBook(rechaptered)

        assertEquals(
          listOf(
            PlaybackCommand.PreparePlayback(
              book = rechaptered,
              reconcileInBackground = false,
              suppressBackgroundSeek = true,
            ),
            PlaybackCommand.SetTimer(45.0, ChaptersTimerOption(2)),
          ),
          listOf(eventBus.commands.first(), eventBus.commands.first()),
        )
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
      }

    @Test
    fun `reconciled paused book adjusts ChaptersTimerOption on position advance when chapter IDs are unchanged`() =
      runTest {
        playing(fourChapterBook(at = 0.0), playing = false)
        repository.updateTimer(ChaptersTimerOption(3))
        assertEquals(PlaybackCommand.SetTimer(120.0, ChaptersTimerOption(3)), eventBus.commands.first())

        val advanced = fourChapterBook(at = 40.0)
        repository.applyBackgroundReconciledBook(advanced)

        assertEquals(
          listOf(
            PlaybackCommand.PreparePlayback(
              book = advanced,
              reconcileInBackground = false,
              suppressBackgroundSeek = true,
            ),
            PlaybackCommand.SetTimer(80.0, ChaptersTimerOption(2)),
          ),
          listOf(eventBus.commands.first(), eventBus.commands.first()),
        )
        assertEquals(ChaptersTimerOption(2), repository.timerOption.value)
      }
  }
}
