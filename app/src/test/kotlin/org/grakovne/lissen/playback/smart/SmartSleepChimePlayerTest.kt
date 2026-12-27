package org.grakovne.lissen.playback.smart

import kotlinx.coroutines.ExperimentalCoroutinesApi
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

        player.play(ResetChimeSound.SOFT_CHIME, volume = 0.35f)
        runCurrent()

        assertEquals(1, factory.createdTracks.size)
        val track = factory.createdTracks.single()
        val expectedMusical = ResetChimeSynthesizer.synthesize(ResetChimeSound.SOFT_CHIME)
        val expectedSamples = 432 + expectedMusical.size + 960
        assertEquals(expectedSamples * 2, track.requestedBufferSizeBytes)

        val written = track.writtenBuffer
        assertNotNull(written)
        written!!
        assertEquals(expectedSamples, written.size)
        assertTrue(written.slice(0 until 432).all { it == 0.toShort() }, "Leading 18 ms must be silence")
        assertArrayEquals(
          expectedMusical,
          written.copyOfRange(432, 432 + expectedMusical.size),
          "Musical body must match ResetChimeSynthesizer output bit-for-bit",
        )
        assertTrue(
          written.slice((432 + expectedMusical.size) until written.size).all { it == 0.toShort() },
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

        oddPlayer.play(ResetChimeSound.WOOD_TAP, volume = 0.35f)
        runCurrent()

        val oddTrack = oddMinFactory.createdTracks.single()
        assertEquals(25_002, oddTrack.requestedBufferSizeBytes)
        val oddWritten = oddTrack.writtenBuffer!!
        assertEquals(12_501, oddWritten.size)
        val woodTapPcm = ResetChimeSynthesizer.synthesize(ResetChimeSound.WOOD_TAP)
        assertTrue(oddWritten.slice(0 until 432).all { it == 0.toShort() })
        assertArrayEquals(woodTapPcm, oddWritten.copyOfRange(432, 432 + woodTapPcm.size))
        assertTrue(oddWritten.slice((432 + woodTapPcm.size) until oddWritten.size).all { it == 0.toShort() })

        val errorMinFactory = FakeChimeTrackFactory(minBufferBytes = -2)
        val errorPlayer = SmartSleepChimePlayer(trackFactory = errorMinFactory, audioDispatcher = dispatcher)

        errorPlayer.play(ResetChimeSound.WOOD_TAP, volume = 0.35f)
        runCurrent()

        val fallbackTrack = errorMinFactory.createdTracks.single()
        assertEquals((432 + woodTapPcm.size + 960) * 2, fallbackTrack.requestedBufferSizeBytes)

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

        player.play(ResetChimeSound.WARM_BELL, volume = 0.35f)
        runCurrent()

        player.play(ResetChimeSound.WARM_BELL, volume = 0.35f)
        runCurrent()

        val secondWritten = factory.createdTracks[1].writtenBuffer!!
        val expectedWarmBell = ResetChimeSynthesizer.synthesize(ResetChimeSound.WARM_BELL)
        assertArrayEquals(
          expectedWarmBell,
          secondWritten.copyOfRange(432, 432 + expectedWarmBell.size),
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
