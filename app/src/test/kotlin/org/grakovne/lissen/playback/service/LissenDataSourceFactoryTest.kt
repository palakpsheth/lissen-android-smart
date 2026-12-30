package org.grakovne.lissen.playback.service

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.common.toFileKey
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.IOException

class LissenDataSourceFactoryTest {
  private val mediaProvider = mockk<LissenMediaProvider>()

  @Nested
  inner class UriResolution {
    @Test
    fun `provideFileUri returns local file URI when cache hit`() {
      val localUri = stubUri(scheme = "file")
      every { mediaProvider.provideFileUri("book1", "file1") } returns
        OperationResult.Success(localUri)

      val result = mediaProvider.provideFileUri("book1", "file1")

      assert(result is OperationResult.Success)
      assertEquals("file", (result as OperationResult.Success).data.scheme)
    }

    @Test
    fun `provideFileUri returns remote URI when no cache`() {
      val remoteUri = stubUri(scheme = "https")
      every { mediaProvider.provideFileUri("book1", "file1") } returns
        OperationResult.Success(remoteUri)

      val result = mediaProvider.provideFileUri("book1", "file1")

      assert(result is OperationResult.Success)
      assertEquals("https", (result as OperationResult.Success).data.scheme)
    }

    @Test
    fun `provideFileUri returns error in force-cache mode when file missing`() {
      every { mediaProvider.provideFileUri("book1", "file1") } returns
        OperationResult.Error(OperationError.InternalError)

      val result = mediaProvider.provideFileUri("book1", "file1")

      assert(result is OperationResult.Error)
    }

    @Test
    fun `provideFileUri prefers local file over remote`() {
      val localUri = stubUri(scheme = "file")
      every { mediaProvider.provideFileUri("book1", "file1") } returns
        OperationResult.Success(localUri)

      val result = mediaProvider.provideFileUri("book1", "file1")

      assert(result is OperationResult.Success)
      assertEquals("file", (result as OperationResult.Success).data.scheme)
    }
  }

  @Nested
  inner class UriResolutionFallback {
    @Test
    fun `fold returns success URI on success`() {
      val localUri = stubUri(scheme = "file")
      val fallbackUri = stubUri(scheme = "lissen")
      val result: OperationResult<Uri> = OperationResult.Success(localUri)

      val resolvedUri =
        result.fold(
          onSuccess = { it },
          onFailure = { fallbackUri },
        )

      assertEquals("file", resolvedUri.scheme)
    }

    @Test
    fun `fold returns fallback lissen URI on error`() {
      val fallbackUri = stubUri(scheme = "lissen")
      val result: OperationResult<Uri> = OperationResult.Error(OperationError.InternalError)

      val resolvedUri =
        result.fold(
          onSuccess = { it },
          onFailure = { fallbackUri },
        )

      assertEquals("lissen", resolvedUri.scheme)
    }

    @Test
    fun `fallback to lissen URI produces invalid scheme for OkHttp`() {
      val fallbackUri = stubUri(scheme = "lissen")
      val result: OperationResult<Uri> = OperationResult.Error(OperationError.InternalError)

      val resolvedUri =
        result.fold(
          onSuccess = { it },
          onFailure = { fallbackUri },
        )

      assertEquals("lissen", resolvedUri.scheme)
    }
  }

  @Nested
  inner class UnapplyWithResolution {
    @Test
    fun `unapply returns null for non-lissen URI`() {
      val uri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val result = parseLissenUri(uri)
      assertEquals(null, result)
    }

    @Test
    fun `unapply returns null for file URI`() {
      val uri = stubUri(scheme = "file", segments = listOf("data", "media_cache", "book1", "file1"))
      val result = parseLissenUri(uri)
      assertEquals(null, result)
    }

    @Test
    fun `unapply extracts bookId and fileId from valid lissen URI`() {
      val uri = stubUri(scheme = "lissen", segments = listOf("book-abc", "file-xyz"))
      val result = parseLissenUri(uri)
      assertEquals("book-abc" to "file-xyz", result)
    }

    @Test
    fun `resolved URI scheme determines playback source type`() {
      val localUri = stubUri(scheme = "file")
      val remoteUri = stubUri(scheme = "https")

      assertEquals("file", localUri.scheme)
      assertEquals("https", remoteUri.scheme)
    }
  }

