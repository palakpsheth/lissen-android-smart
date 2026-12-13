package org.grakovne.lissen.playback.smart.telemetry

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.random.Random

class SmartSleepBinaryCodecTest {
  @TempDir
  lateinit var tempDir: File

  @Test
  fun `encodeFrame1Hz produces exact 64 bytes and round-trips all fields including stepCountDelta`() {
    val frame = sampleFrame(elapsedMs = 1_234_567L, stepCountDelta = 17)

    val encoded = SmartSleepBinaryCodec.encodeFrame1Hz(frame)
    assertEquals(SmartSleepBinaryCodec.FRAME_1HZ_RECORD_SIZE, encoded.size)
    assertEquals(64, encoded.size)

    val decoded = SmartSleepBinaryCodec.decodeFrame1Hz(encoded, 0)
    assertEquals(frame, decoded)
  }

  @Test
  fun `encodeFrame1Hz round-trips null nullable floats and minutesToNextAlarm via NaN and -1 sentinels`() {
    val frame =
      sampleFrame(
        elapsedMs = 42_000L,
        lux = null,
        gyroRms1s = null,
        gyroRms3s = null,
        minutesToNextAlarm = null,
        screenBrightness = null,
        pressureHpa = null,
        speedKmh = null,
        stepCountDelta = 0,
      )

    val encoded = SmartSleepBinaryCodec.encodeFrame1Hz(frame)
    assertEquals(64, encoded.size)

    val decoded = SmartSleepBinaryCodec.decodeFrame1Hz(encoded, 0)
    assertEquals(frame, decoded)
  }

  @Test
  fun `encodeImuSample20Hz produces exact 20 bytes and round-trips extreme values`() {
    val sample =
      ImuSample20Hz(
        dtMs = 50,
        axMmS2 = Short.MIN_VALUE,
        ayMmS2 = Short.MAX_VALUE,
        azMmS2 = -9810,
        wxMradS = -1234,
        wyMradS = 5678,
        wzMradS = 0,
        gravZMmS2 = 9806,
        flags = 0x00FF,
      )

    val encoded = SmartSleepBinaryCodec.encodeImuSample20Hz(sample)
    assertEquals(SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE, encoded.size)
    assertEquals(20, encoded.size)

    val decoded = SmartSleepBinaryCodec.decodeImuSample20Hz(encoded, 0)
    assertEquals(sample, decoded)

    // Verify non-zero offset decoding for both 1Hz frames and 20Hz IMU records
    val frame = sampleFrame(elapsedMs = 77_000L, stepCountDelta = 9)
    val frameBytes = SmartSleepBinaryCodec.encodeFrame1Hz(frame)
    val paddedFrame = ByteArray(16) + frameBytes + ByteArray(8)
    assertEquals(frame, SmartSleepBinaryCodec.decodeFrame1Hz(paddedFrame, 16))

    val paddedImu = ByteArray(12) + encoded + ByteArray(4)
    assertEquals(sample, SmartSleepBinaryCodec.decodeImuSample20Hz(paddedImu, 12))
  }

