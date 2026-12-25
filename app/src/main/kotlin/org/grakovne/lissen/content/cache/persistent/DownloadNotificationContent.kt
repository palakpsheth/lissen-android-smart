package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt

enum class DownloadNotificationAction {
  PAUSE,
  RESUME,
  RETRY,
}

data class DownloadNotificationContent(
  val title: String?,
  val titleCount: Int,
  val percent: Int?,
  val indeterminate: Boolean,
  val speedText: String?,
  val etaText: String?,
  val paused: Boolean,
  val error: Boolean,
  val action: DownloadNotificationAction,
  val showDelete: Boolean = true,
  val activeIndex: Int = 0,
  val totalCount: Int = titleCount,
  val errorMessage: String? = null,
)

class DownloadNotificationFormatter
  @Inject
  constructor() {
    fun format(items: List<Pair<DetailedItem, CacheState>>): DownloadNotificationContent {
      val active = items.filter { it.second.status is CacheStatus.Caching }
      val pausedItems = items.filter { it.second.status is CacheStatus.Paused }
      val errors = items.filter { it.second.status is CacheStatus.Error }
      val completedCount = items.count { it.second.status is CacheStatus.Completed }

      val primaryItems = active + pausedItems + errors
      val title = primaryItems.firstOrNull()?.first?.title
      val titleCount = primaryItems.size
      val totalCount = completedCount + titleCount
      val activeIndex = if (titleCount > 0) completedCount + 1 else completedCount

      val paused = active.isEmpty() && pausedItems.isNotEmpty()
      val error = active.isEmpty() && pausedItems.isEmpty() && errors.isNotEmpty()
      val action =
        when {
          active.isNotEmpty() -> DownloadNotificationAction.PAUSE
          pausedItems.isNotEmpty() -> DownloadNotificationAction.RESUME
          else -> DownloadNotificationAction.RETRY
        }

      val percent =
        when {
          active.isNotEmpty() -> computePercent(active)
          pausedItems.isNotEmpty() -> computePercent(pausedItems)
          errors.isNotEmpty() -> computePercent(errors)
          else -> null
        }
      val indeterminate = active.isNotEmpty() && percent == null

      val bytesPerSecond = active.sumOf { it.second.bytesPerSecond }
      val speedText = bytesPerSecond.takeIf { it > 0L }?.let(::formatSpeed)
      val etaText =
        active
          .mapNotNull { it.second.etaSeconds }
          .maxOrNull()
          ?.takeIf { bytesPerSecond > 0L }
          ?.let(::formatEta)
      val errorMessage = if (error) errors.firstOrNull()?.second?.message else null

      return DownloadNotificationContent(
        title = title,
        titleCount = titleCount,
        percent = percent,
        indeterminate = indeterminate,
        speedText = speedText,
        etaText = etaText,
        paused = paused,
        error = error,
        action = action,
        showDelete = true,
        activeIndex = activeIndex,
        totalCount = totalCount,
        errorMessage = errorMessage,
      )
    }

    fun formatSpeed(bytesPerSecond: Long): String {
      val safe = bytesPerSecond.coerceAtLeast(0L)
      return when {
        safe < 1_000L -> "$safe B/s"
        safe < 1_000_000L -> "${safe / 1_000L} KB/s"
        safe < 1_000_000_000L -> String.format(Locale.US, "%.1f MB/s", safe / 1_000_000.0)
        else -> String.format(Locale.US, "%.1f GB/s", safe / 1_000_000_000.0)
      }
    }

    fun formatEta(seconds: Long): String {
      val safe = seconds.coerceAtLeast(0L)
      return when {
        safe < 60L -> {
          "< 1 min"
        }

        safe < 3_600L -> {
          val minutes = safe / 60L
          val remSeconds = safe % 60L
          String.format(Locale.US, "%d min %02d s", minutes, remSeconds)
        }

        else -> {
          val hours = safe / 3_600L
          val remMinutes = (safe % 3_600L) / 60L
          String.format(Locale.US, "%d h %02d min", hours, remMinutes)
        }
      }
    }

    private fun computePercent(items: List<Pair<DetailedItem, CacheState>>): Int? {
      if (items.isEmpty()) return null
      val states = items.map { it.second }
      if (states.all { it.bytesTotal > 0L }) {
        val totalBytes = states.sumOf { it.bytesTotal }
        if (totalBytes > 0L) {
          val doneBytes = states.sumOf { it.bytesDone.coerceAtLeast(0L) }
          return ((doneBytes.toDouble() / totalBytes.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)
        }
      }
      val progresses =
        states.map { state ->
          if (state.bytesTotal > 0L) {
            (state.bytesDone.coerceAtLeast(0L).toDouble() / state.bytesTotal.toDouble()).coerceIn(0.0, 1.0)
          } else {
            state.progress.coerceIn(0.0, 1.0)
          }
        }
      return if (progresses.any { it > 0.0 }) {
        (progresses.average() * 100.0).roundToInt().coerceIn(0, 100)
      } else {
        null
      }
    }
  }
