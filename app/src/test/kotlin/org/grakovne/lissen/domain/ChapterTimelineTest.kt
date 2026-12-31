package org.grakovne.lissen.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random
import kotlin.math.max

class ChapterTimelineTest {
  private fun chapter(
    start: Double,
    end: Double,
    id: String = "$start-$end",
    index: Int = 0,
    title: String = "chapter $id",
    available: Boolean = true,
  ) = PlayingChapter(
    available = available,
    podcastEpisodeState = null,
    duration = end - start,
    start = start,
    end = end,
    title = title,
    id = id,
    index = index,
  )

  @Test
  fun `a valid list is returned with the same instances and no change reported`() {
    val source = listOf(chapter(0.0, 100.0, index = 0), chapter(100.0, 250.0, index = 1), chapter(250.0, 300.0, index = 2))

    val result = source.normalize(audioDuration = 300.0)

    assertFalse(result.report.changed)
    assertEquals(source.size, result.chapters.size)
    source.forEachIndexed { index, item -> assertSame(item, result.chapters[index]) }
  }

  @Test
  fun `an unsorted list is sorted by start`() {
    val source = listOf(chapter(100.0, 200.0), chapter(0.0, 100.0))

    val result = source.normalize(audioDuration = 200.0)

    assertEquals(listOf(0.0, 100.0), result.chapters.map { it.start })
    assertTrue(result.report.wasUnsorted)
  }

  @Test
  fun `an overlap is clamped and the duration follows the new bounds`() {
    val source = listOf(chapter(0.0, 100.0), chapter(50.0, 150.0))

    val result = source.normalize(audioDuration = 150.0)

    assertEquals(100.0, result.chapters[1].start, 0.001)
    assertEquals(50.0, result.chapters[1].duration, 0.001)
    assertEquals(1, result.report.clampedStarts)
  }

  @Test
  fun `negative spans are dropped while zero length marks are preserved`() {
    val source = listOf(chapter(0.0, 50.0), chapter(50.0, 50.0), chapter(80.0, 70.0), chapter(50.0, 100.0))

    val result = source.normalize(audioDuration = 100.0)

    // a zero-length chapter is a real mark (an unknown-duration podcast episode is one):
    // dropping it removes the episode from the queue while its file stays
    assertEquals(listOf(0.0 to 50.0, 50.0 to 50.0, 50.0 to 100.0), result.chapters.map { it.start to it.end })
    assertEquals(1, result.report.droppedInvalid)
  }

  @Test
  fun `a list ending before the audio is extended to the audio end`() {
    val source = listOf(chapter(0.0, 40.0), chapter(40.0, 90.0))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(100.0, result.chapters.last().end, 0.001)
    assertEquals(60.0, result.chapters.last().duration, 0.001)
    assertTrue(result.report.extendedToAudioEnd)
  }

  @Test
  fun `a list outlasting the audio is kept and reported, never shrunk`() {
    val source = listOf(chapter(0.0, 120.0))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(120.0, result.chapters.single().end, 0.001)
    assertEquals(20.0, result.report.excessOverAudio, 0.001)
    assertFalse(result.report.changed)
  }

  @Test
  fun `a null audio duration makes no coverage adjustment`() {
    val source = listOf(chapter(0.0, 40.0, index = 0), chapter(40.0, 90.0, index = 1))

    val result = source.normalize(audioDuration = null)

    assertEquals(90.0, result.chapters.last().end, 0.001)
    assertFalse(result.report.extendedToAudioEnd)
  }

  @Test
  fun `stale indices are renumbered to the list position`() {
    val source = listOf(chapter(0.0, 100.0, index = 5), chapter(100.0, 200.0, index = 6))

    val result = source.normalize(audioDuration = 200.0)

    assertEquals(listOf(0, 1), result.chapters.map { it.index })
    assertTrue(result.report.renumbered)
  }

  @Test
  fun `normalizing twice is a no-op`() {
    val source =
      listOf(
        chapter(50.0, 150.0, index = 3),
        chapter(0.0, 100.0, index = 4),
        chapter(900.0, 900.0, index = 5),
      )

    val once = source.normalize(audioDuration = 400.0)
    val twice = once.chapters.normalize(audioDuration = 400.0)

    assertEquals(once.chapters, twice.chapters)
    assertFalse(twice.report.changed)
  }

  @Test
  fun `a NaN duration is repaired even when the bounds are valid`() {
    val source = listOf(chapter(0.0, 100.0).copy(duration = Double.NaN))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(100.0, result.chapters.single().duration, 0.001)
    assertTrue(result.report.durationsRepaired)
  }

