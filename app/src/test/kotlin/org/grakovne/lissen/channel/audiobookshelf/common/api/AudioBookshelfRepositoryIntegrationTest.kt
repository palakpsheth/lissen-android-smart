package org.grakovne.lissen.channel.audiobookshelf.common.api

import android.content.Context
import android.os.StatFs
import com.squareup.moshi.Moshi
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.common.client.AudiobookshelfApiClient
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LoginResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.model.metadata.LibrariesResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.ProgressSyncRequest
import org.grakovne.lissen.channel.common.ApiClient
import org.grakovne.lissen.channel.common.LibraryFilters
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File

/** Real Retrofit, Moshi and OkHttp against [MockWebServer]. */
class AudioBookshelfRepositoryIntegrationTest {
  private val server = MockWebServer()

  @TempDir
  lateinit var cacheDir: File

  private val context = mockk<Context>(relaxed = true)
  private val hostProvider = mockk<AudiobookshelfHostProvider>()
  private val session = mockk<SessionPreferences>(relaxed = true)
  private val connection = mockk<ConnectionPreferences>(relaxed = true)
  private val requestHeadersProvider = mockk<RequestHeadersProvider>()
  private val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val refreshScope = RefreshScope()

  private lateinit var service: AudioBookShelfApiService
  private lateinit var repository: AudioBookshelfRepository

