package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.PlayingChapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReconcileChapterAvailabilityTest {
  @Test
  fun `one shared file makes every chapter available`() {
    val chapters = listOf(chapter("c0", 0.0, 20.0, available = true), chapter("c1", 20.0, 40.0, available = false))
    val result = chapters.withFileAvailability(listOf(file("f0", 40.0))) { true }

    assertEquals(listOf(true, true), result.map { it.available })
  }

  @Test
  fun `a missing file leaves every chapter on it unavailable`() {
    val chapters = listOf(chapter("c0", 0.0, 20.0), chapter("c1", 20.0, 40.0))
    val result = chapters.withFileAvailability(listOf(file("f0", 40.0))) { false }

    assertEquals(listOf(false, false), result.map { it.available })
  }

  @Test
  fun `a chapter spanning two files needs both`() {
    val chapters =
      listOf(
        chapter("c0", 0.0, 10.0),
        chapter("c1", 10.0, 20.0),
        chapter("c2", 5.0, 15.0),
      )
    val result = chapters.withFileAvailability(listOf(file("f0", 10.0), file("f1", 10.0))) { it == "f0" }

    assertEquals(listOf(true, false, false), result.map { it.available })
  }

  @Test
  fun `a zero-duration chapter on a boundary keeps its stored flag`() {
    val chapters = listOf(chapter("c0", 10.0, 10.0, available = true), chapter("c1", 10.0, 10.0, available = false))
    val result = chapters.withFileAvailability(listOf(file("f0", 10.0), file("f1", 10.0))) { it == "f0" }

    assertEquals(listOf(true, false), result.map { it.available })
  }

  @Test
  fun `a zero-duration mark at the very end of the audio keeps its stored flag`() {
    val chapters = listOf(chapter("end", 20.0, 20.0, available = false))
    val result = chapters.withFileAvailability(listOf(file("f0", 10.0), file("f1", 10.0))) { true }

    assertEquals(listOf(false), result.map { it.available })
  }

  @Test
  fun `overlapping bounds are reconciled independently`() {
    val chapters = listOf(chapter("c0", 0.0, 12.0), chapter("c1", 10.0, 20.0))
    val result = chapters.withFileAvailability(listOf(file("f0", 20.0))) { true }

    assertEquals(listOf(true, true), result.map { it.available })
  }

  @Test
  fun `no files keeps every stored flag`() {
    val chapters = listOf(chapter("c0", 0.0, 10.0, available = true), chapter("c1", 10.0, 20.0, available = false))
    val result = chapters.withFileAvailability(emptyList()) { true }

    assertEquals(listOf(true, false), result.map { it.available })
  }

  private fun chapter(
    id: String,
    start: Double,
    end: Double,
    available: Boolean = true,
  ) = PlayingChapter(available, null, end - start, start, end, id, id)

  private fun file(
    id: String,
    duration: Double,
  ) = BookFile(id, id, duration, 0L, "audio/mpeg")
}
