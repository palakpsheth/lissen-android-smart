package org.grakovne.lissen.playback

import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.timelineEnd
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.grakovne.lissen.playback.autoskip.chapterEndSeconds
import org.grakovne.lissen.playback.service.calculateChapterIndex
import org.grakovne.lissen.playback.service.calculateChapterIndexAndPosition

data class ChapterProgress(
  val index: Int,
  val position: Double,
  val duration: Double,
)

data class SeekTarget(
  val totalPosition: Double,
  val chapterIndex: Int,
  val chapterPositionMs: Long,
  /** Set when the requested chapter was unavailable and another one was chosen. */
  val redirectedFrom: Int? = null,
)

data class ResumePosition(
  val chapterIndex: Int,
  val chapterOffset: Double,
)

enum class ScrollingDirection {
  FORWARD,
  BACKWARD,
}

object PlaybackGeometry {
  const val MIN_PLAYBACK_SPEED = 0.5f
  const val MAX_PLAYBACK_SPEED = 3f

  const val CURRENT_TRACK_REPLAY_THRESHOLD = 5.0

  fun chapterProgress(
    book: DetailedItem,
    totalPosition: Double,
  ): ChapterProgress {
    val (index, position) = calculateChapterIndexAndPosition(book, totalPosition)

    return ChapterProgress(
      index = index,
      position = position,
      duration = book.chapters.getOrNull(index)?.duration ?: 0.0,
    )
  }

  fun resumePosition(
    book: DetailedItem,
    progress: Double?,
    restartWindow: (Double) -> Boolean,
  ): ResumePosition {
    val position = progress?.takeIf { it.isFinite() } ?: return ResumePosition(0, 0.0)
    if (restartWindow(position)) return ResumePosition(0, 0.0)

    val (index, offset) = calculateChapterIndexAndPosition(book, position)
    val chapter = book.chapters.getOrNull(index) ?: return ResumePosition(0, 0.0)

    return ResumePosition(index.coerceAtLeast(0), offset.coerceIn(0.0, chapter.duration.coerceAtLeast(0.0)))
  }

  fun totalPosition(
    book: DetailedItem,
    mediaItemIndex: Int,
    filePosition: Double,
    chapterStart: Double? = null,
  ): Double {
    // the queue item knows where its chapter really starts; the book sum assumes the
    // media item index and the chapter index are the same list
    if (chapterStart != null) return chapterStart + filePosition

    val chapters = book.chapters
    val safePosition = filePosition.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val index = mediaItemIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
    val chapter = chapters.getOrNull(index) ?: return safePosition

    return (chapter.start + safePosition).coerceIn(chapter.start, chapter.end.coerceAtLeast(chapter.start))
  }

  fun totalDuration(book: DetailedItem): Double = book.chapters.timelineEnd()

  fun absolutePosition(
    book: DetailedItem,
    totalPosition: Double,
    chapterPosition: Double,
  ): Double? =
    book
      .chapters
      .getOrNull(calculateChapterIndex(book, totalPosition))
      ?.let { it.start + chapterPosition }

  /**
   * A seek into a chapter that is not on the device moves to the nearest available chapter in
   * either direction (the seek direction only breaks ties), and is refused when nothing is
   * available. The target reports [SeekTarget.redirectedFrom] when it moved.
   *
   * @param respectAvailability true ([from]..[to] playback seek) lands on the nearest available
   *   chapter; false (bookmark target) keeps the exact target even when its chapter is missing.
   */
  fun resolveSeek(
    book: DetailedItem,
    from: Double,
    to: Double,
    respectAvailability: Boolean = true,
  ): SeekTarget? {
    val chapters = book.chapters
    if (chapters.isEmpty()) return null

    val clamped = to.coerceAtLeast(0.0).coerceAtMost(totalDuration(book))
    val direction =
      when (from > clamped) {
        true -> ScrollingDirection.BACKWARD
        false -> ScrollingDirection.FORWARD
      }

    val requestedIndex = calculateChapterIndex(book, clamped)
    val requestedAvailable = chapters.getOrNull(requestedIndex)?.available != false
    if (!respectAvailability || requestedAvailable) {
      val (chapterIndex, chapterPosition) = calculateChapterIndexAndPosition(book, clamped)
      return SeekTarget(
        totalPosition = clamped,
        chapterIndex = chapterIndex,
        chapterPositionMs = (chapterPosition * 1000).toLong(),
      )
    }

    // Never jump silently to a distant chapter (the old backward-first search could land on
    // chapter 0): pick the nearest available one in either direction, or refuse.
    val nearest = nearestAvailable(book, requestedIndex, direction) ?: return null
    val safePosition = chapters[nearest].start
    val (chapterIndex, chapterPosition) = calculateChapterIndexAndPosition(book, safePosition)

    return SeekTarget(
      totalPosition = safePosition,
      chapterIndex = chapterIndex,
      chapterPositionMs = (chapterPosition * 1000).toLong(),
      redirectedFrom = requestedIndex,
    )
  }

  private fun nearestAvailable(
    book: DetailedItem,
    index: Int,
    direction: ScrollingDirection,
  ): Int? {
    val chapters = book.chapters
    val forward = (index..chapters.lastIndex).firstOrNull { chapters[it].available }
    val backward = (index downTo 0).firstOrNull { chapters[it].available }

    return listOfNotNull(forward, backward)
      .minWithOrNull(
        compareBy<Int> { kotlin.math.abs(it - index) }
          .thenBy { if (direction == ScrollingDirection.FORWARD) -it else it },
      )
  }

  fun nextChapter(
    book: DetailedItem,
    totalPosition: Double,
  ): Int = calculateChapterIndex(book, totalPosition) + 1

  /** A "previous" press a few seconds into a chapter (or in the first chapter) replays it instead of leaving it. */
  fun previousChapter(
    book: DetailedItem,
    totalPosition: Double,
    rewindRequired: Boolean,
  ): Int? {
    val (index, position) = calculateChapterIndexAndPosition(book, totalPosition)
    val replay = position > CURRENT_TRACK_REPLAY_THRESHOLD || index == 0

    return when {
      replay && rewindRequired -> index
      index > 0 -> index - 1
      else -> null
    }
  }

  fun remainingInChapter(
    book: DetailedItem,
    totalPosition: Double,
    speed: Float,
    autoSkip: AutoSkipConfiguration = AutoSkipConfiguration.disabled,
  ): Double? {
    val (index, position) = calculateChapterIndexAndPosition(book, totalPosition)
    val chapter = book.chapters.getOrNull(index) ?: return null

    return (autoSkip.chapterEndSeconds(chapter, position) - position).coerceAtLeast(0.0) / speed
  }

  fun clampPlaybackSpeed(factor: Float): Float = factor.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
}
