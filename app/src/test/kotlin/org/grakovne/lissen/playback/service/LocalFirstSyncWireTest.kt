package org.grakovne.lissen.playback.service

import android.content.Context
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.common.RouteProbe
import org.grakovne.lissen.channel.audiobookshelf.common.api.ApiHttpCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookShelfApiService
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepository
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.channel.audiobookshelf.common.client.AudiobookshelfApiClient
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LocalSessionSyncResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LoginResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.OfflineSessionRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.DeviceInfo
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncRequest
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.LocalSessionSyncResultResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.playback.ProgressSyncRequest
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.cache.temporary.CachedFinishedMarkProvider
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.domain.connection.LocalUrl
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Wire-level JVM integration tests exercising real Retrofit + OkHttp + Moshi + [MockWebServer]
 * through [PendingActionProcessor], [OfflineSessionSyncService], [AudioBookshelfRepository],
 * [AudioBookShelfApiService], and real [AudiobookshelfHostProvider].
 */
class LocalFirstSyncWireTest {
  @TempDir
  lateinit var cacheDir: File

  private val servers = mutableListOf<MockWebServer>()

  private val mapAdapter =
    moshi.adapter<Map<String, Any?>>(
      Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
    )
  private val listOfMapsAdapter =
    moshi.adapter<List<Map<String, Any?>>>(
      Types.newParameterizedType(
        List::class.java,
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
      ),
    )

  private data class SimulatedProgress(
    val currentTime: Double,
    val progress: Double,
    val duration: Double,
    val isFinished: Boolean,
    val lastUpdate: Long,
    val totalListeningSeconds: Double,
  )

  private data class WireCapture(
    val method: String,
    val path: String,
    val body: String,
  )

  @BeforeEach
  fun setUp() {
    servers.clear()
  }

  @AfterEach
  fun tearDown() {
    servers.forEach { server ->
      val _ = runCatching { server.close() }
    }
    servers.clear()
    unmockkAll()
  }

