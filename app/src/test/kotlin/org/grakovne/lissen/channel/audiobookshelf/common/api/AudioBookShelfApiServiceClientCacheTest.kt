package org.grakovne.lissen.channel.audiobookshelf.common.api

import android.content.Context
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.common.client.AudiobookshelfApiClient
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LoginResponseConverter
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.domain.UserAccount
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AudioBookShelfApiServiceClientCacheTest {
  private val context = mockk<Context>(relaxed = true)
  private val hostProvider = mockk<AudiobookshelfHostProvider>()
  private val session = mockk<SessionPreferences>(relaxed = true)
  private val connection = mockk<ConnectionPreferences>(relaxed = true)
  private val requestHeadersProvider = mockk<RequestHeadersProvider>()
  private val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)

  @TempDir
  lateinit var tempDir: File

  private val factoryCalls = AtomicInteger(0)

  private lateinit var conditionalCache: ConditionalCache
  private lateinit var apiHttpCache: ApiHttpCache
  private lateinit var service: AudioBookShelfApiService

  @BeforeEach
  fun setup() {
    coEvery { hostProvider.resolveHost() } returns Host.external("https://example.org")
    every { hostProvider.invalidateInternalHost() } just Runs
    every { hostProvider.fallbackToExternalHost(any(), any()) } returns false
    every { hostProvider.hasAlternateHost() } returns false
    every { session.getHost() } returns "https://example.org"
    every { session.getAccessToken() } returns "access-token"
    every { connection.getSslBypass() } returns false
    every { connection.getClientCertAlias() } returns null
    every { networkService.isNetworkAvailable() } returns true
    every { requestHeadersProvider.fetchRequestHeaders() } answers {
      listOf(ServerRequestHeader("User-Agent", "Lissen"))
    }

    conditionalCache = ConditionalCache()
    apiHttpCache = ApiHttpCache(Cache(File(tempDir, "http_cache"), 10L * 1024 * 1024))

    service =
      AudioBookShelfApiService(
        context = context,
        hostProvider = hostProvider,
        session = session,
        connection = connection,
        requestHeadersProvider = requestHeadersProvider,
        loginResponseConverter = loginResponseConverter,
        conditionalCache = conditionalCache,
        networkService = networkService,
        apiHttpCache = apiHttpCache,
        refreshScope = RefreshScope(),
      )

    service.clientFactory = { _ ->
      factoryCalls.incrementAndGet()
      AudioBookShelfApiService.ChannelClients(
        api = mockk<AudiobookshelfApiClient>(),
        http = OkHttpClient.Builder().cache(apiHttpCache.cache).build(),
      )
    }
  }

  private suspend fun makeSuccessfulRequest() = service.makeRequest { Response.success("ok") }

  @Test
  fun `repeated requests reuse the same client despite fresh header identity`() =
    runTest {
      repeat(5) {
        assertTrue(makeSuccessfulRequest() is OperationResult.Success)
      }

      assertEquals(1, factoryCalls.get())
    }

  @Test
  fun `token refresh does not rebuild the client`() =
    runTest {
      makeSuccessfulRequest()

      every { session.getAccessToken() } returns "refreshed-token"
      makeSuccessfulRequest()

      assertEquals(1, factoryCalls.get())
    }

  @Test
  fun `host change rebuilds the client`() =
    runTest {
      makeSuccessfulRequest()

      coEvery { hostProvider.resolveHost() } returns Host.external("https://another.example.org")
      makeSuccessfulRequest()

      assertEquals(2, factoryCalls.get())
    }

  @Test
  fun `download client shares the cached api client instead of building its own`() =
    runTest {
      makeSuccessfulRequest()
      val downloadClient = service.provideHttpClient()

      makeSuccessfulRequest()

      assertSame(downloadClient, service.provideHttpClient())
      assertEquals(1, factoryCalls.get())
    }

  @Test
  fun `download client does not use the api http cache and sets 30s read and 20s connect timeouts`() =
    runTest {
      makeSuccessfulRequest()
      val downloadClient = service.provideHttpClient()
      assertNotNull(downloadClient)
      assertNull(downloadClient?.cache)
      assertEquals(30_000, downloadClient?.readTimeoutMillis)
      assertEquals(20_000, downloadClient?.connectTimeoutMillis)
    }

  @Test
  fun `real createClients caches api calls on disk bypasses ConditionalCache and isolates downloadHttp`() =
    runTest {
      val server = MockWebServer()
      server.start()
      try {
        coEvery { hostProvider.resolveHost() } returns Host.external(server.url("/").toString())
        val realService =
          AudioBookShelfApiService(
            context = context,
            hostProvider = hostProvider,
            session = session,
            connection = connection,
            requestHeadersProvider = requestHeadersProvider,
            loginResponseConverter = loginResponseConverter,
            conditionalCache = conditionalCache,
            networkService = networkService,
            apiHttpCache = apiHttpCache,
            refreshScope = RefreshScope(),
          )

        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .addHeader("ETag", "W/\"libs-v1\"")
            .body("""{"libraries":[{"id":"lib-1","name":"Books","mediaType":"book","displayOrder":1}]}""")
            .build(),
        )
        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("ETag", "W/\"audio-v1\"")
            .body("audio-bytes")
            .build(),
        )

        val first = realService.makeRequest { it.fetchLibraries() }
        val second = realService.makeRequest { it.fetchLibraries() }
        assertTrue(first is OperationResult.Success)
        assertEquals(first, second)
        assertEquals(1, server.requestCount)
        assertNull(conditionalCache.value<Any?>("fetchLibraries ${server.url("/api/libraries")}"))

        val downloadClient = realService.provideHttpClient()!!
        assertNull(downloadClient.cache)
        assertEquals(30_000, downloadClient.readTimeoutMillis)
        assertEquals(20_000, downloadClient.connectTimeoutMillis)
        val audioUrl = server.url("/api/items/book-1/file/f0")
        val audioBody =
          withContext(Dispatchers.IO) {
            downloadClient
              .newCall(
                Request
                  .Builder()
                  .url(audioUrl)
                  .tag(Cacheable::class.java, Cacheable())
                  .build(),
              ).execute()
              .use { it.body.string() }
          }
        assertEquals("audio-bytes", audioBody)
        val cachedUrls = mutableListOf<String>()
        val it = apiHttpCache.cache.urls()
        while (it.hasNext()) cachedUrls += it.next()
        assertFalse(cachedUrls.contains(audioUrl.toString()))
      } finally {
        try {
          server.close()
        } catch (_: Throwable) {
          // Best-effort server cleanup.
        }
      }
    }

  @Test
  fun `fetchPersonalizedFeed caches with weak ETag revalidates on refresh and evicts as progress`() =
    runTest {
      val server = MockWebServer()
      server.start()
      try {
        val refreshScope = RefreshScope()
        coEvery { hostProvider.resolveHost() } returns Host.external(server.url("/").toString())
        val realService =
          AudioBookShelfApiService(
            context = context,
            hostProvider = hostProvider,
            session = session,
            connection = connection,
            requestHeadersProvider = requestHeadersProvider,
            loginResponseConverter = loginResponseConverter,
            conditionalCache = conditionalCache,
            networkService = networkService,
            apiHttpCache = apiHttpCache,
            refreshScope = refreshScope,
          )

        val feedV1 =
          """
          [
            {
              "id": "continue-listening",
              "labelStringKey": "LabelContinueListening",
              "entities": [
                {
                  "id": "book-1",
                  "libraryId": "lib-1",
                  "media": {
                    "id": "book-1",
                    "metadata": {
                      "title": "A Sleepy Hollow Journey",
                      "seriesName": "Midnight Tales #1",
                      "authorName": "Washington Irving"
                    }
                  }
                }
              ]
            }
          ]
          """.trimIndent()
        val feedV2 =
          """
          [
            {
              "id": "continue-listening",
              "labelStringKey": "LabelContinueListening",
              "entities": [
                {
                  "id": "book-5",
                  "libraryId": "lib-1",
                  "media": {
                    "id": "book-5",
                    "metadata": {
                      "title": "Solo Drift Chronicles",
                      "seriesName": "",
                      "authorName": "Morgan Hale"
                    }
                  }
                }
              ]
            }
          ]
          """.trimIndent()

        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader("ETag", "W/\"feed-v1\"")
            .body(feedV1)
            .build(),
        )
        server.enqueue(
          MockResponse
            .Builder()
            .code(304)
            .addHeader("ETag", "W/\"feed-v1\"")
            .build(),
        )
        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader("ETag", "W/\"feed-v2\"")
            .body(feedV2)
            .build(),
        )

        val first = realService.makeRequest { it.fetchPersonalizedFeed("lib-1") }
        val cached = realService.makeRequest { it.fetchPersonalizedFeed("lib-1") }
        assertTrue(first is OperationResult.Success)
        assertEquals(first, cached)
        assertEquals(1, server.requestCount)
        assertEquals(
          "book-1",
          (first as OperationResult.Success)
            .data
            .single()
            .entities
            .single()
            .id,
        )

        val revalidated =
          refreshScope.revalidating {
            realService.makeRequest { it.fetchPersonalizedFeed("lib-1") }
          }
        assertEquals(first, revalidated)
        assertEquals(2, server.requestCount)
        assertNull(server.takeRequest().headers["If-None-Match"])
        assertEquals("W/\"feed-v1\"", server.takeRequest().headers["If-None-Match"])

        val evicted = apiHttpCache.evictProgressPaths()
        assertEquals(1, evicted)

        val refetched = realService.makeRequest { it.fetchPersonalizedFeed("lib-1") }
        assertTrue(refetched is OperationResult.Success)
        assertEquals(3, server.requestCount)
        assertNull(server.takeRequest().headers["If-None-Match"])
        assertEquals(
          "book-5",
          (refetched as OperationResult.Success)
            .data
            .single()
            .entities
            .single()
            .id,
        )
      } finally {
        try {
          server.close()
        } catch (_: Throwable) {
          // Best-effort server cleanup.
        }
      }
    }

  @Test
  fun `refreshAccessToken refreshes via api and returns false when refresh token is missing`() =
    runTest {
      val api = mockk<AudiobookshelfApiClient>()
      service.clientFactory = { _ ->
        AudioBookShelfApiService.ChannelClients(
          api = api,
          http = OkHttpClient.Builder().cache(apiHttpCache.cache).build(),
        )
      }

      every { session.getRefreshToken() } returns null
      assertFalse(service.refreshAccessToken())

      var currentAccess = "expired-access"
      every { session.getAccessToken() } answers { currentAccess }
      every { session.getRefreshToken() } returns "refresh-1"
      every { session.saveAccessToken(any()) } answers { currentAccess = firstArg() }
      coEvery { api.refreshToken("refresh-1") } returns Response.success(mockk(relaxed = true))
      every { loginResponseConverter.apply(any()) } returns
        UserAccount(
          token = "new-token",
          accessToken = "new-access",
          refreshToken = "refresh-2",
          username = "u1",
          preferredLibraryId = "lib1",
        )

      assertTrue(service.refreshAccessToken())
      assertEquals("new-access", currentAccess)
    }

  @Test
  fun `concurrent requests create the client exactly once`() =
    runTest {
      withContext(Dispatchers.Default) {
        (1..16)
          .map { async { makeSuccessfulRequest() } }
          .awaitAll()
      }

      assertEquals(1, factoryCalls.get())
    }

  @Test
  fun `idempotent request falls back to external host on NetworkError and retries once including 401 token refresh`() =
    runTest {
      val internalHost = Host.internal("http://192.168.1.5:13378/")
      val externalHost = Host.external("https://example.org")
      var currentHost = internalHost
      var alternateAvailable = true

      coEvery { hostProvider.resolveHost() } answers { currentHost }
      every { hostProvider.hasAlternateHost() } answers { alternateAvailable }
      every { hostProvider.fallbackToExternalHost(any(), any()) } answers {
        currentHost = externalHost
        alternateAvailable = false
        true
      }

      val internalApi = mockk<AudiobookshelfApiClient>()
      val externalApi = mockk<AudiobookshelfApiClient>()
      service.clientFactory = { resolved ->
        AudioBookShelfApiService.ChannelClients(
          api = if (resolved == internalHost) internalApi else externalApi,
          http = OkHttpClient.Builder().cache(apiHttpCache.cache).build(),
        )
      }

      var currentAccess = "stale-token"
      every { session.getAccessToken() } answers { currentAccess }
      every { session.getRefreshToken() } returns "refresh-1"
      every { session.saveAccessToken(any()) } answers { currentAccess = firstArg() }

      coEvery { internalApi.fetchServerStatus() } throws IOException("LAN unreachable")
      var externalCalls = 0
      coEvery { externalApi.fetchServerStatus() } coAnswers {
        externalCalls++
        if (externalCalls == 1) {
          Response.error(401, "".toResponseBody())
        } else {
          Response.success(mockk(relaxed = true))
        }
      }
      coEvery { externalApi.refreshToken("refresh-1") } returns Response.success(mockk(relaxed = true))
      every { loginResponseConverter.apply(any()) } returns
        UserAccount(
          token = "t",
          accessToken = "fresh-token",
          refreshToken = "refresh-2",
          username = "u1",
          preferredLibraryId = "lib1",
        )

      val result = service.makeRequest(idempotent = true) { it.fetchServerStatus() }

      assertTrue(result is OperationResult.Success)
      assertEquals(externalHost, currentHost)
      assertEquals("fresh-token", currentAccess)
      assertEquals(2, externalCalls)
      verify(exactly = 1) { hostProvider.fallbackToExternalHost(internalHost, any()) }
      verify(exactly = 0) { hostProvider.invalidateInternalHost() }
    }

  @Test
  fun `idempotent request does not retry dead internal host when fallbackToExternalHost returns false`() =
    runTest {
      val internalHost = Host.internal("http://192.168.1.5:13378/")
      coEvery { hostProvider.resolveHost() } returns internalHost
      every { hostProvider.hasAlternateHost() } returns true
      every { hostProvider.fallbackToExternalHost(internalHost, any()) } returns false

      var calls = 0
      val result =
        service.makeRequest<String>(idempotent = true) {
          calls++
          throw IOException("offline LAN miss")
        }

      assertEquals(OperationResult.Error<String>(OperationError.NetworkError), result)
      assertEquals(1, calls)
      verify(exactly = 1) { hostProvider.fallbackToExternalHost(internalHost, any()) }
    }

  @Test
  fun `createClients binds hasAlternateHost to INTERNAL resolvedHost so parallel LAN failures fail over to external`() =
    runTest {
      val deadLanServer = MockWebServer()
      deadLanServer.start()
      val lanUrl = deadLanServer.url("/").toString()
      val externalServer = MockWebServer()
      externalServer.start()
      val externalUrl = externalServer.url("/").toString()

      try {
        every { session.getHost() } returns externalUrl
        var currentHost = Host.internal(lanUrl)
        var alternateAvailable = true
        coEvery { hostProvider.resolveHost() } answers { currentHost }
        every { hostProvider.hasAlternateHost() } answers { alternateAvailable }
        every { hostProvider.fallbackToExternalHost(any(), any()) } answers {
          currentHost = Host.external(externalUrl)
          alternateAvailable = false
          true
        }

        val realService =
          AudioBookShelfApiService(
            context = context,
            hostProvider = hostProvider,
            session = session,
            connection = connection,
            requestHeadersProvider = requestHeadersProvider,
            loginResponseConverter = loginResponseConverter,
            conditionalCache = conditionalCache,
            networkService = networkService,
            apiHttpCache = apiHttpCache,
            refreshScope = RefreshScope(),
          )

        // Seed an old response into the shared disk HTTP cache under the LAN URL
        deadLanServer.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .addHeader("Cache-Control", "private, max-age=1")
            .body("""{"libraries":[{"id":"stale-lan-cache","name":"Stale","mediaType":"book","displayOrder":1}]}""")
            .build(),
        )
        val seeded = realService.makeRequest(idempotent = true) { it.fetchLibraries() }
        assertTrue(seeded is OperationResult.Success)
        deadLanServer.close()

        // Simulate sibling 1 flipping hasAlternateHost() -> false while sibling 2 uses cached INTERNAL client
        alternateAvailable = false

        externalServer.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body("""{"libraries":[{"id":"live-external","name":"Live External","mediaType":"book","displayOrder":1}]}""")
            .build(),
        )

        val refreshScope = RefreshScope()
        val freshService =
          AudioBookShelfApiService(
            context = context,
            hostProvider = hostProvider,
            session = session,
            connection = connection,
            requestHeadersProvider = requestHeadersProvider,
            loginResponseConverter = loginResponseConverter,
            conditionalCache = conditionalCache,
            networkService = networkService,
            apiHttpCache = apiHttpCache,
            refreshScope = refreshScope,
          )
        currentHost = Host.internal(lanUrl)
        // Even if hostProvider.hasAlternateHost() was already flipped to false by a concurrent request,
        // the INTERNAL client's OfflineFallbackInterceptor must rethrow IOException so executeWithRetry fails over to external!
        alternateAvailable = false

        val failover = refreshScope.revalidating { freshService.makeRequest(idempotent = true) { it.fetchLibraries() } }
        assertTrue(failover is OperationResult.Success, "Expected failover to live external, got $failover")
        assertEquals(
          "live-external",
          (failover as OperationResult.Success)
            .data
            .libraries
            .single()
            .id,
        )
      } finally {
        try {
          deadLanServer.close()
        } catch (_: Throwable) {
          // Best-effort server cleanup.
        }
        try {
          externalServer.close()
        } catch (_: Throwable) {
          // Best-effort server cleanup.
        }
      }
    }

  @Test
  fun `non-idempotent request pins external host on NetworkError without replaying the call`() =
    runTest {
      val internalHost = Host.internal("http://192.168.1.5:13378/")
      val externalHost = Host.external("https://example.org")
      var currentHost = internalHost
      var alternateAvailable = true

      coEvery { hostProvider.resolveHost() } answers { currentHost }
      every { hostProvider.hasAlternateHost() } answers { alternateAvailable }
      every { hostProvider.fallbackToExternalHost(any(), any()) } answers {
        currentHost = externalHost
        alternateAvailable = false
        true
      }

      var calls = 0
      val result =
        service.makeRequest<String> {
          calls++
          throw IOException("LAN write broken")
        }

      assertEquals(OperationResult.Error<String>(OperationError.NetworkError), result)
      assertEquals(1, calls)
      assertEquals(externalHost, currentHost)
      verify(exactly = 1) { hostProvider.fallbackToExternalHost(internalHost, any()) }
    }
}
