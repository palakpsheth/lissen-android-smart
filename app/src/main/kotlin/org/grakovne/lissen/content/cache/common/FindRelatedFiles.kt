package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.PlayingChapter

internal const val CHAPTER_FILE_OVERLAP_EPSILON = 0.01

fun findRelatedFiles(
  chapter: PlayingChapter,
  files: List<BookFile>,
  minOverlap: Double = 0.0,
): List<BookFile> {
  val chapterStartRounded = chapter.start.round()
  val chapterEndRounded = chapter.end.round()

  val startTimes =
    files
      .runningFold(0.0) { acc, file -> acc + file.duration }
      .dropLast(1)

  val fileStartTimes = files.zip(startTimes)

  return fileStartTimes
    .filter { (file, fileStartTime) ->
      val fileEndTime = fileStartTime + file.duration
      val fileStartTimeRounded = fileStartTime.round()
      val fileEndTimeRounded = fileEndTime.round()

      val touchesChapter = fileStartTimeRounded < chapterEndRounded && chapterStartRounded < fileEndTimeRounded
      val overlap = minOf(fileEndTime, chapter.end) - maxOf(fileStartTime, chapter.start)

      // the default keeps a zero-duration mark on the file it sits on; a requested minimum
      // drops the clips the player would skip
      touchesChapter && (minOverlap <= 0.0 || minOverlap < overlap)
    }.map { it.first }
}

private const val PRECISION = 0.01

private fun Double.round(): Double = kotlin.math.round(this / PRECISION) * PRECISION
