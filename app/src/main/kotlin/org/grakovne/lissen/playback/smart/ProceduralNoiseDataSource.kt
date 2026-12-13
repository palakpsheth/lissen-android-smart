package org.grakovne.lissen.playback.smart

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import org.grakovne.lissen.domain.AmbientSoundMode
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Seek-capable Media3 [DataSource] that synthesizes a canonical 44-byte RIFF/WAVE 24 kHz mono
 * 16-bit PCM stream for `lissen-ambient://<MODE>/<durationSeconds>` URIs.
 */
@UnstableApi
class ProceduralNoiseDataSource(
  private val generator: ProceduralNoiseGenerator = ProceduralNoiseGenerator(),
) : BaseDataSource(false) {
  class Factory : DataSource.Factory {
    override fun createDataSource(): DataSource = ProceduralNoiseDataSource()
  }

  private var currentUri: Uri? = null
  private var headerBytes: ByteArray? = null
  private var activeMode: AmbientSoundMode = AmbientSoundMode.OFF
  private var totalSamples: Long = 0L
  private var readPosition: Long = 0L
  private var bytesRemaining: Long = 0L
  private var opened: Boolean = false
  private val pcmScratch = ShortArray(PCM_SCRATCH_SAMPLES)

  override fun open(dataSpec: DataSpec): Long {
    if (opened) {
      close()
    }

    transferInitializing(dataSpec)

    val (mode, durationSeconds) =
      try {
        parseAmbientUri(dataSpec.uri.toString())
      } catch (e: IllegalArgumentException) {
        throw DataSourceException(
          "Invalid ambient URI: ${dataSpec.uri}",
          e,
          PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
      }

    val samples = durationSeconds.toLong() * SAMPLE_RATE_HZ
    val dataSize = samples * BYTES_PER_SAMPLE
    val totalLength = WAV_HEADER_SIZE + dataSize

    if (dataSpec.position > totalLength) {
      throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
    }

    currentUri = dataSpec.uri
    activeMode = mode
    totalSamples = samples
    headerBytes = buildWavHeader(dataSize)
    readPosition = dataSpec.position

    val available = totalLength - dataSpec.position
    bytesRemaining =
      if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
        minOf(available, dataSpec.length)
      } else {
        available
      }

    opened = true
    transferStarted(dataSpec)
    return bytesRemaining
  }

  override fun read(
    buffer: ByteArray,
    offset: Int,
    length: Int,
  ): Int {
    if (length == 0) return 0
    if (!opened || bytesRemaining <= 0L) return C.RESULT_END_OF_INPUT

    val header = headerBytes ?: return C.RESULT_END_OF_INPUT
    val toRead = minOf(length.toLong(), bytesRemaining).toInt()
    var written = 0

    while (written < toRead) {
      if (readPosition < WAV_HEADER_SIZE) {
        val headerOffset = readPosition.toInt()
        val headerCount = minOf(toRead - written, WAV_HEADER_SIZE - headerOffset)
        System.arraycopy(header, headerOffset, buffer, offset + written, headerCount)
        readPosition += headerCount
        written += headerCount
      } else {
        val pcmBytePos = readPosition - WAV_HEADER_SIZE
        val firstSampleIndex = pcmBytePos / BYTES_PER_SAMPLE
        val startOdd = (pcmBytePos and 1L) == 1L
        val maxChunkBytes = pcmScratch.size * BYTES_PER_SAMPLE - if (startOdd) 1 else 0
        val chunkBytes = minOf(toRead - written, maxChunkBytes)
        val lastSampleIndex = (pcmBytePos + chunkBytes - 1L) / BYTES_PER_SAMPLE
        val sampleCount = (lastSampleIndex - firstSampleIndex + 1L).toInt()

        generator.fillPcm16(
          mode = activeMode,
          buffer = pcmScratch,
          offset = 0,
          count = sampleCount,
          startSampleIndex = firstSampleIndex,
          totalSamples = totalSamples,
        )

        var outIdx = offset + written
        var localByte = if (startOdd) 1 else 0
        val endLocalByte = localByte + chunkBytes
        while (localByte < endLocalByte) {
          val sample = pcmScratch[localByte ushr 1].toInt()
          buffer[outIdx++] =
            if ((localByte and 1) == 0) {
              (sample and 0xFF).toByte()
            } else {
              ((sample ushr 8) and 0xFF).toByte()
            }
          localByte++
        }

        readPosition += chunkBytes
        written += chunkBytes
      }
    }

    bytesRemaining -= written
    bytesTransferred(written)
    return written
  }

  override fun getUri(): Uri? = currentUri

  override fun close() {
    currentUri = null
    headerBytes = null
    activeMode = AmbientSoundMode.OFF
    totalSamples = 0L
    readPosition = 0L
    bytesRemaining = 0L
    if (opened) {
      opened = false
      transferEnded()
    }
  }

  private companion object {
    private const val WAV_HEADER_SIZE = 44
    private const val RIFF_FIXED_OVERHEAD = 36L
    private const val FMT_CHUNK_SIZE = 16
    private const val AUDIO_FORMAT_PCM: Short = 1
    private const val BYTES_PER_SAMPLE = CHANNELS * (BITS_PER_SAMPLE / 8)
    private const val BYTE_RATE = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE
    private const val PCM_SCRATCH_SAMPLES = 4096

    private fun buildWavHeader(dataSize: Long): ByteArray =
      ByteBuffer
        .allocate(WAV_HEADER_SIZE)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray(Charsets.US_ASCII))
        .putInt((RIFF_FIXED_OVERHEAD + dataSize).toInt())
        .put("WAVE".toByteArray(Charsets.US_ASCII))
        .put("fmt ".toByteArray(Charsets.US_ASCII))
        .putInt(FMT_CHUNK_SIZE)
        .putShort(AUDIO_FORMAT_PCM)
        .putShort(CHANNELS.toShort())
        .putInt(SAMPLE_RATE_HZ)
        .putInt(BYTE_RATE)
        .putShort(BYTES_PER_SAMPLE.toShort())
        .putShort(BITS_PER_SAMPLE.toShort())
        .put("data".toByteArray(Charsets.US_ASCII))
        .putInt(dataSize.toInt())
        .array()
  }
}
