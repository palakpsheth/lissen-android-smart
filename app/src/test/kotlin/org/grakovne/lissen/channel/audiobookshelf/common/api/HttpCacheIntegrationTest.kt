package org.grakovne.lissen.channel.audiobookshelf.common.api

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class HttpCacheIntegrationTest {
  private val server = MockWebServer()

  @TempDir
  lateinit var cacheDir: File

  private var online = true
  private var alternateHost = false
  private val refreshScope = RefreshScope()
  private lateinit var apiHttpCache: ApiHttpCache
  private lateinit var client: OkHttpClient

  @BeforeEach
  fun setUp() {
    server.start()
    apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "http_cache"), 10L * 1024 * 1024))
    client =
      OkHttpClient
        .Builder()
        .cache(apiHttpCache.cache)
        .addInterceptor(RefreshInterceptor(refreshScope))
        .addInterceptor(OfflineFallbackInterceptor(networkAvailable = { online }, hasAlternateHost = { alternateHost }))
        .addNetworkInterceptor(ResponseCacheInterceptor())
        .build()
  }

  @AfterEach
  fun tearDown() {
    try {
      server.close()
    } catch (_: Exception) {
      // Best-effort server cleanup.
    }
  }

  private fun request(
    path: String = "/api/libraries",
    bearerToken: String? = null,
  ) = Request
    .Builder()
    .url(server.url(path))
    .apply { bearerToken?.let { header("Authorization", "Bearer $it") } }
    .tag(Cacheable::class.java, Cacheable())
    .build()

  private fun ok(
    body: String = "body",
    cacheControl: String? = null,
    contentType: String? = "application/json; charset=utf-8",
  ) = MockResponse
    .Builder()
    .code(200)
    .addHeader("ETag", "W/\"v1\"")
    .apply { contentType?.let { addHeader("Content-Type", it) } }
    .apply { cacheControl?.let { addHeader("Cache-Control", it) } }
    .body(body)
    .build()

  @Test
  fun `second get is served from the disk cache without a network call`() =
    runBlocking {
      server.enqueue(ok())

      val first = client.newCall(request()).execute().use { it.body.string() }
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", first)
      assertEquals("body", second)
      assertEquals(1, server.requestCount)
    }

  @Test
  fun `authenticated get with weak etag caches on disk and revalidates with authorization`() =
    runBlocking {
      server.enqueue(ok(body = "authed"))
      server.enqueue(
        MockResponse
          .Builder()
          .code(304)
          .addHeader("ETag", "W/\"v1\"")
          .build(),
      )

      val first = client.newCall(request(bearerToken = "secret-token")).execute().use { it.body.string() }
      val cached = client.newCall(request(bearerToken = "secret-token")).execute().use { it.body.string() }
      assertEquals("authed", first)
      assertEquals("authed", cached)
      assertEquals(1, server.requestCount)

      val revalidated =
        refreshScope.revalidating {
          client.newCall(request(bearerToken = "secret-token")).execute().use { it.body.string() }
        }

      assertEquals("authed", revalidated)
      assertEquals(2, server.requestCount)
      val firstReq = server.takeRequest()
      val secondReq = server.takeRequest()
      assertEquals("Bearer secret-token", firstReq.headers["Authorization"])
      assertEquals("Bearer secret-token", secondReq.headers["Authorization"])
      assertEquals("W/\"v1\"", secondReq.headers["If-None-Match"])
    }

  @Test
  fun `metadata response gets a 3600 second cache control header`() =
    runBlocking {
      server.enqueue(ok())

      val response = client.newCall(request()).execute()
      response.use { assertEquals("private, max-age=3600", it.headers["Cache-Control"]) }
    }

  @Test
  fun `personalized response gets a 60 second cache control header`() =
    runBlocking {
      server.enqueue(ok())

      val response = client.newCall(request("/api/libraries/lib-1/personalized")).execute()
      response.use { assertEquals("private, max-age=60", it.headers["Cache-Control"]) }
    }

  @Test
  fun `expired entry revalidates with etag and returns the cached body`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      server.enqueue(
        MockResponse
          .Builder()
          .code(304)
          .addHeader("ETag", "W/\"v1\"")
          .build(),
      )

      client.newCall(request()).execute().use { it.body.string() }
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
      assertEquals(null, server.takeRequest().headers["If-None-Match"])
      assertEquals("W/\"v1\"", server.takeRequest().headers["If-None-Match"])
    }

  @Test
  fun `offline serves a stale cached response when network is unavailable`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      client.newCall(request()).execute().use { it.body.string() }

      online = false
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
      assertEquals(1, server.requestCount)
    }

  @Test
  fun `offline cache miss throws IOException`() {
    online = false
    assertThrows(IOException::class.java) { client.newCall(request()).execute() }
  }

  @Test
  fun `network failure falls back to the cached response`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      client.newCall(request()).execute().use { it.body.string() }
      server.close()

      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
    }

  @Test
  fun `network failure rethrows when alternate host is available`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      client.newCall(request()).execute().use { it.body.string() }
      alternateHost = true
      server.close()

      assertThrows(IOException::class.java) { client.newCall(request()).execute() }
    }

  @Test
  fun `refresh scope revalidates a fresh entry`() =
    runBlocking {
      server.enqueue(ok(body = "old"))
      server.enqueue(ok(body = "new"))

      client.newCall(request()).execute().use { it.body.string() }
      val refreshed = refreshScope.revalidating { client.newCall(request()).execute().use { it.body.string() } }

      assertEquals("new", refreshed)
      assertEquals(2, server.requestCount)
    }

  @Test
  fun `evicting progress paths removes progress entries while preserving metadata entries`() =
    runBlocking {
      server.enqueue(ok(body = "libs-1"))
      server.enqueue(ok(body = "series-items-1"))
      server.enqueue(ok(body = "me-1"))
      server.enqueue(ok(body = "prog-1"))
      server.enqueue(ok(body = "feed-1"))
      server.enqueue(ok(body = "progress-filtered-1"))

      client.newCall(request("/abs/api/libraries")).execute().use { it.body.string() }
      client
        .newCall(request("/abs/api/libraries/lib-1/items?filter=series.c2VyaWVzLTE%3D"))
        .execute()
        .use { it.body.string() }
      client.newCall(request("/abs/api/me")).execute().use { it.body.string() }
      client.newCall(request("/abs/api/me/progress/book-1")).execute().use { it.body.string() }
      client.newCall(request("/abs/api/libraries/lib-1/personalized")).execute().use { it.body.string() }
      val filteredResp =
        client
          .newCall(request("/abs/api/libraries/lib-1/items?filter=progress.bm90LWZpbmlzaGVk"))
          .execute()
      filteredResp.use {
        assertEquals("private, max-age=60", it.headers["Cache-Control"])
        assertEquals("progress-filtered-1", it.body.string())
      }
      assertEquals(6, server.requestCount)

      val removed = apiHttpCache.evictProgressPaths()
      assertEquals(4, removed)

      val libs = client.newCall(request("/abs/api/libraries")).execute().use { it.body.string() }
      val seriesItems =
        client
          .newCall(request("/abs/api/libraries/lib-1/items?filter=series.c2VyaWVzLTE%3D"))
          .execute()
          .use { it.body.string() }
      assertEquals("libs-1", libs)
      assertEquals("series-items-1", seriesItems)
      assertEquals(6, server.requestCount)

      server.enqueue(ok(body = "me-2"))
      server.enqueue(ok(body = "progress-filtered-2"))
      val me = client.newCall(request("/abs/api/me")).execute().use { it.body.string() }
      val filteredRefetched =
        client
          .newCall(request("/abs/api/libraries/lib-1/items?filter=progress.bm90LWZpbmlzaGVk"))
          .execute()
          .use { it.body.string() }
      assertEquals("me-2", me)
      assertEquals("progress-filtered-2", filteredRefetched)
      assertEquals(8, server.requestCount)
    }

  @Test
  fun `captive portal html and missing content-type are not stamped with synthetic cache control`() =
    runBlocking {
      server.enqueue(ok(body = "<html>Sign in to Wi-Fi</html>", contentType = "text/html; charset=utf-8"))
      server.enqueue(ok(body = """{"libraries":[]}""", contentType = "APPLICATION/JSON"))

      val portalResponse = client.newCall(request()).execute()
      portalResponse.use {
        assertNull(it.headers["Cache-Control"])
        assertEquals("<html>Sign in to Wi-Fi</html>", it.body.string())
      }

      val realResponse = client.newCall(request()).execute()
      realResponse.use {
        assertEquals("private, max-age=3600", it.headers["Cache-Control"])
        assertEquals("""{"libraries":[]}""", it.body.string())
      }
      assertEquals(2, server.requestCount)

      server.enqueue(ok(body = "no-content-type", contentType = null))
      val untypedResponse = client.newCall(request("/api/items/book-9")).execute()
      untypedResponse.use {
        assertNull(it.headers["Cache-Control"])
        assertEquals("no-content-type", it.body.string())
      }
    }

  @Test
  fun `evicting the cache forces the next call to hit the network`() =
    runBlocking {
      server.enqueue(ok(body = "first"))
      server.enqueue(ok(body = "second"))

      client.newCall(request()).execute().use { it.body.string() }
      apiHttpCache.evictAll()
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("second", second)
      assertEquals(2, server.requestCount)
    }

  @Test
  fun `no-store request bypasses offline and network-failure cache fallback`() =
    runBlocking {
      val path = "/api/me/progress/book-1"
      server.enqueue(ok(body = "stale"))
      server.enqueue(ok(body = "fresh"))

      client.newCall(request(path)).execute().use { it.body.string() }

      online = false
      val noStoreRequest =
        Request
          .Builder()
          .url(server.url(path))
          .header("Cache-Control", "no-store")
          .tag(Cacheable::class.java, Cacheable())
          .build()
      val live = client.newCall(noStoreRequest).execute().use { it.body.string() }
      assertEquals("fresh", live)
      assertEquals(2, server.requestCount)

      online = true
      server.close()
      assertThrows(IOException::class.java) { client.newCall(noStoreRequest).execute() }
      Unit
    }
}
