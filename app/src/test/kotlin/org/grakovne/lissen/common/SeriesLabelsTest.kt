package org.grakovne.lissen.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesLabelsTest {
  @Test
  fun `single label keeps name and sequence`() {
    assertEquals(listOf(SeriesLabel("Midnight Tales", "2")), parseSeriesLabels("Midnight Tales #2"))
  }

  @Test
  fun `label without sequence keeps the whole name`() {
    assertEquals(listOf(SeriesLabel("Standalone Saga", null)), parseSeriesLabels("Standalone Saga"))
  }

  @Test
  fun `multiple labels are split on comma-space`() {
    assertEquals(
      listOf(SeriesLabel("Ryanverse", "7"), SeriesLabel("Jack Ryan", "6")),
      parseSeriesLabels("Ryanverse #7, Jack Ryan #6"),
    )
  }

  @Test
  fun `blank and null input produce no labels`() {
    assertTrue(parseSeriesLabels(null).isEmpty())
    assertTrue(parseSeriesLabels("   ").isEmpty())
  }

  @Test
  fun `leading zeros and decimal sequences are preserved as text`() {
    assertEquals(
      listOf(SeriesLabel("Dune", "01"), SeriesLabel("Other", "5.6")),
      parseSeriesLabels("Dune #01, Other #5.6"),
    )
  }

  @Test
  fun `real-collection series names with commas and multiple series parse intact`() {
    // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — 3 comma-series (19 books) + Night Fall 2-series book.
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant (GraphicAudio)", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant (GraphicAudio) #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Have Sword, Will Travel", "01")),
      parseSeriesLabels("Have Sword, Will Travel #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Secret Histories (Eddie Drood)", "12"), SeriesLabel("Nightside", "13")),
      parseSeriesLabels("Secret Histories (Eddie Drood) #12, Nightside #13"),
    )
    assertEquals(
      listOf(SeriesLabel("Series A", "1"), SeriesLabel("Series B", null)),
      parseSeriesLabels("Series A #1, Series B"),
    )
  }

  @Test
  fun `splits unnumbered known series before numbered series while keeping comma-in-name series intact`() {
    val known =
      setOf(
        "Series A",
        "Series B",
        "Series C",
        "Fred",
        "Fred, the Vampire Accountant",
        "Have Sword, Will Travel",
        "Nightside",
      )

    assertEquals(
      listOf(SeriesLabel("Series A", null), SeriesLabel("Series B", "2")),
      parseSeriesLabels("Series A, Series B #2", knownSeriesNames = known),
    )
    assertEquals(
      listOf(SeriesLabel("Series A", null), SeriesLabel("Series B", null), SeriesLabel("Series C", "3")),
      parseSeriesLabels("Series A, Series B, Series C #3", knownSeriesNames = known),
    )
    assertEquals(
      listOf(SeriesLabel("series a", null), SeriesLabel("Series B", "2")),
      parseSeriesLabels("series a, Series B #2", knownSeriesNames = setOf("SERIES A")),
    )
    assertEquals(
      listOf(SeriesLabel("Have Sword, Will Travel", null), SeriesLabel("Nightside", "13")),
      parseSeriesLabels("Have Sword, Will Travel, Nightside #13", knownSeriesNames = known),
    )
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant #01", knownSeriesNames = known),
    )
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant #01", knownSeriesNames = setOf("Series A", "Series B")),
    )
  }
}