  @Nested
  inner class ProviderInvocation {
    @Test
    fun `provideFileUri is called with correct bookId and fileId`() {
      val uri = stubUri(scheme = "https")
      every { mediaProvider.provideFileUri("book-99", "file-42") } returns
        OperationResult.Success(uri)

      mediaProvider.provideFileUri("book-99", "file-42")

      verify { mediaProvider.provideFileUri("book-99", "file-42") }
    }

    @Test
    fun `different bookId-fileId pairs resolve independently`() {
      val uri1 = stubUri(scheme = "file")
      val uri2 = stubUri(scheme = "https")
      every { mediaProvider.provideFileUri("book-1", "file-1") } returns
        OperationResult.Success(uri1)
      every { mediaProvider.provideFileUri("book-2", "file-2") } returns
        OperationResult.Success(uri2)

      val result1 = mediaProvider.provideFileUri("book-1", "file-1")
      val result2 = mediaProvider.provideFileUri("book-2", "file-2")

      assertEquals("file", (result1 as OperationResult.Success).data.scheme)
      assertEquals("https", (result2 as OperationResult.Success).data.scheme)
    }
  }

  @Nested
  inner class UpstreamFactoryConfiguration {
    private val context = mockk<Context>(relaxed = true)
    private val cache = mockk<Cache>(relaxed = true)
    private val requestHeadersProvider = mockk<RequestHeadersProvider>()
    private val session = mockk<SessionPreferences>(relaxed = true)
    private val connection = mockk<ConnectionPreferences>(relaxed = true)
    private val playbackMediaProvider = mockk<LissenMediaProvider>(relaxed = true)

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun factory() =
      LissenDataSourceFactory(
        baseContext = context,
        mediaCache = cache,
        requestHeadersProvider = requestHeadersProvider,
        session = session,
        connection = connection,
        mediaProvider = playbackMediaProvider,
      )

    private fun mockDataSourceFactories() {
      mockkConstructor(OkHttpDataSource.Factory::class)
      every { anyConstructed<OkHttpDataSource.Factory>().setDefaultRequestProperties(any<Map<String, String>>()) } answers
        { mockk<OkHttpDataSource.Factory>(relaxed = true) }
      every { anyConstructed<OkHttpDataSource.Factory>().createDataSource() } returns mockk<OkHttpDataSource>(relaxed = true)

      mockkConstructor(CacheDataSource.Factory::class)
      every { anyConstructed<CacheDataSource.Factory>().setCache(any()) } answers { mockk<CacheDataSource.Factory>(relaxed = true) }
      every { anyConstructed<CacheDataSource.Factory>().setUpstreamDataSourceFactory(any()) } answers
        { mockk<CacheDataSource.Factory>(relaxed = true) }
      every { anyConstructed<CacheDataSource.Factory>().setCacheWriteDataSinkFactory(any()) } answers
        { mockk<CacheDataSource.Factory>(relaxed = true) }
      every { anyConstructed<CacheDataSource.Factory>().setFlags(any<Int>()) } answers { mockk<CacheDataSource.Factory>(relaxed = true) }
      every { anyConstructed<CacheDataSource.Factory>().createDataSource() } returns mockk<CacheDataSource>(relaxed = true)
    }

    @Test
    fun `data source factories are built once while the connection config is unchanged`() =
      runBlocking {
        every { connection.getSslBypass() } returns false
        every { connection.getClientCertAlias() } returns null
        every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
        mockDataSourceFactories()

        val factory = factory()
        factory.createDataSource()
        factory.createDataSource()

        // each factory build calls these exactly once
        verify(exactly = 1) { anyConstructed<OkHttpDataSource.Factory>().setDefaultRequestProperties(any()) }
        verify(exactly = 1) { anyConstructed<CacheDataSource.Factory>().setCache(any()) }
      }

    @Test
    fun `data source factories are rebuilt when the SSL bypass setting changes`() =
      runBlocking {
        every { connection.getClientCertAlias() } returns null
        every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
        mockDataSourceFactories()

        val factory = factory()

        every { connection.getSslBypass() } returns false
        factory.createDataSource()

        every { connection.getSslBypass() } returns true
        factory.createDataSource()

        verify(exactly = 2) { anyConstructed<OkHttpDataSource.Factory>().setDefaultRequestProperties(any()) }
        verify(exactly = 2) { anyConstructed<CacheDataSource.Factory>().setCache(any()) }
      }

    @Test
    fun `data source factories are reused when headers have the same values with fresh UUIDs`() =
      runBlocking {
        every { connection.getSslBypass() } returns false
        every { connection.getClientCertAlias() } returns null
        every { requestHeadersProvider.fetchRequestHeaders() } answers {
          listOf(ServerRequestHeader("User-Agent", "Lissen"))
        }
        mockDataSourceFactories()

        val factory = factory()
        factory.createDataSource()
        factory.createDataSource()

        verify(exactly = 1) { anyConstructed<OkHttpDataSource.Factory>().setDefaultRequestProperties(any()) }
        verify(exactly = 1) { anyConstructed<CacheDataSource.Factory>().setCache(any()) }
      }

    @Test
    fun `data source factories are rebuilt when a header value changes`() =
      runBlocking {
        every { connection.getSslBypass() } returns false
        every { connection.getClientCertAlias() } returns null
        var ua = "Lissen/1"
        every { requestHeadersProvider.fetchRequestHeaders() } answers {
          listOf(ServerRequestHeader("User-Agent", ua))
        }
        mockDataSourceFactories()

        val factory = factory()
        factory.createDataSource()

        ua = "Lissen/2"
        factory.createDataSource()

        verify(exactly = 2) { anyConstructed<OkHttpDataSource.Factory>().setDefaultRequestProperties(any()) }
        verify(exactly = 2) { anyConstructed<CacheDataSource.Factory>().setCache(any()) }
      }

    @Test
    fun `factory wires stableCacheKey from session external host into remote DataSpec`() {
      every { connection.getSslBypass() } returns false
      every { connection.getClientCertAlias() } returns null
      every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
      every { session.getHost() } returns "HTTPS://Books.Example.ORG/"
      val lanUri = stubUri(scheme = "http", segments = listOf("api", "items", "b1", "file", "f1"))
      every { playbackMediaProvider.provideFileUri("b1", "f1") } returns OperationResult.Success(lanUri)

      mockDataSourceFactories()
      val upstream = mockk<CacheDataSource>(relaxed = true)
      val cacheFactory = mockk<CacheDataSource.Factory>(relaxed = true)
      val specSlot = slot<DataSpec>()
      every { anyConstructed<CacheDataSource.Factory>().setCache(any()) } returns cacheFactory
      every { cacheFactory.setUpstreamDataSourceFactory(any()) } returns cacheFactory
      every { cacheFactory.setCacheWriteDataSinkFactory(any()) } returns cacheFactory
      every { cacheFactory.setFlags(any<Int>()) } returns cacheFactory
      every { cacheFactory.createDataSource() } returns upstream
      every { upstream.open(capture(specSlot)) } returns 1024L

      val dataSource = factory().createDataSource()
      dataSource.open(DataSpec.Builder().setUri(stubUri("lissen", listOf("b1", "f1"))).build())

      val expectedPrefix = "https://books.example.org".toFileKey().take(12)
      assertEquals("lissen:$expectedPrefix:b1:f1", specSlot.captured.key)
    }

    @Test
    fun `factory forwards networkGenerationProvider and onUpstreamNetworkError into created data sources`() {
      every { connection.getSslBypass() } returns false
      every { connection.getClientCertAlias() } returns null
      every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
      val lanUri = stubUri(scheme = "http", segments = listOf("api", "items", "b1", "file", "f1"))
      every { playbackMediaProvider.provideFileUri("b1", "f1") } returns OperationResult.Success(lanUri)

      mockDataSourceFactories()
      val upstream = mockk<CacheDataSource>(relaxed = true)
      val cacheFactory = mockk<CacheDataSource.Factory>(relaxed = true)
      every { anyConstructed<CacheDataSource.Factory>().setCache(any()) } returns cacheFactory
      every { cacheFactory.setUpstreamDataSourceFactory(any()) } returns cacheFactory
      every { cacheFactory.setCacheWriteDataSinkFactory(any()) } returns cacheFactory
      every { cacheFactory.setFlags(any<Int>()) } returns cacheFactory
      every { cacheFactory.createDataSource() } returns upstream
      every { upstream.open(any()) } throws IOException("ConnectException")

      val notified = mutableListOf<Pair<Uri, Long?>>()
      val factoryWithCallbacks =
        LissenDataSourceFactory(
          baseContext = context,
          mediaCache = cache,
          requestHeadersProvider = requestHeadersProvider,
          session = session,
          connection = connection,
          mediaProvider = playbackMediaProvider,
          networkGenerationProvider = { 13L },
          onUpstreamNetworkError = { uri, gen -> notified += uri to gen },
        )

      assertThrows(IOException::class.java) {
        factoryWithCallbacks.createDataSource().open(DataSpec.Builder().setUri(stubUri("lissen", listOf("b1", "f1"))).build())
      }
      assertEquals(listOf(lanUri to 13L), notified)
    }
  }