  @Test
  fun `metadata is preserved`() {
    val source = listOf(chapter(0.0, 100.0, id = "abc", title = "Prologue", available = false))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals("abc", result.chapters.single().id)
    assertEquals("Prologue", result.chapters.single().title)
    assertFalse(result.chapters.single().available)
  }

  @Test
  fun `an interior gap is absorbed by the preceding chapter`() {
    val source = listOf(chapter(0.0, 40.0), chapter(50.0, 100.0))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(50.0, result.chapters[0].end, 0.001)
    assertEquals(1, result.report.filledGaps)
  }

  @Test
  fun `non-finite bounds are dropped or clamped`() {
    val source =
      listOf(
        chapter(Double.NaN, 10.0),
        chapter(10.0, Double.POSITIVE_INFINITY),
        chapter(20.0, Double.NEGATIVE_INFINITY),
        chapter(30.0, Double.NaN),
        chapter(110.0, 130.0),
      )

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(listOf(10.0, 110.0), result.chapters.map { it.start })
    assertEquals(110.0, result.chapters[0].end, 0.001)
    assertEquals(1, result.report.filledGaps)
    assertEquals(3, result.report.droppedInvalid)
  }

  @Test
  fun `a mark-only list is extended to the audio end`() {
    val result = listOf(chapter(50.0, 50.0)).normalize(audioDuration = 100.0)

    assertEquals(50.0, result.chapters.single().start)
    assertEquals(100.0, result.chapters.single().end)
    assertTrue(result.report.extendedToAudioEnd)
  }

  @Test
  fun `the timeline end ignores trailing marks`() {
    assertEquals(100.0, listOf(chapter(0.0, 100.0), chapter(50.0, 50.0)).timelineEnd(), 0.001)
  }

  @Test
  fun `an infinite end clamped to the audio is reported`() {
    val source = listOf(chapter(0.0, Double.POSITIVE_INFINITY).copy(duration = 100.0))

    val result = source.normalize(audioDuration = 100.0)

    assertEquals(100.0, result.chapters.single().end, 0.001)
    assertEquals(1, result.report.clampedEnds)
  }

  @Test
  fun `an all-invalid list is returned untouched`() {
    val source = listOf(chapter(10.0, 5.0), chapter(Double.NaN, 5.0))

    val result = source.normalize(audioDuration = 100.0)

    assertTrue(result.report.keptOriginal)
    source.forEachIndexed { index, item -> assertSame(item, result.chapters[index]) }
  }

  @Test
  fun `random timelines stay ordered, positive, idempotent and audio preserving`() {
    val random = Random(20261217)

    repeat(500) {
      val count = random.nextInt(0, 20)
      val source =
        List(count) {
          val start = random.nextDouble(-50.0, 2_000.0)
          val duration = if (random.nextInt(10) == 0) 0.0 else random.nextDouble(1.0, 400.0)
          chapter(start, start + duration)
        }
      val audio = if (random.nextBoolean()) random.nextDouble(0.0, 3_000.0) else null

      val result = source.normalize(audio)
      val twice = result.chapters.normalize(audio)

      assertEquals(result.chapters, twice.chapters, "not idempotent for $source")

      // nothing survived: the original list is returned untouched by contract
      if (result.report.keptOriginal) return@repeat

      val normalizedPlayable = result.chapters.filter { it.end > it.start }
      for (index in 0 until normalizedPlayable.lastIndex) {
        assertTrue(normalizedPlayable[index].end <= normalizedPlayable[index + 1].start + CHAPTER_EPSILON, "overlap in $result")
      }
      result.chapters.forEach {
        // zero-length marks are preserved by design
        assertTrue(it.end >= it.start, "negative chapter in $result")
        assertEquals(it.end - it.start, it.duration, 1e-9, "stale duration in $result")
      }

      val sourcePlayable = source.filter { it.start.isFinite() && it.end.isFinite() && it.end > it.start && it.end > 0.0 }
      val playable = result.chapters.filter { it.end > it.start }
      if (sourcePlayable.isNotEmpty()) {
        val expectedStart = max(0.0, sourcePlayable.minOf { it.start })
        val expectedEnd = sourcePlayable.maxOf { it.end }
        val audioEnd = audio?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        assertEquals(expectedStart, playable.first().start, 1e-6, "lost the head for $source")
        assertTrue(playable.last().end >= max(expectedEnd, audioEnd) - CHAPTER_EPSILON, "lost audio for $source")
        for (index in 0 until playable.lastIndex) {
          assertTrue(playable[index + 1].start - playable[index].end <= CHAPTER_EPSILON, "interior hole in $result")
        }
        assertEquals(
          playable.last().end - playable.first().start,
          playable.sumOf { it.duration },
          CHAPTER_EPSILON * playable.size,
          "chapter durations do not add up in $result",
        )
      }
    }
  }
}
