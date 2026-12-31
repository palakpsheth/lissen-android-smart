package org.grakovne.lissen.playback.service

import android.content.Context
import com.squareup.moshi.Moshi
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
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
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end wire test through Retrofit + OkHttp + [MockWebServer] simulating Audiobookshelf 2.37.1's
 * `/api/session/local-all` initial-insert `lastUpdate = Date.now()` stamp behavior.
 */
class OfflineSessionSyncWireTest {
  private val server = MockWebServer()

  @TempDir
  lateinit var cacheDir: File

  private data class SimulatedServerProgress(
    val currentTime: Double,
    val lastUpdate: Long,
    val totalListeningSeconds: Double,
  )

  private val serverWallClockNowMs = 9_999_999_999_000L
  private val serverProgressByKey = linkedMapOf<Pair<String, String?>, SimulatedServerProgress>()
  private val wireBatches = CopyOnWriteArrayList<LocalSessionSyncRequest>()

  private val outboxGate = OutboxGate()
  private val rows = linkedMapOf<String, PendingActionEntity>()
  private val pendingActionDao = mockk<PendingActionDao>(relaxed = true)
  private lateinit var pendingActionRepository: PendingActionRepository
  private lateinit var offlineSessionRepository: OfflineSessionRepository
  private lateinit var syncService: OfflineSessionSyncService