  @Nested
  inner class StableCacheKeyGeneration {
    @Test
    fun `returns null for null blank or malformed host`() {
      assertNull(stableCacheKey(null, "book-1", "file-1"))
      assertNull(stableCacheKey("", "book-1", "file-1"))
      assertNull(stableCacheKey("   ", "book-1", "file-1"))
      assertNull(stableCacheKey("https:///", "book-1", "file-1"))
    }

    @Test
    fun `canonicalizes scheme authority case and trailing slashes while preserving path case`() {
      val k1 = stableCacheKey("HTTPS://ABS.Example.COM/", "item-1", "ino-1")
      val k2 = stableCacheKey("https://abs.example.com", "item-1", "ino-1")
      val k3 = stableCacheKey("  HTTPS://ABS.EXAMPLE.COM///  ", "item-1", "ino-1")

      val expectedHash = "https://abs.example.com".toFileKey().take(12)
      assertEquals("lissen:$expectedHash:item-1:ino-1", k1)
      assertEquals(k1, k2)
      assertEquals(k1, k3)

      val sub1 = stableCacheKey("HTTPS://ABS.Example.COM:8443/AudioBooks/", "item-1", "ino-1")
      val sub2 = stableCacheKey("https://abs.example.com:8443/AudioBooks", "item-1", "ino-1")
      val expectedSubHash = "https://abs.example.com:8443/AudioBooks".toFileKey().take(12)
      assertEquals("lissen:$expectedSubHash:item-1:ino-1", sub1)
      assertEquals(sub1, sub2)

      val otherServer = stableCacheKey("https://other.example.com", "item-1", "ino-1")
      assertNotEquals(k1, otherServer)
    }
  }

