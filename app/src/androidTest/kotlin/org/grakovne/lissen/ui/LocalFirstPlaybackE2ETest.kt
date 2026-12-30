package org.grakovne.lissen.ui

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.squareup.moshi.Types
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.R
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.DownloadCoordinator
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.outbox.AccountDataResetter
import org.grakovne.lissen.content.outbox.PendingActionProcessor
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.ui.activity.AppActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URI
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class LocalFirstPlaybackE2ETest {
  @get:Rule(order = 0)
  val grantPermissionsRule: GrantPermissionRule =
    GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

  @get:Rule(order = 1)
  val hiltRule = HiltAndroidRule(this)

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var mediaRepository: MediaRepository

  @Inject
  lateinit var accountDataResetter: AccountDataResetter

  @Inject
  lateinit var pendingActionProcessor: PendingActionProcessor

  @Inject
  lateinit var networkService: NetworkService

  @Inject
  lateinit var downloadCoordinator: DownloadCoordinator

  @Inject
  lateinit var localCacheRepository: LocalCacheRepository

  @Inject
  lateinit var syncStateStore: SyncStateStore

  @Inject
  lateinit var playbackTeardown: PlaybackGraphTeardown

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        runBlocking {
          downloadCoordinator.clearAllAndDropCache()
          accountDataResetter.reset()
        }
        resetMockServer()
        preferencesReset.clearAll()
        E2ESession.restore()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
          mediaRepository.clearPlayingBook()
        }
        val _ = runCatching { networkService.onCreate() }
        pendingActionProcessor.onCreate()
      }

      override fun after() {
        resetMockServer()
        runBlocking {
          pendingActionProcessor.cancelDrain()
          downloadCoordinator.clearAllAndDropCache()
          accountDataResetter.reset()
        }
        val _ =
          runCatching {
            val cm = targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkService.defaultNetworkCallback)
          }
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  private val targetContext
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private val requestsAdapter =
    moshi.adapter<List<Map<String, Any?>>>(
      Types.newParameterizedType(
        List::class.java,
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
      ),
    )

  private val mapAdapter =
    moshi.adapter<Map<String, Any?>>(
      Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
    )

  @Test
  fun downloadedBookPlaysLocallyWithoutRemotePlayOrFileRequestsSyncsViaLocalAllAndSurvivesInoDrift() {
    val bookId = "book-1"
    val initialFileId = "file-book-1-main"

    // 1. Log in and download book-1 from the library action sheet without ever opening a remote stream first.
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_$bookId"))
    composeRule.onNodeWithTag("bookItem_$bookId").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionDownload").performClick()

    composeRule.waitUntil(TIMEOUT_MS) {
      downloadCoordinator.statusOf(bookId).status is CacheStatus.Completed &&
        runBlocking { localCacheRepository.fetchBook(bookId) != null } &&
        localCacheRepository.provideFileUri(bookId, initialFileId) != null
    }

    // 2. Reset recorded requests on mock_abs_server.py before opening & playing the downloaded book online.
    resetMockRequests()
    assertTrue("Expected empty request log right after /__reset_requests", fetchMockRequests().isEmpty())

    // 3. Open the downloaded book, play until a local playback session is active and position advances, then pause.
    openBookFromLibrary(bookId)
    assertTrue("Downloaded book should prepare locally first", mediaRepository.playingBook.value?.localProvided == true)

    playAdvanceAndPause(minAdvanceSeconds = 2.5, waitForLocalSession = true)

    // 4. Wait for the local playback session to release and sync via POST /api/session/local-all.
    composeRule.waitUntil(TIMEOUT_MS) {
      syncStateStore.value.localSession == null
    }
    if (!networkService.networkAvailable.value) {
      // On an offline KVM emulator without NET_CAPABILITY_VALIDATED, NetworkService.networkAvailable
      // may drop to false even though 10.0.2.2 loopback is reachable; drain the queued outbox directly.
      composeRule.waitUntil(TIMEOUT_MS) {
        hasRecordedRequest("POST", "/api/session/local-all") ||
          runBlocking { localCacheRepository.hasOfflineSessions(bookId) }
      }
      if (!hasRecordedRequest("POST", "/api/session/local-all")) {
        pendingActionProcessor.requestDrain()
      }
    }
    composeRule.waitUntil(TIMEOUT_MS) {
      hasRecordedRequest("POST", "/api/session/local-all")
    }

    val playbackRequests = fetchMockRequests()
    assertNoRemotePlaybackOrFileRequests(playbackRequests, bookId, phase = "initial downloaded playback")

    val syncedServerTime = fetchServerProgressCurrentTime(bookId)
    assertTrue(
      "Expected POST /api/session/local-all to sync updated progress > 0 for $bookId, observed $syncedServerTime",
      syncedServerTime >= 1.5,
    )

    // 5. Return to library, clear active player, mutate server file ino (which also bumps server updatedAt), and reset request log.
    returnToLibraryAndClearPlayer()
    val preMutationUpdatedAt = runBlocking { localCacheRepository.fetchBook(bookId)?.updatedAt ?: 0L }
    val mutatedInoMap = mutateServerIno(bookId)
    assertTrue("Expected /__mutate_ino to remap $initialFileId, got $mutatedInoMap", mutatedInoMap.containsKey(initialFileId))
    resetMockRequests()

    // 6. Reopen downloaded book so background server reconciliation fetches drifted ino & persists local bijection.
    openBookFromLibrary(bookId)
    composeRule.waitUntil(TIMEOUT_MS) {
      hasRecordedRequest("GET", "/api/items/$bookId") &&
        runBlocking { (localCacheRepository.fetchBook(bookId)?.updatedAt ?: 0L) > preMutationUpdatedAt }
    }
    assertEquals(
      listOf(initialFileId),
      runBlocking { localCacheRepository.fetchBook(bookId)?.files?.map { it.id } },
    )

    // Play after ino mutation reconciliation, then reopen once more to verify the persisted Room row stays local!
    playAdvanceAndPause(minAdvanceSeconds = 2.0)

    returnToLibraryAndClearPlayer()
    openBookFromLibrary(bookId)
    playAdvanceAndPause(minAdvanceSeconds = 2.0)

    val postMutationRequests = fetchMockRequests()
    assertNoRemotePlaybackOrFileRequests(postMutationRequests, bookId, phase = "post-ino-mutation playback")
    assertEquals(
      listOf(initialFileId),
      runBlocking { localCacheRepository.fetchBook(bookId)?.files?.map { it.id } },
    )
  }

  private fun openBookFromLibrary(bookId: String) {
    composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)
    composeRule.onNodeWithTag("libraryGrid").performScrollToNode(hasTestTag("bookItem_$bookId"))
    composeRule.onNodeWithTag("bookItem_$bookId").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.playingBook.value?.id == bookId && mediaRepository.isPlaybackReady.value
    }
  }

  private fun playAdvanceAndPause(
    minAdvanceSeconds: Double,
    waitForLocalSession: Boolean = false,
  ) {
    val startPosition = mediaRepository.totalPosition.value
    composeRule.onNodeWithContentDescription(targetContext.getString(R.string.a11y_play)).performClick()
    composeRule.waitUntil(TIMEOUT_MS) {
      mediaRepository.isPlaying.value &&
        mediaRepository.totalPosition.value >= startPosition + minAdvanceSeconds &&
        (!waitForLocalSession || syncStateStore.value.localSession != null)
    }
    composeRule.onNodeWithContentDescription(targetContext.getString(R.string.a11y_pause)).performClick()
    composeRule.waitUntil(TIMEOUT_MS) { !mediaRepository.isPlaying.value }
  }

  private fun returnToLibraryAndClearPlayer() {
    composeRule.onNodeWithTag("playerBackButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryScreen"), TIMEOUT_MS)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      mediaRepository.clearPlayingBook()
    }
    composeRule.waitUntil(TIMEOUT_MS) { mediaRepository.playingBook.value == null }
  }

  private fun assertNoRemotePlaybackOrFileRequests(
    requests: List<RecordedHttpRequest>,
    bookId: String,
    phase: String,
  ) {
    val remotePlayHits =
      requests.filter { req ->
        req.method == "POST" && req.path.startsWith("/api/items/$bookId/play")
      }
    assertTrue(
      "Expected zero POST /api/items/$bookId/play requests during $phase, got: $remotePlayHits",
      remotePlayHits.isEmpty(),
    )

    val remoteFileHits =
      requests.filter { req ->
        (req.method == "GET" || req.method == "HEAD") && req.path.startsWith("/api/items/$bookId/file/")
      }
    assertTrue(
      "Expected zero /api/items/$bookId/file/* requests during $phase, got: $remoteFileHits",
      remoteFileHits.isEmpty(),
    )
  }

  private fun hasRecordedRequest(
    method: String,
    path: String,
  ): Boolean = fetchMockRequests().any { it.method == method && it.path == path }

  private data class RecordedHttpRequest(
    val method: String,
    val path: String,
  )

  private fun fetchMockRequests(): List<RecordedHttpRequest> {
    val (status, body) = requestMock("GET", "/__requests")
    assertEquals("Expected 200 from GET /__requests", 200, status)
    val parsed = requestsAdapter.fromJson(body).orEmpty()
    return parsed.map { entry ->
      RecordedHttpRequest(
        method = entry["method"]?.toString().orEmpty(),
        path = entry["path"]?.toString().orEmpty(),
      )
    }
  }

  private fun fetchServerProgressCurrentTime(bookId: String): Double {
    val (status, body) = requestMock("GET", "/api/me/progress/$bookId")
    assertEquals("Expected 200 from GET /api/me/progress/$bookId", 200, status)
    val parsed = mapAdapter.fromJson(body).orEmpty()
    return (parsed["currentTime"] as? Number)?.toDouble() ?: 0.0
  }

  private fun mutateServerIno(bookId: String): Map<String, String> {
    val (status, body) = requestMock("POST", "/__mutate_ino", """{"itemId":"$bookId"}""")
    assertEquals("Expected 200 from POST /__mutate_ino", 200, status)
    return mapAdapter
      .fromJson(body)
      .orEmpty()
      .mapValues { (_, value) -> value?.toString().orEmpty() }
  }

  private fun resetMockRequests() {
    val (status, _) = requestMock("POST", "/__reset_requests", "{}")
    assertEquals("Expected 200 from POST /__reset_requests", 200, status)
  }

  private fun resetMockServer() {
    try {
      requestMock("POST", "/__reset", "{}")
    } catch (_: Exception) {
      // Ignore reset errors if run against a server without /__reset.
    }
  }

  private fun requestMock(
    method: String,
    path: String,
    jsonBody: String? = null,
  ): Pair<Int, String> {
    val connection =
      URI.create("${E2E_HOST.trimEnd('/')}$path").toURL().openConnection() as HttpURLConnection
    return try {
      connection.requestMethod = method
      connection.connectTimeout = HTTP_TIMEOUT_MS
      connection.readTimeout = HTTP_TIMEOUT_MS
      if (jsonBody != null) {
        connection.setRequestProperty("Content-Type", "application/json")
        connection.doOutput = true
        connection.outputStream.use { it.write(jsonBody.toByteArray()) }
      }
      val status = connection.responseCode
      val stream = if (status in 200..399) connection.inputStream else connection.errorStream
      val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
      status to body
    } finally {
      connection.disconnect()
    }
  }

  private companion object {
    const val HTTP_TIMEOUT_MS = 5_000
  }
}
