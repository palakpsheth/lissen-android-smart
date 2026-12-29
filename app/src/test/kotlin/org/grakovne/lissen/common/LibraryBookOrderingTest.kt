package org.grakovne.lissen.common

import org.grakovne.lissen.domain.Book
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// Real-data provenance: live ABS 2.37.1 library (1,943 books, 262 authors, 265 series; audited 2026-12-28):
// - Alex Archer "Rogue Angel" #01-#06 all carry publishedYear = "2007"
// - Adrian Tchaikovsky "Shadows of the Apt" carries mixed audiobook release years (#02/#03 = "2009",
//   #01 = "2020", #05-#10 = "2024") alongside standalone "Walking to Aldebaran" ("2019")
// - Simon R. Green "Night Fall" belongs to two series: "Secret Histories (Eddie Drood) #12, Nightside #13"
// - Anne McCaffrey "Dragonriders of Pern" spans #1..#29 across multiple publication decades
class LibraryBookOrderingTest {
  private fun book(
    id: String,
    title: String,
    series: String? = null,
    year: String? = null,
    author: String? = "Test Author",
    createdAt: Long? = null,
    updatedAt: Long? = null,
  ) = Book(
    id = id,
    subtitle = null,
    series = series,
    title = title,
    author = author,
    publishedYear = year,
    createdAt = createdAt,
    updatedAt = updatedAt,
  )

  private fun order(
    option: LibraryOrderingOption,
    direction: LibraryOrderingDirection = LibraryOrderingDirection.ASCENDING,
  ) = LibraryOrderingConfiguration(option = option, direction = direction)

  @Test
  fun `parsePublishedYear accepts 1 to 4 digit years and ISO dates while rejecting invalid or scientific values`() {
    assertEquals(2017, parsePublishedYear("2017"))
    assertEquals(1965, parsePublishedYear(" 1965 "))
    assertEquals(2020, parsePublishedYear("2020-05-14"))
    assertEquals(2020, parsePublishedYear("2020/05/14"))
    assertEquals(800, parsePublishedYear("800"))
    assertEquals(9999, parsePublishedYear("9999"))
    assertEquals(1, parsePublishedYear("1"))

    assertNull(parsePublishedYear(null))
    assertNull(parsePublishedYear(""))
    assertNull(parsePublishedYear("   "))
    assertNull(parsePublishedYear("0"))
    assertNull(parsePublishedYear("0000"))
    assertNull(parsePublishedYear("-5"))
    assertNull(parsePublishedYear("+2020"))
    assertNull(parsePublishedYear("20201231"))
    assertNull(parsePublishedYear("1e4"))
    assertNull(parsePublishedYear("2E3"))
    assertNull(parsePublishedYear("2020abc"))
    assertNull(parsePublishedYear("Unknown"))
  }

  @Test
  fun `author group PUBLISHED_YEAR sorts valid years ASC and DESC with missing or malformed years always last`() {
    val books =
      listOf(
        book("null-year", "Null Year", year = null),
        book("bad-8digit", "Eight Digit", year = "20201231"),
        book("bad-sci", "Sci Notation", year = "1e4"),
        book("bad-zero", "Zero Year", year = "0"),
        book("bad-neg", "Negative Year", year = "-5"),
        book("bad-empty", "Empty Year", year = ""),
        book("bad-text", "Unknown Year", year = "Unknown"),
        book("iso-2020", "ISO Book", year = "2020-05-14"),
        book("y-1968", "Dragonflight", series = "Dragonriders of Pern #1", year = "1968"),
        book("y-2017", "Children of Time", series = "Children of Time #01", year = "2017"),
      )

    val asc = books.sortedForAuthorGroup(order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING))
    assertEquals(
      listOf("y-1968", "y-2017", "iso-2020"),
      asc.take(3).map { it.id },
    )
    assertEquals(
      setOf("null-year", "bad-8digit", "bad-sci", "bad-zero", "bad-neg", "bad-empty", "bad-text"),
      asc.drop(3).map { it.id }.toSet(),
    )