  @Test
  fun `local-all orders newest updatedAt first for ABS 2_37_1 initial-insert Date_now and preserves listening stats`() =
    runBlocking {
      val serverWallClockNowMs = 9_999_999_000_000L
      val serverProgress = linkedMapOf<String, SimulatedProgress>()
      val recordedListeningSeconds = linkedMapOf<String, Double>()
      val captured = CopyOnWriteArrayList<WireCapture>()
      val syncReqAdapter = moshi.adapter(LocalSessionSyncRequest::class.java)
      val syncRespAdapter = moshi.adapter(LocalSessionSyncResponse::class.java)

      val server =
        startedServer { request ->
          val body = request.body?.utf8().orEmpty()
          captured += WireCapture(request.method, request.url.encodedPath, body)
          if (request.method == "POST" && request.url.encodedPath == "/api/session/local-all") {
            val payload = syncReqAdapter.fromJson(body) ?: return@startedServer MockResponse.Builder().code(400).build()
            val results =
              payload.sessions.map { incoming ->
                synchronized(serverProgress) {
                  recordedListeningSeconds[incoming.id] = incoming.timeListening
                  val existing = serverProgress[incoming.libraryItemId]
                  if (existing == null) {
                    // ABS 2.37.1 User.js:798-825 stamps lastUpdate = Date.now() on initial row insert.
                    serverProgress[incoming.libraryItemId] =
                      SimulatedProgress(
                        currentTime = incoming.currentTime,
                        progress = (incoming.currentTime / incoming.duration).coerceIn(0.0, 1.0),
                        duration = incoming.duration,
                        isFinished = false,
                        lastUpdate = serverWallClockNowMs,
                        totalListeningSeconds = incoming.timeListening,
                      )
                  } else if (incoming.updatedAt >= existing.lastUpdate) {
                    serverProgress[incoming.libraryItemId] =
                      existing.copy(
                        currentTime = incoming.currentTime,
                        progress = (incoming.currentTime / incoming.duration).coerceIn(0.0, 1.0),
                        lastUpdate = incoming.updatedAt,
                        totalListeningSeconds = existing.totalListeningSeconds + incoming.timeListening,
                      )
                  } else {
                    serverProgress[incoming.libraryItemId] =
                      existing.copy(
                        totalListeningSeconds = existing.totalListeningSeconds + incoming.timeListening,
                      )
                  }
                }
                LocalSessionSyncResultResponse(id = incoming.id, success = true)
              }
            MockResponse
              .Builder()
              .code(200)
              .headers(Headers.headersOf("Content-Type", "application/json"))
              .body(syncRespAdapter.toJson(LocalSessionSyncResponse(results = results)))
              .build()
          } else {
            MockResponse.Builder().code(404).build()
          }
        }

      val harness = buildOutboxWireHarness(server)

      // Three historical past-timestamped sessions for a brand-new book with no prior server progress.
      val session1 =
        offlineSession(
          id = "sess-oldest",
          itemId = "book-new",
          currentTime = 60.0,
          timeListening = 60.0,
          startedAt = 1_700_000_000_000L,
          updatedAt = 1_700_000_060_000L,
        )
      val session2 =
        offlineSession(
          id = "sess-middle",
          itemId = "book-new",
          currentTime = 210.0,
          timeListening = 150.0,
          startedAt = 1_700_001_000_000L,
          updatedAt = 1_700_001_150_000L,
        )
      val session3 =
        offlineSession(
          id = "sess-newest",
          itemId = "book-new",
          currentTime = 510.0,
          timeListening = 300.0,
          startedAt = 1_700_002_000_000L,
          updatedAt = 1_700_002_300_000L,
        )

      listOf(session1, session2, session3).forEach { session ->
        harness.pendingActionRepository.enqueueOfflineSession(session, now = session.updatedAt, notifyEnqueued = false)
      }

      val retryDelay = harness.processor.drainOnce()
      assertNull(retryDelay)
      assertTrue(harness.pendingActionRepository.fetchPending().isEmpty())

      val post = captured.single { it.method == "POST" && it.path == "/api/session/local-all" }
      val decodedReq = syncReqAdapter.fromJson(post.body)!!
      assertEquals(
        listOf("sess-newest", "sess-middle", "sess-oldest"),
        decodedReq.sessions.map { it.id },
      )
      assertEquals(
        listOf(1_700_002_300_000L, 1_700_001_150_000L, 1_700_000_060_000L),
        decodedReq.sessions.map { it.updatedAt },
      )

      val stored = serverProgress["book-new"]
      assertNotNull(stored)
      assertEquals(510.0, stored!!.currentTime, 0.001)
      assertEquals(510.0, stored.totalListeningSeconds, 0.001)
      assertEquals(
        mapOf("sess-newest" to 300.0, "sess-middle" to 150.0, "sess-oldest" to 60.0),
        recordedListeningSeconds,
      )
    }

