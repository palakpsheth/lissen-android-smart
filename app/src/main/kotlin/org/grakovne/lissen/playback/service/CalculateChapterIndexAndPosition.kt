package org.grakovne.lissen.playback.service

import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.timelineEnd

fun calculateChapterPosition(
  book: DetailedItem,
  overallPosition: Double,
) = calculateChapterIndexAndPosition(book, overallPosition).position

fun calculateChapterIndex(
  item: DetailedItem,
  totalPosition: Double,
) = calculateChapterIndexAndPosition(item, totalPosition).index

data class ChapterPosition(
  val index: Int,
  val position: Double,
)

/**
 * Total for any input: the index is always inside the book (or -1 for an empty one) and the
 * position is never negative. A boundary position within [BOUNDARY_EPSILON] of a chapter end
 * enters the next playable chapter at 0; the bias is capped at half the chapter so a chapter
 * shorter than the bias stays selectable. Containment (`start <= position <= end`) is guaranteed
 * for normalized books; unsorted lists still get a totality answer.
 */
fun calculateChapterIndexAndPosition(
  book: DetailedItem,
  overallPosition: Double,
): ChapterPosition {
  val chapters = book.chapters
  if (chapters.isEmpty()) return ChapterPosition(-1, 0.0)
  if (!overallPosition.isFinite()) return ChapterPosition(0, 0.0)

  // A trailing zero-length mark can have a smaller end than an earlier chapter, and an
  // all-invalid list is returned untouched, so the bound is the playable maximum (or any end).
  val end = chapters.timelineEnd()
  val position = overallPosition.coerceIn(0.0, end)

  if (position >= end - BOUNDARY_EPSILON) {
    val lastPlayable = chapters.indexOfLast { it.duration > 0.0 }
    return ChapterPosition(if (lastPlayable >= 0) lastPlayable else chapters.lastIndex, 0.0)
  }

  var index = -1
  chapters.forEachIndexed { i, chapter ->
    if (chapter.duration > 0.0 && chapter.start <= position && (index == -1 || chapter.start >= chapters[index].start)) {
      index = i
    }
  }
  if (index == -1) return ChapterPosition(0, 0.0)

  val chapter = chapters[index]
  val next = (index + 1..chapters.lastIndex).firstOrNull { chapters[it].duration > 0.0 }
  val boundary = chapter.end - minOf(BOUNDARY_EPSILON, chapter.duration / 2)

  return if (next != null && position >= boundary) {
    ChapterPosition(next, (position - chapters[next].start).coerceIn(0.0, chapters[next].duration))
  } else {
    ChapterPosition(index, (position - chapter.start).coerceIn(0.0, chapter.duration.coerceAtLeast(0.0)))
  }
}

private const val BOUNDARY_EPSILON = 0.1
