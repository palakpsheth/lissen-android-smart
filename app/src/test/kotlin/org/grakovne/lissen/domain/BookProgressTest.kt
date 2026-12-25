package org.grakovne.lissen.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// Real-data provenance: live ABS 2.37.1 mediaProgresses table (audited 2026-12-24) includes a
// zero-duration anomaly row (duration = 0.0, currentTime = 145.2, isFinished = 0, progress = 0.0035)
// and per-row progressId values required for DELETE /api/me/progress/{id}.
class BookProgressTest {
  @Test
  fun `newer lastUpdate wins per book`() {
    val remote =
      listOf(
        BookProgress("b1", 10.0, 0.1, false, 1000L),
        BookProgress("b2", 20.0, 0.2, false, 1000L),
      )
    val local = listOf(BookProgress("b1", 0.0, 0.0, true, 2000L))

    val merged = mergeBookProgress(remote, local)

    assertEquals(0.0, merged.getValue("b1").currentTime)
    assertEquals(true, merged.getValue("b1").isFinished)
    assertEquals(20.0, merged.getValue("b2").currentTime)
  }

  @Test
  fun `progressId defaults to null and survives when a newer local update lacks it`() {
    val defaultProgress = BookProgress("b1", 10.0, 0.1, false, 1000L)
    assertNull(defaultProgress.progressId)

    val remote = listOf(BookProgress("b1", 10.0, 0.1, false, 1000L, progressId = "prog-1"))
    val local = listOf(BookProgress("b1", 50.0, 0.5, false, 2000L))

    val merged = mergeBookProgress(remote, local)

    assertEquals(50.0, merged.getValue("b1").currentTime)
    assertEquals("prog-1", merged.getValue("b1").progressId)
  }

  @Test
  fun `null progress is not started`() {
    assertEquals(BookProgressState.NotStarted, bookProgressState(null, 100.0))
  }

  @Test
  fun `finished wins over current time`() {
    assertEquals(
      BookProgressState.Finished,
      bookProgressState(BookProgress("b1", 50.0, 0.5, true, 1L), 100.0),
    )
  }

  @Test
  fun `zero current time is not started`() {
    assertEquals(
      BookProgressState.NotStarted,
      bookProgressState(BookProgress("b1", 0.0, 0.0, false, 1L), 100.0),
    )
  }

  @Test
  fun `uses the server progress fraction`() {
    assertEquals(
      BookProgressState.InProgress(42),
      bookProgressState(BookProgress("b1", 10.0, 0.42, false, 1L), 100.0),
    )
  }

  @Test
  fun `falls back to current time over duration`() {
    assertEquals(
      BookProgressState.InProgress(25),
      bookProgressState(BookProgress("b1", 25.0, 0.0, false, 1L), 100.0),
    )
  }

  @Test
  fun `zero duration and non-finite values never throw`() {
    assertEquals(
      BookProgressState.InProgress(0),
      bookProgressState(BookProgress("b1", 25.0, Double.NaN, false, 1L), 0.0),
    )
    assertEquals(
      BookProgressState.NotStarted,
      bookProgressState(BookProgress("b1", Double.NaN, 0.0, false, 1L), 100.0),
    )
  }

  @Test
  fun `real zero-duration book progress with fractional progress stays in progress`() {
    assertEquals(
      BookProgressState.InProgress(0),
      bookProgressState(BookProgress("b1", 145.2, 0.0035, false, 1L), 0.0),
    )
    assertEquals(
      BookProgressState.InProgress(35),
      bookProgressState(BookProgress("b1", 145.2, 0.35, false, 1L), 0.0),
    )
  }
}
