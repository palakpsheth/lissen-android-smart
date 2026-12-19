package org.grakovne.lissen.ui.screens.player.composable

import org.grakovne.lissen.domain.PlayingChapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ChapterRowIndicesTest {
  private fun chapter(
    id: String,
    title: String,
  ) = PlayingChapter(
    available = true,
    podcastEpisodeState = null,
    duration = 10.0,
    start = 0.0,
    end = 10.0,
    title = title,
    id = id,
  )

  private val chapters = listOf(chapter("a", "Prologue"), chapter("b", "Chapter One"), chapter("c", "chapter one, part two"))

  @Test
  fun `an empty token keeps every row in book order`() {
    assertEquals(listOf(0, 1, 2), chapterRowIndices(chapters, ""))
  }

  @Test
  fun `a token keeps the full-list indices of the matching rows`() {
    assertEquals(listOf(1, 2), chapterRowIndices(chapters, "chapter one"))
  }

  @Test
  fun `matching is case insensitive`() {
    assertEquals(listOf(2), chapterRowIndices(chapters, "PART TWO"))
  }

  @Test
  fun `duplicate titles keep both rows`() {
    val duplicates = listOf(chapter("dup", "Same"), chapter("dup", "Same"))

    assertEquals(listOf(0, 1), chapterRowIndices(duplicates, "same"))
  }
}
