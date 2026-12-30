package org.grakovne.lissen.content.cache.persistent.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.api.CachedFinishedMarkRepository
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.entity.CachedFinishedMarkEntity
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.FinishedMarkSyncState
import org.grakovne.lissen.domain.FinishedMarkSyncState.PENDING_CREATE
import org.grakovne.lissen.domain.FinishedMarkSyncState.PENDING_DELETE
import org.grakovne.lissen.domain.FinishedMarkSyncState.SYNCED
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CachedFinishedMarkDaoTest {
  private lateinit var db: LocalCacheStorage
  private lateinit var dao: CachedFinishedMarkDao
  private lateinit var bookDao: CachedBookDao
  private lateinit var offlineSessionRepository: OfflineSessionRepository
  private lateinit var localCacheRepository: LocalCacheRepository

  @Before
  fun setup() {
    db =
      Room
        .inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), LocalCacheStorage::class.java)
        .build()
    dao = db.cachedFinishedMarkDao()
    bookDao = db.cachedBookDao()

    val outboxGate = OutboxGate()
    val pendingActionRepository = PendingActionRepository(db.pendingActionDao(), outboxGate)
    offlineSessionRepository = OfflineSessionRepository(pendingActionRepository)
    localCacheRepository =
      LocalCacheRepository(
        cachedBookRepository = mockk(),
        cachedLibraryRepository = mockk(),
        cachedBookmarkRepository = mockk(),
        cachedFinishedMarkRepository = CachedFinishedMarkRepository(dao),
        offlineSessionRepository = offlineSessionRepository,
        catalogRepository = mockk(relaxed = true),
        database = db,
        pendingActionDao = db.pendingActionDao(),
        pendingActionRepository = pendingActionRepository,
        outboxGate = outboxGate,
      )
  }

  @After
  fun teardown() = db.close()

  @Test
  fun anUnknownBookIsNotFinished() =
    runBlocking {
      assertFalse(dao.finishedFlow(BOOK).first())
    }

  @Test
  fun withoutAMarkTheProgressDecides() =
    runBlocking {
      bookDao.upsertMediaProgress(progress(finished = true))
      assertTrue(dao.finishedFlow(BOOK).first())

      bookDao.upsertMediaProgress(progress(finished = false))
      assertFalse(dao.finishedFlow(BOOK).first())
    }

  @Test
  fun theMarkOverridesTheProgress() =
    runBlocking {
      bookDao.upsertMediaProgress(progress(finished = false))
      dao.upsert(mark(PENDING_CREATE))
      assertTrue(dao.finishedFlow(BOOK).first())
      dao.upsert(mark(SYNCED))
      assertTrue(dao.finishedFlow(BOOK).first())

      bookDao.upsertMediaProgress(progress(finished = true))
      dao.upsert(mark(PENDING_DELETE))
      assertFalse(dao.finishedFlow(BOOK).first())
    }

  @Test
  fun onlyTheExpectedStateIsUpdatedOrDeleted() =
    runBlocking {
      dao.upsert(mark(PENDING_DELETE))

      dao.updateSyncState(BOOK, from = PENDING_CREATE, to = SYNCED)
      assertEquals(0, dao.delete(BOOK, SYNCED))
      assertEquals(PENDING_DELETE, dao.fetchByLibraryItemId(BOOK)?.syncState)

      assertEquals(1, dao.delete(BOOK, PENDING_DELETE))
      assertNull(dao.fetchByLibraryItemId(BOOK))
    }

  @Test
  fun aMarkSetAgainIsNotTakenForTheUploadedOne() =
    runBlocking {
      dao.upsert(mark(PENDING_CREATE))

      dao.updateSyncState(BOOK, from = PENDING_CREATE, to = SYNCED, markedAt = 6L)
      assertEquals(PENDING_CREATE, dao.fetchByLibraryItemId(BOOK)?.syncState)

      dao.updateSyncState(BOOK, from = PENDING_CREATE, to = SYNCED, markedAt = 7L)
      assertEquals(mark(SYNCED), dao.fetchByLibraryItemId(BOOK))
    }

  @Test
  fun onlyUnsyncedMarksArePending() =
    runBlocking {
      dao.upsert(mark(SYNCED, id = "synced"))
      dao.upsert(mark(PENDING_CREATE, id = "created"))
      dao.upsert(mark(PENDING_DELETE, id = "deleted"))

      assertEquals(setOf("created", "deleted"), dao.fetchNonSyncedIds().toSet())
      assertEquals(setOf("created"), dao.fetchUnsentIds().toSet())
    }

  @Test
  fun aMarkWaitsForTheOfflineSessionsOfItsBook() =
    runBlocking {
      dao.upsert(mark(PENDING_CREATE, id = BOOK))
      dao.upsert(mark(PENDING_CREATE, id = BLOCKED_BOOK))

      val pendingSessionAction = offlineSessionAction(sessionId = "session-pending", bookId = BOOK, state = PendingActionState.PENDING)
      val blockedSessionAction =
        offlineSessionAction(sessionId = "session-blocked", bookId = BLOCKED_BOOK, state = PendingActionState.BLOCKED)
      db.pendingActionDao().upsert(pendingSessionAction)
      db.pendingActionDao().upsert(blockedSessionAction)

      assertTrue(offlineSessionRepository.hasSessions(BOOK))
      assertFalse(offlineSessionRepository.hasSessions(BLOCKED_BOOK))
      assertEquals(listOf(BLOCKED_BOOK), localCacheRepository.fetchPendingFinishedMarks())

      db.pendingActionDao().delete(pendingSessionAction.id)
      assertFalse(offlineSessionRepository.hasSessions(BOOK))
      assertEquals(setOf(BOOK, BLOCKED_BOOK), localCacheRepository.fetchPendingFinishedMarks().toSet())
    }

  @Test
  fun fetchNonSyncedIdsReturnsPendingCreateAndPendingDeleteOnly() =
    runBlocking {
      dao.upsert(mark(SYNCED, id = "synced"))
      dao.upsert(mark(PENDING_CREATE, id = "created"))
      dao.upsert(mark(PENDING_DELETE, id = "deleted"))

      assertEquals(setOf("created", "deleted"), dao.fetchNonSyncedIds().toSet())
    }

  @Test
  fun deleteSyncedByIdsDeletesOnlyMatchingSyncedMarks() =
    runBlocking {
      dao.upsert(mark(SYNCED, id = "s1"))
      dao.upsert(mark(SYNCED, id = "s2"))
      dao.upsert(mark(PENDING_CREATE, id = "pc"))
      dao.upsert(mark(PENDING_DELETE, id = "pd"))

      val deleted = dao.deleteSyncedByIds(listOf("s1", "pc", "pd"))
      assertEquals(1, deleted)
      assertNull(dao.fetchByLibraryItemId("s1"))
      assertEquals(SYNCED, dao.fetchByLibraryItemId("s2")?.syncState)
      assertEquals(PENDING_CREATE, dao.fetchByLibraryItemId("pc")?.syncState)
      assertEquals(PENDING_DELETE, dao.fetchByLibraryItemId("pd")?.syncState)
    }

  @Test
  fun deleteByIdsDeletesMatchingMarksRegardlessOfSyncState() =
    runBlocking {
      dao.upsert(mark(SYNCED, id = "s1"))
      dao.upsert(mark(PENDING_CREATE, id = "pc"))
      dao.upsert(mark(PENDING_DELETE, id = "pd"))
      dao.upsert(mark(SYNCED, id = "keep"))

      val deleted = dao.deleteByIds(listOf("s1", "pc", "pd"))
      assertEquals(3, deleted)
      assertNull(dao.fetchByLibraryItemId("s1"))
      assertNull(dao.fetchByLibraryItemId("pc"))
      assertNull(dao.fetchByLibraryItemId("pd"))
      assertEquals(SYNCED, dao.fetchByLibraryItemId("keep")?.syncState)
    }

  @Test
  fun theServerDecidesWhetherTheBookIsFinishedButOnlyANewerPositionIsTaken() =
    runBlocking {
      bookDao.adoptMediaProgress(progress(finished = false, lastUpdate = 1L))
      assertNull("a book never played here gets no row", bookDao.fetchMediaProgress(BOOK))

      bookDao.adoptMediaProgress(progress(finished = true, lastUpdate = 2L))
      assertEquals(progress(finished = true, lastUpdate = 2L), bookDao.fetchMediaProgress(BOOK))

      bookDao.adoptMediaProgress(progress(finished = false, lastUpdate = 1L).copy(currentTime = 5.0))
      assertEquals(progress(finished = false, lastUpdate = 2L), bookDao.fetchMediaProgress(BOOK))

      bookDao.adoptMediaProgress(progress(finished = false, lastUpdate = 3L).copy(currentTime = 5.0))
      assertEquals(5.0, bookDao.fetchMediaProgress(BOOK)?.currentTime)
    }

  @Test
  fun aStalePendingDeleteDoesNotRemoveAReplacementPendingDeleteWithNewerMarkedAt() =
    runBlocking {
      dao.upsert(mark(PENDING_DELETE, markedAt = 20L))

      assertEquals(0, dao.delete(BOOK, PENDING_DELETE, markedAt = 10L))
      assertEquals(mark(PENDING_DELETE, markedAt = 20L), dao.fetchByLibraryItemId(BOOK))

      assertEquals(1, dao.delete(BOOK, PENDING_DELETE, markedAt = 20L))
      assertNull(dao.fetchByLibraryItemId(BOOK))
    }

  @Test
  fun adoptMediaProgressPreservesStoredProgressIdWhenIncomingProgressIdIsNullAndOverridesWhenNonNull() =
    runBlocking {
      bookDao.upsertMediaProgress(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 10.0,
          isFinished = false,
          lastUpdate = 10L,
          progressId = "mp-server-1",
        ),
      )

      // Newer lastUpdate with progressId = null preserves stored progressId
      bookDao.adoptMediaProgress(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 45.0,
          isFinished = false,
          lastUpdate = 20L,
          progressId = null,
        ),
      )
      assertEquals(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 45.0,
          isFinished = false,
          lastUpdate = 20L,
          progressId = "mp-server-1",
        ),
        bookDao.fetchMediaProgress(BOOK),
      )

      // Older lastUpdate updates only isFinished while preserving currentTime, lastUpdate, and progressId
      bookDao.adoptMediaProgress(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 5.0,
          isFinished = true,
          lastUpdate = 15L,
          progressId = null,
        ),
      )
      assertEquals(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 45.0,
          isFinished = true,
          lastUpdate = 20L,
          progressId = "mp-server-1",
        ),
        bookDao.fetchMediaProgress(BOOK),
      )

      // Newer lastUpdate with explicit non-null progressId replaces stored progressId
      bookDao.adoptMediaProgress(
        MediaProgressEntity(
          bookId = BOOK,
          currentTime = 60.0,
          isFinished = false,
          lastUpdate = 30L,
          progressId = "mp-server-2",
        ),
      )
      assertEquals("mp-server-2", bookDao.fetchMediaProgress(BOOK)?.progressId)
      assertEquals(60.0, bookDao.fetchMediaProgress(BOOK)?.currentTime)
    }

  private fun mark(
    syncState: FinishedMarkSyncState,
    id: String = BOOK,
    markedAt: Long = 7L,
  ) = CachedFinishedMarkEntity(libraryItemId = id, currentTime = 10.0, duration = 100.0, markedAt = markedAt, syncState = syncState)

  private fun offlineSessionAction(
    sessionId: String,
    bookId: String,
    state: PendingActionState,
  ): PendingActionEntity {
    val session =
      OfflineSession(
        id = sessionId,
        libraryItemId = bookId,
        episodeId = null,
        libraryType = LibraryType.LIBRARY,
        displayTitle = "Title",
        displayAuthor = null,
        duration = 100.0,
        startTime = 0.0,
        currentTime = 10.0,
        timeListening = 10.0,
        startedAt = 1L,
        updatedAt = 2L,
      )
    return PendingActionEntity(
      id = PendingActionRepository.offlineSessionActionId(sessionId),
      type = PendingActionType.OFFLINE_SESSION.name,
      payload = moshi.adapter(OfflineSession::class.java).toJson(session),
      createdAt = 1L,
      updatedAt = 2L,
      attempts = 0,
      lastError = null,
      state = state.name,
    )
  }

  private fun progress(
    finished: Boolean,
    lastUpdate: Long = 1L,
  ) = MediaProgressEntity(bookId = BOOK, currentTime = 10.0, isFinished = finished, lastUpdate = lastUpdate)

  private companion object {
    private const val BOOK = "book"
    private const val BLOCKED_BOOK = "blocked-book"
  }
}
