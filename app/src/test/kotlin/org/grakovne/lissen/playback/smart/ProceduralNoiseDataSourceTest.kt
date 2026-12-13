package org.grakovne.lissen.playback.smart

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.wav.WavExtractor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.util.Pair as AndroidPair

@UnstableApi
class ProceduralNoiseDataSourceTest {
  @Nested
  inner class WavHeaderAndFactory {
    @Test
    fun `factory creates independent ProceduralNoiseDataSource instances`() {
      val factory = ProceduralNoiseDataSource.Factory()
      val ds1 = factory.createDataSource()
      val ds2 = factory.createDataSource()

      assertTrue(ds1 is ProceduralNoiseDataSource)
      assertTrue(ds2 is ProceduralNoiseDataSource)
      assertNotSame(ds1, ds2)
    }

    @Test
    fun `produces exact 44-byte little-endian RIFF WAVE header`() {
      val durationSeconds = 60
      val expectedDataSize = durationSeconds * SAMPLE_RATE_HZ * CHANNELS * (BITS_PER_SAMPLE / 8)
      val expectedTotalLength = 44L + expectedDataSize

      val uri = stubUri("lissen-ambient://BROWN_NOISE/$durationSeconds")
      val dataSource = ProceduralNoiseDataSource()
      try {
        val openedLength = dataSource.open(DataSpec(uri))
        assertEquals(expectedTotalLength, openedLength)
        assertEquals(uri, dataSource.uri)

        val header = ByteArray(44)
        var offset = 0
        while (offset < header.size) {
          val read = dataSource.read(header, offset, header.size - offset)
          assertTrue(read > 0)
          offset += read
        }

        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", readAscii(bb, 4))
        assertEquals(36 + expectedDataSize, bb.int)
        assertEquals("WAVE", readAscii(bb, 4))
        assertEquals("fmt ", readAscii(bb, 4))
        assertEquals(16, bb.int)
        assertEquals(1.toShort(), bb.short)
        assertEquals(1.toShort(), bb.short)
        assertEquals(24_000, bb.int)
        assertEquals(48_000, bb.int)
        assertEquals(2.toShort(), bb.short)
        assertEquals(16.toShort(), bb.short)
        assertEquals("data", readAscii(bb, 4))
        assertEquals(expectedDataSize, bb.int)
      } finally {
        dataSource.close()
      }
    }
  }

