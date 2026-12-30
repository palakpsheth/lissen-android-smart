package org.grakovne.lissen.content.cache.persistent.api

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackProgress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OfflineSessionRepositoryTest {
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val outboxGate = OutboxGate()
  private val repository = OfflineSessionRepository(pendingActions, outboxGate)

  @Test
  fun `fetch returns only pending decoded offline sessions ordered by startedAt and ignores blocked rows`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(
          offlineAction(session(id = "s2", startedAt = 2_000L)),
          PendingAction("progress:b1", PendingActionType.PROGRESS_UPDATE, "{}", 1L, 1L, 0, null, PendingActionState.PENDING),
          offlineAction(session(id = "s1", startedAt = 1_000L)),
        )
      coEvery { pendingActions.fetchAll() } returns
        listOf(
          offlineAction(session(id = "s-blocked", startedAt = 500L)).copy(state = PendingActionState.BLOCKED),
          offlineAction(session(id = "s2", startedAt = 2_000L)),
          offlineAction(session(id = "s1", startedAt = 1_000L)),
        )

      val result = repository.fetch()

      assertEquals(listOf("s1", "s2"), result.map { it.id })
      assertEquals(listOf(LibraryType.LIBRARY, LibraryType.LIBRARY), result.map { it.libraryType })
      coVerify(exactly = 1) { pendingActions.fetchPending() }
      coVerify(exactly = 0) { pendingActions.fetchAll() }
    }

  @Test
  fun `a first snapshot with nothing listened opens no row`() =
    runTest {
      coEvery { pendingActions.fetchById("offline_session:session") } returns null

      val written = repository.record("session", item(), LibraryType.LIBRARY, 0, PlaybackProgress(5.0, 5.0), timeListened = 0.0)

      assertFalse(written)
      coVerify(exactly = 0) { pendingActions.enqueueOfflineSession(any(), any(), any()) }
    }

  @Test
  fun `allowZeroListening records a new row and forwards notifyEnqueued`() =
    runTest {
      val stored = slot<OfflineSession>()
      coEvery { pendingActions.fetchById("offline_session:ep-end") } returns null

      val written =
        repository.record(
          sessionId = "ep-end",
          item = item(),
          libraryType = LibraryType.PODCAST,
          chapterIndex = 0,
          progress = PlaybackProgress(120.0, 120.0),
          timeListened = 0.0,
          allowZeroListening = true,
          notifyEnqueued = false,
        )

      assertTrue(written)
      coVerify(exactly = 1) { pendingActions.enqueueOfflineSession(capture(stored), any(), notifyEnqueued = false) }
      assertEquals("ep-end", stored.captured.id)
      assertEquals(0.0, stored.captured.timeListening)
    }

  @Test
  fun `a first snapshot with listened time enqueues an offline session`() =
    runTest {
      val stored = slot<OfflineSession>()
      var lockedDuringFetch = false
      var lockedDuringEnqueue = false
      var lockedDuringNotify = true
      coEvery { pendingActions.fetchById("offline_session:session") } answers {
        lockedDuringFetch = outboxGate.dbMutex.isLocked
        null
      }
      coEvery { pendingActions.enqueueOfflineSession(capture(stored), any(), notifyEnqueued = false) } answers {
        lockedDuringEnqueue = outboxGate.dbMutex.isLocked
        offlineAction(firstArg())
      }
      io.mockk.every { pendingActions.notifyEnqueued() } answers {
        lockedDuringNotify = outboxGate.dbMutex.isLocked
      }

      val written = repository.record("session", item(), LibraryType.LIBRARY, 0, PlaybackProgress(5.0, 5.0), timeListened = 4.0)

      assertTrue(written)
      assertTrue(lockedDuringFetch)
      assertTrue(lockedDuringEnqueue)
      assertFalse(lockedDuringNotify)
      assertEquals("session", stored.captured.id)
      assertEquals(4.0, stored.captured.timeListening)
      assertEquals(5.0, stored.captured.startTime)
    }

  @Test
  fun `record skips read and write when expectedGeneration mismatches`() =
    runTest {
      val staleGen = outboxGate.generation()
      outboxGate.nextGeneration()

      val written =
        repository.record(
          sessionId = "session",
          item = item(),
          libraryType = LibraryType.LIBRARY,
          chapterIndex = 0,
          progress = PlaybackProgress(5.0, 5.0),
          timeListened = 4.0,
          allowZeroListening = false,
          notifyEnqueued = true,
          expectedGeneration = staleGen,
        )

      assertFalse(written)
      coVerify(exactly = 0) { pendingActions.fetchById(any()) }
      coVerify(exactly = 0) { pendingActions.enqueueOfflineSession(any(), any(), any()) }
    }

  @Test
  fun `record accumulates into the existing offline session action`() =
    runTest {
      val stored = slot<OfflineSession>()
      coEvery { pendingActions.fetchById("offline_session:s1") } returns
        offlineAction(session(id = "s1", currentTime = 30.0, timeListening = 20.0))

      repository.record(
        sessionId = "s1",
        item = item(),
        libraryType = LibraryType.LIBRARY,
        chapterIndex = 0,
        progress = PlaybackProgress(currentTotalTime = 45.0, currentChapterTime = 45.0),
        timeListened = 15.0,
      )

      coVerify { pendingActions.enqueueOfflineSession(capture(stored), any(), notifyEnqueued = false) }
      assertEquals("s1", stored.captured.id)
      assertEquals(45.0, stored.captured.currentTime)
      assertEquals(35.0, stored.captured.timeListening)
      assertEquals(10.0, stored.captured.startTime)
    }

  @Test
  fun `drop removes the prefixed ids`() =
    runTest {
      repository.drop(listOf("s1", "s2"))

      coVerify(exactly = 1) {
        pendingActions.deleteByIds(match { it.toSet() == setOf("offline_session:s1", "offline_session:s2") })
      }
    }

  @Test
  fun `drop with no ids does not query outbox`() =
    runTest {
      repository.drop(emptyList())

      coVerify(exactly = 0) { pendingActions.deleteByIds(any()) }
    }

  @Test
  fun `dropAll clears offline sessions in outbox`() =
    runTest {
      repository.dropAll()

      coVerify(exactly = 1) { pendingActions.dropOfflineSessions() }
    }

  @Test
  fun `pendingLibraryItemIds and hasSessions count only pending offline session rows`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns
        listOf(
          offlineAction(session(id = "s1").copy(libraryItemId = "book-1")),
          offlineAction(session(id = "s2").copy(libraryItemId = "book-blocked")).copy(state = PendingActionState.BLOCKED),
          offlineAction(session(id = "s3").copy(libraryItemId = "   ")),
          PendingAction("progress:book-2", PendingActionType.PROGRESS_UPDATE, "{}", 1L, 1L, 0, null, PendingActionState.PENDING),
        )

      assertEquals(setOf("book-1"), repository.pendingLibraryItemIds())
      assertTrue(repository.hasSessions("book-1"))
      assertFalse(repository.hasSessions("book-blocked"))
      assertFalse(repository.hasSessions("book-2"))
      assertFalse(repository.hasSessions(""))
    }

  private fun item() =
    DetailedItem(
      id = "item",
      title = "Book",
      subtitle = null,
      author = "Author",
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "library",
      libraryType = LibraryType.LIBRARY,
      localProvided = true,
      createdAt = 0L,
      updatedAt = 0L,
    )

  private fun session(
    id: String = "session",
    currentTime: Double = 20.0,
    timeListening: Double = 10.0,
    startedAt: Long = 1_000L,
  ) = OfflineSession(
    id = id,
    libraryItemId = "item",
    episodeId = null,
    libraryType = LibraryType.LIBRARY,
    displayTitle = "Book",
    displayAuthor = "Author",
    duration = 300.0,
    startTime = 10.0,
    currentTime = currentTime,
    timeListening = timeListening,
    startedAt = startedAt,
    updatedAt = 2_000L,
  )

  private fun offlineAction(session: OfflineSession) =
    PendingAction(
      id = "offline_session:${session.id}",
      type = PendingActionType.OFFLINE_SESSION,
      payload = moshi.adapter(OfflineSession::class.java).toJson(session),
      createdAt = session.startedAt,
      updatedAt = session.updatedAt,
      attempts = 0,
      lastError = null,
      state = PendingActionState.PENDING,
    )
}