    val desc = books.sortedForAuthorGroup(order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING))
    assertEquals(
      listOf("iso-2020", "y-2017", "y-1968"),
      desc.take(3).map { it.id },
    )
    assertEquals(
      setOf("null-year", "bad-8digit", "bad-sci", "bad-zero", "bad-neg", "bad-empty", "bad-text"),
      desc.drop(3).map { it.id }.toSet(),
    )
  }

  @Test
  fun `author group PUBLISHED_YEAR breaks same-year ties by primary series sequence range title and id`() {
    // Real provenance: Rogue Angel #01-#06 all published in 2007
    val rogueAngel =
      listOf(
        book("ra-6", "Sacrifice", series = "Rogue Angel #06", year = "2007"),
        book("ra-2", " Solomon's Jar".trim(), series = "Rogue Angel #02", year = "2007"),
        book("ra-standalone", "Standalone 2007", series = null, year = "2007"),
        book("ra-1-range", "Omnibus", series = "Rogue Angel #1-3", year = "2007"),
        book("ra-1", "Destiny", series = "Rogue Angel #01", year = "2007"),
        book("ab-1", "Alpha Series One", series = "Alpha Chronicles #01", year = "2007"),
      )

    val asc = rogueAngel.sortedForAuthorGroup(order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING))
    assertEquals(
      listOf("ab-1", "ra-1", "ra-1-range", "ra-2", "ra-6", "ra-standalone"),
      asc.map { it.id },
    )

    // AUTHOR option falls back to AUTHOR grouping default (PUBLISHED_YEAR ASC)
    assertEquals(
      asc.map { it.id },
      rogueAngel.sortedForAuthorGroup(order(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )
  }

  @Test
  fun `author group SERIES keeps series contiguous anchored by earliest year without duplicates`() {
    // Real provenance: Adrian Tchaikovsky Shadows of the Apt + Walking to Aldebaran + Simon R. Green Night Fall
    val books =
      listOf(
        book("sota-5", "Salute the Dark", series = "Shadows of the Apt #05", year = "2024"),
        book("sota-1", "Empire in Black and Gold", series = "Shadows of the Apt #01", year = "2020"),
        book("standalone-2019", "Walking to Aldebaran", series = null, year = "2019"),
        book("sota-2", "Dragonfly Falling", series = "Shadows of the Apt #02", year = "2009"),
        book("sota-3", "Blood of the Mantis", series = "Shadows of the Apt #03", year = "2009"),
        book("night-fall", "Night Fall", series = "Secret Histories (Eddie Drood) #12, Nightside #13", year = "2018"),
        book("nightside-1", "Something from the Nightside", series = "Nightside #01", year = "2003"),
        book("yearless-2", "Mystery Two", series = "Yearless Saga #2", year = null),
        book("yearless-1", "Mystery One", series = "Yearless Saga #1", year = null),
        book("yearless-solo", "A Yearless Standalone", series = null, year = ""),
      )

    val asc = books.sortedForAuthorGroup(order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING))
    assertEquals(
      listOf(
        // Nightside anchored at 2003
        "nightside-1",
        // Shadows of the Apt anchored at 2009, kept contiguous #01 -> #02 -> #03 -> #05
        "sota-1",
        "sota-2",
        "sota-3",
        "sota-5",
        // Secret Histories (Eddie Drood) anchored at 2018 (Night Fall appears ONCE, not duplicated in Nightside)
        "night-fall",
        // Walking to Aldebaran standalone anchored at 2019
        "standalone-2019",
        // Yearless groups ALWAYS last, ordered by display name ("a yearless standalone" < "yearless saga")
        "yearless-solo",
        "yearless-1",
        "yearless-2",
      ),
      asc.map { it.id },
    )

    val desc = books.sortedForAuthorGroup(order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING))
    assertEquals(
      listOf(
        // 2019 -> 2018 -> 2009 (still #01 -> #05 inside series!) -> 2003 -> yearless ALWAYS last
        "standalone-2019",
        "night-fall",
        "sota-1",
        "sota-2",
        "sota-3",
        "sota-5",
        "nightside-1",
        "yearless-solo",
        "yearless-1",
        "yearless-2",
      ),
      desc.map { it.id },
    )
  }

  @Test
  fun `author group supports Pern multi-decade chronological and series sorting`() {
    val pern =
      listOf(
        book("pern-29", "Sky Dragons", series = "Dragonriders of Pern #29", year = "2012"),
        book("pern-3", "The White Dragon", series = "Dragonriders of Pern #3", year = "1978"),
        book("pern-1", "Dragonflight", series = "Dragonriders of Pern #1", year = "1968"),
      )

    assertEquals(
      listOf("pern-1", "pern-3", "pern-29"),
      pern.sortedForAuthorGroup(order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("pern-29", "pern-3", "pern-1"),
      pern.sortedForAuthorGroup(order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )
  }

  @Test
  fun `author group TITLE CREATED_AT and UPDATED_AT sort ASC and DESC with null or non-positive timestamps last`() {
    val books =
      listOf(
        book("b-zero", "Bravo", createdAt = 0L, updatedAt = -10L),
        book("b-null", "charlie", createdAt = null, updatedAt = null),
        book("b-old", "Delta", createdAt = 100L, updatedAt = 500L),
        book("b-new", "alpha", createdAt = 200L, updatedAt = 300L),
      )

    assertEquals(
      listOf("b-new", "b-zero", "b-null", "b-old"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("b-old", "b-null", "b-zero", "b-new"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    assertEquals(
      listOf("b-old", "b-new", "b-zero", "b-null"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("b-new", "b-old", "b-zero", "b-null"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    assertEquals(
      listOf("b-new", "b-old", "b-zero", "b-null"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("b-old", "b-new", "b-zero", "b-null"),
      books.sortedForAuthorGroup(order(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )
  }

  @Test
  fun `series group supports all 6 options in ASC and DESC with unnumbered and missing values last`() {
    val books =
      listOf(
        book("s-3", "Book Gamma", series = "Dune #3", year = "1976", createdAt = 300L, updatedAt = 100L),
        book("s-unnumbered", "Dune Companion", series = "Dune", year = null, createdAt = 0L, updatedAt = null),
        book("s-1", "Book Beta", series = "Dune #1", year = "1965", createdAt = 100L, updatedAt = 300L),
        book("s-2", "Book Alpha", series = "Dune #2", year = "1965", createdAt = 200L, updatedAt = 200L),
      )

    // SERIES ASC (#1 -> #N, unnumbered last) & DESC (#N -> #1, unnumbered still last)
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-3", "s-2", "s-1", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    // AUTHOR falls back to #1 -> #N ASC in both directions
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    // PUBLISHED_YEAR breaks ties by target series sequence (#1 before #2 despite "Book Beta" > "Book Alpha")
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-3", "s-1", "s-2", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    // TITLE
    assertEquals(
      listOf("s-2", "s-1", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-unnumbered", "s-3", "s-1", "s-2"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.TITLE, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    // CREATED_AT
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-3", "s-2", "s-1", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )

    // UPDATED_AT
    assertEquals(
      listOf("s-3", "s-2", "s-1", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.ASCENDING)).map { it.id },
    )
    assertEquals(
      listOf("s-1", "s-2", "s-3", "s-unnumbered"),
      books.sortedForSeriesGroup("Dune", order(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.DESCENDING)).map { it.id },
    )
  }

  @Test
  fun `author SERIES and series group preserve sequence order across mixed-case series names`() {
    val mixedCasePern =
      listOf(
        book("pern-2", "Dragonquest", series = "Dragonriders Of Pern #2", year = "1971"),
        book("pern-1", "Dragonflight", series = "Dragonriders of Pern #1", year = "1968"),
      )

    assertEquals(
      listOf("pern-1", "pern-2"),
      mixedCasePern
        .sortedForAuthorGroup(order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING))
        .map { it.id },
    )
    assertEquals(
      listOf("pern-1", "pern-2"),
      mixedCasePern
        .sortedForSeriesGroup("dragonriders of pern", order(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING))
        .map { it.id },
    )
  }
}
