package org.grakovne.lissen.content.outbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PendingActionRepositoryTest {
  private val dao = mockk<PendingActionDao>(relaxed = true)
  private val gate = OutboxGate()
  private val repository = PendingActionRepository(dao, gate)

  @Test
  fun `progress updates write a pending row keyed by book`() =
    runBlocking {
      val saved = slot<PendingActionEntity>()
      coEvery { dao.upsert(capture(saved)) } returns Unit

      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = 100L)

      assertEquals("progress:b1", saved.captured.id)
      assertEquals("PROGRESS_UPDATE", saved.captured.type)
      assertEquals("PENDING", saved.captured.state)
      assertEquals(100L, saved.captured.createdAt)
      assertEquals(
        ProgressUpdatePayload("b1", isFinished = true),
        moshi.adapter(ProgressUpdatePayload::class.java).fromJson(saved.captured.payload),
      )
    }

  @Test
  fun `re-enqueueing a book stamps fresh createdAt and overwrites the intent`() =
    runBlocking {
      coEvery { dao.fetchById("progress:b1") } returns
        PendingActionEntity("progress:b1", "PROGRESS_UPDATE", "{}", 10L, 10L, 3, "old", "BLOCKED")
      val saved = slot<PendingActionEntity>()
      coEvery { dao.upsert(capture(saved)) } returns Unit

      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = false)), now = 500L)

      assertEquals(500L, saved.captured.createdAt)
      assertEquals(500L, saved.captured.updatedAt)
      assertEquals(0, saved.captured.attempts)
      assertEquals("PENDING", saved.captured.state)
    }

  @Test
  fun `enqueueing a bookmark delete removes the pending create`() =
    runBlocking {
      val bookmark = Bookmark("b1", "Mark", 42.0, 1000L, BookmarkSyncState.SYNCED)

      repository.enqueueBookmarkDelete(bookmark, now = 5L)

      coVerify { dao.delete("bookmark:create:b1:42") }
      coVerify { dao.upsert(match { it.id == "bookmark:delete:b1:42" && it.type == "BOOKMARK_DELETE" }) }
    }

  @Test
  fun `enqueueing a bookmark create removes the pending delete`() =
    runBlocking {
      val bookmark = Bookmark("b1", "Mark", 42.9, 1000L, BookmarkSyncState.PENDING_CREATE)

      repository.enqueueBookmarkCreate(bookmark, now = 5L)

      coVerify { dao.delete("bookmark:delete:b1:42") }
      coVerify { dao.upsert(match { it.id == "bookmark:create:b1:42" && it.type == "BOOKMARK_CREATE" }) }
    }

  @Test
  fun `enqueueOfflineSession writes prefixed row and keeps existing createdAt`() =
    runBlocking {
      coEvery { dao.fetchById("offline_session:s1") } returns
        PendingActionEntity("offline_session:s1", "OFFLINE_SESSION", "{}", 12L, 15L, 1, "err", "PENDING")
      val saved = slot<PendingActionEntity>()
      coEvery { dao.upsert(capture(saved)) } returns Unit

      val session =
        OfflineSession(
          id = "s1",
          libraryItemId = "b1",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Dune",
          displayAuthor = "Frank Herbert",
          duration = 300.0,
          startTime = 10.0,
          currentTime = 50.0,
          timeListening = 40.0,
          startedAt = 100L,
          updatedAt = 200L,
        )

      repository.enqueueOfflineSession(session, now = 250L)

      assertEquals("offline_session:s1", saved.captured.id)
      assertEquals(12L, saved.captured.createdAt)
      assertEquals(250L, saved.captured.updatedAt)
      assertEquals(0, saved.captured.attempts)
    }

  @Test
  fun `deleteIfUnchanged returns whether a row was deleted`() =
    runBlocking {
      coEvery { dao.deleteIfUnchanged("progress:b1", 7L) } returns 1

      assertTrue(repository.deleteIfUnchanged("progress:b1", 7L))
    }

  @Test
  fun `markFailure increments attempts when updatedAt matches and ignores stale rows`() =
    runBlocking {
      coEvery { dao.fetchById("progress:b1") } returns
        PendingActionEntity("progress:b1", "PROGRESS_UPDATE", "{}", 1L, 10L, 2, null, "PENDING")
      coEvery { dao.updateFailure("progress:b1", 10L, 3, "503", "PENDING", 20L) } returns 1

      assertTrue(repository.markFailure("progress:b1", 10L, "503", PendingActionState.PENDING, now = 20L))
      assertFalse(repository.markFailure("progress:b1", 9L, "503", PendingActionState.PENDING, now = 20L))
    }

  @Test
  fun `pendingBookIds extracts book ids from pending progress rows`() =
    runBlocking {
      val json = moshi.adapter(ProgressUpdatePayload::class.java).toJson(ProgressUpdatePayload("book-7", isFinished = true))
      coEvery { dao.fetchByType("PROGRESS_UPDATE") } returns
        listOf(
          PendingActionEntity("progress:book-7", "PROGRESS_UPDATE", json, 1L, 1L, 0, null, "PENDING"),
        )

      assertEquals(setOf("book-7"), repository.pendingBookIds())
    }

  @Test
  fun `observeCount maps missing entity to zero and present entity to one`() =
    runBlocking {
      every { dao.observeById("progress:missing") } returns flowOf(null)
      every { dao.observeById("progress:present") } returns
        flowOf(PendingActionEntity("progress:present", "PROGRESS_UPDATE", "{}", 1L, 1L, 0, null, "PENDING"))

      assertEquals(0, repository.observeCount("progress:missing").first())
      assertEquals(1, repository.observeCount("progress:present").first())
    }

  @Test
  fun `onEnqueued listener is invoked outside dbMutex`() =
    runBlocking {
      var lockHeldDuringCallback = true
      repository.setOnEnqueued {
        lockHeldDuringCallback = gate.dbMutex.isLocked
      }

      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = 1L)

      assertFalse(lockHeldDuringCallback)
    }

  @Test
  fun `same-millisecond replacement produces strictly greater updatedAt and rejects stale ack or failure`() =
    runBlocking {
      val rows = linkedMapOf<String, PendingActionEntity>()
      coEvery { dao.fetchById(any()) } answers { rows[firstArg()] }
      coEvery { dao.upsert(any()) } answers {
        val entity = firstArg<PendingActionEntity>()
        rows[entity.id] = entity
      }
      coEvery { dao.delete(any()) } answers {
        if (rows.remove(firstArg()) != null) 1 else 0
      }
      coEvery { dao.deleteIfUnchanged(any(), any()) } answers {
        val id = firstArg<String>()
        val expected = secondArg<Long>()
        if (rows[id]?.updatedAt == expected) {
          rows.remove(id)
          1
        } else {
          0
        }
      }
      coEvery { dao.updateFailure(any(), any(), any(), any(), any(), any()) } answers {
        val id = firstArg<String>()
        val expected = secondArg<Long>()
        val existing = rows[id]
        if (existing != null && existing.updatedAt == expected) {
          rows[id] =
            existing.copy(
              attempts = thirdArg(),
              lastError = arg(3),
              state = arg(4),
              updatedAt = arg(5),
            )
          1
        } else {
          0
        }
      }

      val now = 1_000L
      val first = repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = now).single()
      val replacement = repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = false)), now = now).single()

      assertTrue(replacement.updatedAt > first.updatedAt)
      assertFalse(repository.deleteIfUnchanged(first.id, first.updatedAt))
      assertFalse(repository.markFailure(first.id, first.updatedAt, "503", PendingActionState.BLOCKED, now = now))
      assertEquals(replacement.updatedAt, rows[first.id]?.updatedAt)
      assertEquals("PENDING", rows[first.id]?.state)
      assertEquals(
        ProgressUpdatePayload("b1", isFinished = false),
        moshi.adapter(ProgressUpdatePayload::class.java).fromJson(rows[first.id]!!.payload),
      )

      assertTrue(repository.markFailure(first.id, replacement.updatedAt, "503", PendingActionState.PENDING, now = now))
      val afterFailureUpdatedAt = rows[first.id]!!.updatedAt
      assertTrue(afterFailureUpdatedAt > replacement.updatedAt)

      val bookmark = Bookmark("b1", "Mark", 42.0, now, BookmarkSyncState.PENDING_CREATE)
      val bmCreate1 = repository.enqueueBookmarkCreate(bookmark, now = now)
      val bmDelete = repository.enqueueBookmarkDelete(bookmark, now = now)
      val bmCreate2 = repository.enqueueBookmarkCreate(bookmark, now = now)
      assertTrue(bmDelete.updatedAt > bmCreate1.updatedAt)
      assertTrue(bmCreate2.updatedAt > bmDelete.updatedAt)

      val session =
        OfflineSession(
          id = "s1",
          libraryItemId = "b1",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Dune",
          displayAuthor = "Frank Herbert",
          duration = 300.0,
          startTime = 0.0,
          currentTime = 30.0,
          timeListening = 30.0,
          startedAt = now,
          updatedAt = now,
        )
      val sess1 = repository.enqueueOfflineSession(session, now = now)
      val sess2 = repository.enqueueOfflineSession(session.copy(currentTime = 60.0), now = now)
      assertTrue(sess2.updatedAt > sess1.updatedAt)
    }

  @Test
  fun `pendingBookIds includes both pending progress updates and pending offline sessions`() =
    runBlocking {
      val progressJson = moshi.adapter(ProgressUpdatePayload::class.java).toJson(ProgressUpdatePayload("book-7", isFinished = true))
      val sessionJson =
        moshi.adapter(OfflineSession::class.java).toJson(
          OfflineSession(
            id = "sess-9",
            libraryItemId = "book-9",
            episodeId = null,
            libraryType = LibraryType.LIBRARY,
            displayTitle = "Book 9",
            displayAuthor = null,
            duration = 100.0,
            startTime = 0.0,
            currentTime = 25.0,
            timeListening = 25.0,
            startedAt = 10L,
            updatedAt = 20L,
          ),
        )
      coEvery { dao.fetchByType("PROGRESS_UPDATE") } returns
        listOf(
          PendingActionEntity("progress:book-7", "PROGRESS_UPDATE", progressJson, 1L, 1L, 0, null, "PENDING"),
        )
      coEvery { dao.fetchByType("OFFLINE_SESSION") } returns
        listOf(
          PendingActionEntity("offline_session:sess-9", "OFFLINE_SESSION", sessionJson, 1L, 1L, 0, null, "PENDING"),
        )

      assertEquals(setOf("book-7", "book-9"), repository.pendingBookIds())
    }

  @Test
  fun `bookmark enqueue skips listener when notifyEnqueued is false until notifyEnqueued is invoked`() =
    runBlocking {
      var notifications = 0
      repository.setOnEnqueued { notifications++ }
      val bookmark = Bookmark("b1", "Mark", 12.0, 100L, BookmarkSyncState.PENDING_CREATE)

      repository.enqueueBookmarkCreate(bookmark, now = 100L, notifyEnqueued = false)
      repository.enqueueBookmarkDelete(bookmark, now = 101L, notifyEnqueued = false)
      assertEquals(0, notifications)

      repository.notifyEnqueued()
      assertEquals(1, notifications)
    }

  @Test
  fun `enqueuePositionUpdate writes position prefix with fresh createdAt and duration payload`() =
    runBlocking {
      val rows = linkedMapOf<String, PendingActionEntity>()
      coEvery { dao.fetchById(any()) } answers { rows[firstArg()] }
      coEvery { dao.upsert(any()) } answers {
        val entity = firstArg<PendingActionEntity>()
        rows[entity.id] = entity
      }

      val first =
        repository.enqueuePositionUpdate(
          payload = ProgressUpdatePayload(libraryItemId = "b1", currentTime = 30.0, progress = 0.1, duration = 300.0),
          now = 100L,
        )
      val second =
        repository.enqueuePositionUpdate(
          payload = ProgressUpdatePayload(libraryItemId = "b1", currentTime = 90.0, progress = 0.3, duration = 300.0),
          now = 250L,
        )

      assertEquals("position:b1", PendingActionRepository.positionActionId("b1"))
      assertEquals("position:b1", first.id)
      assertEquals(100L, first.createdAt)
      assertEquals(250L, second.createdAt)
      assertTrue(second.updatedAt >= 250L)

      val decoded = moshi.adapter(ProgressUpdatePayload::class.java).fromJson(second.payload)!!
      assertEquals(90.0, decoded.currentTime)
      assertEquals(0.3, decoded.progress)
      assertEquals(300.0, decoded.duration)
    }

  @Test
  fun `enqueueOfflineSession atomically deletes pending position action for that book and honors notifyEnqueued false`() =
    runBlocking {
      var notifications = 0
      repository.setOnEnqueued { notifications++ }

      val session =
        OfflineSession(
          id = "s-new",
          libraryItemId = "b1",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Dune",
          displayAuthor = "Frank Herbert",
          duration = 300.0,
          startTime = 90.0,
          currentTime = 120.0,
          timeListening = 30.0,
          startedAt = 300L,
          updatedAt = 330L,
        )

      repository.enqueueOfflineSession(session, now = 330L, notifyEnqueued = false)

      coVerify { dao.delete("position:b1") }
      assertEquals(0, notifications)
    }

  @Test
  fun `pendingBookIds recognizes position-prefixed progress rows even when payload falls back to action id`() =
    runBlocking {
      val positionJson =
        moshi
          .adapter(ProgressUpdatePayload::class.java)
          .toJson(ProgressUpdatePayload("book-pos-1", currentTime = 15.0, progress = 0.1, duration = 150.0))
      coEvery { dao.fetchByType("PROGRESS_UPDATE") } returns
        listOf(
          PendingActionEntity("position:book-pos-1", "PROGRESS_UPDATE", positionJson, 1L, 1L, 0, null, "PENDING"),
          PendingActionEntity("position:book-pos-fallback", "PROGRESS_UPDATE", "invalid-json", 2L, 2L, 0, null, "PENDING"),
        )
      coEvery { dao.fetchByType("OFFLINE_SESSION") } returns emptyList()

      assertEquals(setOf("book-pos-1", "book-pos-fallback"), repository.pendingBookIds())
    }

  @Test
  fun `enqueueOfflineSession and enqueuePositionUpdate delete non-delete progress rows but coexist after deleteProgressId rows`() =
    runBlocking {
      val rows = linkedMapOf<String, PendingActionEntity>()
      coEvery { dao.fetchById(any()) } answers { rows[firstArg()] }
      coEvery { dao.upsert(any()) } answers {
        val entity = firstArg<PendingActionEntity>()
        rows[entity.id] = entity
      }
      coEvery { dao.delete(any()) } answers {
        if (rows.remove(firstArg()) != null) 1 else 0
      }

      // 1. Non-delete progress:b1 (isFinished = true) is deleted by newer enqueuePositionUpdate
      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = 100L)
      assertTrue("progress:b1" in rows)

      repository.enqueuePositionUpdate(
        payload = ProgressUpdatePayload("b1", currentTime = 45.0, progress = 0.15, duration = 300.0),
        now = 200L,
      )
      assertFalse("progress:b1" in rows)
      assertTrue("position:b1" in rows)

      // 2. Non-delete progress:b1 (isFinished = false) is deleted by newer enqueueOfflineSession
      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = false)), now = 300L)
      assertTrue("progress:b1" in rows)
      assertFalse("position:b1" in rows)

      val session =
        OfflineSession(
          id = "s-listen",
          libraryItemId = "b1",
          episodeId = null,
          libraryType = LibraryType.LIBRARY,
          displayTitle = "Dune",
          displayAuthor = "Frank Herbert",
          duration = 300.0,
          startTime = 0.0,
          currentTime = 60.0,
          timeListening = 60.0,
          startedAt = 350L,
          updatedAt = 410L,
        )
      repository.enqueueOfflineSession(session, now = 410L)
      assertFalse("progress:b1" in rows)
      assertTrue("offline_session:s-listen" in rows)
      rows.clear()

      // 3. Delete progress:b1 (deleteProgressId != null) coexists with both position:b1 and offline_session:* and drains first
      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", deleteProgressId = "mp-1")), now = 500L)
      val posCoexisting =
        repository.enqueuePositionUpdate(
          payload = ProgressUpdatePayload("b1", currentTime = 90.0, progress = 0.3, duration = 300.0),
          now = 500L,
        )
      assertTrue("progress:b1" in rows)
      assertTrue("position:b1" in rows)
      assertTrue(posCoexisting.createdAt > rows["progress:b1"]!!.createdAt)

      val sessSameMs =
        repository.enqueueOfflineSession(
          session = session.copy(id = "s-after-delete", startedAt = 500L, updatedAt = 500L),
          now = 500L,
        )
      assertTrue("progress:b1" in rows)
      assertFalse("position:b1" in rows)
      assertTrue("offline_session:s-after-delete" in rows)
      assertTrue(sessSameMs.createdAt > rows["progress:b1"]!!.createdAt)
    }
}