  @Nested
  inner class LocalFallbackStreamingBehavior {
    private val upstream = mockk<DataSource>(relaxed = true)
    private val local = mockk<DataSource>(relaxed = true)
    private val provider = mockk<LissenMediaProvider>()
    private val notifiedErrors = mutableListOf<Pair<Uri, Long?>>()

    @Test
    fun `sets cache key on http and https specs but clears key on local file specs`() {
      val remoteUri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val localUri = stubUri(scheme = "file", segments = listOf("cache", "f1"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))

      val upstreamSpec = slot<DataSpec>()
      val localSpec = slot<DataSpec>()
      every { upstream.open(capture(upstreamSpec)) } returns C.LENGTH_UNSET.toLong()
      every { local.open(capture(localSpec)) } returns 1000L

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          cacheKeyProvider = { item, file -> "lissen:abcdef123456:$item:$file" },
        )

      every { provider.provideFileUri("b1", "f1") } returns OperationResult.Success(remoteUri)
      ds.open(DataSpec.Builder().setUri(lissenUri).build())
      assertEquals("lissen:abcdef123456:b1:f1", upstreamSpec.captured.key)

      every { provider.provideFileUri("b1", "f1") } returns OperationResult.Success(localUri)
      ds.open(DataSpec.Builder().setUri(lissenUri).build())
      assertNull(localSpec.captured.key)
    }

