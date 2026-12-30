package org.grakovne.lissen.playback

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.service.LissenDataSourceFactory
import org.grakovne.lissen.playback.service.LocalFallbackDataSource
import org.grakovne.lissen.playback.service.stableCacheKey
import org.grakovne.lissen.playback.service.toLissenUri
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
@RunWith(AndroidJUnit4::class)
class LocalFirstCacheIntegrationTest {
  private lateinit var context: Context
  private lateinit var cacheDir: File
  private lateinit var tempFilesDir: File
  private lateinit var simpleCache: SimpleCache
  private val servers = mutableListOf<MockWebServer>()

  private lateinit var requestHeadersProvider: RequestHeadersProvider
  private lateinit var session: SessionPreferences
  private lateinit var connection: ConnectionPreferences
  private lateinit var mediaProvider: LissenMediaProvider

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    val suffix = UUID.randomUUID().toString()
    cacheDir = File(context.cacheDir, "local-first-media-cache-$suffix").apply { mkdirs() }
    tempFilesDir = File(context.cacheDir, "local-first-temp-files-$suffix").apply { mkdirs() }
    simpleCache =
      SimpleCache(
        cacheDir,
        LeastRecentlyUsedCacheEvictor(16L * 1024L * 1024L),
        StandaloneDatabaseProvider(context),
      )

    requestHeadersProvider = mockk()
    session = mockk(relaxed = true)
    connection = mockk(relaxed = true)
    mediaProvider = mockk()

