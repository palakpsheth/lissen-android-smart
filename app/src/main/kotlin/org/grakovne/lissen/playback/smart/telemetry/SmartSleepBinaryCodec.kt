package org.grakovne.lissen.playback.smart.telemetry

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.ImuSample20Hz
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.round

object SmartSleepBinaryCodec {
  private val MAGIC = byteArrayOf('L'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte())

  const val SCHEMA_VERSION = 1
  const val FILE_HEADER_SIZE = 9
  const val CHUNK_ENVELOPE_SIZE = 10
  const val STREAM_TYPE_FRAMES_1HZ: Byte = 1
  const val STREAM_TYPE_IMU_20HZ: Byte = 2
  const val STREAM_TYPE_BURSTS_20HZ: Byte = 3
  const val FRAME_1HZ_RECORD_SIZE = 64
  const val IMU_20HZ_RECORD_SIZE = 20
  const val MAX_TOTAL_UNCOMPRESSED_BYTES = 32 * 1024 * 1024
  const val MAX_TOTAL_FRAMES_1HZ_RECORDS = 250_000
  const val MAX_TOTAL_IMU_20HZ_RECORDS = 1_000_000
  const val MAX_TOTAL_BURSTS_20HZ_RECORDS = 4_096

  private const val BURST_HEADER_SIZE = 10
  private const val MAX_RECORDS_PER_CHUNK = 0xFFFF
  private const val MAX_COMPRESSED_CHUNK_BYTES = 16 * 1024 * 1024

  private const val FLAG_FACE_DOWN = 1 shl 0
  private const val FLAG_DND_ACTIVE = 1 shl 1
  private const val FLAG_SCREEN_INTERACTIVE = 1 shl 2
  private const val FLAG_DEVICE_LOCKED = 1 shl 3
  private const val FLAG_AIRPLANE_MODE = 1 shl 4
  private const val FLAG_IN_CAR_MODE = 1 shl 5