  @Test
  fun `frames 1Hz round-trip across 4 chunks with valid LSTS header`() {
    val file = File(tempDir, "frames_1hz.bin")
    val chunk1 = (0 until 15).map { sampleFrame(elapsedMs = it * 1000L, stepCountDelta = it) }
    val chunk2 = (15 until 30).map { sampleFrame(elapsedMs = it * 1000L, lux = null, minutesToNextAlarm = null, stepCountDelta = 0) }
    val chunk3 = (30 until 45).map { sampleFrame(elapsedMs = it * 1000L, gyroRms1s = null, speedKmh = null, stepCountDelta = 3) }
    val chunk4 = (45 until 60).map { sampleFrame(elapsedMs = it * 1000L, pressureHpa = null, screenBrightness = null, stepCountDelta = 1) }

    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk1)
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk2)
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk3)
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk4)

    val raw = file.readBytes()
    assertTrue(raw.size > 9)
    assertArrayEquals("LSTS".toByteArray(Charsets.US_ASCII), raw.copyOfRange(0, 4))
    val header = ByteBuffer.wrap(raw, 4, 5).order(ByteOrder.BIG_ENDIAN)
    assertEquals(1, header.short.toInt() and 0xFFFF)
    assertEquals(SmartSleepBinaryCodec.STREAM_TYPE_FRAMES_1HZ.toInt(), header.get().toInt() and 0xFF)
    assertEquals(64, header.short.toInt() and 0xFFFF)

    val expected = chunk1 + chunk2 + chunk3 + chunk4
    assertEquals(expected, SmartSleepBinaryCodec.readFrames1Hz(file))
  }

  @Test
  fun `imu 20Hz samples round-trip across 4 chunks and sample counter matches`() {
    val file = File(tempDir, "imu_20hz.bin")
    val rng = Random(1337)
    val chunks =
      List(4) { chunkIdx ->
        List(25) { i ->
          ImuSample20Hz(
            dtMs = 50 + (i % 3),
            axMmS2 = rng.nextInt(-2000, 2000).toShort(),
            ayMmS2 = rng.nextInt(-2000, 2000).toShort(),
            azMmS2 = rng.nextInt(-2000, 2000).toShort(),
            wxMradS = rng.nextInt(-500, 500).toShort(),
            wyMradS = rng.nextInt(-500, 500).toShort(),
            wzMradS = rng.nextInt(-500, 500).toShort(),
            gravZMmS2 = (-9810 + chunkIdx).toShort(),
            flags = (i % 8).toShort(),
          )
        }
      }

    chunks.forEach { SmartSleepBinaryCodec.appendImu20HzChunk(file, it) }

    val raw = file.readBytes()
    assertArrayEquals("LSTS".toByteArray(Charsets.US_ASCII), raw.copyOfRange(0, 4))
    val header = ByteBuffer.wrap(raw, 4, 5).order(ByteOrder.BIG_ENDIAN)
    assertEquals(1, header.short.toInt() and 0xFFFF)
    assertEquals(SmartSleepBinaryCodec.STREAM_TYPE_IMU_20HZ.toInt(), header.get().toInt() and 0xFF)
    assertEquals(20, header.short.toInt() and 0xFFFF)

    val expected = chunks.flatten()
    assertEquals(expected, SmartSleepBinaryCodec.readImu20Hz(file))
    assertEquals(expected.size.toLong(), SmartSleepBinaryCodec.countImu20HzSamples(file))
  }

  @Test
  fun `readFrames1Hz cleanly recovers prior intact chunks on mid-chunk truncation and corrupted CRC32`() {
    val file = File(tempDir, "truncated_frames.bin")
    val chunk1 = (0 until 10).map { sampleFrame(elapsedMs = it * 1000L, stepCountDelta = 1) }
    val chunk2 = (10 until 20).map { sampleFrame(elapsedMs = it * 1000L, stepCountDelta = 2) }
    val chunk3 = (20 until 30).map { sampleFrame(elapsedMs = it * 1000L, stepCountDelta = 3) }
    val chunk4 = (30 until 40).map { sampleFrame(elapsedMs = it * 1000L, stepCountDelta = 4) }

    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk1)
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk2)
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk3)
    val intactLenAfter3Chunks = file.length().toInt()
    SmartSleepBinaryCodec.appendFrames1HzChunk(file, chunk4)
    val fullBytes = file.readBytes()
    val expectedIntact = chunk1 + chunk2 + chunk3

    // Truncate inside chunk 4's envelope header (4 bytes into envelope)
    val truncHeaderFile = File(tempDir, "trunc_header.bin")
    truncHeaderFile.writeBytes(fullBytes.copyOf(intactLenAfter3Chunks + 4))
    assertEquals(expectedIntact, SmartSleepBinaryCodec.readFrames1Hz(truncHeaderFile))

    // Truncate mid-payload inside chunk 4
    val truncPayloadFile = File(tempDir, "trunc_payload.bin")
    val midPoint = intactLenAfter3Chunks + (fullBytes.size - intactLenAfter3Chunks) / 2
    truncPayloadFile.writeBytes(fullBytes.copyOf(midPoint))
    assertEquals(expectedIntact, SmartSleepBinaryCodec.readFrames1Hz(truncPayloadFile))

    // Truncate 1 byte short of chunk 4 end
    val truncLastByteFile = File(tempDir, "trunc_last_byte.bin")
    truncLastByteFile.writeBytes(fullBytes.copyOf(fullBytes.size - 1))
    assertEquals(expectedIntact, SmartSleepBinaryCodec.readFrames1Hz(truncLastByteFile))

    // Corrupt CRC32 of chunk 4 (bytes +6..+9 after chunk 3)
    val badCrcBytes = fullBytes.copyOf()
    badCrcBytes[intactLenAfter3Chunks + 6] = (badCrcBytes[intactLenAfter3Chunks + 6].toInt() xor 0xFF).toByte()
    val badCrcFile = File(tempDir, "bad_crc.bin")
    badCrcFile.writeBytes(badCrcBytes)
    assertEquals(expectedIntact, SmartSleepBinaryCodec.readFrames1Hz(badCrcFile))

    // Corrupt deflated payload byte in chunk 4
    val badPayloadBytes = fullBytes.copyOf()
    badPayloadBytes[fullBytes.size - 2] = (badPayloadBytes[fullBytes.size - 2].toInt() xor 0x5A).toByte()
    val badPayloadFile = File(tempDir, "bad_payload.bin")
    badPayloadFile.writeBytes(badPayloadBytes)
    assertEquals(expectedIntact, SmartSleepBinaryCodec.readFrames1Hz(badPayloadFile))
  }

  @Test
  fun `readImu20Hz recovers prior intact chunks on truncation and bad CRC32`() {
    val file = File(tempDir, "imu_corrupt.bin")
    val c1 = List(20) { ImuSample20Hz(50, it.toShort(), 1, 2, 3, 4, 5, -9810, 0) }
    val c2 = List(20) { ImuSample20Hz(50, (it + 20).toShort(), -1, -2, -3, -4, -5, -9800, 1) }
    val c3 = List(20) { ImuSample20Hz(50, (it + 40).toShort(), 7, 8, 9, 10, 11, -9790, 2) }

    SmartSleepBinaryCodec.appendImu20HzChunk(file, c1)
    SmartSleepBinaryCodec.appendImu20HzChunk(file, c2)
    val lenAfter2 = file.length().toInt()
    SmartSleepBinaryCodec.appendImu20HzChunk(file, c3)
    val fullBytes = file.readBytes()

    val truncFile = File(tempDir, "imu_trunc.bin")
    truncFile.writeBytes(fullBytes.copyOf(lenAfter2 + 12))
    assertEquals(c1 + c2, SmartSleepBinaryCodec.readImu20Hz(truncFile))
    assertEquals(40L, SmartSleepBinaryCodec.countImu20HzSamples(truncFile))

    val badCrc = fullBytes.copyOf()
    badCrc[lenAfter2 + 8] = (badCrc[lenAfter2 + 8].toInt() xor 0xAA).toByte()
    val badCrcFile = File(tempDir, "imu_bad_crc.bin")
    badCrcFile.writeBytes(badCrc)
    assertEquals(c1 + c2, SmartSleepBinaryCodec.readImu20Hz(badCrcFile))
  }

  @Test
  fun `ImuBurstWindow round-trips multiple bursts and recovers cleanly on truncation`() {
    val file = File(tempDir, "bursts_20hz.bin")
    val burst1 =
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.MATTRESS_TOSS_RESET,
        startElapsedMs = 120_000L,
        samples = List(40) { i -> ImuSample20Hz(50, (i * 10).toShort(), -5, 12, 3, -4, 6, -9810, 1) },
      )
    val burst2 =
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.SHAKE_RESCUE,
        startElapsedMs = 540_000L,
        samples = List(60) { i -> ImuSample20Hz(50, (-i * 15).toShort(), 25, -30, 100, -80, 40, 9750, 3) },
      )
    val burst3 =
      ImuBurstWindow(
        triggerEvent = SmartSleepEventType.CANARY_FADE_START,
        startElapsedMs = 900_000L,
        samples = List(30) { i -> ImuSample20Hz(50, i.toShort(), 0, 0, 0, 0, 0, -9810, 0) },
      )

    SmartSleepBinaryCodec.appendBurstWindow(file, burst1)
    SmartSleepBinaryCodec.appendBurstWindow(file, burst2)
    val lenAfter2 = file.length().toInt()
    SmartSleepBinaryCodec.appendBurstWindow(file, burst3)

    assertEquals(listOf(burst1, burst2, burst3), SmartSleepBinaryCodec.readBurstWindows(file))

    val truncFile = File(tempDir, "bursts_trunc.bin")
    truncFile.writeBytes(file.readBytes().copyOf(lenAfter2 + 11))
    assertEquals(listOf(burst1, burst2), SmartSleepBinaryCodec.readBurstWindows(truncFile))
  }

  @Test
  fun `readers return emptyList for missing empty or invalid magic files`() {
    val missing = File(tempDir, "missing.bin")
    assertEquals(emptyList<TelemetryFrame1Hz>(), SmartSleepBinaryCodec.readFrames1Hz(missing))
    assertEquals(emptyList<ImuSample20Hz>(), SmartSleepBinaryCodec.readImu20Hz(missing))
    assertEquals(emptyList<ImuBurstWindow>(), SmartSleepBinaryCodec.readBurstWindows(missing))
    assertEquals(0L, SmartSleepBinaryCodec.countImu20HzSamples(missing))

    val badMagic = File(tempDir, "bad_magic.bin").apply { writeBytes("NOPE1234567890".toByteArray()) }
    assertEquals(emptyList<TelemetryFrame1Hz>(), SmartSleepBinaryCodec.readFrames1Hz(badMagic))
    assertEquals(emptyList<ImuSample20Hz>(), SmartSleepBinaryCodec.readImu20Hz(badMagic))
    assertEquals(emptyList<ImuBurstWindow>(), SmartSleepBinaryCodec.readBurstWindows(badMagic))
  }

  @Test
  fun `readChunks stops cleanly at cumulative uncompressed byte and record ceilings on multi-chunk zlib zero-bombs`() {
    // 1. 1 Hz frames zero-bomb: 10 chunks * 60_000 zero frames = 600_000 frames (~38.4 MB uncompressed in ~40 KB on disk)
    // Ceiling is 250_000 frames -> must stop after 4 chunks (240_000 frames) without OOM
    val framesBomb = File(tempDir, "frames_bomb.bin")
    writeRepeatedZeroChunks(
      file = framesBomb,
      streamType = SmartSleepBinaryCodec.STREAM_TYPE_FRAMES_1HZ,
      recordSize = SmartSleepBinaryCodec.FRAME_1HZ_RECORD_SIZE,
      recordCountPerChunk = 60_000,
      uncompressedPayload = ByteArray(60_000 * SmartSleepBinaryCodec.FRAME_1HZ_RECORD_SIZE),
      chunkCount = 10,
    )
    val decodedFrames = SmartSleepBinaryCodec.readFrames1Hz(framesBomb)
    assertEquals(240_000, decodedFrames.size)

    // 2. 20 Hz IMU zero-bomb: 18 chunks * 65_535 zero samples = 1_179_630 samples (~23.6 MB uncompressed)
    // Ceiling is 1_000_000 samples -> must stop after 15 chunks (983_025 samples) without OOM
    val imuBomb = File(tempDir, "imu_bomb.bin")
    writeRepeatedZeroChunks(
      file = imuBomb,
      streamType = SmartSleepBinaryCodec.STREAM_TYPE_IMU_20HZ,
      recordSize = SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE,
      recordCountPerChunk = 65_535,
      uncompressedPayload = ByteArray(65_535 * SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE),
      chunkCount = 18,
    )
    val decodedImu = SmartSleepBinaryCodec.readImu20Hz(imuBomb)
    assertEquals(15 * 65_535, decodedImu.size)

    // 3. Bursts uncompressed byte zero-bomb: 30 chunks * (10 + 65_535 * 20) B = ~39.3 MB uncompressed in ~40 KB on disk
    // Ceiling is 32 MB (33_554_432 B) -> must stop after 25 chunks (32_767_750 B <= 32 MB) without OOM
    val burstsByteBomb = File(tempDir, "bursts_byte_bomb.bin")
    val burstPayloadSize = 10 + 65_535 * SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE
    writeRepeatedZeroChunks(
      file = burstsByteBomb,
      streamType = SmartSleepBinaryCodec.STREAM_TYPE_BURSTS_20HZ,
      recordSize = SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE,
      recordCountPerChunk = 65_535,
      uncompressedPayload = ByteArray(burstPayloadSize),
      chunkCount = 30,
    )
    val decodedByteBombBursts = SmartSleepBinaryCodec.readBurstWindows(burstsByteBomb)
    assertEquals(25, decodedByteBombBursts.size)
    assertTrue(decodedByteBombBursts.size.toLong() * burstPayloadSize <= 32L * 1024L * 1024L)

    // 4. Bursts record count bomb: 4_500 tiny 1-sample bursts (<< 32 MB)
    // Ceiling is 4_096 bursts -> must stop cleanly at 4_096
    val burstsCountBomb = File(tempDir, "bursts_count_bomb.bin")
    writeRepeatedZeroChunks(
      file = burstsCountBomb,
      streamType = SmartSleepBinaryCodec.STREAM_TYPE_BURSTS_20HZ,
      recordSize = SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE,
      recordCountPerChunk = 1,
      uncompressedPayload = ByteArray(10 + SmartSleepBinaryCodec.IMU_20HZ_RECORD_SIZE),
      chunkCount = 4_500,
    )
    val decodedCountBombBursts = SmartSleepBinaryCodec.readBurstWindows(burstsCountBomb)
    assertEquals(4_096, decodedCountBombBursts.size)
  }

  private fun writeRepeatedZeroChunks(
    file: File,
    streamType: Byte,
    recordSize: Int,
    recordCountPerChunk: Int,
    uncompressedPayload: ByteArray,
    chunkCount: Int,
  ) {
    val crc = CRC32().apply { update(uncompressedPayload) }.value
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    val deflated =
      try {
        deflater.setInput(uncompressedPayload)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
          val n = deflater.deflate(buf)
          if (n > 0) {
            out.write(buf, 0, n)
          } else if (deflater.needsInput()) {
            break
          }
        }
        out.toByteArray()
      } finally {
        deflater.end()
      }

    val header =
      ByteBuffer
        .allocate(SmartSleepBinaryCodec.FILE_HEADER_SIZE)
        .order(ByteOrder.BIG_ENDIAN)
        .apply {
          put("LSTS".toByteArray(Charsets.US_ASCII))
          putShort(SmartSleepBinaryCodec.SCHEMA_VERSION.toShort())
          put(streamType)
          putShort(recordSize.toShort())
        }.array()

    val chunk =
      ByteBuffer
        .allocate(SmartSleepBinaryCodec.CHUNK_ENVELOPE_SIZE + deflated.size)
        .order(ByteOrder.BIG_ENDIAN)
        .apply {
          putShort(recordCountPerChunk.toShort())
          putInt(deflated.size)
          putInt(crc.toInt())
          put(deflated)
        }.array()

    FileOutputStream(file).use { fos ->
      fos.write(header)
      repeat(chunkCount) {
        fos.write(chunk)
      }
      fos.flush()
    }
  }

  private fun sampleFrame(
    elapsedMs: Long,
    lux: Float? = 2.5f,
    gyroRms1s: Float? = 0.03f,
    gyroRms3s: Float? = 0.025f,
    minutesToNextAlarm: Int? = 420,
    screenBrightness: Float? = 0.08f,
    pressureHpa: Float? = 1013.25f,
    speedKmh: Float? = 0.0f,
    stepCountDelta: Int = 2,
  ): TelemetryFrame1Hz =
    TelemetryFrame1Hz(
      elapsedMs = elapsedMs,
      lux = lux,
      linearAccelRms1s = 0.12f,
      linearAccelRms3s = 0.09f,
      linearAccelP9560s = 0.24f,
      linearAccelPeak = 1.45f,
      gyroRms1s = gyroRms1s,
      gyroRms3s = gyroRms3s,
      gravityZ = -9.81f,
      isFaceDown = true,
      chargingTypeOrdinal = 2,
      batteryPercent = 87,
      batteryTempDeciC = 295,
      dndActive = true,
      minutesToNextAlarm = minutesToNextAlarm,
      localMinuteOfDay = 1395,
      dayOfWeek = 6,
      utcOffsetMinutes = -420,
      volumeFraction = 0.22f,
      audioRoute = AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP,
      screenInteractive = false,
      deviceLocked = true,
      screenBrightness = screenBrightness,
      secondsSinceUnlock = 940,
      networkTransport = NetworkTransport.WIFI,
      airplaneMode = false,
      pressureHpa = pressureHpa,
      inCarMode = false,
      speedKmh = speedKmh,
      playbackSpeed = 1.25f,
      stepCountDelta = stepCountDelta,
      readiness = 0.78f,
      phase = SmartSleepPhase.ARMED_MATTRESS,
      surface = SmartSleepSurface.MATTRESS,
    )
}