  @Nested
  inner class SeekingAndBounds {
    @Test
    fun `arbitrary odd-byte offset seek matches full stream byte-for-byte`() {
      val uri = stubUri("lissen-ambient://SOFT_RAIN/2")
      val fullBytes = readAll(DataSpec(uri))
      val expectedTotal = 44 + 2 * SAMPLE_RATE_HZ * 2
      assertEquals(expectedTotal, fullBytes.size)

      val oddPosition = 44L + 24_001L
      val dataSource = ProceduralNoiseDataSource()
      val actual = ByteArrayOutputStream()
      try {
        val remaining = dataSource.open(DataSpec(uri, oddPosition, C.LENGTH_UNSET.toLong()))
        assertEquals(expectedTotal - oddPosition, remaining)

        // Read with varying odd chunk sizes to stress sample-boundary alignment.
        val chunkSizes = intArrayOf(1, 3, 7, 17, 255, 4097, 8191)
        var idx = 0
        while (true) {
          val chunkSize = chunkSizes[idx % chunkSizes.size]
          val buf = ByteArray(chunkSize)
          val read = dataSource.read(buf, 0, buf.size)
          if (read == C.RESULT_END_OF_INPUT) break
          actual.write(buf, 0, read)
          idx++
        }
      } finally {
        dataSource.close()
      }

      assertArrayEquals(
        fullBytes.copyOfRange(oddPosition.toInt(), fullBytes.size),
        actual.toByteArray(),
      )
    }

    @Test
    fun `mid-header seek spanning into PCM data matches full stream byte-for-byte`() {
      val uri = stubUri("lissen-ambient://BROWN_NOISE/1")
      val fullBytes = readAll(DataSpec(uri))
      val startPos = 13L
      val length = 200L

      val slice = readAll(DataSpec(uri, startPos, length))

      assertEquals(length.toInt(), slice.size)
      assertArrayEquals(
        fullBytes.copyOfRange(startPos.toInt(), (startPos + length).toInt()),
        slice,
      )
    }

    @Test
    fun `bounded DataSpec length limits bytes read and clamps at EOF`() {
      val uri = stubUri("lissen-ambient://BROWN_NOISE/1")
      val fullBytes = readAll(DataSpec(uri))

      val boundedStart = 44L + 100L
      val boundedLength = 1_024L
      val boundedDs = ProceduralNoiseDataSource()
      try {
        assertEquals(boundedLength, boundedDs.open(DataSpec(uri, boundedStart, boundedLength)))
        val buf = ByteArray(2_048)
        var total = 0
        while (true) {
          val n = boundedDs.read(buf, total, buf.size - total)
          if (n == C.RESULT_END_OF_INPUT) break
          total += n
        }
        assertEquals(boundedLength.toInt(), total)
        assertArrayEquals(
          fullBytes.copyOfRange(boundedStart.toInt(), (boundedStart + boundedLength).toInt()),
          buf.copyOf(total),
        )
      } finally {
        boundedDs.close()
      }

      // Bounded request extending past EOF clamps to available remaining bytes.
      val nearEofStart = fullBytes.size.toLong() - 50L
      val clampedDs = ProceduralNoiseDataSource()
      try {
        assertEquals(50L, clampedDs.open(DataSpec(uri, nearEofStart, 200L)))
        val out = ByteArray(200)
        val n = clampedDs.read(out, 0, out.size)
        assertEquals(50, n)
        assertEquals(C.RESULT_END_OF_INPUT, clampedDs.read(out, 0, out.size))
        assertArrayEquals(fullBytes.copyOfRange(nearEofStart.toInt(), fullBytes.size), out.copyOf(50))
      } finally {
        clampedDs.close()
      }
    }

    @Test
    fun `position past EOF throws DataSourceException with ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE`() {
      val uri = stubUri("lissen-ambient://BROWN_NOISE/1")
      val totalLength = 44L + SAMPLE_RATE_HZ * 2L
      val dataSource = ProceduralNoiseDataSource()

      val ex =
        assertThrows(DataSourceException::class.java) {
          dataSource.open(DataSpec(uri, totalLength + 1L, C.LENGTH_UNSET.toLong()))
        }
      assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, ex.reason)
      assertTrue(DataSourceException.isCausedByPositionOutOfRange(ex))
      dataSource.close()
    }

    @Test
    fun `position equal to EOF succeeds with zero bytes remaining`() {
      val uri = stubUri("lissen-ambient://BROWN_NOISE/1")
      val totalLength = 44L + SAMPLE_RATE_HZ * 2L
      val dataSource = ProceduralNoiseDataSource()
      try {
        assertEquals(0L, dataSource.open(DataSpec(uri, totalLength, C.LENGTH_UNSET.toLong())))
        assertEquals(C.RESULT_END_OF_INPUT, dataSource.read(ByteArray(16), 0, 16))
      } finally {
        dataSource.close()
      }
    }

