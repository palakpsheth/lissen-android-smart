package org.grakovne.lissen.common

import org.grakovne.lissen.domain.Book
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// Real-data provenance: live ABS 2.37.1 collection (1,943 books, 265 series; audited 2026-12-24)
// has 157/157 sequences matching ^(\d+(?:\.\d+)?)(?:-\d+(?:\.\d+)?)?$ (leading zeros, decimals,
// ranges) and 3 CAST(sequence AS FLOAT) collision series: "Star Wars: The New Jedi Order"
// ('01'/'1-19'), "Descendants of War" ('4'/'04'), and "Star Wars: Rise of the Empire Era (Legends)" ('01'/'01').
class SeriesOrderingTest {
  private fun book(
    id: String,
    series: String?,
    title: String = "Title $id",
  ) = Book(id = id, subtitle = null, series = series, title = title, author = null)

  @Test
  fun `books are ordered by ascending series index`() {
    val ordered =
      listOf(
        book("c", series = "Dune #22"),
        book("b", series = "Dune #2"),
        book("a", series = "Dune #1"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("a", "b", "c"), ordered.map { it.id })
  }

  @Test
  fun `index is compared numerically and not lexicographically`() {
    val ordered =
      listOf(
        book("ten", series = "Dune #10"),
        book("two", series = "Dune #2"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("two", "ten"), ordered.map { it.id })
  }

  @Test
  fun `books without a parseable index keep their original order at the end`() {
    val ordered =
      listOf(
        book("x", series = "Dune"),
        book("two", series = "Dune #2"),
        book("y", series = null),
        book("one", series = "Dune #1"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("one", "two", "x", "y"), ordered.map { it.id })
  }

  @Test
  fun `sequence is taken from the requested series`() {
    val book = book("remorse", series = "Ryanverse #6, John Clark #1")

    assertEquals("6", book.seriesSequence("Ryanverse"))
    assertEquals("1", book.seriesSequence("John Clark"))
  }

  @Test
  fun `series name must match a whole entry`() {
    val book = book("honor", series = "Ryanverse #7, Jack Ryan #6")

    assertNull(book.seriesSequence("Ryan"))
  }

  @Test
  fun `series names with separators are matched literally`() {
    val book = book("x", series = "Star Wars: Thrawn, Book #1 #3, Other #9")

    assertEquals("3", book.seriesSequence("Star Wars: Thrawn, Book #1"))
  }

  @Test
  fun `requested series without a sequence does not borrow another one`() {
    val book = book("x", series = "Ryanverse, Jack Ryan #6")

    assertNull(book.seriesSequence("Ryanverse"))
  }

  @Test
  fun `without a series name the last sequence is used`() {
    val book = book("honor", series = "Ryanverse #7, Jack Ryan #6")

    assertEquals("6", book.seriesSequence())
  }

  @Test
  fun `books are ordered by their position in the requested series`() {
    val ordered =
      listOf(
        book("honor", series = "Ryanverse #7, Jack Ryan #6"),
        book("remorse", series = "Ryanverse #6, John Clark #1"),
        book("games", series = "Ryanverse #2, Jack Ryan #2"),
      ).sortedBySeriesPosition("Ryanverse")

    assertEquals(listOf("games", "remorse", "honor"), ordered.map { it.id })
  }

  @Test
  fun `leading zeros compare numerically`() {
    val ordered =
      listOf(
        book("ten", series = "Dune #10"),
        book("one", series = "Dune #01"),
        book("eight", series = "Dune #08"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("one", "eight", "ten"), ordered.map { it.id })
  }

  @Test
  fun `decimal and range sequences order by their numeric start`() {
    val ordered =
      listOf(
        book("range", series = "Dune #1-4"),
        book("decimal", series = "Dune #1.5"),
        book("one", series = "Dune #01"),
        book("first", series = "Dune #1.0"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("first", "one", "range", "decimal"), ordered.map { it.id })
  }

  @Test
  fun `seriesSequenceValue returns null for malformed values`() {
    assertNull(seriesSequenceValue(null))
    assertNull(seriesSequenceValue(""))
    assertNull(seriesSequenceValue("abc"))
    assertNull(seriesSequenceValue("-1"))
    assertNull(seriesSequenceValue("1e309"))
    assertNull(seriesSequenceValue("1.2.3"))
    assertEquals(5.6, seriesSequenceValue("5.6"))
    assertEquals(1.0, seriesSequenceValue("1-4"))
    assertEquals(8.0, seriesSequenceValue("08"))
  }

  @Test
  fun `real ABS float-collision pairs sort deterministically regardless of input order`() {
    val njoSingle = book("njo-1", series = "Star Wars: The New Jedi Order #01", title = "Vector Prime")
    val njoRange = book("njo-all", series = "Star Wars: The New Jedi Order #1-19", title = "A Complete Omnibus")
    assertEquals(
      listOf("njo-1", "njo-all"),
      listOf(njoRange, njoSingle).sortedBySeriesPosition("Star Wars: The New Jedi Order").map { it.id },
    )
    assertEquals(
      listOf("njo-1", "njo-all"),
      listOf(njoSingle, njoRange).sortedBySeriesPosition("Star Wars: The New Jedi Order").map { it.id },
    )

    val dowA = book("dow-4", series = "Descendants of War #4", title = "Beta Book")
    val dowB = book("dow-04", series = "Descendants of War #04", title = "Alpha Book")
    assertEquals(
      listOf("dow-04", "dow-4"),
      listOf(dowA, dowB).sortedBySeriesPosition("Descendants of War").map { it.id },
    )
    assertEquals(
      listOf("dow-04", "dow-4"),
      listOf(dowB, dowA).sortedBySeriesPosition("Descendants of War").map { it.id },
    )

    val riseA = book("rise-b", series = "Star Wars: Rise of the Empire Era (Legends) #01", title = "Same Title")
    val riseB = book("rise-a", series = "Star Wars: Rise of the Empire Era (Legends) #01", title = "Same Title")
    assertEquals(
      listOf("rise-a", "rise-b"),
      listOf(riseA, riseB).sortedBySeriesPosition("Star Wars: Rise of the Empire Era (Legends)").map { it.id },
    )
    assertEquals(
      listOf("rise-a", "rise-b"),
      listOf(riseB, riseA).sortedBySeriesPosition("Star Wars: Rise of the Empire Era (Legends)").map { it.id },
    )
  }
}
