package org.grakovne.lissen.ui.screens.player.composable

import org.grakovne.lissen.domain.BookSeries
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesLinksTest {
  @Test
  fun `labels include the sequence when present`() {
    assertEquals(
      listOf(
        SeriesLink(id = "s1", name = "Dune", label = "Dune #2"),
        SeriesLink(id = "s2", name = "Other", label = "Other"),
      ),
      seriesLinks(
        listOf(
          BookSeries("2", "Dune", "s1"),
          BookSeries(null, "Other", "s2"),
        ),
      ),
    )
  }

  @Test
  fun `blank names are dropped and blank ids or sequences are normalized`() {
    assertEquals(
      listOf(
        SeriesLink(id = null, name = "Dune", label = "Dune #1"),
        SeriesLink(id = "s2", name = "Foundation", label = "Foundation"),
      ),
      seriesLinks(
        listOf(
          BookSeries(" 1 ", " Dune ", " "),
          BookSeries("   ", "Foundation", " s2 "),
          BookSeries("3", "   ", "s3"),
        ),
      ),
    )
  }

  @Test
  fun `no series gives no links`() {
    assertTrue(seriesLinks(emptyList()).isEmpty())
  }
}