  @BeforeEach
  fun setUp() {
    val requestAdapter = moshi.adapter(LocalSessionSyncRequest::class.java)
    val responseAdapter = moshi.adapter(LocalSessionSyncResponse::class.java)

    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          if (request.method != "POST" || request.url.encodedPath != "/api/session/local-all") {
            return MockResponse.Builder().code(404).build()
          }
          val bodyText = request.body?.utf8().orEmpty()
          val parsed = requestAdapter.fromJson(bodyText) ?: return MockResponse.Builder().code(400).build()
          wireBatches += parsed

          val results =
            synchronized(serverProgressByKey) {
              parsed.sessions.map { incoming ->
                val key = incoming.libraryItemId to incoming.episodeId
                val existing = serverProgressByKey[key]
                if (existing == null) {
                  // Mirrors ABS 2.37.1 User.js initial mediaProgress row insert: stamps lastUpdate = Date.now()!
                  serverProgressByKey[key] =
                    SimulatedServerProgress(
                      currentTime = incoming.currentTime,
                      lastUpdate = serverWallClockNowMs,
                      totalListeningSeconds = incoming.timeListening,
                    )
                } else if (incoming.updatedAt >= existing.lastUpdate) {
                  serverProgressByKey[key] =
                    SimulatedServerProgress(
                      currentTime = incoming.currentTime,
                      lastUpdate = incoming.updatedAt,
                      totalListeningSeconds = existing.totalListeningSeconds + incoming.timeListening,
                    )
                } else {
                  // Mirrors ABS 2.37.1 PlaybackSessionManager.js:214 stale session progressSynced = false
                  serverProgressByKey[key] =
                    existing.copy(
                      totalListeningSeconds = existing.totalListeningSeconds + incoming.timeListening,
                    )
                }
                LocalSessionSyncResultResponse(id = incoming.id, success = true)
              }
            }

          return MockResponse
            .Builder()
            .code(200)
            .headers(Headers.headersOf("Content-Type", "application/json"))
            .body(responseAdapter.toJson(LocalSessionSyncResponse(results = results)))
            .build()
        }
      }
    server.start()

    coEvery { pendingActionDao.fetchById(any()) } answers { rows[firstArg()] }
    coEvery { pendingActionDao.fetchPending() } answers {
      rows.values
        .filter { it.state == "PENDING" }
        .sortedWith(compareBy<PendingActionEntity> { it.createdAt }.thenBy { it.id })
    }
    coEvery { pendingActionDao.upsert(any()) } answers {
      val entity = firstArg<PendingActionEntity>()
      rows[entity.id] = entity
    }
    coEvery { pendingActionDao.delete(any()) } answers {
      if (rows.remove(firstArg()) != null) 1 else 0
    }
    coEvery { pendingActionDao.deleteByIds(any()) } answers {
      var removed = 0
      firstArg<List<String>>().forEach { id ->
        if (rows.remove(id) != null) removed++
      }
      removed
    }

    pendingActionRepository = PendingActionRepository(pendingActionDao, outboxGate)
    offlineSessionRepository = OfflineSessionRepository(pendingActionRepository)

    val context = mockk<Context>(relaxed = true)
    val hostProvider = mockk<AudiobookshelfHostProvider>()
    val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
    val connectionPreferences = mockk<ConnectionPreferences>(relaxed = true)
    val requestHeadersProvider = mockk<RequestHeadersProvider>()
    val loginResponseConverter = mockk<LoginResponseConverter>(relaxed = true)
    val networkService = mockk<NetworkService>(relaxed = true)
    val refreshScope = RefreshScope()

    every { context.cacheDir } returns cacheDir
    coEvery { hostProvider.resolveHost() } returns Host.external(server.url("").toString())
    every { hostProvider.invalidateInternalHost() } just Runs
    every { sessionPreferences.getAccessToken() } returns "token"
    every { sessionPreferences.getDeviceId() } returns "device-wire"
    every { connectionPreferences.getSslBypass() } returns false
    every { connectionPreferences.getClientCertAlias() } returns null
    every { requestHeadersProvider.fetchRequestHeaders() } returns emptyList()
    every { networkService.isNetworkAvailable() } returns true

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
        apiHttpCache = ApiHttpCache(Cache(File(cacheDir, "http_cache"), 1024L * 1024L)),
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
    apiService.clientFactory = { _ -> AudioBookShelfApiService.ChannelClients(api = api, http = http) }

    val absRepository = AudioBookshelfRepository(context, apiService, networkService, refreshScope)
    val requestConverter = OfflineSessionRequestConverter()
    val responseConverter = LocalSessionSyncResponseConverter()

    val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
    coEvery { mediaProvider.syncOfflineSessions(any(), any()) } coAnswers {
      val sessions = firstArg<List<OfflineSession>>()
      val deviceId = secondArg<String>()
      val deviceInfo = DeviceInfo(clientName = "Lissen", deviceId = deviceId, deviceName = "Lissen")
      absRepository
        .syncLocalSessions(
          LocalSessionSyncRequest(
            deviceInfo = deviceInfo,
            sessions = sessions.map { requestConverter.apply(it, deviceInfo, "Lissen Test") },
          ),
        ).map { responseConverter.apply(it) }
    }

    syncService =
      OfflineSessionSyncService(
        offlineSessions = offlineSessionRepository,
        mediaProvider = mediaProvider,
        sessionPreferences = sessionPreferences,
        outboxGate = outboxGate,
      )
  }

  @AfterEach
  fun tearDown() {
    try {
      server.close()
    } catch (_: Throwable) {
      // Best-effort server cleanup.
    }
    unmockkAll()
  }

  @Test
  fun `uploads offline sessions descending by updatedAt per item and episode, defeating ABS 2_37_1 initial-insert Date_now bug`() =
    runBlocking {
      // Three historical sessions for book-1 in chronological order, plus two episodes of podcast-1
      val older =
        offlineSession(
          id = "s-morning",
          itemId = "book-1",
          currentTime = 120.0,
          timeListening = 120.0,
          startedAt = 1_000_000L,
          updatedAt = 1_120_000L,
        )
      val ep1Old =
        offlineSession(
          id = "p-ep1-old",
          itemId = "podcast-1",
          episodeId = "ep-1",
          libraryType = LibraryType.PODCAST,
          currentTime = 30.0,
          timeListening = 30.0,
          startedAt = 1_200_000L,
          updatedAt = 1_230_000L,
        )
      val middle =
        offlineSession(
          id = "s-afternoon",
          itemId = "book-1",
          currentTime = 420.0,
          timeListening = 300.0,
          startedAt = 2_000_000L,
          updatedAt = 2_300_000L,
        )
      val ep1New =
        offlineSession(
          id = "p-ep1-new",
          itemId = "podcast-1",
          episodeId = "ep-1",
          libraryType = LibraryType.PODCAST,
          currentTime = 180.0,
          timeListening = 150.0,
          startedAt = 2_400_000L,
          updatedAt = 2_550_000L,
        )
      val newest =
        offlineSession(
          id = "s-evening",
          itemId = "book-1",
          currentTime = 900.0,
          timeListening = 480.0,
          startedAt = 3_000_000L,
          updatedAt = 3_480_000L,
        )

      listOf(older, ep1Old, middle, ep1New, newest).forEach { session ->
        pendingActionRepository.enqueueOfflineSession(session, now = session.updatedAt, notifyEnqueued = false)
      }

      val (outcome, uploadedBookIds) = syncService.uploadOnceWithIds(excluding = null)

      assertEquals(OfflineSessionUploadResult.Acknowledged, outcome)
      assertEquals(setOf("book-1", "podcast-1"), uploadedBookIds)
      assertTrue(offlineSessionRepository.fetch().isEmpty())

      assertEquals(1, wireBatches.size)
      val sentSessions = wireBatches.single().sessions
      val bookWireOrder = sentSessions.filter { it.libraryItemId == "book-1" }.map { it.id }
      val ep1WireOrder = sentSessions.filter { it.libraryItemId == "podcast-1" && it.episodeId == "ep-1" }.map { it.id }

      assertEquals(listOf("s-evening", "s-afternoon", "s-morning"), bookWireOrder)
      assertEquals(listOf("p-ep1-new", "p-ep1-old"), ep1WireOrder)

      // ABS 2.37.1 server keeps the newest position AND accumulates 100% of listening time!
      val bookServerProgress = serverProgressByKey["book-1" to null]!!
      assertEquals(900.0, bookServerProgress.currentTime)
      assertEquals(900.0, bookServerProgress.totalListeningSeconds)

      val ep1ServerProgress = serverProgressByKey["podcast-1" to "ep-1"]!!
      assertEquals(180.0, ep1ServerProgress.currentTime)
      assertEquals(180.0, ep1ServerProgress.totalListeningSeconds)
    }

  @Test
  fun `pre-chunk sorting groups same-book sessions across 20-session batch boundary newest-first`() =
    runBlocking {
      val bookOld =
        offlineSession(
          id = "target-old",
          itemId = "target-book",
          currentTime = 45.0,
          timeListening = 45.0,
          startedAt = 1_000L,
          updatedAt = 2_000L,
        )
      pendingActionRepository.enqueueOfflineSession(bookOld, now = bookOld.updatedAt, notifyEnqueued = false)

      (1..22).forEach { idx ->
        val filler =
          offlineSession(
            id = "filler-$idx",
            itemId = "filler-book-$idx",
            currentTime = 10.0,
            timeListening = 10.0,
            startedAt = 10_000L + idx,
            updatedAt = 20_000L + idx,
          )
        pendingActionRepository.enqueueOfflineSession(filler, now = filler.updatedAt, notifyEnqueued = false)
      }

      val bookNew =
        offlineSession(
          id = "target-new",
          itemId = "target-book",
          currentTime = 640.0,
          timeListening = 595.0,
          startedAt = 50_000L,
          updatedAt = 60_000L,
        )
      pendingActionRepository.enqueueOfflineSession(bookNew, now = bookNew.updatedAt, notifyEnqueued = false)

      val (outcome, uploadedIds) = syncService.uploadOnceWithIds(excluding = null)

      assertEquals(OfflineSessionUploadResult.Acknowledged, outcome)
      assertTrue("target-book" in uploadedIds)
      assertEquals(2, wireBatches.size)
      assertEquals(
        listOf("target-new", "target-old"),
        wireBatches
          .first()
          .sessions
          .take(2)
          .map { it.id },
      )
      assertEquals(640.0, serverProgressByKey["target-book" to null]!!.currentTime)
      assertEquals(640.0, serverProgressByKey["target-book" to null]!!.totalListeningSeconds)
    }

  private fun offlineSession(
    id: String,
    itemId: String,
    episodeId: String? = null,
    libraryType: LibraryType = LibraryType.LIBRARY,
    currentTime: Double,
    timeListening: Double,
    startedAt: Long,
    updatedAt: Long,
  ) = OfflineSession(
    id = id,
    libraryItemId = itemId,
    episodeId = episodeId,
    libraryType = libraryType,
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
