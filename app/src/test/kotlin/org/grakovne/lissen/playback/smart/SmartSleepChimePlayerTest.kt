package org.grakovne.lissen.playback.smart

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class SmartSleepChimePlayerTest {
  @Nested
  inner class BufferPaddingAndAlignment {
    @Test
    fun `prepends 18 ms leading silence and appends 40 ms trailing silence around synthesized chime`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeChimeTrackFactory(minBufferBytes = 0)
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)
        val leadingSilenceSamples = (18 * SAMPLE_RATE_HZ) / 1_000
        val trailingSilenceSamples = (40 * SAMPLE_RATE_HZ) / 1_000

        val token = player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        assertTrue(token >= 1L)
        runCurrent()

        assertEquals(1, factory.createdTracks.size)
        val track = factory.createdTracks.single()
        val expectedMusical = ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME)
        val expectedSamples = leadingSilenceSamples + expectedMusical.size + trailingSilenceSamples
        assertEquals(expectedSamples * 2, track.requestedBufferSizeBytes)

        val written = track.writtenBuffer
        assertNotNull(written)
        written!!
        assertEquals(expectedSamples, written.size)
        assertTrue(written.slice(0 until leadingSilenceSamples).all { it == 0.toShort() }, "Leading 18 ms must be silence")
        assertArrayEquals(
          expectedMusical,
          written.copyOfRange(leadingSilenceSamples, leadingSilenceSamples + expectedMusical.size),
          "Musical body must match ResetChimeSynthesizer output bit-for-bit",
        )
        assertTrue(
          written.slice((leadingSilenceSamples + expectedMusical.size) until written.size).all { it == 0.toShort() },
          "Trailing 40 ms must be silence",
        )

        advanceUntilIdle()
        assertTrue(track.released)
      }

    @Test
    fun `rounds odd minBufferSizeBytes up to even 2-byte PCM16 boundary and handles negative HAL errors`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oddMinFactory = FakeChimeTrackFactory(minBufferBytes = 25_001)
        val oddPlayer = SmartSleepChimePlayer(trackFactory = oddMinFactory, audioDispatcher = dispatcher)
        val leadingSilenceSamples = (18 * SAMPLE_RATE_HZ) / 1_000
        val trailingSilenceSamples = (40 * SAMPLE_RATE_HZ) / 1_000

        oddPlayer.play(ResetChimeSound.WOOD_TAP, volume = 0.35f)
        runCurrent()

        val oddTrack = oddMinFactory.createdTracks.single()
        assertEquals(25_002, oddTrack.requestedBufferSizeBytes)
        val oddWritten = oddTrack.writtenBuffer!!
        assertEquals(12_501, oddWritten.size)
        val woodTapPcm = ResetChimeSynthesizer.synthesize(ResetChimeSound.WOOD_TAP)
        assertTrue(oddWritten.slice(0 until leadingSilenceSamples).all { it == 0.toShort() })
        assertArrayEquals(woodTapPcm, oddWritten.copyOfRange(leadingSilenceSamples, leadingSilenceSamples + woodTapPcm.size))
        assertTrue(oddWritten.slice((leadingSilenceSamples + woodTapPcm.size) until oddWritten.size).all { it == 0.toShort() })

        val errorMinFactory = FakeChimeTrackFactory(minBufferBytes = -2)
        val errorPlayer = SmartSleepChimePlayer(trackFactory = errorMinFactory, audioDispatcher = dispatcher)

        errorPlayer.play(ResetChimeSound.WOOD_TAP, volume = 0.35f)
        runCurrent()

        val fallbackTrack = errorMinFactory.createdTracks.single()
        assertEquals((leadingSilenceSamples + woodTapPcm.size + trailingSilenceSamples) * 2, fallbackTrack.requestedBufferSizeBytes)

        advanceUntilIdle()
      }

    @Test
    fun `in-place buffer mutation by track write does not corrupt cached synthesized chime`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var corruptFirstWrite = true
        val factory =
          FakeChimeTrackFactory(
            minBufferBytes = 0,
            onWrite = { pcm ->
              if (corruptFirstWrite) {
                corruptFirstWrite = false
                pcm.fill(Short.MAX_VALUE)
              }
              pcm.size
            },
          )
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)
        val leadingSilenceSamples = (18 * SAMPLE_RATE_HZ) / 1_000

        player.play(ResetChimeSound.WARM_BELL, volume = 0.35f)
        runCurrent()

        player.play(ResetChimeSound.WARM_BELL, volume = 0.35f)
        runCurrent()

        val secondWritten = factory.createdTracks[1].writtenBuffer!!
        val expectedWarmBell = ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL)
        assertArrayEquals(
          expectedWarmBell,
          secondWritten.copyOfRange(leadingSilenceSamples, leadingSilenceSamples + expectedWarmBell.size),
        )

        advanceUntilIdle()
      }
  }

  @Nested
  inner class TrackInitializationAndFailureSafety {
    @Test
    fun `checks isInitialized before write and releases uninitialized track without write or play`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val uninitFactory = FakeChimeTrackFactory(initialInitialized = false)
        val uninitPlayer = SmartSleepChimePlayer(trackFactory = uninitFactory, audioDispatcher = dispatcher)

        uninitPlayer.play(ResetChimeSound.WARM_BELL, volume = 0.40f)
        runCurrent()

        val uninitTrack = uninitFactory.createdTracks.single()
        assertEquals(listOf("isInitialized", "release"), uninitTrack.ops)
        assertTrue(uninitTrack.released)

        val healthyFactory = FakeChimeTrackFactory(initialInitialized = true)
        val healthyPlayer = SmartSleepChimePlayer(trackFactory = healthyFactory, audioDispatcher = dispatcher)

        healthyPlayer.play(ResetChimeSound.WARM_BELL, volume = 0.40f)
        runCurrent()

        val healthyTrack = healthyFactory.createdTracks.single()
        assertEquals(listOf("isInitialized", "write", "setVolume(0.4)", "play"), healthyTrack.ops)
        advanceUntilIdle()
      }

    @Test
    fun `short write releases track immediately without calling play`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory =
          FakeChimeTrackFactory(
            onWrite = { pcm -> pcm.size - 1 },
          )
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()

        val track = factory.createdTracks.single()
        assertEquals(listOf("isInitialized", "write", "release"), track.ops)
        assertTrue(track.released)
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `exceptions during create, write, or play release cleanly and keep player healthy`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var mode = "throw_create"
        val factory =
          FakeChimeTrackFactory(
            onCreate = {
              if (mode == "throw_create") {
                throw UnsupportedOperationException("HAL audio track exhausted")
              }
            },
            onWrite = { pcm ->
              if (mode == "throw_write") {
                throw IllegalStateException("HAL write failed")
              }
              pcm.size
            },
            onPlay = {
              if (mode == "throw_play") {
                throw IllegalStateException("HAL play failed")
              }
            },
          )
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        // 1. Exception in create()
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        assertEquals(1, factory.createAttempts)
        assertEquals(0, factory.createdTracks.size)

        // 2. Exception in write()
        mode = "throw_write"
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        assertEquals(1, factory.createdTracks.size)
        assertTrue(factory.createdTracks[0].released)
        assertFalse(factory.createdTracks[0].ops.contains("play"))

        // 3. Exception in play()
        mode = "throw_play"
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        assertEquals(2, factory.createdTracks.size)
        assertTrue(factory.createdTracks[1].released)

        // 4. Subsequent healthy play() still works
        mode = "ok"
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.50f)
        runCurrent()
        assertEquals(3, factory.createdTracks.size)
        assertFalse(factory.createdTracks[2].released)
        assertTrue(factory.createdTracks[2].ops.contains("play"))

        advanceUntilIdle()
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `playStartedCount increments only after track play succeeds`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var mode = "uninitialized"
        lateinit var player: SmartSleepChimePlayer
        val factory =
          FakeChimeTrackFactory(
            onCreate = {
              if (mode == "throw_create") {
                throw UnsupportedOperationException("HAL exhausted")
              }
              if (mode == "cancel_create") {
                player.stop()
              }
            },
            onWrite = { pcm ->
              when (mode) {
                "short_write" -> pcm.size - 1
                "throw_write" -> throw IllegalStateException("write failed")
                else -> pcm.size
              }
            },
            onPlay = {
              if (mode == "throw_play") {
                throw IllegalStateException("play failed")
              }
            },
          )
        player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)
        assertEquals(0, player.playStartedCount.get())

        // Uninitialized track
        val uninitFactory = FakeChimeTrackFactory(initialInitialized = false)
        val uninitPlayer = SmartSleepChimePlayer(trackFactory = uninitFactory, audioDispatcher = dispatcher)
        uninitPlayer.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        assertEquals(0, uninitPlayer.playStartedCount.get())

        // Failures before or inside track.play()
        listOf("throw_create", "cancel_create", "short_write", "throw_write", "throw_play").forEach { failureMode ->
          mode = failureMode
          player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
          runCurrent()
          assertEquals(0, player.playStartedCount.get(), "playStartedCount must not increment on $failureMode")
        }

        // Healthy play: still 0 while queued, 1 after track.play() succeeds, 2 after second play
        mode = "ok"
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        assertEquals(0, player.playStartedCount.get())
        runCurrent()
        assertEquals(1, player.playStartedCount.get())

        player.play(ResetChimeSound.WARM_BELL, volume = 0.45f)
        runCurrent()
        assertEquals(2, player.playStartedCount.get())

        advanceUntilIdle()
      }
  }

  @Nested
  inner class LifecycleConfinementAndVolumeClamping {
    @Test
    fun `stale generation during create or write releases track without calling play`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        lateinit var player: SmartSleepChimePlayer
        var cancelDuring = "create"
        val factory =
          FakeChimeTrackFactory(
            onCreate = {
              if (cancelDuring == "create") {
                player.stop()
              }
            },
            onWrite = { pcm ->
              if (cancelDuring == "write") {
                player.stop()
              }
              pcm.size
            },
          )
        player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        // Generation invalidated inside create()
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        assertEquals(1, factory.createdTracks.size)
        assertTrue(factory.createdTracks[0].released)
        assertFalse(factory.createdTracks[0].ops.contains("write"))
        assertFalse(factory.createdTracks[0].ops.contains("play"))

        // Generation invalidated inside write()
        cancelDuring = "write"
        player.play(ResetChimeSound.WARM_BELL, volume = 0.35f)
        runCurrent()
        assertEquals(2, factory.createdTracks.size)
        assertTrue(factory.createdTracks[1].released)
        assertFalse(factory.createdTracks[1].ops.contains("play"))
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `stop mutes to zero then pauses, flushes, stops, and releases active track immediately`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeChimeTrackFactory()
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.60f)
        runCurrent()

        val track = factory.createdTracks.single()
        assertFalse(track.released)

        player.stop()
        runCurrent()

        assertTrue(track.released)
        assertEquals(
          listOf(
            "isInitialized",
            "write",
            "setVolume(0.6)",
            "play",
            "isInitialized",
            "setVolume(0.0)",
            "pause",
            "flush",
            "stop",
            "release",
          ),
          track.ops,
        )
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `stop preempted behind a newer play does not kill the newer track`() =
      runTest {
        val delegate = StandardTestDispatcher(testScheduler)
        val dispatcher = HoldableCoroutineDispatcher(delegate)
        val factory = FakeChimeTrackFactory()
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        // 1. Start initial chime track
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        val firstTrack = factory.createdTracks[0]
        assertFalse(firstTrack.released)

        // 2. Simulate Thread A calling stop(), incrementing generation, and getting preempted before dispatch runs
        dispatcher.holdNextDispatch = true
        player.stop()
        assertEquals(1, dispatcher.heldCount)

        // 3. Thread B calls play() -> increments generation past stopGen, tears down firstTrack, and starts newerTrack
        player.play(ResetChimeSound.WARM_BELL, volume = 0.55f)
        runCurrent()
        assertTrue(firstTrack.released)
        val newerTrack = factory.createdTracks[1]
        assertFalse(newerTrack.released)
        assertEquals(1, factory.liveTrackCount)

        // 4. Delayed stop() coroutine now executes on audioDispatcher -> must NOT kill newerTrack!
        dispatcher.releaseHeld()
        runCurrent()
        assertFalse(newerTrack.released, "Superseded stop() must not release a newer play() track")
        assertFalse(newerTrack.ops.contains("setVolume(0.0)"), "Superseded stop() must not mute a newer play() track")
        assertEquals(1, factory.liveTrackCount)

        advanceUntilIdle()
        assertTrue(newerTrack.released)
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `stopIfCurrent cancels matching active track, ignores zero or stale tokens, and ignores superseded stop behind newer play`() =
      runTest {
        val delegate = StandardTestDispatcher(testScheduler)
        val dispatcher = HoldableCoroutineDispatcher(delegate)
        val factory = FakeChimeTrackFactory()
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        // 1. Ignores 0L (and negative tokens) without touching active track
        val token1 = player.play(ResetChimeSound.SOFT_CHIME, volume = 0.40f)
        runCurrent()
        val track1 = factory.createdTracks[0]
        assertFalse(track1.released)

        player.stopIfCurrent(0L)
        player.stopIfCurrent(-5L)
        runCurrent()
        assertFalse(track1.released, "stopIfCurrent(<= 0L) must be a no-op")

        // 2. Matching token cancels active track immediately
        player.stopIfCurrent(token1)
        runCurrent()
        assertTrue(track1.released, "Matching token must stop and release active track")
        assertTrue(track1.ops.contains("setVolume(0.0)"))

        // 3. Stale token after newer play() is ignored (e.g. ViewModel preview cleared after rescue chime starts)
        val previewToken = player.play(ResetChimeSound.WOOD_TAP, volume = 0.30f)
        runCurrent()
        val previewTrack = factory.createdTracks[1]

        val rescueToken = player.play(ResetChimeSound.WARM_BELL, volume = 0.50f)
        runCurrent()
        val rescueTrack = factory.createdTracks[2]
        assertTrue(rescueToken > previewToken)
        assertTrue(previewTrack.released)
        assertFalse(rescueTrack.released)

        player.stopIfCurrent(previewToken)
        runCurrent()
        assertFalse(rescueTrack.released, "Stale preview token must not stop newer rescue chime")

        // 4. Superseded stopIfCurrent behind queued / preempted newer play() does not kill newer track
        dispatcher.holdNextDispatch = true
        player.stopIfCurrent(rescueToken)
        assertEquals(1, dispatcher.heldCount)

        val newestToken = player.play(ResetChimeSound.SOFT_CHIME, volume = 0.65f)
        assertTrue(newestToken > rescueToken + 1L)
        runCurrent()
        assertTrue(rescueTrack.released)
        val newestTrack = factory.createdTracks[3]
        assertFalse(newestTrack.released)

        dispatcher.releaseHeld()
        runCurrent()
        assertFalse(newestTrack.released, "Superseded stopIfCurrent must not release newer track")
        assertFalse(newestTrack.ops.contains("setVolume(0.0)"))

        // Queued back-to-back stopIfCurrent(newestToken) + play() before dispatcher runs
        player.stopIfCurrent(newestToken)
        val queuedToken = player.play(ResetChimeSound.WOOD_TAP, volume = 0.45f)
        assertTrue(queuedToken > newestToken + 1L)
        runCurrent()
        val queuedTrack = factory.createdTracks[4]
        assertTrue(newestTrack.released)
        assertFalse(queuedTrack.released)

        advanceUntilIdle()
        assertTrue(queuedTrack.released)
        assertEquals(0, factory.liveTrackCount)
      }

    @Test
    fun `idle cleanup waits paddedDurationMs plus cleanupGraceMs before releasing without mute`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeChimeTrackFactory(minBufferBytes = 0)
        val graceMs = 1_000L
        val player =
          SmartSleepChimePlayer(
            trackFactory = factory,
            audioDispatcher = dispatcher,
            cleanupGraceMs = graceMs,
          )

        // SOFT_CHIME: 432 + 8160 + 960 = 9552 samples -> 9552 * 1000 / 24000 = 398 ms. Total = 1398 ms.
        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()
        val track = factory.createdTracks.single()

        advanceTimeBy(1_397L)
        runCurrent()
        assertFalse(track.released, "Track must remain alive 1 ms before paddedDurationMs + cleanupGraceMs")

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(track.released, "Track must be released at paddedDurationMs + cleanupGraceMs")
        assertFalse(
          track.ops.contains("setVolume(0.0)"),
          "Natural idle cleanup after silence tail should not force setVolume(0f)",
        )
        assertEquals(
          listOf("isInitialized", "pause", "flush", "stop", "release"),
          track.ops.takeLast(5),
        )
      }

    @Test
    fun `50 rapid back-to-back play calls keep at most 1 live track and leak 0 tracks`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeChimeTrackFactory()
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)
        val sounds = ResetChimeSound.entries

        // Burst of 25 queued calls before dispatcher runs + 25 interleaved calls every 15 ms.
        repeat(25) { idx ->
          player.play(sounds[idx % sounds.size], volume = 0.25f)
        }
        runCurrent()
        assertEquals(1, factory.maxConcurrentLiveTracks)

        repeat(25) { idx ->
          advanceTimeBy(15L)
          player.play(sounds[idx % sounds.size], volume = 0.35f)
          runCurrent()
          assertTrue(
            factory.liveTrackCount <= 1,
            "At most 1 AudioTrack may be live at any instant (was ${factory.liveTrackCount})",
          )
        }

        assertEquals(1, factory.maxConcurrentLiveTracks)
        advanceUntilIdle()
        assertEquals(0, factory.liveTrackCount, "All created tracks must be released after cleanup")
        assertTrue(factory.createdTracks.all { it.released })
      }

    @Test
    fun `clamps NaN, infinities, negative, and out-of-range volumes safely`() =
      runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factory = FakeChimeTrackFactory()
        val player = SmartSleepChimePlayer(trackFactory = factory, audioDispatcher = dispatcher)

        val cases =
          listOf(
            Float.NaN to SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
            Float.POSITIVE_INFINITY to SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
            Float.NEGATIVE_INFINITY to SleepTimerSettings.DEFAULT_RESET_CHIME_VOLUME,
            -5.0f to SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
            0.0f to SleepTimerSettings.MIN_RESET_CHIME_VOLUME,
            99.0f to SleepTimerSettings.MAX_RESET_CHIME_VOLUME,
            0.42f to 0.42f,
          )

        cases.forEach { (inputVolume, expectedVolume) ->
          assertEquals(expectedVolume, SleepTimerSettings.clampResetChimeVolume(inputVolume), 0.0001f)
          player.play(ResetChimeSound.WOOD_TAP, volume = inputVolume)
          runCurrent()
          val latestTrack = factory.createdTracks.last()
          assertEquals(
            expectedVolume,
            latestTrack.lastNonZeroVolume,
            0.0001f,
            "Unexpected clamped volume for input=$inputVolume",
          )
        }

        advanceUntilIdle()
        assertEquals(0, factory.liveTrackCount)
      }
  }

  @OptIn(InternalCoroutinesApi::class)
  private class HoldableCoroutineDispatcher(
    private val delegate: CoroutineDispatcher,
  ) : CoroutineDispatcher(),
    Delay by (delegate as Delay) {
    var holdNextDispatch: Boolean = false
    private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()

    val heldCount: Int
      get() = held.size

    override fun dispatch(
      context: CoroutineContext,
      block: Runnable,
    ) {
      if (holdNextDispatch) {
        holdNextDispatch = false
        held.addLast(context to block)
      } else {
        delegate.dispatch(context, block)
      }
    }

    fun releaseHeld() {
      while (held.isNotEmpty()) {
        val (ctx, runnable) = held.removeFirst()
        delegate.dispatch(ctx, runnable)
      }
    }
  }

  private class FakeChimeTrackFactory(
    private val minBufferBytes: Int = 4_096,
    private val initialInitialized: Boolean = true,
    private val onCreate: () -> Unit = {},
    private val onWrite: (ShortArray) -> Int = { it.size },
    private val onPlay: () -> Unit = {},
  ) : ChimeTrackFactory {
    var createAttempts: Int = 0
      private set
    val createdTracks = mutableListOf<FakeChimeTrackHandle>()
    var liveTrackCount: Int = 0
      private set
    var maxConcurrentLiveTracks: Int = 0
      private set

    override fun minBufferSizeBytes(): Int = minBufferBytes

    override fun create(bufferSizeBytes: Int): ChimeTrackHandle {
      createAttempts++
      onCreate()
      liveTrackCount++
      maxConcurrentLiveTracks = maxOf(maxConcurrentLiveTracks, liveTrackCount)
      return FakeChimeTrackHandle(
        requestedBufferSizeBytes = bufferSizeBytes,
        initialInitialized = initialInitialized,
        onWrite = onWrite,
        onPlay = onPlay,
        onFirstRelease = { liveTrackCount-- },
      ).also { createdTracks += it }
    }
  }

  private class FakeChimeTrackHandle(
    val requestedBufferSizeBytes: Int,
    initialInitialized: Boolean,
    private val onWrite: (ShortArray) -> Int,
    private val onPlay: () -> Unit,
    private val onFirstRelease: () -> Unit,
  ) : ChimeTrackHandle {
    private var initializedState: Boolean = initialInitialized
    val ops = mutableListOf<String>()
    var writtenBuffer: ShortArray? = null
      private set
    var lastNonZeroVolume: Float = -1f
      private set
    var released: Boolean = false
      private set

    override val isInitialized: Boolean
      get() {
        ops += "isInitialized"
        return initializedState && !released
      }

    override fun write(pcm: ShortArray): Int {
      ops += "write"
      writtenBuffer = pcm.copyOf()
      return onWrite(pcm)
    }

    override fun setVolume(volume: Float) {
      ops += "setVolume($volume)"
      if (volume > 0f) {
        lastNonZeroVolume = volume
      }
    }

    override fun play() {
      ops += "play"
      onPlay()
    }

    override fun pause() {
      ops += "pause"
    }

    override fun flush() {
      ops += "flush"
    }

    override fun stop() {
      ops += "stop"
    }

    override fun release() {
      ops += "release"
      if (!released) {
        released = true
        initializedState = false
        onFirstRelease()
      }
    }
  }
}