  fun encodeFrame1Hz(frame: TelemetryFrame1Hz): ByteArray {
    val buffer = ByteBuffer.allocate(FRAME_1HZ_RECORD_SIZE).order(ByteOrder.BIG_ENDIAN)
    buffer.putInt(frame.elapsedMs.coerceIn(0L, 0xFFFF_FFFFL).toInt())
    buffer.putFloat(frame.lux ?: Float.NaN)
    buffer.putShort(encodeUnsignedScaled16(frame.linearAccelRms1s, 1_000f))
    buffer.putShort(encodeUnsignedScaled16(frame.linearAccelRms3s, 1_000f))
    buffer.putShort(encodeUnsignedScaled16(frame.linearAccelP9560s, 1_000f))
    buffer.putShort(encodeUnsignedScaled16(frame.linearAccelPeak, 1_000f))
    buffer.putFloat(frame.gyroRms1s ?: Float.NaN)
    buffer.putFloat(frame.gyroRms3s ?: Float.NaN)
    buffer.putShort(encodeSignedScaled16(frame.gravityZ, 1_000f))
    buffer.putShort(encodeUnsignedScaled16(frame.volumeFraction, 10_000f))
    buffer.putFloat(frame.screenBrightness ?: Float.NaN)
    buffer.putFloat(frame.pressureHpa ?: Float.NaN)
    buffer.putFloat(frame.speedKmh ?: Float.NaN)
    buffer.putShort(encodeUnsignedScaled16(frame.playbackSpeed, 1_000f))
    buffer.putShort(encodeUnsignedScaled16(frame.readiness, 10_000f))
    buffer.putInt(frame.secondsSinceUnlock)
    buffer.putShort((frame.minutesToNextAlarm?.coerceIn(0, Short.MAX_VALUE.toInt()) ?: -1).toShort())
    buffer.putShort(frame.localMinuteOfDay.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
    buffer.putShort(frame.utcOffsetMinutes.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
    buffer.putShort(frame.batteryTempDeciC.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
    buffer.putShort(frame.stepCountDelta.coerceIn(0, 0xFFFF).toShort())
    buffer.put(frame.batteryPercent.coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte())
    buffer.put(frame.chargingTypeOrdinal.coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte())
    buffer.put(frame.dayOfWeek.coerceIn(Byte.MIN_VALUE.toInt(), Byte.MAX_VALUE.toInt()).toByte())
    buffer.put((((frame.audioRoute.ordinal and 0x0F) shl 4) or (frame.networkTransport.ordinal and 0x0F)).toByte())
    buffer.put((((frame.phase.ordinal and 0x0F) shl 4) or (frame.surface.ordinal and 0x0F)).toByte())
    var flags = 0
    if (frame.isFaceDown) flags = flags or FLAG_FACE_DOWN
    if (frame.dndActive) flags = flags or FLAG_DND_ACTIVE
    if (frame.screenInteractive) flags = flags or FLAG_SCREEN_INTERACTIVE
    if (frame.deviceLocked) flags = flags or FLAG_DEVICE_LOCKED
    if (frame.airplaneMode) flags = flags or FLAG_AIRPLANE_MODE
    if (frame.inCarMode) flags = flags or FLAG_IN_CAR_MODE
    buffer.put(flags.toByte())
    return buffer.array()
  }

  fun decodeFrame1Hz(
    bytes: ByteArray,
    offset: Int = 0,
  ): TelemetryFrame1Hz {
    require(offset >= 0 && offset + FRAME_1HZ_RECORD_SIZE <= bytes.size) {
      "Insufficient bytes for TelemetryFrame1Hz at offset=$offset (size=${bytes.size})"
    }
    val buffer = ByteBuffer.wrap(bytes, offset, FRAME_1HZ_RECORD_SIZE).order(ByteOrder.BIG_ENDIAN)
    val elapsedMs = buffer.int.toLong() and 0xFFFF_FFFFL
    val lux = buffer.float.takeIf { !it.isNaN() }
    val linearAccelRms1s = (buffer.short.toInt() and 0xFFFF) / 1_000f
    val linearAccelRms3s = (buffer.short.toInt() and 0xFFFF) / 1_000f
    val linearAccelP9560s = (buffer.short.toInt() and 0xFFFF) / 1_000f
    val linearAccelPeak = (buffer.short.toInt() and 0xFFFF) / 1_000f
    val gyroRms1s = buffer.float.takeIf { !it.isNaN() }
    val gyroRms3s = buffer.float.takeIf { !it.isNaN() }
    val gravityZ = buffer.short / 1_000f
    val volumeFraction = (buffer.short.toInt() and 0xFFFF) / 10_000f
    val screenBrightness = buffer.float.takeIf { !it.isNaN() }
    val pressureHpa = buffer.float.takeIf { !it.isNaN() }
    val speedKmh = buffer.float.takeIf { !it.isNaN() }
    val playbackSpeed = (buffer.short.toInt() and 0xFFFF) / 1_000f
    val readiness = (buffer.short.toInt() and 0xFFFF) / 10_000f
    val secondsSinceUnlock = buffer.int
    val rawAlarm = buffer.short.toInt()
    val minutesToNextAlarm = rawAlarm.takeIf { it >= 0 }
    val localMinuteOfDay = buffer.short.toInt()
    val utcOffsetMinutes = buffer.short.toInt()
    val batteryTempDeciC = buffer.short.toInt()
    val stepCountDelta = buffer.short.toInt() and 0xFFFF
    val batteryPercent = buffer.get().toInt()
    val chargingTypeOrdinal = buffer.get().toInt()
    val dayOfWeek = buffer.get().toInt()
    val routeAndNet = buffer.get().toInt() and 0xFF
    val audioRoute = AudioOutputRoute.entries.getOrElse(routeAndNet ushr 4) { AudioOutputRoute.UNKNOWN }
    val networkTransport = NetworkTransport.entries.getOrElse(routeAndNet and 0x0F) { NetworkTransport.OTHER }
    val phaseAndSurface = buffer.get().toInt() and 0xFF
    val phase = SmartSleepPhase.entries.getOrElse(phaseAndSurface ushr 4) { SmartSleepPhase.INACTIVE }
    val surface = SmartSleepSurface.entries.getOrElse(phaseAndSurface and 0x0F) { SmartSleepSurface.UNKNOWN }
    val flags = buffer.get().toInt() and 0xFF

    return TelemetryFrame1Hz(
      elapsedMs = elapsedMs,
      lux = lux,
      linearAccelRms1s = linearAccelRms1s,
      linearAccelRms3s = linearAccelRms3s,
      linearAccelP9560s = linearAccelP9560s,
      linearAccelPeak = linearAccelPeak,
      gyroRms1s = gyroRms1s,
      gyroRms3s = gyroRms3s,
      gravityZ = gravityZ,
      isFaceDown = (flags and FLAG_FACE_DOWN) != 0,
      chargingTypeOrdinal = chargingTypeOrdinal,
      batteryPercent = batteryPercent,
      batteryTempDeciC = batteryTempDeciC,
      dndActive = (flags and FLAG_DND_ACTIVE) != 0,
      minutesToNextAlarm = minutesToNextAlarm,
      localMinuteOfDay = localMinuteOfDay,
      dayOfWeek = dayOfWeek,
      utcOffsetMinutes = utcOffsetMinutes,
      volumeFraction = volumeFraction,
      audioRoute = audioRoute,
      screenInteractive = (flags and FLAG_SCREEN_INTERACTIVE) != 0,
      deviceLocked = (flags and FLAG_DEVICE_LOCKED) != 0,
      screenBrightness = screenBrightness,
      secondsSinceUnlock = secondsSinceUnlock,
      networkTransport = networkTransport,
      airplaneMode = (flags and FLAG_AIRPLANE_MODE) != 0,
      pressureHpa = pressureHpa,
      inCarMode = (flags and FLAG_IN_CAR_MODE) != 0,
      speedKmh = speedKmh,
      playbackSpeed = playbackSpeed,
      stepCountDelta = stepCountDelta,
      readiness = readiness,
      phase = phase,
      surface = surface,
    )
  }

  fun encodeImuSample20Hz(sample: ImuSample20Hz): ByteArray {
    val buffer = ByteBuffer.allocate(IMU_20HZ_RECORD_SIZE).order(ByteOrder.BIG_ENDIAN)
    buffer.putInt(sample.dtMs)
    buffer.putShort(sample.axMmS2)
    buffer.putShort(sample.ayMmS2)
    buffer.putShort(sample.azMmS2)
    buffer.putShort(sample.wxMradS)
    buffer.putShort(sample.wyMradS)
    buffer.putShort(sample.wzMradS)
    buffer.putShort(sample.gravZMmS2)
    buffer.putShort(sample.flags)
    return buffer.array()
  }

  fun decodeImuSample20Hz(
    bytes: ByteArray,
    offset: Int = 0,
  ): ImuSample20Hz {
    require(offset >= 0 && offset + IMU_20HZ_RECORD_SIZE <= bytes.size) {
      "Insufficient bytes for ImuSample20Hz at offset=$offset (size=${bytes.size})"
    }
    val buffer = ByteBuffer.wrap(bytes, offset, IMU_20HZ_RECORD_SIZE).order(ByteOrder.BIG_ENDIAN)
    return ImuSample20Hz(
      dtMs = buffer.int,
      axMmS2 = buffer.short,
      ayMmS2 = buffer.short,
      azMmS2 = buffer.short,
      wxMradS = buffer.short,
      wyMradS = buffer.short,
      wzMradS = buffer.short,
      gravZMmS2 = buffer.short,
      flags = buffer.short,
    )
  }

  fun appendFrames1HzChunk(
    file: File,
    frames: List<TelemetryFrame1Hz>,
  ) {
    if (frames.isEmpty()) return
    frames.chunked(MAX_RECORDS_PER_CHUNK).forEach { batch ->
      val payload = ByteArray(batch.size * FRAME_1HZ_RECORD_SIZE)
      batch.forEachIndexed { idx, frame ->
        val encoded = encodeFrame1Hz(frame)
        System.arraycopy(encoded, 0, payload, idx * FRAME_1HZ_RECORD_SIZE, FRAME_1HZ_RECORD_SIZE)
      }
      appendChunk(
        file = file,
        streamType = STREAM_TYPE_FRAMES_1HZ,
        recordSize = FRAME_1HZ_RECORD_SIZE,
        recordCount = batch.size,
        uncompressedPayload = payload,
      )
    }
  }

  fun readFrames1Hz(file: File): List<TelemetryFrame1Hz> {
    val result = mutableListOf<TelemetryFrame1Hz>()
    readChunks(
      file = file,
      expectedStreamType = STREAM_TYPE_FRAMES_1HZ,
      expectedRecordSize = FRAME_1HZ_RECORD_SIZE,
      maxTotalRecords = MAX_TOTAL_FRAMES_1HZ_RECORDS,
      expectedUncompressedLength = { count -> count * FRAME_1HZ_RECORD_SIZE },
    ) { recordCount, uncompressed ->
      for (i in 0 until recordCount) {
        result.add(decodeFrame1Hz(uncompressed, i * FRAME_1HZ_RECORD_SIZE))
      }
    }
    return result
  }

  fun appendImu20HzChunk(
    file: File,
    samples: List<ImuSample20Hz>,
  ) {
    if (samples.isEmpty()) return
    samples.chunked(MAX_RECORDS_PER_CHUNK).forEach { batch ->
      val payload = ByteArray(batch.size * IMU_20HZ_RECORD_SIZE)
      batch.forEachIndexed { idx, sample ->
        val encoded = encodeImuSample20Hz(sample)
        System.arraycopy(encoded, 0, payload, idx * IMU_20HZ_RECORD_SIZE, IMU_20HZ_RECORD_SIZE)
      }
      appendChunk(
        file = file,
        streamType = STREAM_TYPE_IMU_20HZ,
        recordSize = IMU_20HZ_RECORD_SIZE,
        recordCount = batch.size,
        uncompressedPayload = payload,
      )
    }
  }

  fun readImu20Hz(file: File): List<ImuSample20Hz> {
    val result = mutableListOf<ImuSample20Hz>()
    readChunks(
      file = file,
      expectedStreamType = STREAM_TYPE_IMU_20HZ,
      expectedRecordSize = IMU_20HZ_RECORD_SIZE,
      maxTotalRecords = MAX_TOTAL_IMU_20HZ_RECORDS,
      expectedUncompressedLength = { count -> count * IMU_20HZ_RECORD_SIZE },
    ) { recordCount, uncompressed ->
      for (i in 0 until recordCount) {
        result.add(decodeImuSample20Hz(uncompressed, i * IMU_20HZ_RECORD_SIZE))
      }
    }
    return result
  }

  fun countImu20HzSamples(file: File): Long {
    if (!file.exists() || !file.isFile) return 0L
    val fileLen = file.length()
    if (fileLen < FILE_HEADER_SIZE) return 0L

    return runCatching {
      BufferedInputStream(FileInputStream(file)).use { input ->
        if (!readAndValidateHeader(input, STREAM_TYPE_IMU_20HZ, IMU_20HZ_RECORD_SIZE)) {
          return 0L
        }
        var remaining = fileLen - FILE_HEADER_SIZE
        var totalSamples = 0L
        while (remaining >= CHUNK_ENVELOPE_SIZE) {
          val envelopeBytes = readExactOrNull(input, CHUNK_ENVELOPE_SIZE) ?: break
          remaining -= CHUNK_ENVELOPE_SIZE
          val env = ByteBuffer.wrap(envelopeBytes).order(ByteOrder.BIG_ENDIAN)
          val recordCount = env.short.toInt() and 0xFFFF
          val compressedLen = env.int.toLong() and 0xFFFF_FFFFL
          if (compressedLen <= 0L || compressedLen > remaining || compressedLen > MAX_COMPRESSED_CHUNK_BYTES) {
            break
          }
          if (!skipExact(input, compressedLen)) {
            break
          }
          remaining -= compressedLen
          totalSamples += recordCount.toLong()
        }
        totalSamples
      }
    }.getOrDefault(0L)
  }

  fun appendBurstWindow(
    file: File,
    burst: ImuBurstWindow,
  ) {
    val samples =
      if (burst.samples.size <= MAX_RECORDS_PER_CHUNK) {
        burst.samples
      } else {
        burst.samples.take(MAX_RECORDS_PER_CHUNK)
      }
    val payload = ByteArray(BURST_HEADER_SIZE + samples.size * IMU_20HZ_RECORD_SIZE)
    val header = ByteBuffer.wrap(payload, 0, BURST_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
    header.putShort(burst.triggerEvent.ordinal.toShort())
    header.putLong(burst.startElapsedMs)
    samples.forEachIndexed { idx, sample ->
      val encoded = encodeImuSample20Hz(sample)
      System.arraycopy(encoded, 0, payload, BURST_HEADER_SIZE + idx * IMU_20HZ_RECORD_SIZE, IMU_20HZ_RECORD_SIZE)
    }
    appendChunk(
      file = file,
      streamType = STREAM_TYPE_BURSTS_20HZ,
      recordSize = IMU_20HZ_RECORD_SIZE,
      recordCount = samples.size,
      uncompressedPayload = payload,
    )
  }

  fun readBurstWindows(file: File): List<ImuBurstWindow> {
    val result = mutableListOf<ImuBurstWindow>()
    readChunks(
      file = file,
      expectedStreamType = STREAM_TYPE_BURSTS_20HZ,
      expectedRecordSize = IMU_20HZ_RECORD_SIZE,
      maxTotalRecords = MAX_TOTAL_BURSTS_20HZ_RECORDS,
      expectedUncompressedLength = { count -> BURST_HEADER_SIZE + count * IMU_20HZ_RECORD_SIZE },
      recordsPerChunk = { 1 },
    ) { recordCount, uncompressed ->
      val header = ByteBuffer.wrap(uncompressed, 0, BURST_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
      val triggerOrdinal = header.short.toInt() and 0xFFFF
      val triggerEvent =
        SmartSleepEventType.entries.getOrElse(triggerOrdinal) {
          SmartSleepEventType.SURFACE_CLASSIFIED
        }
      val startElapsedMs = header.long
      val samples =
        List(recordCount) { i ->
          decodeImuSample20Hz(uncompressed, BURST_HEADER_SIZE + i * IMU_20HZ_RECORD_SIZE)
        }
      result.add(
        ImuBurstWindow(
          triggerEvent = triggerEvent,
          startElapsedMs = startElapsedMs,
          samples = samples,
        ),
      )
    }
    return result
  }

  private fun appendChunk(
    file: File,
    streamType: Byte,
    recordSize: Int,
    recordCount: Int,
    uncompressedPayload: ByteArray,
  ) {
    file.parentFile?.mkdirs()
    val crc = CRC32().apply { update(uncompressedPayload) }.value
    val deflated = deflate(uncompressedPayload)

    val needsHeader = !file.exists() || file.length() == 0L
    val totalLen = (if (needsHeader) FILE_HEADER_SIZE else 0) + CHUNK_ENVELOPE_SIZE + deflated.size
    val out = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)

    if (needsHeader) {
      out.put(MAGIC)
      out.putShort(SCHEMA_VERSION.toShort())
      out.put(streamType)
      out.putShort(recordSize.toShort())
    }

    out.putShort(recordCount.toShort())
    out.putInt(deflated.size)
    out.putInt(crc.toInt())
    out.put(deflated)

    FileOutputStream(file, true).use { fos ->
      fos.write(out.array())
      fos.flush()
    }
  }

  private fun readChunks(
    file: File,
    expectedStreamType: Byte,
    expectedRecordSize: Int,
    maxTotalRecords: Int,
    expectedUncompressedLength: (Int) -> Int,
    recordsPerChunk: (Int) -> Int = { it },
    onChunk: (recordCount: Int, uncompressed: ByteArray) -> Unit,
  ) {
    if (!file.exists() || !file.isFile) return
    val fileLen = file.length()
    if (fileLen < FILE_HEADER_SIZE) return

    try {
      BufferedInputStream(FileInputStream(file)).use { input ->
        if (!readAndValidateHeader(input, expectedStreamType, expectedRecordSize)) {
          return
        }
        var remaining = fileLen - FILE_HEADER_SIZE
        var totalUncompressedBytes = 0L
        var totalRecords = 0L
        while (remaining >= CHUNK_ENVELOPE_SIZE) {
          val envelopeBytes = readExactOrNull(input, CHUNK_ENVELOPE_SIZE) ?: break
          remaining -= CHUNK_ENVELOPE_SIZE

          val env = ByteBuffer.wrap(envelopeBytes).order(ByteOrder.BIG_ENDIAN)
          val recordCount = env.short.toInt() and 0xFFFF
          val compressedLenLong = env.int.toLong() and 0xFFFF_FFFFL
          val expectedCrc = env.int.toLong() and 0xFFFF_FFFFL

          if (compressedLenLong <= 0L || compressedLenLong > remaining || compressedLenLong > MAX_COMPRESSED_CHUNK_BYTES) {
            break
          }

          val expectedUncompressed = expectedUncompressedLength(recordCount)
          val chunkRecords = recordsPerChunk(recordCount)
          if (expectedUncompressed <= 0 || chunkRecords <= 0) {
            break
          }
          if (totalUncompressedBytes + expectedUncompressed.toLong() > MAX_TOTAL_UNCOMPRESSED_BYTES.toLong()) {
            break
          }
          if (totalRecords + chunkRecords.toLong() > maxTotalRecords.toLong()) {
            break
          }

          val compressedLen = compressedLenLong.toInt()
          val compressedBytes = readExactOrNull(input, compressedLen) ?: break
          remaining -= compressedLenLong

          val uncompressed = inflateExact(compressedBytes, expectedUncompressed) ?: break

          val actualCrc = CRC32().apply { update(uncompressed) }.value and 0xFFFF_FFFFL
          if (actualCrc != expectedCrc) {
            break
          }

          totalUncompressedBytes += expectedUncompressed.toLong()
          totalRecords += chunkRecords.toLong()
          onChunk(recordCount, uncompressed)
        }
      }
    } catch (_: Exception) {
      // Stop cleanly on truncated or corrupted tail bytes and return prior CRC-verified chunks.
    }
  }

  private fun readAndValidateHeader(
    input: InputStream,
    expectedStreamType: Byte,
    expectedRecordSize: Int,
  ): Boolean {
    val headerBytes = readExactOrNull(input, FILE_HEADER_SIZE) ?: return false
    for (i in MAGIC.indices) {
      if (headerBytes[i] != MAGIC[i]) return false
    }
    val buf = ByteBuffer.wrap(headerBytes, MAGIC.size, FILE_HEADER_SIZE - MAGIC.size).order(ByteOrder.BIG_ENDIAN)
    val schemaVersion = buf.short.toInt() and 0xFFFF
    val streamType = buf.get()
    val recordSize = buf.short.toInt() and 0xFFFF
    return schemaVersion == SCHEMA_VERSION && streamType == expectedStreamType && recordSize == expectedRecordSize
  }

  private fun deflate(uncompressed: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
    return try {
      deflater.setInput(uncompressed)
      deflater.finish()
      val output = ByteArrayOutputStream(maxOf(64, uncompressed.size / 2))
      val buffer = ByteArray(4096)
      while (!deflater.finished()) {
        val count = deflater.deflate(buffer)
        if (count > 0) {
          output.write(buffer, 0, count)
        } else if (deflater.needsInput()) {
          break
        }
      }
      output.toByteArray()
    } finally {
      deflater.end()
    }
  }

  private fun inflateExact(
    compressed: ByteArray,
    expectedSize: Int,
  ): ByteArray? {
    if (expectedSize < 0) return null
    val inflater = Inflater()
    return try {
      inflater.setInput(compressed)
      val output = ByteArray(expectedSize)
      var offset = 0
      while (offset < expectedSize && !inflater.finished()) {
        val read = inflater.inflate(output, offset, expectedSize - offset)
        if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
          return null
        }
        offset += read
      }
      if (offset != expectedSize) return null

      val probe = ByteArray(1)
      while (!inflater.finished()) {
        val extra = inflater.inflate(probe)
        if (extra > 0) return null
        if (inflater.needsInput() || inflater.needsDictionary()) return null
      }
      output
    } catch (_: DataFormatException) {
      null
    } finally {
      inflater.end()
    }
  }

  private fun readExactOrNull(
    input: InputStream,
    size: Int,
  ): ByteArray? {
    val buf = ByteArray(size)
    var offset = 0
    while (offset < size) {
      val read = input.read(buf, offset, size - offset)
      if (read < 0) return null
      offset += read
    }
    return buf
  }

  private fun skipExact(
    input: InputStream,
    count: Long,
  ): Boolean {
    var remaining = count
    while (remaining > 0L) {
      val skipped = input.skip(remaining)
      if (skipped > 0L) {
        remaining -= skipped
      } else {
        if (input.read() < 0) return false
        remaining -= 1L
      }
    }
    return true
  }

  private fun encodeUnsignedScaled16(
    value: Float,
    scale: Float,
  ): Short {
    val safe = if (value.isFinite()) value else 0f
    return round(safe * scale).toInt().coerceIn(0, 0xFFFF).toShort()
  }

  private fun encodeSignedScaled16(
    value: Float,
    scale: Float,
  ): Short {
    val safe = if (value.isFinite()) value else 0f
    return round(safe * scale).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
  }
}
