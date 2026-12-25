package org.grakovne.lissen.content.cache.persistent.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.grakovne.lissen.content.cache.persistent.dao.DownloadQueueDao
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity
import org.grakovne.lissen.content.cache.persistent.entity.toDomain
import org.grakovne.lissen.content.cache.persistent.entity.toEntity
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadQueueRepository
  @Inject
  constructor(
    private val dao: DownloadQueueDao,
  ) {
    fun observeAll(): Flow<List<DownloadQueueItem>> =
      dao.observeAll().map { entities ->
        entities.map(DownloadQueueEntity::toDomain)
      }

    fun observeById(itemId: String): Flow<DownloadQueueItem?> =
      dao.observeById(itemId).map { entity ->
        entity?.toDomain()
      }

    suspend fun fetchAll(): List<DownloadQueueItem> = dao.fetchAll().map(DownloadQueueEntity::toDomain)

    suspend fun fetchById(itemId: String): DownloadQueueItem? = dao.fetchById(itemId)?.takeIf { it.itemId == itemId }?.toDomain()

    suspend fun fetchBySeries(seriesId: String): List<DownloadQueueItem> = dao.fetchBySeries(seriesId).map(DownloadQueueEntity::toDomain)

    suspend fun enqueueBook(
      itemId: String,
      title: String,
      option: DownloadOption = AllItemsDownloadOption,
      currentPosition: Double = 0.0,
      libraryId: String?,
      libraryType: LibraryType?,
      seriesId: String? = null,
      seriesTitle: String? = null,
      sequential: Boolean = false,
    ): DownloadQueueItem {
      val now = System.currentTimeMillis()
      val item =
        DownloadQueueItem(
          itemId = itemId,
          title = title,
          seriesId = seriesId,
          seriesTitle = seriesTitle,
          option = option,
          currentPosition = currentPosition,
          libraryId = libraryId,
          libraryType = libraryType,
          state = DownloadQueueState.QUEUED,
          sequential = sequential,
          bytesDone = 0L,
          bytesTotal = 0L,
          attempts = 0,
          lastError = null,
          enqueuedAt = now,
          updatedAt = now,
        )
      dao.upsert(item.toEntity())
      return item
    }

    suspend fun enqueueSeries(
      seriesId: String,
      seriesTitle: String,
      libraryId: String?,
      libraryType: LibraryType?,
      books: List<Pair<String, String>>,
    ): List<DownloadQueueItem> {
      val baseNow = System.currentTimeMillis()
      return books.mapIndexed { index, (bookId, bookTitle) ->
        val timestamp = baseNow + index
        val item =
          DownloadQueueItem(
            itemId = bookId,
            title = bookTitle,
            seriesId = seriesId,
            seriesTitle = seriesTitle,
            option = AllItemsDownloadOption,
            currentPosition = 0.0,
            libraryId = libraryId,
            libraryType = libraryType,
            state = DownloadQueueState.QUEUED,
            sequential = true,
            bytesDone = 0L,
            bytesTotal = 0L,
            attempts = 0,
            lastError = null,
            enqueuedAt = timestamp,
            updatedAt = timestamp,
          )
        dao.upsert(item.toEntity())
        item
      }
    }

    suspend fun updateState(
      itemId: String,
      state: DownloadQueueState,
      bytesDone: Long = 0L,
      bytesTotal: Long = 0L,
      attempts: Int = 0,
      lastError: String? = null,
      updatedAt: Long = System.currentTimeMillis(),
    ) {
      dao.updateState(
        itemId = itemId,
        state = state.name,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
        attempts = attempts,
        lastError = lastError,
        updatedAt = updatedAt,
      )
    }

    suspend fun pause(itemId: String) {
      val existing = dao.fetchById(itemId)?.takeIf { it.itemId == itemId } ?: return
      if (existing.state in PAUSABLE_STATES) {
        transitionRow(existing, DownloadQueueState.PAUSED)
      }
    }

    suspend fun pauseSeries(seriesId: String) {
      val now = System.currentTimeMillis()
      dao
        .fetchBySeries(seriesId)
        .filter { it.state in PAUSABLE_STATES }
        .forEach { row -> transitionRow(row, DownloadQueueState.PAUSED, now) }
    }

    suspend fun pauseAll() {
      val now = System.currentTimeMillis()
      dao
        .fetchAll()
        .filter { it.state in PAUSABLE_STATES }
        .forEach { row -> transitionRow(row, DownloadQueueState.PAUSED, now) }
    }

    suspend fun resume(itemId: String) {
      val existing = dao.fetchById(itemId)?.takeIf { it.itemId == itemId } ?: return
      if (existing.state == DownloadQueueState.PAUSED.name) {
        transitionRow(existing, DownloadQueueState.QUEUED)
      }
    }

    suspend fun resumeSeries(seriesId: String) {
      val now = System.currentTimeMillis()
      dao
        .fetchBySeries(seriesId)
        .filter { it.state == DownloadQueueState.PAUSED.name }
        .forEach { row -> transitionRow(row, DownloadQueueState.QUEUED, now) }
    }

    suspend fun resumeAll() {
      val now = System.currentTimeMillis()
      dao
        .fetchAll()
        .filter { it.state == DownloadQueueState.PAUSED.name }
        .forEach { row -> transitionRow(row, DownloadQueueState.QUEUED, now) }
    }

    suspend fun stop(itemId: String) {
      dao.delete(itemId)
    }

    suspend fun stopSeries(seriesId: String) {
      dao.deleteBySeries(seriesId)
    }

    suspend fun retry(itemId: String) {
      val existing = dao.fetchById(itemId)?.takeIf { it.itemId == itemId }
      dao.updateState(
        itemId = itemId,
        state = DownloadQueueState.QUEUED.name,
        bytesDone = existing?.bytesDone ?: 0L,
        bytesTotal = existing?.bytesTotal ?: 0L,
        attempts = 0,
        lastError = null,
        updatedAt = System.currentTimeMillis(),
      )
    }

    suspend fun complete(itemId: String) {
      dao.delete(itemId)
    }

    suspend fun clearAll() {
      dao.deleteAll()
    }

    suspend fun recoverOnStart(): List<DownloadQueueItem> = recoverOnStart(emptySet())

    suspend fun recoverOnStart(excludeItemIds: Set<String>): List<DownloadQueueItem> {
      val now = System.currentTimeMillis()
      val runnable = mutableListOf<DownloadQueueItem>()
      for (row in dao.fetchAll()) {
        if (row.itemId in excludeItemIds) continue
        when (row.state) {
          DownloadQueueState.ACTIVE.name -> {
            transitionRow(row, DownloadQueueState.QUEUED, now)
            runnable += row.copy(state = DownloadQueueState.QUEUED.name, updatedAt = now).toDomain()
          }

          DownloadQueueState.QUEUED.name -> {
            runnable += row.toDomain()
          }
        }
      }
      return runnable
    }

    private suspend fun transitionRow(
      row: DownloadQueueEntity,
      targetState: DownloadQueueState,
      now: Long = System.currentTimeMillis(),
    ) {
      dao.updateState(
        itemId = row.itemId,
        state = targetState.name,
        bytesDone = row.bytesDone,
        bytesTotal = row.bytesTotal,
        attempts = row.attempts,
        lastError = row.lastError,
        updatedAt = now,
      )
    }

    companion object {
      private val PAUSABLE_STATES =
        setOf(
          DownloadQueueState.ACTIVE.name,
          DownloadQueueState.QUEUED.name,
        )
    }
  }
