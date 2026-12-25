package org.grakovne.lissen.content.cache.persistent.api

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.content.cache.persistent.dao.DownloadQueueDao
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity
import org.grakovne.lissen.content.cache.persistent.entity.toDomain
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadQueueRepositoryTest {
  private val dao = mockk<DownloadQueueDao>(relaxed = true)
  private val repository = DownloadQueueRepository(dao)

  private fun entity(
    id: String,
    state: DownloadQueueState,
    seriesId: String? = null,
  ) = DownloadQueueEntity(
    itemId = id,
    title = "Title $id",
    seriesId = seriesId,
    seriesTitle = null,
    optionId = "all_items",
    currentPosition = 0.0,
    libraryId = "lib-1",
    libraryType = "LIBRARY",
    state = state.name,
    sequential = seriesId != null,
    bytesDone = 0,
    bytesTotal = 0,
    attempts = 0,
    lastError = null,
    enqueuedAt = 1,
    updatedAt = 1,
  )

  @Test
  fun `enqueueBook persists a queued row`() =
    runBlocking {
      val item = repository.enqueueBook("b1", "Dune", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)

      assertEquals("b1", item.itemId)
      assertEquals(DownloadQueueState.QUEUED, item.state)
      coVerify { dao.upsert(match { it.itemId == "b1" && it.optionId == "all_items" && !it.sequential }) }
    }

  @Test
  fun `enqueueSeries marks every book queued and sequential`() =
    runBlocking {
      val items =
        repository.enqueueSeries(
          seriesId = "s1",
          seriesTitle = "Dune",
          libraryId = "lib-1",
          libraryType = LibraryType.LIBRARY,
          books = listOf("b1" to "Dune", "b2" to "Dune Messiah"),
        )

      assertEquals(2, items.size)
      assertTrue(items.all { it.sequential && it.seriesId == "s1" })
      coVerify(exactly = 2) { dao.upsert(match { it.seriesId == "s1" && it.sequential && it.state == "QUEUED" }) }
    }

  @Test
  fun `pauseSeries pauses only active or queued rows of that series`() =
    runBlocking {
      coEvery { dao.fetchBySeries("s1") } returns
        listOf(
          entity("b1", DownloadQueueState.ACTIVE, "s1"),
          entity("b2", DownloadQueueState.QUEUED, "s1"),
          entity("b3", DownloadQueueState.PAUSED, "s1"),
        )

      repository.pauseSeries("s1")

      coVerify { dao.updateState("b1", "PAUSED", any(), any(), any(), any(), any()) }
      coVerify { dao.updateState("b2", "PAUSED", any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { dao.updateState("b3", any(), any(), any(), any(), any(), any()) }
    }

  @Test
  fun `resumeSeries requeues only paused rows of that series`() =
    runBlocking {
      coEvery { dao.fetchBySeries("s1") } returns
        listOf(
          entity("b1", DownloadQueueState.PAUSED, "s1"),
          entity("b2", DownloadQueueState.QUEUED, "s1"),
        )

      repository.resumeSeries("s1")

      coVerify { dao.updateState("b1", "QUEUED", any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { dao.updateState("b2", any(), any(), any(), any(), any(), any()) }
    }

  @Test
  fun `stopSeries deletes every row of the series`() =
    runBlocking {
      repository.stopSeries("s1")

      coVerify { dao.deleteBySeries("s1") }
    }

  @Test
  fun `recoverOnStart requeues active rows and keeps paused rows`() =
    runBlocking {
      coEvery { dao.fetchAll() } returns
        listOf(
          entity("b1", DownloadQueueState.ACTIVE),
          entity("b2", DownloadQueueState.PAUSED),
          entity("b3", DownloadQueueState.QUEUED),
        )

      val recovered = repository.recoverOnStart()

      coVerify { dao.updateState("b1", "QUEUED", any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { dao.updateState("b2", "QUEUED", any(), any(), any(), any(), any()) }
      assertEquals(setOf("b1", "b3"), recovered.map { it.itemId }.toSet())
    }

  @Test
  fun `progress is the bytes fraction clamped to zero and one`() {
    assertEquals(0.0, entity("b1", DownloadQueueState.ACTIVE).toDomain().progress)
    assertEquals(0.25, entity("b1", DownloadQueueState.ACTIVE).copy(bytesDone = 50, bytesTotal = 200).toDomain().progress)
    assertEquals(1.0, entity("b1", DownloadQueueState.ACTIVE).copy(bytesDone = 300, bytesTotal = 200).toDomain().progress)
  }

  @Test
  fun `toTask maps option, position, libraryType, sequential and seriesId`() {
    val task =
      entity("b1", DownloadQueueState.QUEUED, seriesId = "s1")
        .copy(optionId = "remaining_items", currentPosition = 123.5)
        .toDomain()
        .toTask()

    assertEquals("b1", task.itemId)
    assertEquals(RemainingItemsDownloadOption, task.options)
    assertEquals(123.5, task.currentPosition)
    assertEquals(LibraryType.LIBRARY, task.libraryType)
    assertTrue(task.sequential)
    assertEquals("s1", task.seriesId)
  }
}