    @Test
    fun `invalid ambient URI throws DataSourceException`() {
      val uri = stubUri("https://example.com/not-ambient.wav")
      val dataSource = ProceduralNoiseDataSource()

      assertThrows(DataSourceException::class.java) {
        dataSource.open(DataSpec(uri))
      }
      dataSource.close()
    }
  }

  @Nested
  inner class LifecycleAndCloseIdempotency {
    @Test
    fun `invokes BaseDataSource transfer lifecycle and idempotent close`() {
      val uri = stubUri("lissen-ambient://BROWN_NOISE/1")
      val spec = DataSpec(uri, 0L, 128L)
      val listener = mockk<TransferListener>(relaxed = true)
      val dataSource = ProceduralNoiseDataSource()
      dataSource.addTransferListener(listener)

      assertEquals(128L, dataSource.open(spec))
      val buf = ByteArray(128)
      assertEquals(0, dataSource.read(buf, 0, 0))
      var total = 0
      while (total < 128) {
        val read = dataSource.read(buf, total, 128 - total)
        assertTrue(read > 0)
        total += read
      }
      assertEquals(C.RESULT_END_OF_INPUT, dataSource.read(buf, 0, 16))

      // Idempotent close: transferEnded must fire exactly once.
      dataSource.close()
      dataSource.close()
      dataSource.close()

      assertNull(dataSource.uri)
      verify(exactly = 1) { listener.onTransferInitializing(dataSource, spec, false) }
      verify(exactly = 1) { listener.onTransferStart(dataSource, spec, false) }
      verify(exactly = 1) { listener.onTransferEnd(dataSource, spec, false) }
    }

    @Test
    fun `closing without successful open never emits transferEnded`() {
      val listener = mockk<TransferListener>(relaxed = true)
      val dataSource = ProceduralNoiseDataSource()
      dataSource.addTransferListener(listener)

      dataSource.close()
      dataSource.close()

      verify(exactly = 0) { listener.onTransferEnd(any(), any(), any()) }
    }
  }

  @Nested
  inner class Media3WavExtractorIntegration {
    @Test
    fun `real Media3 WavExtractor sniffs, parses format, extracts all samples, and seeks cleanly`() {
      ParsableByteArray.setShouldEnforceLimitOnLegacyMethods(true)
      mockkStatic(AndroidPair::class)
      every { AndroidPair.create<Any, Any>(any(), any()) } answers {
        val first = firstArg<Any>()
        val second = secondArg<Any>()
        val pair = mockk<AndroidPair<Any, Any>>()
        val firstField = AndroidPair::class.java.getDeclaredField("first")
        firstField.isAccessible = true
        firstField.set(pair, first)
        val secondField = AndroidPair::class.java.getDeclaredField("second")
        secondField.isAccessible = true
        secondField.set(pair, second)
        pair
      }

      try {
        val durationSeconds = 2
        val uri = stubUri("lissen-ambient://BROWN_NOISE/$durationSeconds")
        val fullStream = readAll(DataSpec(uri))
        val expectedPcm = fullStream.copyOfRange(44, fullStream.size)

        val dataSource = ProceduralNoiseDataSource()
        val output = CapturingExtractorOutput()
        val extractor = WavExtractor()
        try {
          val totalLength = dataSource.open(DataSpec(uri))
          val input = DefaultExtractorInput(dataSource, 0L, totalLength)

          assertTrue(extractor.sniff(input), "WavExtractor must sniff procedural WAV stream")
          input.resetPeekPosition()
          extractor.init(output)

          val positionHolder = PositionHolder()
          while (true) {
            val result = extractor.read(input, positionHolder)
            if (result == Extractor.RESULT_END_OF_INPUT) break
            assertEquals(Extractor.RESULT_CONTINUE, result)
          }
        } finally {
          dataSource.close()
        }

        assertTrue(output.tracksEnded)
        val format = output.trackOutput.capturedFormat
        assertNotNull(format)
        assertEquals(MimeTypes.AUDIO_RAW, format!!.sampleMimeType)
        assertEquals(SAMPLE_RATE_HZ, format.sampleRate)
        assertEquals(CHANNELS, format.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, format.pcmEncoding)

        val seekMap = output.capturedSeekMap
        assertNotNull(seekMap)
        assertTrue(seekMap!!.isSeekable)
        assertEquals(durationSeconds * 1_000_000L, seekMap.durationUs)

        val extractedPcm = output.trackOutput.capturedBytes.toByteArray()
        assertEquals(expectedPcm.size, extractedPcm.size)
        assertArrayEquals(expectedPcm, extractedPcm)

        // Verify real WavExtractor seek to t = 1.0s extracts the exact second half of PCM bytes.
        val seekTimeUs = 1_000_000L
        val seekPoint = seekMap.getSeekPoints(seekTimeUs).first
        assertEquals(44L + SAMPLE_RATE_HZ * 2L, seekPoint.position)

        output.trackOutput.capturedBytes.reset()
        extractor.seek(seekPoint.position, seekTimeUs)

        val seekDataSource = ProceduralNoiseDataSource()
        try {
          val remaining = seekDataSource.open(DataSpec(uri, seekPoint.position, C.LENGTH_UNSET.toLong()))
          val seekInput = DefaultExtractorInput(seekDataSource, seekPoint.position, seekPoint.position + remaining)
          val seekPositionHolder = PositionHolder()
          while (true) {
            val result = extractor.read(seekInput, seekPositionHolder)
            if (result == Extractor.RESULT_END_OF_INPUT) break
            assertEquals(Extractor.RESULT_CONTINUE, result)
          }
        } finally {
          seekDataSource.close()
        }

        val seekedPcm = output.trackOutput.capturedBytes.toByteArray()
        assertArrayEquals(
          expectedPcm.copyOfRange(SAMPLE_RATE_HZ * 2, expectedPcm.size),
          seekedPcm,
        )
        extractor.release()
      } finally {
        unmockkStatic(AndroidPair::class)
        ParsableByteArray.setShouldEnforceLimitOnLegacyMethods(null)
      }
    }
  }

  private fun readAll(spec: DataSpec): ByteArray {
    val ds = ProceduralNoiseDataSource()
    val out = ByteArrayOutputStream()
    try {
      ds.open(spec)
      val buf = ByteArray(4096)
      while (true) {
        val read = ds.read(buf, 0, buf.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buf, 0, read)
      }
    } finally {
      ds.close()
    }
    return out.toByteArray()
  }

  private fun stubUri(uriString: String): Uri {
    val uri = mockk<Uri>()
    every { uri.toString() } returns uriString
    return uri
  }

  private fun readAscii(
    buffer: ByteBuffer,
    count: Int,
  ): String {
    val bytes = ByteArray(count)
    buffer.get(bytes)
    return String(bytes, Charsets.US_ASCII)
  }

  private class CapturingExtractorOutput : ExtractorOutput {
    val trackOutput = CapturingTrackOutput()
    var tracksEnded: Boolean = false
    var capturedSeekMap: SeekMap? = null

    override fun track(
      id: Int,
      type: Int,
    ): TrackOutput = trackOutput

    override fun endTracks() {
      tracksEnded = true
    }

    override fun seekMap(seekMap: SeekMap) {
      capturedSeekMap = seekMap
    }
  }

  private class CapturingTrackOutput : TrackOutput {
    var capturedFormat: Format? = null
    val capturedBytes = ByteArrayOutputStream()

    override fun format(format: Format) {
      capturedFormat = format
    }

    override fun sampleData(
      input: DataReader,
      length: Int,
      allowEndOfInput: Boolean,
      sampleDataPart: Int,
    ): Int {
      val buf = ByteArray(length)
      val read = input.read(buf, 0, length)
      if (read == C.RESULT_END_OF_INPUT) {
        if (allowEndOfInput) return C.RESULT_END_OF_INPUT
        throw java.io.EOFException()
      }
      capturedBytes.write(buf, 0, read)
      return read
    }

    override fun sampleData(
      data: ParsableByteArray,
      length: Int,
      sampleDataPart: Int,
    ) {
      val buf = ByteArray(length)
      data.readBytes(buf, 0, length)
      capturedBytes.write(buf, 0, length)
    }

    override fun sampleMetadata(
      timeUs: Long,
      flags: Int,
      size: Int,
      offset: Int,
      cryptoData: TrackOutput.CryptoData?,
    ) = Unit
  }
}