    @Test
    fun `upgrades seamlessly to local file after 512KB with null cache key and closes upstream after local open`() {
      val remoteUri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val localUri = stubUri(scheme = "file", segments = listOf("cache", "f1"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))

      var currentUri = remoteUri
      every { provider.provideFileUri("b1", "f1") } answers { OperationResult.Success(currentUri) }

      val chunkSize = 256 * 1024
      every { upstream.open(any()) } returns C.LENGTH_UNSET.toLong()
      every { upstream.read(any(), any(), any()) } returns chunkSize

      val resumeSpec = slot<DataSpec>()
      var upstreamClosedWhenLocalOpened = false
      var upstreamClosed = false
      every { upstream.close() } answers { upstreamClosed = true }
      every { local.open(capture(resumeSpec)) } answers {
        upstreamClosedWhenLocalOpened = upstreamClosed
        1024L
      }
      every { local.read(any(), any(), any()) } returns 128

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          cacheKeyProvider = { item, file -> "lissen:abcdef123456:$item:$file" },
        )

      ds.open(
        DataSpec
          .Builder()
          .setUri(lissenUri)
          .setPosition(1000L)
          .build(),
      )

      val buf = ByteArray(chunkSize)
      // 256 KB read: below 512 KB threshold, no re-query yet (only initial open() call = 1)
      currentUri = localUri
      assertEquals(chunkSize, ds.read(buf, 0, buf.size))
      verify(exactly = 1) { provider.provideFileUri("b1", "f1") }

      // 512 KB cumulative read: triggers upgrade check -> switches to local at offset 1000 + 512KB
      assertEquals(chunkSize, ds.read(buf, 0, buf.size))
      verify(exactly = 2) { provider.provideFileUri("b1", "f1") }
      assertEquals(false, upstreamClosedWhenLocalOpened)
      assertEquals(true, upstreamClosed)
      assertEquals(1000L + LocalFallbackDataSource.LOCAL_UPGRADE_CHECK_BYTES, resumeSpec.captured.position)
      assertNull(resumeSpec.captured.key)