  @Test
  fun `paused-seek PATCH sends duration progress and currentTime while omitting isFinished on both batch and single-item fallback`() =
    runBlocking {
      val failBatch = AtomicBoolean(false)
      val captured = CopyOnWriteArrayList<WireCapture>()
      val server =
        startedServer { request ->
          val body = request.body?.utf8().orEmpty()
          captured += WireCapture(request.method, request.url.encodedPath, body)
          when {
            request.method == "PATCH" && request.url.encodedPath == "/api/me/progress/batch/update" -> {
              if (failBatch.get()) {
                MockResponse
                  .Builder()
                  .code(404)
                  .body("Not Found")
                  .build()
              } else {
                MockResponse
                  .Builder()
                  .code(200)
                  .body("OK")
                  .build()
              }
            }

            request.method == "PATCH" && request.url.encodedPath == "/api/me/progress/book-paused" -> {
              MockResponse
                .Builder()
                .code(200)
                .body("OK")
                .build()
            }

            else -> {
              MockResponse.Builder().code(404).build()
            }
          }
        }

      val harness = buildOutboxWireHarness(server)

      // 1. Batch PATCH path (primary outbox path for paused-seek position updates)
      harness.pendingActionRepository.enqueuePositionUpdate(
        payload =
          ProgressUpdatePayload(
            libraryItemId = "book-paused",
            currentTime = 145.5,
            progress = 145.5 / 300.0,
            duration = 300.0,
          ),
        now = 1_700_010_000_000L,
        notifyEnqueued = false,
      )

      assertNull(harness.processor.drainOnce())
      assertTrue(harness.pendingActionRepository.fetchPending().isEmpty())

      val batchReq = captured.single { it.method == "PATCH" && it.path == "/api/me/progress/batch/update" }
      val batchItems = listOfMapsAdapter.fromJson(batchReq.body)!!
      assertEquals(1, batchItems.size)
      val batchEntry = batchItems.single()
      assertEquals("book-paused", batchEntry["libraryItemId"])
      assertEquals(300.0, (batchEntry["duration"] as Number).toDouble(), 0.001)
      assertEquals(145.5, (batchEntry["currentTime"] as Number).toDouble(), 0.001)
      assertEquals(145.5 / 300.0, (batchEntry["progress"] as Number).toDouble(), 0.0001)
      assertFalse(
        batchEntry.containsKey("isFinished"),
        "Paused-seek batch PATCH must omit isFinished to preserve ABS finished-mark semantics: ${batchReq.body}",
      )

      // 2. Single-item PATCH /api/me/progress/{id} fallback when batch endpoint returns 404
      captured.clear()
      failBatch.set(true)
      harness.pendingActionRepository.enqueuePositionUpdate(
        payload =
          ProgressUpdatePayload(
            libraryItemId = "book-paused",
            currentTime = 210.0,
            progress = 0.7,
            duration = 300.0,
          ),
        now = 1_700_020_000_000L,
        notifyEnqueued = false,
      )

      assertNull(harness.processor.drainOnce())
      assertTrue(harness.pendingActionRepository.fetchPending().isEmpty())

      val singleReq = captured.single { it.method == "PATCH" && it.path == "/api/me/progress/book-paused" }
      val singleBody = mapAdapter.fromJson(singleReq.body)!!
      assertEquals(300.0, (singleBody["duration"] as Number).toDouble(), 0.001)
      assertEquals(210.0, (singleBody["currentTime"] as Number).toDouble(), 0.001)
      assertEquals(0.7, (singleBody["progress"] as Number).toDouble(), 0.0001)
      assertFalse(
        singleBody.containsKey("isFinished"),
        "Paused-seek single PATCH must omit isFinished to preserve ABS finished-mark semantics: ${singleReq.body}",
      )
      assertFalse(
        singleBody.containsKey("libraryItemId"),
        "Single PATCH /api/me/progress/{id} should carry id in URL path, not body: ${singleReq.body}",
      )
    }

