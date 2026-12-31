package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.PlayingChapter

internal const val CHAPTER_FILE_OVERLAP_EPSILON = 0.01

internal data class FileTimelineRange(
  val file: BookFile,
  val start: Double,
  val end: Double,
  val startRounded: Double,
  val endRounded: Double,
)

internal class FileTimeline(
  val ranges: List<FileTimelineRange>,
  val monotonic: Boolean,
)

internal fun buildFileTimeline(files: List<BookFile>): FileTimeline {
  var accumulated = 0.0
  var monotonic = true
  val ranges = ArrayList<FileTimelineRange>(files.size)

  for (file in files) {
    val start = accumulated
    val end = start + file.duration
    if (!file.duration.isFinite() || file.duration < 0.0) {
      monotonic = false
    }
    ranges +=
      FileTimelineRange(
        file = file,
        start = start,
        end = end,
        startRounded = start.round(),
        endRounded = end.round(),
      )
    accumulated = end
  }

  return FileTimeline(ranges = ranges, monotonic = monotonic)
}

internal fun findRelatedFiles(
  chapter: PlayingChapter,
  timeline: FileTimeline,
  minOverlap: Double = 0.0,
): List<BookFile> {
  val ranges = timeline.ranges
  if (ranges.isEmpty()) return emptyList()

  val chapterStartRounded = chapter.start.round()
  val chapterEndRounded = chapter.end.round()
  val matches = mutableListOf<BookFile>()

  if (timeline.monotonic) {
    var low = 0
    var high = ranges.size
    while (low < high) {
      val mid = (low + high) ushr 1
      if (ranges[mid].endRounded <= chapterStartRounded) {
        low = mid + 1
      } else {
        high = mid
      }
    }

    var index = low
    while (index < ranges.size && ranges[index].startRounded < chapterEndRounded) {
      val range = ranges[index]
      val overlap = minOf(range.end, chapter.end) - maxOf(range.start, chapter.start)
      // the default keeps a zero-duration mark on the file it sits on; a requested minimum
      // drops the clips the player would skip
      if (chapterStartRounded < range.endRounded && (minOverlap <= 0.0 || minOverlap < overlap)) {
        matches += range.file
      }
      index++
    }
    return matches
  }

  for (range in ranges) {
    val touchesChapter = range.startRounded < chapterEndRounded && chapterStartRounded < range.endRounded
    val overlap = minOf(range.end, chapter.end) - maxOf(range.start, chapter.start)
    if (touchesChapter && (minOverlap <= 0.0 || minOverlap < overlap)) {
      matches += range.file
    }
  }
  return matches
}

fun findRelatedFiles(
  chapter: PlayingChapter,
  files: List<BookFile>,
  minOverlap: Double = 0.0,
): List<BookFile> = findRelatedFiles(chapter, buildFileTimeline(files), minOverlap)

private const val PRECISION = 0.01

private fun Double.round(): Double = kotlin.math.round(this / PRECISION) * PRECISION