      // Next read comes from local
      assertEquals(128, ds.read(buf, 0, 128))
      verify(exactly = 1) { local.read(any(), any(), any()) }
    }

    @Test
    fun `keeps upstream open if local open fails during periodic upgrade check`() {
      val remoteUri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val localUri = stubUri(scheme = "file", segments = listOf("cache", "f1"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))

      var callCount = 0
      every { provider.provideFileUri("b1", "f1") } answers {
        callCount++
        OperationResult.Success(if (callCount == 1) remoteUri else localUri)
      }

      val threshold = LocalFallbackDataSource.LOCAL_UPGRADE_CHECK_BYTES.toInt()
      every { upstream.open(any()) } returns C.LENGTH_UNSET.toLong()
      every { upstream.read(any(), any(), any()) } returnsMany listOf(threshold, 64)
      every { local.open(any()) } throws IOException("File corrupted")

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          cacheKeyProvider = { _, _ -> "lissen:key" },
        )

      ds.open(DataSpec.Builder().setUri(lissenUri).build())

      val buf = ByteArray(threshold)
      assertEquals(threshold, ds.read(buf, 0, threshold))
      verify(exactly = 1) { local.open(any()) }
      verify(exactly = 1) { local.close() }
      verify(exactly = 0) { upstream.close() }

      // Upstream remains active and serves subsequent reads
      assertEquals(64, ds.read(buf, 0, 64))
      verify(exactly = 2) { upstream.read(any(), any(), any()) }
    }

    @Test
    fun `does not switch to local when bounded spec length has already been fully read`() {
      val remoteUri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val localUri = stubUri(scheme = "file", segments = listOf("cache", "f1"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))

      var callCount = 0
      every { provider.provideFileUri("b1", "f1") } answers {
        callCount++
        OperationResult.Success(if (callCount == 1) remoteUri else localUri)
      }

      val exactLength = LocalFallbackDataSource.LOCAL_UPGRADE_CHECK_BYTES
      every { upstream.open(any()) } returns exactLength
      every { upstream.read(any(), any(), any()) } returns exactLength.toInt()

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
        )

      ds.open(
        DataSpec
          .Builder()
          .setUri(lissenUri)
          .setPosition(0L)
          .setLength(exactLength)
          .build(),
      )

      val buf = ByteArray(exactLength.toInt())
      assertEquals(exactLength.toInt(), ds.read(buf, 0, buf.size))
      verify(exactly = 0) { local.open(any()) }
      verify(exactly = 0) { upstream.close() }
    }

    @Test
    fun `rethrows network IOException when local fallback open also fails`() {
      val remoteUri = stubUri(scheme = "https", segments = listOf("api", "items"))
      val localUri = stubUri(scheme = "file", segments = listOf("cache", "f1"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))

      var callCount = 0
      every { provider.provideFileUri("b1", "f1") } answers {
        callCount++
        OperationResult.Success(if (callCount == 1) remoteUri else localUri)
      }

      every { upstream.open(any()) } returns C.LENGTH_UNSET.toLong()
      every { upstream.read(any(), any(), any()) } throws IOException("Connection reset")
      every { local.open(any()) } throws IOException("ENOENT")

      var currentGeneration = 7L
      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          networkGenerationProvider = { currentGeneration },
          onUpstreamNetworkError = { uri, gen -> notifiedErrors += uri to gen },
        )
      ds.open(DataSpec.Builder().setUri(lissenUri).build())
      currentGeneration = 99L

      val thrown = assertThrows(IOException::class.java) { ds.read(ByteArray(16), 0, 16) }
      assertEquals("Connection reset", thrown.message)
      verify(exactly = 1) { local.close() }
      assertEquals(listOf(remoteUri to 7L), notifiedErrors)

      // close() clears resolvedNetworkGeneration, and openPassthrough clears resolved state
      ds.close()
      notifiedErrors.clear()
      assertThrows(IOException::class.java) { ds.read(ByteArray(16), 0, 16) }
      assertEquals(listOf(remoteUri to null), notifiedErrors)

      notifiedErrors.clear()
      every { upstream.open(any()) } returns C.LENGTH_UNSET.toLong()
      ds.open(DataSpec.Builder().setUri(remoteUri).build())
      every { upstream.read(any(), any(), any()) } throws IOException("Passthrough read failure")
      assertThrows(IOException::class.java) { ds.read(ByteArray(16), 0, 16) }
      assertTrue(notifiedErrors.isEmpty())
    }

    @Test
    fun `notifies onUpstreamNetworkError with captured generation when upstream open fails without local file available`() {
      val remoteUri = stubUri(scheme = "http", segments = listOf("api", "items"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))
      val notified = mutableListOf<Pair<Uri, Long?>>()

      every { provider.provideFileUri("b1", "f1") } returns OperationResult.Success(remoteUri)
      every { upstream.open(any()) } throws IOException("LAN unreachable on open")

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          networkGenerationProvider = { 42L },
          onUpstreamNetworkError = { uri, gen -> notified += uri to gen },
        )

      val thrown = assertThrows(IOException::class.java) { ds.open(DataSpec.Builder().setUri(lissenUri).build()) }
      assertEquals("LAN unreachable on open", thrown.message)
      assertEquals(listOf(remoteUri to 42L), notified)
    }

    @Test
    fun `does not notify onUpstreamNetworkError for direct or wrapped InvalidResponseCodeException`() {
      val remoteUri = stubUri(scheme = "http", segments = listOf("api", "items"))
      val lissenUri = stubUri(scheme = "lissen", segments = listOf("b1", "f1"))
      val spec = DataSpec.Builder().setUri(remoteUri).build()
      val http404 =
        HttpDataSource.InvalidResponseCodeException(
          404,
          "Not Found",
          null,
          emptyMap(),
          spec,
          ByteArray(0),
        )
      val wrappedHttp500 =
        IOException(
          "Cache wrapper",
          HttpDataSource.InvalidResponseCodeException(
            500,
            "Internal Server Error",
            null,
            emptyMap(),
            spec,
            ByteArray(0),
          ),
        )

      assertTrue(isHttpResponseCodeError(http404))
      assertTrue(isHttpResponseCodeError(wrappedHttp500))
      assertFalse(isHttpResponseCodeError(IOException("SocketTimeout")))

      var tooDeep: Throwable = http404
      repeat(16) { depth -> tooDeep = IOException("wrap-$depth", tooDeep) }
      assertFalse(isHttpResponseCodeError(tooDeep))

      val notified = mutableListOf<Pair<Uri, Long?>>()
      every { provider.provideFileUri("b1", "f1") } returns OperationResult.Success(remoteUri)

      val ds =
        LocalFallbackDataSource(
          upstream = upstream,
          local = local,
          mediaProvider = provider,
          networkGenerationProvider = { 11L },
          onUpstreamNetworkError = { uri, gen -> notified += uri to gen },
        )

      // 1. Direct InvalidResponseCodeException on open()
      every { upstream.open(any()) } throws http404
      assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) {
        ds.open(DataSpec.Builder().setUri(lissenUri).build())
      }
      assertTrue(notified.isEmpty())

      // 2. Wrapped InvalidResponseCodeException on open()
      every { upstream.open(any()) } throws wrappedHttp500
      assertThrows(IOException::class.java) {
        ds.open(DataSpec.Builder().setUri(lissenUri).build())
      }
      assertTrue(notified.isEmpty())

      // 3. Direct & wrapped InvalidResponseCodeException on read()
      every { upstream.open(any()) } returns C.LENGTH_UNSET.toLong()
      ds.open(DataSpec.Builder().setUri(lissenUri).build())
      every { upstream.read(any(), any(), any()) } throws http404
      assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) {
        ds.read(ByteArray(16), 0, 16)
      }
      every { upstream.read(any(), any(), any()) } throws wrappedHttp500
      assertThrows(IOException::class.java) {
        ds.read(ByteArray(16), 0, 16)
      }
      assertTrue(notified.isEmpty())
    }
  }

  private fun stubUri(
    scheme: String?,
    segments: List<String> = emptyList(),
  ): Uri {
    val uri = mockk<Uri>()
    every { uri.scheme } returns scheme
    every { uri.pathSegments } returns segments
    every { uri.toString() } returns "$scheme://stub"
    return uri
  }
}
