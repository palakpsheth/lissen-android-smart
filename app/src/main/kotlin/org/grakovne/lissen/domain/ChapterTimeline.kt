package org.grakovne.lissen.domain

import kotlin.math.abs
import kotlin.math.max

/** Bounds closer than this are treated as the same point. */
const val CHAPTER_EPSILON = 0.01

/** ChapterOrdering treats durations within this tolerance as matching the span. */
private const val DURATION_EPSILON = 1e-3

/**
 * What [normalize] had to repair. [excessOverAudio] is informational only: an outlasting chapter
 * list is deliberately not shrunk (the file durations may under-report), and it is not part of
 * [changed] so that normalizing twice stays a no-op.
 */
data class ChapterIntegrityReport(
  val audioDuration: Double? = null,
  val originalCount: Int = 0,
  val droppedInvalid: Int = 0,
  val wasUnsorted: Boolean = false,
  val clampedStarts: Int = 0,
  val filledGaps: Int = 0,
  val extendedToAudioEnd: Boolean = false,
  val clampedEnds: Int = 0,
  val excessOverAudio: Double = 0.0,
  val renumbered: Boolean = false,
  val durationsRepaired: Boolean = false,
  val keptOriginal: Boolean = false,
) {
  val changed: Boolean
    get() =
      droppedInvalid > 0 || wasUnsorted || clampedStarts > 0 || filledGaps > 0 ||
        extendedToAudioEnd || clampedEnds > 0 || renumbered || durationsRepaired || keptOriginal
}

data class NormalizedChapters(
  val chapters: List<PlayingChapter>,
  val report: ChapterIntegrityReport,
)

/**
 * The single place chapter bounds are made trustworthy: sorted, non-overlapping, gap-free and
 * ending at (or past) the audio, with [PlayingChapter.duration] equal to the span.
 *
 * - Non-finite starts, NaN or -Infinity ends, and negative spans are dropped; a +Infinity end is
 *   clamped to a known audio duration, or dropped without one.
 * - Zero-length chapters are marks, not spans: they are preserved (an unknown-duration podcast
 *   episode is one) and never consume the timeline.
 * - Interior gaps between playable chapters are absorbed by the preceding chapter, so a position
 *   in a gap still maps to a chapter that contains it.
 * - A list that ends before the audio is extended; a list that outlasts it is kept and reported,
 *   never shrunk (clipping playback to a short file-duration sum would lose real audio).
 * - If nothing survives, the original list is returned untouched.
 */
