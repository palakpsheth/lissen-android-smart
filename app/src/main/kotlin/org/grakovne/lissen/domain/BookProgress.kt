package org.grakovne.lissen.domain

import androidx.annotation.Keep
import kotlin.math.roundToInt

@Keep
data class BookProgress(
  val libraryItemId: String,
  val currentTime: Double,
  val progress: Double,
  val isFinished: Boolean,
  val lastUpdate: Long,
  val progressId: String? = null,
)

@Keep
sealed interface BookProgressState {
  @Keep
  data object NotStarted : BookProgressState

  @Keep
  data class InProgress(
    val percentage: Int,
  ) : BookProgressState

  @Keep
  data object Finished : BookProgressState
}

fun mergeBookProgress(
  remote: List<BookProgress>,
  local: List<BookProgress>,
): Map<String, BookProgress> =
  (remote + local)
    .groupBy { it.libraryItemId }
    .mapValues { (_, entries) ->
      val latest = entries.maxBy { it.lastUpdate }
      if (latest.progressId != null) {
        latest
      } else {
        val knownProgressId = entries.firstNotNullOfOrNull { it.progressId }
        if (knownProgressId != null) latest.copy(progressId = knownProgressId) else latest
      }
    }

fun bookProgressState(
  progress: BookProgress?,
  duration: Double,
): BookProgressState {
  if (progress == null) return BookProgressState.NotStarted
  if (progress.isFinished) return BookProgressState.Finished
  if (!progress.currentTime.isFinite() || progress.currentTime <= 0.0) return BookProgressState.NotStarted
  val fraction =
    progress.progress.takeIf { it.isFinite() && it in 0.0..1.0 && it > 0.0 }
      ?: if (duration.isFinite() && duration > 0.0) {
        (progress.currentTime / duration).coerceIn(0.0, 1.0)
      } else {
        0.0
      }
  return BookProgressState.InProgress((fraction * 100.0).coerceIn(0.0, 100.0).roundToInt())
}