  @Test
  fun `internal to external failover retries GET once and pins external while POST switches host without retry`() =
    runBlocking {
      val internalServer =
        startedServer {
          MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
      val externalPaths = CopyOnWriteArrayList<Pair<String, String>>()
      val externalServer =
        startedServer { request ->
          externalPaths += request.method to request.url.encodedPath
          when {
            request.method == "GET" && request.url.encodedPath == "/api/items/book-1" -> {
              MockResponse
                .Builder()
                .code(200)
                .headers(Headers.headersOf("Content-Type", "application/json"))
                .body(
                  """
                  {
                    "id": "book-1",
                    "ino": "1001",
                    "libraryId": "lib-1",
                    "addedAt": 1700000000000,
                    "ctimeMs": 1700000000000,
                    "media": {
                      "metadata": {
                        "title": "External Failover Book",
                        "subtitle": null,
                        "authors": [],
                        "narrators": [],
                        "genres": [],
                        "series": [],
                        "description": null,
                        "publisher": null,
                        "publishedYear": "2026"
                      },
                      "audioFiles": [],
                      "chapters": []
                    }
                  }
                  """.trimIndent(),
                ).build()
            }

            request.method == "POST" && request.url.encodedPath == "/api/session/local-all" -> {
              MockResponse
                .Builder()
                .code(200)
                .headers(Headers.headersOf("Content-Type", "application/json"))
                .body("""{"results":[]}""")
                .build()
            }

            request.method == "POST" && request.url.encodedPath == "/api/session/sess-1/sync" -> {
              MockResponse
                .Builder()
                .code(200)
                .headers(Headers.headersOf("Content-Type", "application/json"))
                .body("{}")
                .build()
            }

            else -> {
              MockResponse.Builder().code(404).build()
            }
          }
        }

      val internalUrl = internalServer.url("/").toString()
      val externalUrl = externalServer.url("/").toString()
      val localRoute = LocalUrl(route = internalUrl)
      val networkGen = AtomicLong(1L)

      val context = mockk<Context>(relaxed = true)
      val session = mockk<SessionPreferences>(relaxed = true)
      val connection = mockk<ConnectionPreferences>(relaxed = true)
      val networkService = mockk<NetworkService>(relaxed = true)
      val routeProbe = mockk<RouteProbe>()
      val requestHeadersProvider = mockk<RequestHeadersProvider>()
      val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)
      val refreshScope = RefreshScope()

      every { context.cacheDir } returns cacheDir
      every { session.getHost() } returns externalUrl
      every { session.getAccessToken() } returns "token"
      every { connection.getLocalUrls() } returns listOf(localRoute)
      every { connection.getSslBypass() } returns false
      every { connection.getClientCertAlias() } returns null
      every { networkService.isNetworkAvailable() } returns true
      every { networkService.reachesPrivateAddresses() } returns true
      every { networkService.getNetworkGeneration() } answers { networkGen.get() }
      every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
      coEvery { routeProbe.firstServing(listOf(localRoute)) } returns localRoute

      val hostProvider = AudiobookshelfHostProvider(session, connection, networkService, routeProbe)
      val apiService =
        AudioBookShelfApiService(
          context = context,
          hostProvider = hostProvider,
          session = session,
          connection = connection,
          requestHeadersProvider = requestHeadersProvider,
          loginResponseConverter = loginResponseConverter,
          conditionalCache = ConditionalCache(),
          networkService = networkService,
          apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "failover_cache"), 1024L * 1024L)),
          refreshScope = refreshScope,
        )
      apiService.clientFactory = { resolvedHost ->
        val http =
          OkHttpClient
            .Builder()
            .retryOnConnectionFailure(false)
            .build()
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
      val repository = AudioBookshelfRepository(context, apiService, networkService, refreshScope)

      // 1. Idempotent GET (fetchBook) drops on internal -> fails over & retries ONCE on external -> pins external.
      val firstGet = repository.fetchBook("book-1")
      assertTrue(firstGet is OperationResult.Success, "Expected idempotent GET to succeed on external retry, got $firstGet")
      assertEquals(
        "External Failover Book",
        (firstGet as OperationResult.Success)
          .data.media.metadata.title,
      )
      assertEquals(1, internalServer.requestCount)
      assertEquals(listOf("GET" to "/api/items/book-1"), externalPaths)
      assertEquals(Host.external(externalUrl), hostProvider.provideHost())
      coVerify(exactly = 1) { routeProbe.firstServing(listOf(localRoute)) }

      // Subsequent GET stays pinned on external without touching internal or re-probing!
      val secondGet = repository.fetchBook("book-1")
      assertTrue(secondGet is OperationResult.Success)
      assertEquals(1, internalServer.requestCount)
      assertEquals(2, externalPaths.size)
      coVerify(exactly = 1) { routeProbe.firstServing(listOf(localRoute)) }

      // 2. Bump network generation so hostProvider probes back to internal, then send non-idempotent POST syncLocalSessions.
      networkGen.incrementAndGet()
      val syncResult =
        repository.syncLocalSessions(
          LocalSessionSyncRequest(
            deviceInfo = DeviceInfo(clientName = "Lissen", deviceId = "dev-1", deviceName = "Lissen"),
            sessions = emptyList(),
          ),
        )
      assertEquals(OperationResult.Error<Any>(OperationError.NetworkError), syncResult)
      assertEquals(2, internalServer.requestCount)
      assertEquals(
        2,
        externalPaths.size,
        "Non-idempotent POST syncLocalSessions must NOT retry blindly on external server",
      )
      assertEquals(Host.external(externalUrl), hostProvider.provideHost())
      coVerify(exactly = 2) { routeProbe.firstServing(listOf(localRoute)) }

      // 3. Bump network generation again and verify publishLibraryItemProgress (POST) also switches host without retrying.
      networkGen.incrementAndGet()
      val publishResult =
        repository.publishLibraryItemProgress(
          itemId = "sess-1",
          progress = ProgressSyncRequest(timeListened = 12.0, currentTime = 120.0),
        )
      assertEquals(OperationResult.Error<Any>(OperationError.NetworkError), publishResult)
      assertEquals(3, internalServer.requestCount)
      assertEquals(
        2,
        externalPaths.size,
        "Non-idempotent POST publishLibraryItemProgress must NOT retry blindly on external server",
      )
      assertEquals(Host.external(externalUrl), hostProvider.provideHost())
      coVerify(exactly = 3) { routeProbe.firstServing(listOf(localRoute)) }

      // A subsequent caller-initiated retry now goes straight to the pinned external host without re-probing internal!
      val explicitRetry =
        repository.publishLibraryItemProgress(
          itemId = "sess-1",
          progress = ProgressSyncRequest(timeListened = 12.0, currentTime = 120.0),
        )
      assertEquals(OperationResult.Success(Unit), explicitRetry)
      assertEquals(3, internalServer.requestCount)
      assertEquals("POST" to "/api/session/sess-1/sync", externalPaths.last())
      coVerify(exactly = 3) { routeProbe.firstServing(listOf(localRoute)) }
    }

  private data class OutboxWireHarness(
    val pendingActionRepository: PendingActionRepository,
    val offlineSessionRepository: OfflineSessionRepository,
    val processor: PendingActionProcessor,
  )

  private fun buildOutboxWireHarness(server: MockWebServer): OutboxWireHarness {
    val outboxGate = OutboxGate()
    val rows = linkedMapOf<String, PendingActionEntity>()
    val pendingActionDao = mockk<PendingActionDao>(relaxed = true)

    coEvery { pendingActionDao.fetchById(any()) } answers { rows[firstArg()] }
    coEvery { pendingActionDao.fetchPending() } answers {
      rows.values
        .filter { it.state == "PENDING" }
        .sortedWith(compareBy<PendingActionEntity> { it.createdAt }.thenBy { it.id })
    }
    coEvery { pendingActionDao.fetchAll() } answers { rows.values.toList() }
    coEvery { pendingActionDao.fetchByType(any()) } answers {
      val type = firstArg<String>()
      rows.values.filter { it.type == type }
    }
    coEvery { pendingActionDao.upsert(any()) } answers {
      val entity = firstArg<PendingActionEntity>()
      rows[entity.id] = entity
    }
    coEvery { pendingActionDao.delete(any()) } answers {
      if (rows.remove(firstArg()) != null) 1 else 0
    }
    coEvery { pendingActionDao.deleteIfUnchanged(any(), any()) } answers {
      val id = firstArg<String>()
      val expectedUpdatedAt = secondArg<Long>()
      val existing = rows[id]
      if (existing != null && existing.updatedAt == expectedUpdatedAt) {
        rows.remove(id)
        1
      } else {
        0
      }
    }
    coEvery { pendingActionDao.deleteByIds(any()) } answers {
      var removed = 0
      firstArg<List<String>>().forEach { id ->
        if (rows.remove(id) != null) removed++
      }
      removed
    }

    val pendingActionRepository = PendingActionRepository(pendingActionDao, outboxGate)
    val offlineSessionRepository = OfflineSessionRepository(pendingActionRepository)

    val context = mockk<Context>(relaxed = true)
    val hostProvider = mockk<AudiobookshelfHostProvider>()
    val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
    val connectionPreferences = mockk<ConnectionPreferences>(relaxed = true)
    val requestHeadersProvider = mockk<RequestHeadersProvider>()
    val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)
    val networkService = mockk<NetworkService>(relaxed = true)
    val refreshScope = RefreshScope()

    every { context.cacheDir } returns cacheDir
    coEvery { hostProvider.resolveHost() } returns Host.external(server.url("/").toString())
    every { hostProvider.hasAlternateHost() } returns false
    every { hostProvider.invalidateInternalHost() } returns Unit
    every { sessionPreferences.getAccessToken() } returns "token"
    every { sessionPreferences.getDeviceId() } returns "device-wire"
    every { sessionPreferences.authenticatedFlow } returns flowOf(true)
    every { connectionPreferences.getSslBypass() } returns false
    every { connectionPreferences.getClientCertAlias() } returns null
    every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
    every { networkService.isNetworkAvailable() } returns true
    every { networkService.networkAvailable } returns MutableStateFlow(true)

    val apiService =
      AudioBookShelfApiService(
        context = context,
        hostProvider = hostProvider,
        session = sessionPreferences,
        connection = connectionPreferences,
        requestHeadersProvider = requestHeadersProvider,
        loginResponseConverter = loginResponseConverter,
        conditionalCache = ConditionalCache(),
        networkService = networkService,
        apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "wire_${System.nanoTime()}"), 1024L * 1024L)),
        refreshScope = refreshScope,
      )
    val http = OkHttpClient.Builder().build()
    val api =
      Retrofit
        .Builder()
        .baseUrl(server.url("/"))
        .client(http)
        .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().build()))
        .build()
        .create(AudiobookshelfApiClient::class.java)
    apiService.clientFactory = { _ -> AudioBookShelfApiService.ChannelClients(api = api, http = http) }

    val absRepository = AudioBookshelfRepository(context, apiService, networkService, refreshScope)
    val requestConverter = OfflineSessionRequestConverter()
    val responseConverter = LocalSessionSyncResponseConverter()

    val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
    coEvery { mediaProvider.uploadFinishedMarks() } returns emptyList()
    coEvery { mediaProvider.syncOfflineSessions(any(), any()) } coAnswers {
      val sessions = firstArg<List<OfflineSession>>()
      val deviceId = secondArg<String>()
      val deviceInfo = DeviceInfo(clientName = "Lissen", deviceId = deviceId, deviceName = "Lissen")
      absRepository
        .syncLocalSessions(
          LocalSessionSyncRequest(
            deviceInfo = deviceInfo,
            sessions = sessions.map { requestConverter.apply(it, deviceInfo, "Lissen WireTest") },
          ),
        ).map { responseConverter.apply(it) }
    }
    coEvery { mediaProvider.batchUpdateMediaProgress(any()) } coAnswers {
      absRepository.batchUpdateMediaProgress(firstArg<List<UpdateMediaProgressRequest>>())
    }
    coEvery { mediaProvider.updateMediaProgress(any(), any()) } coAnswers {
      absRepository.updateMediaProgress(firstArg(), secondArg())
    }

    val offlineSessionSyncService =
      OfflineSessionSyncService(
        offlineSessions = offlineSessionRepository,
        mediaProvider = mediaProvider,
        sessionPreferences = sessionPreferences,
        outboxGate = outboxGate,
      )

    val cachedFinishedMarkProvider = mockk<CachedFinishedMarkProvider>(relaxed = true)
    coEvery { cachedFinishedMarkProvider.withBookProgressAccess<Any?>(any(), any()) } coAnswers {
      secondArg<suspend () -> Any?>().invoke()
    }

    val processor =
      PendingActionProcessor(
        pendingActions = pendingActionRepository,
        mediaProvider = mediaProvider,
        offlineSessionSyncService = offlineSessionSyncService,
        localCacheRepository = mockk<LocalCacheRepository>(relaxed = true),
        networkService = networkService,
        sessionPreferences = sessionPreferences,
        progressChangeNotifier = ProgressChangeNotifier(),
        syncState = SyncStateStore(),
        outboxGate = outboxGate,
        cachedFinishedMarkProvider = cachedFinishedMarkProvider,
      )

    return OutboxWireHarness(
      pendingActionRepository = pendingActionRepository,
      offlineSessionRepository = offlineSessionRepository,
      processor = processor,
    )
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

  private fun offlineSession(
    id: String,
    itemId: String,
    currentTime: Double,
    timeListening: Double,
    startedAt: Long,
    updatedAt: Long,
  ) = OfflineSession(
    id = id,
    libraryItemId = itemId,
    episodeId = null,
    libraryType = LibraryType.LIBRARY,
    displayTitle = "Title $itemId",
    displayAuthor = "Author",
    duration = 1200.0,
    startTime = 0.0,
    currentTime = currentTime,
    timeListening = timeListening,
    startedAt = startedAt,
    updatedAt = updatedAt,
  )
}