    every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
    every { connection.getSslBypass() } returns false
    every { connection.getClientCertAlias() } returns null
    every { session.getAccessToken() } returns "integration-token"
    every { session.getToken() } returns null
    every { session.getHost() } returns "HTTPS://Books.Example.ORG/"
  }

  @After
  fun tearDown() {
    val _ = runCatching { simpleCache.release() }
    servers.forEach { server ->
      val _ = runCatching { server.close() }
    }
    servers.clear()
    cacheDir.deleteRecursively()
    tempFilesDir.deleteRecursively()
  }

  @Test
  fun lanToWanHostIndependentCacheReuseHitsRealSimpleCacheWithZeroRequestsToOriginB() {
    val payload = deterministicBytes(128 * 1024)
    val originA = startedRangeServer(payload)
    val originB =
      startedServer {
        MockResponse
          .Builder()
          .code(500)
          .body("Origin B must never be contacted")
          .build()
      }

    val itemId = "book-lan-wan"
    val fileId = "file-main"
    val lissenUri = toLissenUri(itemId, fileId)
    val originAUri = originA.url("/api/items/$itemId/file/$fileId").toString().toUri()
    val originBUri = originB.url("/api/items/$itemId/file/$fileId").toString().toUri()

    var currentOriginUri: Uri = originAUri
    var canonicalHost = "HTTPS://Books.Example.ORG/"
    every { session.getHost() } answers { canonicalHost }
    every { mediaProvider.provideFileUri(itemId, fileId) } answers { OperationResult.Success(currentOriginUri) }

    val factory = buildFactory()

    // First stream fills real SimpleCache from LAN origin A under stableCacheKey(session.getHost(), itemId, fileId).
    val firstRead = drain(factory.createDataSource(), DataSpec.Builder().setUri(lissenUri).build())
    assertArrayEquals(payload, firstRead)
    assertEquals(1, originA.requestCount)

    val expectedKey = stableCacheKey("https://books.example.org", itemId, fileId)
    assertTrue("Expected SimpleCache to index $expectedKey, keys=${simpleCache.keys}", expectedKey in simpleCache.keys)

    // Switch resolved origin to WAN origin B (and shut down origin A), keeping equivalent canonical host.
    originA.close()
    currentOriginUri = originBUri
    canonicalHost = "https://books.example.org"

    val secondRead = drain(factory.createDataSource(), DataSpec.Builder().setUri(lissenUri).build())
    assertArrayEquals(payload, secondRead)
    assertEquals(0, originB.requestCount)
  }

  @Test
  fun midStream512KbHttpToLocalUpgradeSwitchesToFileDataSourceWithExactIntactBytes() {
    val payload = deterministicBytes(700 * 1024)
    val origin = startedRangeServer(payload)
    val localFile = File(tempFilesDir, "upgraded.wav").apply { writeBytes(payload) }

    val itemId = "book-upgrade"
    val fileId = "file-1"
    val remoteUri = origin.url("/api/items/$itemId/file/$fileId").toString().toUri()
    val localUri = Uri.fromFile(localFile)

    val provideCalls = AtomicInteger(0)
    every { mediaProvider.provideFileUri(itemId, fileId) } answers {
      if (provideCalls.incrementAndGet() == 1) {
        OperationResult.Success(remoteUri)
      } else {
        OperationResult.Success(localUri)
      }
    }

    val dataSource = buildFactory().createDataSource()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    try {
      dataSource.open(DataSpec.Builder().setUri(toLissenUri(itemId, fileId)).build())
      assertEquals("http", dataSource.uri?.scheme)

      while (true) {
        val read = dataSource.read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buffer, 0, read)
      }
      assertEquals("file", dataSource.uri?.scheme)
      assertEquals(localUri, dataSource.uri)
    } finally {
      dataSource.close()
    }

    assertArrayEquals(payload, out.toByteArray())
    assertEquals(2, provideCalls.get())
  }

  @Test
  fun failedLocalUpgradeAt512KbKeepsHealthyUpstreamCacheDataSourceOpenAndIntact() {
    val payload = deterministicBytes(700 * 1024)
    val origin = startedRangeServer(payload)
    val missingFile = File(tempFilesDir, "nonexistent-${UUID.randomUUID()}.wav")

    val itemId = "book-failed-upgrade"
    val fileId = "file-1"
    val remoteUri = origin.url("/api/items/$itemId/file/$fileId").toString().toUri()
    val missingLocalUri = Uri.fromFile(missingFile)

    val provideCalls = AtomicInteger(0)
    every { mediaProvider.provideFileUri(itemId, fileId) } answers {
      if (provideCalls.incrementAndGet() == 1) {
        OperationResult.Success(remoteUri)
      } else {
        OperationResult.Success(missingLocalUri)
      }
    }

    val dataSource = buildFactory().createDataSource()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    try {
      dataSource.open(DataSpec.Builder().setUri(toLissenUri(itemId, fileId)).build())
      while (true) {
        val read = dataSource.read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buffer, 0, read)
      }
      assertEquals("http", dataSource.uri?.scheme)
    } finally {
      dataSource.close()
    }

    assertArrayEquals(payload, out.toByteArray())
    assertTrue("Expected at least one upgrade attempt after 512 KB, calls=${provideCalls.get()}", provideCalls.get() >= 2)
  }

  @Test
  fun boundedDataSpecGuardSkipsLocalUpgradeWhenBytesReadReachesSpecLength() {
    val payload = deterministicBytes(700 * 1024)
    val origin = startedRangeServer(payload)
    val localFile = File(tempFilesDir, "bounded-local.wav").apply { writeBytes(payload) }

    val itemId = "book-bounded"
    val fileId = "file-1"
    val remoteUri = origin.url("/api/items/$itemId/file/$fileId").toString().toUri()
    val localUri = Uri.fromFile(localFile)

    val provideCalls = AtomicInteger(0)
    every { mediaProvider.provideFileUri(itemId, fileId) } answers {
      if (provideCalls.incrementAndGet() == 1) {
        OperationResult.Success(remoteUri)
      } else {
        OperationResult.Success(localUri)
      }
    }

    val startOffset = 4096L
    val exactThresholdLength = LocalFallbackDataSource.LOCAL_UPGRADE_CHECK_BYTES
    val spec =
      DataSpec
        .Builder()
        .setUri(toLissenUri(itemId, fileId))
        .setPosition(startOffset)
        .setLength(exactThresholdLength)
        .build()

    val dataSource = buildFactory().createDataSource()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    try {
      dataSource.open(spec)
      while (true) {
        val read = dataSource.read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buffer, 0, read)
      }
      assertEquals("http", dataSource.uri?.scheme)
    } finally {
      dataSource.close()
    }

    val expectedSlice =
      payload.copyOfRange(
        startOffset.toInt(),
        (startOffset + exactThresholdLength).toInt(),
      )
    assertArrayEquals(expectedSlice, out.toByteArray())
    assertEquals(
      "Bounded DataSpec reaching bytesRead == spec.length must short-circuit before local upgrade",
      1,
      provideCalls.get(),
    )
  }

  private fun buildFactory() =
    LissenDataSourceFactory(
      baseContext = context,
      mediaCache = simpleCache,
      requestHeadersProvider = requestHeadersProvider,
      session = session,
      connection = connection,
      mediaProvider = mediaProvider,
    )

  private fun drain(
    dataSource: DataSource,
    spec: DataSpec,
  ): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    try {
      dataSource.open(spec)
      while (true) {
        val read = dataSource.read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buffer, 0, read)
      }
    } finally {
      dataSource.close()
    }
    return out.toByteArray()
  }

  private fun startedRangeServer(payload: ByteArray): MockWebServer =
    startedServer { request ->
      val rangeHeader = request.headers["Range"]
      if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
        val parts = rangeHeader.removePrefix("bytes=").split("-")
        val start = parts[0].toInt()
        val end = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (payload.size - 1)
        val clampedEnd = minOf(end, payload.size - 1)
        val slice = payload.copyOfRange(start, clampedEnd + 1)
        MockResponse
          .Builder()
          .code(206)
          .addHeader("Content-Type", "audio/wav")
          .addHeader("Accept-Ranges", "bytes")
          .addHeader("Content-Range", "bytes $start-$clampedEnd/${payload.size}")
          .addHeader("Content-Length", slice.size.toString())
          .body(Buffer().write(slice))
          .build()
      } else {
        MockResponse
          .Builder()
          .code(200)
          .addHeader("Content-Type", "audio/wav")
          .addHeader("Accept-Ranges", "bytes")
          .addHeader("Content-Length", payload.size.toString())
          .body(Buffer().write(payload))
          .build()
      }
    }

  private fun startedServer(handler: (RecordedRequest) -> MockResponse): MockWebServer =
    MockWebServer().apply {
      dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
      start()
      servers += this
    }

  private fun deterministicBytes(size: Int): ByteArray = ByteArray(size) { i -> ((i * 31 + i / 257) and 0xFF).toByte() }
}
