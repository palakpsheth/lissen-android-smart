package org.grakovne.lissen.playback

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.CurrentEpisodeTimerOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.PlaybackFixtures.bookmark
import org.grakovne.lissen.playback.PlaybackFixtures.descending
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.PlaybackFixtures.progress
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.PlaybackSteps
import org.grakovne.lissen.playback.service.DefaultTimerActivator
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
  private val ambientTailController =
    mockk<AmbientTailController>(relaxed = true) {
      every { isAmbientTailPlaying } returns MutableStateFlow(false)
    }
  private val travelContextProvider = mockk<TravelContextProvider>(relaxed = true)
  private val defaultTimerOptionFlow = MutableSharedFlow<TimerOption?>(replay = 1, extraBufferCapacity = 1)

  private lateinit var activator: DefaultTimerActivator
  private lateinit var repository: MediaRepository

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())

    every { preferences.getPlaybackSpeed() } returns 1f
    every { preferences.getSeekTime() } returns SeekTime.Default
    every { preferences.getEffectiveTimerOption(any()) } returns null
    every { preferences.getDefaultTimerOption() } returns null
    every { preferences.getPerBookTimerOption(any()) } returns null
    every { preferences.getPlayingItem() } returns null
    every { preferences.defaultTimerOptionFlow } returns defaultTimerOptionFlow
    every { autoSkipPreferences.get(any()) } returns AutoSkipConfiguration.disabled

    activator = spyk(DefaultTimerActivator(preferences, travelContextProvider))
    repository = buildRepository()
  }

  private fun buildRepository(): MediaRepository {
    val smartSleepTimerService =
      mockk<SmartSleepTimerService>(relaxed = true) {
        every { smartSleepPhase } returns MutableStateFlow(SmartSleepPhase.INACTIVE)
      }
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
        repository.updateTimer(CurrentEpisodeTimerOption)
        assertEquals(PlaybackCommand.SetTimer(35.0, CurrentEpisodeTimerOption), eventBus.commands.first())

        repository.setTotalPosition(60.0)

        assertEquals(PlaybackCommand.SetTimer(10.0, CurrentEpisodeTimerOption), eventBus.commands.first())
      }

    @Test
    fun `an episode timer ends where the auto-skipped outro begins`() =
      runTest {
        every { autoSkipPreferences.get("podcast") } returns AutoSkipConfiguration(introSeconds = 0, outroSeconds = 10)
        playing(podcast(progress = progress(35.0)))

        repository.updateTimer(CurrentEpisodeTimerOption)

        assertEquals(PlaybackCommand.SetTimer(25.0, CurrentEpisodeTimerOption), eventBus.commands.first())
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
        repository.updateTimer(CurrentEpisodeTimerOption)
        assertEquals(PlaybackCommand.SetTimer(35.0, CurrentEpisodeTimerOption), eventBus.commands.first())

        player.currentMediaItemIndex = 2
        player.currentPositionMs = 5_000L
        player.listener.onPositionDiscontinuity(byPlayback = false)

        assertEquals(PlaybackCommand.SetTimer(45.0, CurrentEpisodeTimerOption), eventBus.commands.first())
      }

    @Test
    fun `playback running on into the next chapter leaves the episode timer to expire there`() =
      runTest {
        playing(podcast(progress = progress(35.0)))
        repository.updateTimer(CurrentEpisodeTimerOption)
        assertEquals(PlaybackCommand.SetTimer(35.0, CurrentEpisodeTimerOption), eventBus.commands.first())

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
        repository.updateTimer(CurrentEpisodeTimerOption)
        assertEquals(PlaybackCommand.SetTimer(35.0, CurrentEpisodeTimerOption), eventBus.commands.first())

        every { autoSkipPreferences.get("podcast") } returns AutoSkipConfiguration(introSeconds = 0, outroSeconds = 15)
        repository.refreshTimer()

        assertEquals(PlaybackCommand.SetTimer(20.0, CurrentEpisodeTimerOption), eventBus.commands.first())
      }
  }

  @Nested
  inner class AmbientSeekGuard {
    @Test
    fun `a seek during the ambient tail is ignored`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        every { ambientTailController.isAmbientTailPlaying } returns MutableStateFlow(true)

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
        repository.updateTimer(CurrentEpisodeTimerOption)

        assertNull(repository.timerOption.value)
      }

    @Test
    fun `a failed manual option is retried when playback starts`() =
      runTest {
        repository.updateTimer(CurrentEpisodeTimerOption)
        assertNull(repository.timerOption.value)

        playing(podcast(progress = progress(10.0)), playing = true)

        assertEquals(CurrentEpisodeTimerOption, repository.timerOption.value)
      }

    @Test
    fun `a seek adjustment does not count as a manual timer decision`() =
      runTest {
        playing(podcast(progress = progress(35.0)), playing = true)
        repository.updateTimer(CurrentEpisodeTimerOption)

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

        repository.updateTimer(CurrentEpisodeTimerOption)

        assertEquals(CurrentEpisodeTimerOption, repository.timerOption.value)
        assertEquals(PlaybackCommand.SetTimer(0.0, CurrentEpisodeTimerOption), eventBus.commands.first())
      }

    @Test
    fun `a deferred manual option is scoped to its book`() =
      runTest {
        playing(podcast(id = "book-1", chapters = emptyList()), playing = true)
        repository.updateTimer(CurrentEpisodeTimerOption)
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
        repository.updateTimer(CurrentEpisodeTimerOption)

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
}
