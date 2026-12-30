package org.grakovne.lissen.playback.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.OfflineSessionSyncResult
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OfflineSessionSyncServiceTest {
  private val offlineSessions = mockk<OfflineSessionRepository>(relaxUnitFun = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxUnitFun = true)
  private val outboxGate = OutboxGate()
  private val sessionPreferences =
    mockk<SessionPreferences>(relaxed = true) {
      every { getDeviceId() } returns "device"
    }
  private val service =
    OfflineSessionSyncService(
      offlineSessions = offlineSessions,
      mediaProvider = mediaProvider,
      sessionPreferences = sessionPreferences,
      outboxGate = outboxGate,
    )

  @Test
  fun `upload removes every acknowledged row, rejected ones included`() =
    runTest {
      val sessions = listOf(session("a"), session("b"))
      coEvery { offlineSessions.fetch() } returns sessions
      coEvery { mediaProvider.syncOfflineSessions(sessions, "device") } returns
        OperationResult.Success(
          listOf(
            OfflineSessionSyncResult("a", success = true, error = null),
            OfflineSessionSyncResult("b", success = false, error = "Media item not found"),
          ),
        )

      assertEquals(OfflineSessionUploadResult.Acknowledged, service.uploadOnce(excluding = null))

      coVerify(exactly = 1) { offlineSessions.drop(setOf("a", "b")) }
    }

  @Test
  fun `nothing pending needs no request`() =
    runTest {
      coEvery { offlineSessions.fetch() } returns emptyList()

      assertEquals(OfflineSessionUploadResult.Acknowledged, service.uploadOnce(excluding = null))

      coVerify(exactly = 0) { mediaProvider.syncOfflineSessions(any(), any()) }
    }

  @Test
  fun `the session still being written is excluded from an upload`() =
    runTest {
      val active = session("active")
      val completed = session("completed")
      coEvery { offlineSessions.fetch() } returns listOf(active, completed)
      coEvery { mediaProvider.syncOfflineSessions(listOf(completed), "device") } returns
        OperationResult.Success(listOf(OfflineSessionSyncResult("completed", success = true, error = null)))

      assertEquals(OfflineSessionUploadResult.Acknowledged, service.uploadOnce(excluding = active.id))

      coVerify(exactly = 0) { mediaProvider.syncOfflineSessions(match { active in it }, any()) }
    }

  @Test
  fun `book and podcast sessions travel in one batch`() =
    runTest {
      val sessions = listOf(session("a"), session("b", LibraryType.PODCAST))
      coEvery { offlineSessions.fetch() } returns sessions
      coEvery { mediaProvider.syncOfflineSessions(sessions, "device") } returns OperationResult.Success(emptyList())

      service.uploadOnce(excluding = null)

      coVerify(exactly = 1) { mediaProvider.syncOfflineSessions(any(), any()) }
    }

  @Test
  fun `batches are capped in size and keep the order`() =
    runTest {
      val sessions = (1..45).map { session("s$it") }
      val batches = mutableListOf<List<OfflineSession>>()
      coEvery { offlineSessions.fetch() } returns sessions
      coEvery { mediaProvider.syncOfflineSessions(capture(batches), "device") } answers {
        OperationResult.Success(
          firstArg<List<OfflineSession>>().map {
            OfflineSessionSyncResult(it.id, success = true, error = null)
          },
        )
      }

      assertEquals(OfflineSessionUploadResult.Acknowledged, service.uploadOnce(excluding = null))

      assertEquals(listOf(20, 20, 5), batches.map { it.size })
      assertEquals(sessions, batches.flatten())
    }

  @Test
  fun `transient failure ends the pass and asks for a retry`() =
    runTest {
      coEvery { offlineSessions.fetch() } returns (1..25).map { session("s$it") }
      coEvery { mediaProvider.syncOfflineSessions(any(), any()) } returns
        OperationResult.Error(OperationError.NetworkError)

      assertEquals(
        OfflineSessionUploadResult.TransientError(OperationError.NetworkError),
        service.uploadOnce(excluding = null),
      )

      coVerify(exactly = 1) { mediaProvider.syncOfflineSessions(any(), any()) }
    }

  @Test
  fun `permanent failure moves on to the next batch and does not retry`() =
    runTest {
      coEvery { offlineSessions.fetch() } returns (1..25).map { session("s$it") }
      coEvery { mediaProvider.syncOfflineSessions(any(), any()) } returns
        OperationResult.Error(OperationError.Unauthorized)

      assertEquals(
        OfflineSessionUploadResult.PermanentError(OperationError.Unauthorized),
        service.uploadOnce(excluding = null),
      )

      coVerify(exactly = 2) { mediaProvider.syncOfflineSessions(any(), any()) }
    }

  @Test
  fun `incomplete server response removes acknowledged rows and retries the remainder`() =
    runTest {
      val sessions = listOf(session("a"), session("b"))
      coEvery { offlineSessions.fetch() } returns sessions
      coEvery { mediaProvider.syncOfflineSessions(sessions, "device") } returns
        OperationResult.Success(listOf(OfflineSessionSyncResult("a", success = true, error = null)))

      assertTrue(service.uploadOnce(excluding = null) is OfflineSessionUploadResult.TransientError)

      coVerify(exactly = 1) { offlineSessions.drop(setOf("a")) }
    }

  @Test
  fun `session generation bump skips stale drop after reset`() =
    runTest {
      val sessions = listOf(session("a"))
      coEvery { offlineSessions.fetch() } returns sessions
      coEvery { mediaProvider.syncOfflineSessions(sessions, "device") } coAnswers {
        outboxGate.nextGeneration()
        OperationResult.Success(listOf(OfflineSessionSyncResult("a", success = true, error = null)))
      }

      assertEquals(OfflineSessionUploadResult.Acknowledged, service.uploadOnce(excluding = null))

      coVerify(exactly = 0) { offlineSessions.drop(any()) }
    }

  @Test
  fun `only network and server errors are transient`() {
    assertTrue(OperationError.NetworkError.isTransient())
    assertTrue(OperationError.InternalError.isTransient())
    assertFalse(OperationError.Unauthorized.isTransient())
    assertFalse(OperationError.NotFoundError.isTransient())
    assertFalse(OperationError.UnsupportedError.isTransient())
  }

  @Test
  fun `retry delay grows exponentially and is capped`() {
    assertEquals(5_000L, retryDelayMillis(0))
    assertEquals(10_000L, retryDelayMillis(1))
    assertEquals(300_000L, retryDelayMillis(6))
    assertEquals(300_000L, retryDelayMillis(7))
    assertEquals(300_000L, retryDelayMillis(1_000))
  }

  @Test
  fun `dropping all sessions delegates to the repository on the service scope`() =
    runTest {
      service.dropAllSessions().join()

      coVerify(exactly = 1) { offlineSessions.dropAll() }
      coVerify(exactly = 1) { mediaProvider.dropFinishedMarks() }
    }

  @Test
  fun `sessions for the same item and episode are sorted descending by updatedAt and uploadOnceWithIds tracks uploaded books`() =
    runTest {
      val sOld = session("s-old").copy(libraryItemId = "book-1", episodeId = null, startedAt = 1_000L, updatedAt = 2_000L)
      val pEp1Old =
        session("p1-old", LibraryType.PODCAST).copy(
          libraryItemId = "pod-1",
          episodeId = "ep-1",
          startedAt = 1_500L,
          updatedAt = 2_500L,
        )
      val sNew = session("s-new").copy(libraryItemId = "book-1", episodeId = null, startedAt = 3_000L, updatedAt = 9_000L)
      val pEp1New =
        session("p1-new", LibraryType.PODCAST).copy(
          libraryItemId = "pod-1",
          episodeId = "ep-1",
          startedAt = 4_000L,
          updatedAt = 8_000L,
        )
      val pEp2 =
        session("p2", LibraryType.PODCAST).copy(
          libraryItemId = "pod-1",
          episodeId = "ep-2",
          startedAt = 5_000L,
          updatedAt = 6_000L,
        )

      val captured = mutableListOf<List<OfflineSession>>()
      coEvery { offlineSessions.fetch() } returns listOf(sOld, pEp1Old, sNew, pEp1New, pEp2)
      coEvery { mediaProvider.syncOfflineSessions(capture(captured), "device") } answers {
        OperationResult.Success(
          firstArg<List<OfflineSession>>().map { OfflineSessionSyncResult(it.id, success = true, error = null) },
        )
      }

      val (outcome, uploadedIds) = service.uploadOnceWithIds(excluding = null)

      assertEquals(OfflineSessionUploadResult.Acknowledged, outcome)
      assertEquals(setOf("book-1", "pod-1"), uploadedIds)
      val sent = captured.single()
      assertEquals(listOf("s-new", "s-old"), sent.filter { it.libraryItemId == "book-1" }.map { it.id })
      assertEquals(listOf("p1-new", "p1-old"), sent.filter { it.episodeId == "ep-1" }.map { it.id })
    }

  @Test
  fun `uploadOnceWithIds aborts immediately when expectedGeneration mismatches outboxGate`() =
    runTest {
      val staleGeneration = outboxGate.generation()
      outboxGate.nextGeneration()

      val (outcome, uploadedIds) =
        service.uploadOnceWithIds(
          excluding = null,
          snapshot = listOf(session("a")),
          expectedGeneration = staleGeneration,
        )

      assertEquals(OfflineSessionUploadResult.Acknowledged, outcome)
      assertTrue(uploadedIds.isEmpty())
      coVerify(exactly = 0) { offlineSessions.fetch() }
      coVerify(exactly = 0) { mediaProvider.syncOfflineSessions(any(), any()) }
      coVerify(exactly = 0) { offlineSessions.drop(any()) }
    }

  private fun session(
    id: String,
    libraryType: LibraryType = LibraryType.LIBRARY,
  ) = OfflineSession(
    id = id,
    libraryItemId = "item-$id",
    episodeId = "episode-$id".takeIf { libraryType == LibraryType.PODCAST },
    libraryType = libraryType,
    displayTitle = "Title $id",
    displayAuthor = "Author",
    duration = 300.0,
    startTime = 10.0,
    currentTime = 55.0,
    timeListening = 45.0,
    startedAt = 1_000L,
    updatedAt = 46_000L,
  )
}