  @BeforeEach
  fun setUp() {
    server.start()

    every { context.cacheDir } returns this@AudioBookshelfRepositoryIntegrationTest.cacheDir
    coEvery { hostProvider.resolveHost() } returns Host.external(server.url("").toString())
    every { hostProvider.invalidateInternalHost() } just Runs
    every { session.getAccessToken() } returns "token"
    every { connection.getSslBypass() } returns false
    every { connection.getClientCertAlias() } returns null
    every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
    every { networkService.isNetworkAvailable() } returns true

    service =
      AudioBookShelfApiService(
        context = context,
        hostProvider = hostProvider,
        session = session,
        connection = connection,
        requestHeadersProvider = requestHeadersProvider,
        loginResponseConverter = loginResponseConverter,
        conditionalCache = ConditionalCache(),
        networkService = networkService,
        apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "http_cache"), 10L * 1024 * 1024)),
        refreshScope = refreshScope,
      )

    val http = OkHttpClient.Builder().build()

    val api =
      Retrofit
        .Builder()
        .baseUrl(server.url(""))
        .client(http)
        .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().build()))
        .build()
        .create(AudiobookshelfApiClient::class.java)

    service.clientFactory = { _ -> AudioBookShelfApiService.ChannelClients(api = api, http = http) }

    repository = AudioBookshelfRepository(context, service, networkService, refreshScope)
  }

  @AfterEach
  fun tearDown() {
    try {
      server.close()
    } catch (_: Exception) {
      // Best-effort server cleanup.
    }
    unmockkAll()
  }

  @Test
  fun `fetchLibraries maps the payload`() =
    runBlocking {
      server.enqueue(
        json(
          """{"libraries":[{"id":"b","name":"Books","mediaType":"book","displayOrder":2},{"id":"a","name":"Audio","mediaType":"book","displayOrder":1}]}""",
        ),
      )

      val result = repository.fetchLibraries()

      assertEquals("/api/libraries", server.takeRequest().url.encodedPath)
      val success = result as OperationResult.Success
      assertEquals(listOf("b", "a"), success.data.libraries.map { it.id })
    }

  @Test
  fun `fetchLibraries maps status codes to operation errors`() =
    runBlocking {
      every { session.getRefreshToken() } returns null

      server.enqueue(MockResponse.Builder().code(404).build())
      server.enqueue(MockResponse.Builder().code(500).build())
      server.enqueue(MockResponse.Builder().code(401).build())
      server.enqueue(MockResponse.Builder().code(401).build())

      assertEquals(OperationResult.Error<LibrariesResponse>(OperationError.NotFoundError), repository.fetchLibraries())
      assertEquals(OperationResult.Error<LibrariesResponse>(OperationError.HttpError(500)), repository.fetchLibraries())
      assertEquals(OperationResult.Error<LibrariesResponse>(OperationError.Unauthorized), repository.fetchLibraries())
    }

  @Test
  fun `progressVersion advances online only on first load, revalidation, or invalidation and stays stable offline`() =
    runBlocking {
      suspend fun requestedVersion(
        repo: AudioBookshelfRepository = repository,
        filter: String?,
        page: Int = 0,
      ): String? {
        server.enqueue(json("""{"results":[],"page":0,"total":0}"""))
        repo.fetchLibraryItems("lib-1", 20, page, "title", "0", filter)
        return server.takeRequest().url.queryParameter("progressVersion")
      }
      val byProgress = encodeLibraryFilter(LibraryFilters.PROGRESS, LibraryFilters.NOT_FINISHED)

      val loaded = requestedVersion(filter = byProgress)
      assertNotNull(loaded)
      assertEquals(loaded, requestedVersion(filter = byProgress, page = 1))
      assertEquals(loaded, requestedVersion(filter = byProgress))

      val revalidated = refreshScope.revalidating { requestedVersion(filter = byProgress) }
      assertNotNull(revalidated)
      assertNotEquals(loaded, revalidated)

      repository.invalidateProgressVersion()
      val afterInvalidate = requestedVersion(filter = byProgress)
      assertNotNull(afterInvalidate)
      assertNotEquals(revalidated, afterInvalidate)

      every { networkService.isNetworkAvailable() } returns false
      repository.invalidateProgressVersion()
      assertEquals(afterInvalidate, refreshScope.revalidating { requestedVersion(filter = byProgress) })

      val coldOfflineRepo = AudioBookshelfRepository(context, service, networkService, refreshScope)
      assertNull(requestedVersion(repo = coldOfflineRepo, filter = byProgress))

      every { networkService.isNetworkAvailable() } returns true
      val backOnline = requestedVersion(filter = byProgress)
      assertNotNull(backOnline)
      assertNotEquals(afterInvalidate, backOnline)

      assertNull(requestedVersion(filter = null))
      assertNull(requestedVersion(filter = encodeLibraryFilter(LibraryFilters.GENRES, "Fantasy")))
    }

  @Test
  fun `updateMediaProgress patches only the given fields and accepts a plain text answer`() =
    runBlocking {
      repeat(3) {
        server.enqueue(
          MockResponse
            .Builder()
            .code(200)
            .body("OK")
            .build(),
        )
      }

      val finished = repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = false))
      repository.updateMediaProgress("b1", UpdateMediaProgressRequest(currentTime = 25.0, progress = 0.25))
      repository.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = true, finishedAt = 1_700_000_000_000))

      assertEquals(OperationResult.Success(Unit), finished)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("/api/me/progress/b1", request.url.encodedPath)
      assertEquals("""{"isFinished":false}""", request.body?.utf8())
      assertEquals("""{"currentTime":25.0,"progress":0.25}""", server.takeRequest().body?.utf8())
      assertEquals("""{"isFinished":true,"finishedAt":1700000000000}""", server.takeRequest().body?.utf8())
    }

  @Test
  fun `fetchLibraryItemProgressUncached sends Cache-Control no-store and maps the progress`() =
    runBlocking {
      server.enqueue(
        json("""{"id":"mp-1","libraryItemId":"b1","currentTime":42.5,"isFinished":true,"lastUpdate":1700000000000,"progress":0.5}"""),
      )

      val result = repository.fetchLibraryItemProgressUncached("b1")

      val request = server.takeRequest()
      assertEquals("GET", request.method)
      assertEquals("/api/me/progress/b1", request.url.encodedPath)
      assertEquals("no-store", request.headers["Cache-Control"])
      val success = result as OperationResult.Success
      assertEquals("mp-1", success.data.id)
      assertEquals(42.5, success.data.currentTime)
      assertTrue(success.data.isFinished)
      assertEquals(1_700_000_000_000L, success.data.lastUpdate)
    }

  @Test
  fun `fetchServerStatus reads the version from the unauthenticated status endpoint`() =
    runBlocking {
      server.enqueue(
        json("""{"app":"audiobookshelf","serverVersion":"3.0.0","isInit":true,"language":"ru","authMethods":["local"]}"""),
      )

      val result = repository.fetchServerStatus()

      assertEquals("/status", server.takeRequest().url.encodedPath)
      val success = result as OperationResult.Success
      assertEquals("3.0.0", success.data.serverVersion)
    }

  @Test
  fun `fetchBookCover stores the response body in a cache file`() =
    runBlocking {
      mockDisk(availableBytes = 10L * 1024 * 1024 * 1024)
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .body("cover-bytes")
          .build(),
      )

      val result = repository.fetchBookCover("book-1", null)

      assertEquals("/api/items/book-1/cover", server.takeRequest().url.encodedPath)
      val success = result as OperationResult.Success
      assertEquals("cover-bytes", success.data.readText())
      assertTrue(success.data.delete())
    }

  @Test
  fun `fetchBookCover refuses a body larger than the free disk space`() =
    runBlocking {
      mockDisk(availableBytes = 1)
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .body("cover-bytes")
          .build(),
      )

      val result = repository.fetchBookCover("book-1", null)

      assertEquals(OperationResult.Error<File>(OperationError.InternalError, "not enough disk space"), result)
    }

  @Test
  fun `fetchBookCover maps a missing cover to not found`() =
    runBlocking {
      server.enqueue(MockResponse.Builder().code(404).build())

      assertEquals(OperationResult.Error<File>(OperationError.NotFoundError), repository.fetchBookCover("book-1", null))
    }

  @Test
  fun `fetchBookmarks uses the per-item endpoint, not the whole user state`() =
    runBlocking {
      server.enqueue(
        json("""{"bookmarks":[{"libraryItemId":"book-1","time":42.0,"title":"My mark","createdAt":2000}]}"""),
      )

      val result = repository.fetchBookmarks("book-1")

      assertEquals("/api/me/bookmarks/book-1", server.takeRequest().url.encodedPath)
      val success = result as OperationResult.Success
      assertEquals(listOf("My mark"), success.data.bookmarks.map { it.title })
    }

  @Test
  fun `fetchBookmarks treats a missing item as an empty bookmark list`() =
    runBlocking {
      server.enqueue(MockResponse.Builder().code(404).build())

      assertEquals(
        OperationResult.Success(
          org.grakovne.lissen.channel.audiobookshelf.common.model.bookmark
            .BookmarksResponse(emptyList()),
        ),
        repository.fetchBookmarks("unknown-item"),
      )
    }

  @Test
  fun `fetchAuthorImage stores the response body in a cache file`() =
    runBlocking {
      mockDisk(availableBytes = 10L * 1024 * 1024 * 1024)
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .body("author-bytes")
          .build(),
      )

      val result = repository.fetchAuthorImage("author-1", null)

      val success = result as OperationResult.Success
      assertEquals("author-bytes", success.data.readText())
      assertTrue(success.data.delete())
    }

  @Test
  fun `updateMediaProgress sends a PATCH with the payload`() =
    runBlocking {
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .addHeader("Content-Type", "text/plain")
          .body("OK")
          .build(),
      )

      val result = repository.updateMediaProgress("book-1", UpdateMediaProgressRequest(isFinished = true))

      assertTrue(result is OperationResult.Success)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("/api/me/progress/book-1", request.url.encodedPath)
      assertTrue(request.body!!.utf8().contains("\"isFinished\":true"))
      assertFalse(request.body!!.utf8().contains("currentTime"))
    }

  @Test
  fun `batchUpdateMediaProgress PATCHes the batch endpoint and short-circuits empty lists`() =
    runBlocking {
      assertEquals(OperationResult.Success(Unit), repository.batchUpdateMediaProgress(emptyList()))
      assertEquals(0, server.requestCount)

      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .addHeader("Content-Type", "text/plain")
          .body("OK")
          .build(),
      )

      val result =
        repository.batchUpdateMediaProgress(
          listOf(
            UpdateMediaProgressRequest(libraryItemId = "book-1", isFinished = true),
            UpdateMediaProgressRequest(libraryItemId = "book-2", currentTime = 0.0, progress = 0.0),
          ),
        )

      assertTrue(result is OperationResult.Success)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("/api/me/progress/batch/update", request.url.encodedPath)
      assertTrue(request.body!!.utf8().contains("book-2"))
    }

  @Test
  fun `deleteMediaProgress sends DELETE and treats 404 as success`() =
    runBlocking {
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .addHeader("Content-Type", "text/plain")
          .body("OK")
          .build(),
      )
      server.enqueue(MockResponse.Builder().code(404).build())
      server.enqueue(MockResponse.Builder().code(500).build())

      assertEquals(OperationResult.Success(Unit), repository.deleteMediaProgress("prog-1"))
      val deleteReq = server.takeRequest()
      assertEquals("DELETE", deleteReq.method)
      assertEquals("/api/me/progress/prog-1", deleteReq.url.encodedPath)

      assertEquals(OperationResult.Success(Unit), repository.deleteMediaProgress("prog-missing"))
      server.takeRequest()

      assertEquals(OperationResult.Error<Unit>(OperationError.HttpError(500)), repository.deleteMediaProgress("prog-err"))
    }

  @Test
  fun `publishLibraryItemProgress invalidates progressVersion and failed refresh falls back to committed version`() =
    runBlocking {
      var online = true
      every { networkService.isNetworkAvailable() } answers { online }
      every { hostProvider.hasAlternateHost() } returns false
      val diskCache = Cache(File(cacheDir, "fallback_http_cache"), 10L * 1024 * 1024)
      val cachedService =
        AudioBookShelfApiService(
          context = context,
          hostProvider = hostProvider,
          session = session,
          connection = connection,
          requestHeadersProvider = requestHeadersProvider,
          loginResponseConverter = loginResponseConverter,
          conditionalCache = ConditionalCache(),
          networkService = networkService,
          apiHttpCache = ApiHttpCache(diskCache),
          refreshScope = refreshScope,
        )
      cachedService.clientFactory = { resolvedHost ->
        val apiClient =
          ApiClient(
            host = resolvedHost!!.url,
            requestHeaders = emptyList(),
            session = session,
            connection = connection,
            context = context,
            cache = diskCache,
            refreshScope = refreshScope,
            networkAvailable = { online },
            hasAlternateHost = { false },
            cacheResponses = true,
          )
        AudioBookShelfApiService.ChannelClients(
          api = apiClient.retrofit!!.create(AudiobookshelfApiClient::class.java),
          http = apiClient.httpClient,
        )
      }
      val cachedRepo = AudioBookshelfRepository(context, cachedService, networkService, refreshScope)
      val byProgress = encodeLibraryFilter(LibraryFilters.PROGRESS, LibraryFilters.NOT_FINISHED)

      // 1. Initial online load commits v1 and caches response in disk cache
      server.enqueue(json("""{"results":[],"page":0,"total":11}"""))
      val firstLoad = cachedRepo.fetchLibraryItems("lib-1", 20, 0, "title", "0", byProgress)
      assertEquals(11, (firstLoad as OperationResult.Success).data.total)
      val v1 = server.takeRequest().url.queryParameter("progressVersion")
      assertNotNull(v1)

      // 2. publishLibraryItemProgress invalidates progressVersion on success
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .body("{}")
          .build(),
      )
      assertEquals(
        OperationResult.Success(Unit),
        cachedRepo.publishLibraryItemProgress("sess-1", ProgressSyncRequest(timeListened = 5.0, currentTime = 100.0)),
      )
      assertEquals("/api/session/sess-1/sync", server.takeRequest().url.encodedPath)

      server.enqueue(json("""{"results":[],"page":0,"total":7}"""))
      val afterPublish = cachedRepo.fetchLibraryItems("lib-1", 20, 0, "title", "0", byProgress)
      assertEquals(7, (afterPublish as OperationResult.Success).data.total)
      val v2 = server.takeRequest().url.queryParameter("progressVersion")
      assertNotNull(v2)
      assertNotEquals(v1, v2)

      // 3. Failed 503 refresh must NOT commit a bumped candidate version
      server.enqueue(MockResponse.Builder().code(503).build())
      val failedRefresh =
        refreshScope.revalidating {
          cachedRepo.fetchLibraryItems("lib-1", 20, 0, "title", "0", byProgress)
        }
      assertEquals(OperationResult.Error<Any>(OperationError.HttpError(503)), failedRefresh)
      val attempted503Version = server.takeRequest().url.queryParameter("progressVersion")
      assertNotEquals(v2, attempted503Version)

      // Offline load right after failed 503 refresh still hits disk cache under committed v2
      online = false
      val offlineHit = cachedRepo.fetchLibraryItems("lib-1", 20, 0, "title", "0", byProgress)
      assertEquals(7, (offlineHit as OperationResult.Success).data.total)

      // 4. Online refresh encountering NetworkError (unreachable server) falls back to committed v2 in disk cache
      online = true
      cachedRepo.invalidateProgressVersion()
      server.close()
      val fallbackHit = cachedRepo.fetchLibraryItems("lib-1", 20, 0, "title", "0", byProgress)
      assertEquals(7, (fallbackHit as OperationResult.Success).data.total)
    }

  @Test
  fun `GET reads retry transparently on external host after internal NetworkError while POST mutations do not retry blindly`() =
    runBlocking {
      val deadInternal = MockWebServer()
      deadInternal.start()
      val deadInternalUrl = deadInternal.url("").toString()
      deadInternal.close()

      val externalUrl = server.url("").toString()
      every { session.getHost() } returns externalUrl
      var activeHost = Host.internal(deadInternalUrl)
      coEvery { hostProvider.resolveHost() } answers { activeHost }
      every { hostProvider.hasAlternateHost() } returns true
      every { hostProvider.fallbackToExternalHost(any(), any()) } answers {
        activeHost = Host.external(externalUrl)
        true
      }

      val failoverService =
        AudioBookShelfApiService(
          context = context,
          hostProvider = hostProvider,
          session = session,
          connection = connection,
          requestHeadersProvider = requestHeadersProvider,
          loginResponseConverter = loginResponseConverter,
          conditionalCache = ConditionalCache(),
          networkService = networkService,
          apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "failover_http_cache"), 10L * 1024 * 1024)),
          refreshScope = refreshScope,
        )
      failoverService.clientFactory = { resolvedHost ->
        val http = OkHttpClient.Builder().build()
        val api =
          Retrofit
            .Builder()
            .baseUrl(resolvedHost!!.url)
            .client(http)
            .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().build()))
            .build()
            .create(AudiobookshelfApiClient::class.java)
        AudioBookShelfApiService.ChannelClients(api = api, http = http)
      }
      val failoverRepo = AudioBookshelfRepository(context, failoverService, networkService, refreshScope)

      // 1. Idempotent GET (fetchLibraries) falls back to external host and retries once transparently
      server.enqueue(json("""{"libraries":[{"id":"lib-ext","name":"External Books","mediaType":"book","displayOrder":1}]}"""))
      val readResult = failoverRepo.fetchLibraries()
      assertTrue(readResult is OperationResult.Success, "Expected GET fetchLibraries to succeed on external host retry, got $readResult")
      assertEquals(listOf("lib-ext"), (readResult as OperationResult.Success).data.libraries.map { it.id })
      assertEquals(1, server.requestCount)

      // 2. Non-idempotent POST (startPlayback) switches hostProvider to external host without blindly retrying the POST
      activeHost = Host.internal(deadInternalUrl)
      server.enqueue(
        MockResponse
          .Builder()
          .code(200)
          .body("{}")
          .build(),
      )
      val postResult =
        failoverRepo.startPlayback(
          itemId = "book-1",
          request =
            org.grakovne.lissen.channel.audiobookshelf.common.model.playback.PlaybackStartRequest(
              supportedMimeTypes = listOf("audio/mpeg"),
              deviceInfo =
                org.grakovne.lissen.channel.audiobookshelf.common.model.playback.DeviceInfo(
                  clientName = "Lissen",
                  deviceId = "dev-1",
                  deviceName = "Pixel",
                ),
              forceTranscode = false,
              forceDirectPlay = false,
              mediaPlayer = "exo-player",
            ),
        )
      assertEquals(
        OperationResult.Error<Any>(OperationError.NetworkError),
        postResult,
      )
      assertEquals(Host.external(externalUrl), activeHost)
      assertEquals(1, server.requestCount)
    }

  private fun mockDisk(availableBytes: Long) {
    mockkConstructor(StatFs::class)
    every { anyConstructed<StatFs>().availableBytes } returns availableBytes
  }

  private fun json(body: String) =
    MockResponse
      .Builder()
      .code(200)
      .body(body)
      .addHeader("Content-Type", "application/json")
      .build()
}
