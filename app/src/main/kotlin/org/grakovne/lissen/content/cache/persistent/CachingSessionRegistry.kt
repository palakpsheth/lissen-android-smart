package org.grakovne.lissen.content.cache.persistent

import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import javax.inject.Inject
import javax.inject.Singleton

data class DownloadQueueSnapshot(
  val itemId: String,
  val seriesId: String?,
  val cacheState: CacheState,
)

@Singleton
class CachingSessionRegistry
  @Inject
  constructor() {
    private val lock = Any()
    private val jobs = mutableMapOf<String, Job>()
    private val statuses = LinkedHashMap<String, Pair<DetailedItem, CacheState>>()
    private val pending = mutableSetOf<String>()
    private val paused = mutableSetOf<String>()
    private val itemSeries = mutableMapOf<String, String>()
    private val seriesItems = mutableMapOf<String, MutableSet<String>>()
    private var errorMarked = false

    fun register(
      itemId: String,
      job: Job,
      seriesId: String? = null,
    ) = synchronized(lock) {
      paused.remove(itemId)
      jobs.remove(itemId)?.cancel()
      jobs[itemId] = job
      pending.add(itemId)

      if (seriesId != null) {
        itemSeries[itemId] = seriesId
        seriesItems.getOrPut(seriesId) { mutableSetOf() }.add(itemId)
      }
    }

    fun isScheduled(itemId: String): Boolean =
      synchronized(lock) {
        jobs.containsKey(itemId) || pending.contains(itemId)
      }

    fun isPaused(itemId: String): Boolean =
      synchronized(lock) {
        itemId in paused
      }

    fun requestPause(itemId: String): Boolean =
      synchronized(lock) {
        val known =
          itemId in pending ||
            jobs.containsKey(itemId) ||
            statuses.containsKey(itemId) ||
            itemId in paused
        paused.add(itemId)
        statuses[itemId]?.let { (item, state) ->
          statuses[itemId] =
            item to
            state.copy(
              status = CacheStatus.Paused,
              bytesPerSecond = 0L,
              etaSeconds = null,
            )
        }
        jobs.remove(itemId)?.cancel()
        known
      }

    fun requestPauseSeries(seriesId: String): List<String> =
      synchronized(lock) {
        val targets = seriesIdsLocked(seriesId)
        targets.forEach { requestPause(it) }
        targets
      }

    fun requestResume(itemId: String): Boolean =
      synchronized(lock) {
        val wasPaused = paused.remove(itemId)
        val existing = statuses[itemId]
        if (existing != null) {
          statuses[itemId] = existing.first to existing.second.copy(status = CacheStatus.Caching)
          true
        } else {
          wasPaused || itemId in pending
        }
      }

    fun requestResumeSeries(seriesId: String): List<String> =
      synchronized(lock) {
        val targets = seriesIdsLocked(seriesId).filter { it in paused }
        targets.forEach { requestResume(it) }
        targets
      }

    fun requestStop(itemId: String): List<String> =
      synchronized(lock) {
        paused.remove(itemId)
        pending.remove(itemId)
        statuses.remove(itemId)
        jobs.remove(itemId)?.cancel()
        val seriesId = itemSeries.remove(itemId)
        if (seriesId != null) {
          val remaining = seriesItems[seriesId]
          remaining?.remove(itemId)
          if (remaining != null && remaining.isEmpty()) {
            seriesItems.remove(seriesId)
          }
        }
        listOf(itemId)
      }

    fun requestStopSeries(seriesId: String): List<String> =
      synchronized(lock) {
        val targets = seriesIdsLocked(seriesId)
        targets.forEach { requestStop(it) }
        seriesItems.remove(seriesId)
        targets
      }

    /** Cancels the item and, when it belongs to a series, every other book queued as part of it. */
    fun cancelGroupOf(itemId: String): List<String> =
      synchronized(lock) {
        val seriesId = itemSeries[itemId]

        val targets =
          when (seriesId) {
            null -> listOf(itemId)
            else -> (seriesItems[seriesId]?.toList() ?: emptyList()) + itemId
          }.distinct()

        targets.forEach { cancel(it) }

        if (seriesId != null) {
          seriesItems.remove(seriesId)
          targets.forEach { itemSeries.remove(it) }
        }

        targets
      }

    fun cancel(itemId: String): Boolean =
      synchronized(lock) {
        paused.remove(itemId)
        pending.remove(itemId)
        statuses.remove(itemId)

        val job = jobs.remove(itemId) ?: return false
        job.cancel()
        true
      }

    suspend fun cancelAll(): List<String> {
      val (itemIds, cancelledJobs) =
        synchronized(lock) {
          val ids = (jobs.keys + statuses.keys + pending + paused).distinct()
          ids to teardownLocked()
        }

      cancelledJobs.joinAll()

      return itemIds
    }

    fun drainAll(): List<String> =
      synchronized(lock) {
        val inFlight =
          (
            pending +
              jobs.keys +
              statuses.filterValues { (_, state) -> state.status == CacheStatus.Caching }.keys
          ).distinct()

        teardownLocked()

        inFlight
      }

    private fun teardownLocked(): List<Job> {
      val cancelledJobs = jobs.values.toList()

      clearLocked()

      cancelledJobs.forEach { it.cancel() }
      return cancelledJobs
    }

    fun markError() =
      synchronized(lock) {
        errorMarked = true
      }

    fun settle(
      itemId: String,
      job: Job,
    ) = synchronized(lock) {
      if (jobs[itemId] === job) {
        pending.remove(itemId)
        jobs.remove(itemId)
      }
    }

    fun updateStatus(
      item: DetailedItem,
      state: CacheState,
    ) = synchronized(lock) {
      pending.remove(item.id)
      val effectiveState =
        if (item.id in paused && state.status != CacheStatus.Paused) {
          state.copy(status = CacheStatus.Paused, bytesPerSecond = 0L, etaSeconds = null)
        } else {
          state
        }
      statuses[item.id] = item to effectiveState
    }

    fun notificationItems(): List<Pair<DetailedItem, CacheState>> =
      synchronized(lock) {
        statuses.values.toList()
      }

    fun snapshot(): List<DownloadQueueSnapshot> =
      synchronized(lock) {
        statuses.map { (itemId, pair) ->
          DownloadQueueSnapshot(
            itemId = itemId,
            seriesId = itemSeries[itemId],
            cacheState = pair.second,
          )
        }
      }

    fun isTransferring(): Boolean =
      synchronized(lock) {
        pending.any { it !in paused } ||
          statuses.any { (id, pair) -> id !in paused && pair.second.status == CacheStatus.Caching }
      }

    fun hasLiveWork(): Boolean =
      synchronized(lock) {
        pending.isNotEmpty() ||
          statuses.values.any { (_, state) ->
            state.status == CacheStatus.Caching || state.status == CacheStatus.Paused
          }
      }

    fun inProgress(): Boolean =
      synchronized(lock) {
        pending.isNotEmpty() || statuses.values.any { (_, state) -> state.status == CacheStatus.Caching }
      }

    fun hasErrors(): Boolean =
      synchronized(lock) {
        errorMarked || statuses.values.any { (_, state) -> state.status == CacheStatus.Error }
      }

    private fun seriesIdsLocked(seriesId: String): List<String> =
      (seriesItems[seriesId].orEmpty() + itemSeries.filterValues { it == seriesId }.keys).distinct()

    private fun clearLocked() {
      pending.clear()
      paused.clear()
      statuses.clear()
      jobs.clear()
      itemSeries.clear()
      seriesItems.clear()
      errorMarked = false
    }
  }
