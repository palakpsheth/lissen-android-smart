package org.grakovne.lissen.domain

import androidx.annotation.Keep

@Keep
data class ContinueListening(
  val books: List<RecentBook> = emptyList(),
  val series: List<SeriesInProgress> = emptyList(),
)

@Keep
data class SeriesInProgress(
  val seriesId: String?,
  val seriesName: String,
  val sequence: String?,
  val book: RecentBook,
  val kind: SeriesInProgressKind,
)

@Keep
enum class SeriesInProgressKind {
  CURRENT,
  NEXT,
}