fun List<PlayingChapter>.normalize(audioDuration: Double?): NormalizedChapters {
  val original = this
  val safeAudio = audioDuration?.takeIf { it.isFinite() && it > 0.0 }

  if (original.isEmpty()) {
    return NormalizedChapters(original, ChapterIntegrityReport(audioDuration = safeAudio))
  }

  var droppedInvalid = 0
  var clampedEnds = 0
  var clampedStarts = 0
  val cleaned = mutableListOf<PlayingChapter>()

  for (chapter in original) {
    val start = chapter.start
    var end = chapter.end

    if (!start.isFinite() || end.isNaN() || end == Double.NEGATIVE_INFINITY || end < start) {
      droppedInvalid++
      continue
    }
    if (end == Double.POSITIVE_INFINITY) {
      if (safeAudio == null) {
        droppedInvalid++
        continue
      }
      end = safeAudio
      clampedEnds++
    }

    val clampedStart = start.coerceAtLeast(0.0)
    if (end < clampedStart) {
      droppedInvalid++
      continue
    }
    if (clampedStart != start) clampedStarts++

    cleaned += chapter.copy(start = clampedStart, end = end)
  }

  if (cleaned.isEmpty()) {
    return NormalizedChapters(
      original,
      ChapterIntegrityReport(
        audioDuration = safeAudio,
        originalCount = original.size,
        droppedInvalid = droppedInvalid,
        keptOriginal = true,
      ),
    )
  }

  val sorted = cleaned.sortedBy { it.start }
  val wasUnsorted = sorted != cleaned

  val marks = sorted.filter { it.end - it.start <= 0.0 }
  val playable = sorted.filter { it.end > it.start }

  val withoutOverlaps = mutableListOf<PlayingChapter>()
  for (chapter in playable) {
    val previousEnd = withoutOverlaps.lastOrNull()?.end ?: chapter.start
    val start = max(chapter.start, previousEnd)

    if (chapter.end - start <= 0.0) {
      clampedStarts++
      continue
    }
    if (start != chapter.start) clampedStarts++

    withoutOverlaps += chapter.copy(start = start)
  }

  if (withoutOverlaps.isEmpty()) {
    if (marks.isEmpty()) {
      return NormalizedChapters(
        original,
        ChapterIntegrityReport(
          audioDuration = safeAudio,
          originalCount = original.size,
          droppedInvalid = droppedInvalid,
          keptOriginal = true,
        ),
      )
    }

    val orderedMarks = marks.sortedBy { it.start }
    val lastMark = orderedMarks.last()
    val extendLast = safeAudio != null && lastMark.start < safeAudio - CHAPTER_EPSILON
    val boundedMarks =
      if (extendLast) {
        orderedMarks.dropLast(1) + lastMark.copy(end = safeAudio!!)
      } else {
        orderedMarks
      }
    val onlyMarks = boundedMarks.mapIndexed { index, chapter -> chapter.copy(index = index, duration = chapter.end - chapter.start) }
    return NormalizedChapters(
      onlyMarks,
      ChapterIntegrityReport(
        audioDuration = safeAudio,
        originalCount = original.size,
        droppedInvalid = droppedInvalid,
        extendedToAudioEnd = extendLast,
        renumbered = marks.withIndex().any { (index, chapter) -> chapter.index != index },
      ),
    )
  }

  var filledGaps = 0
  val gapFilled = mutableListOf<PlayingChapter>()
  for ((index, chapter) in withoutOverlaps.withIndex()) {
    val next = withoutOverlaps.getOrNull(index + 1)
    val end =
      if (next != null && next.start - chapter.end > CHAPTER_EPSILON) {
        filledGaps++
        next.start
      } else {
        chapter.end
      }
    gapFilled += chapter.copy(end = end)
  }

  var extendedToAudioEnd = false
  var excessOverAudio = 0.0
  val last = gapFilled.last()
  if (safeAudio != null) {
    if (last.end < safeAudio - CHAPTER_EPSILON) {
      extendedToAudioEnd = true
    }
    excessOverAudio = (last.end - safeAudio).coerceAtLeast(0.0)
  }

  val bounded =
    if (extendedToAudioEnd) {
      gapFilled.dropLast(1) + last.copy(end = safeAudio!!)
    } else {
      gapFilled
    }

  val merged = (bounded + marks).sortedWith(compareBy({ it.start }, { it.end }))

  val renumbered = merged.withIndex().any { (index, chapter) -> chapter.index != index }
  val durationsRepaired =
    merged.any { chapter -> !(abs(chapter.duration - (chapter.end - chapter.start)) <= DURATION_EPSILON) }
  val normalized =
    merged.mapIndexed { index, chapter ->
      chapter.copy(index = index, duration = chapter.end - chapter.start)
    }

  val report =
    ChapterIntegrityReport(
      audioDuration = safeAudio,
      originalCount = original.size,
      droppedInvalid = droppedInvalid,
      wasUnsorted = wasUnsorted,
      clampedStarts = clampedStarts,
      filledGaps = filledGaps,
      extendedToAudioEnd = extendedToAudioEnd,
      clampedEnds = clampedEnds,
      excessOverAudio = excessOverAudio,
      renumbered = renumbered,
      durationsRepaired = durationsRepaired,
    )

  return when (report.changed) {
    true -> NormalizedChapters(normalized, report)
    false -> NormalizedChapters(original, report)
  }
}

/** The furthest playable end, ignoring zero-length marks: the timeline consumers must clamp to. */
fun List<PlayingChapter>.timelineEnd(): Double {
  val playable = filter { it.duration > 0.0 }.maxOfOrNull { it.end }
  return (playable ?: maxOfOrNull { it.end } ?: 0.0).coerceAtLeast(0.0)
}
