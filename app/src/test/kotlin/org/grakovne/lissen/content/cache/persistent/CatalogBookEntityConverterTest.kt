package org.grakovne.lissen.content.cache.persistent

import com.squareup.moshi.Moshi
import org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItemsResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySeriesListAdapter
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySeriesResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.content.cache.persistent.entity.BookSeriesDto
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.DetailedItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CatalogBookEntityConverterTest {
  private val converter = CatalogBookEntityConverter()

  private fun item(
    id: String = "b1",
    title: String? = "Dune",
    seriesName: String? = "Dune #01",
    collapsed: CollapsedSeries? = null,
    genres: List<String>? = listOf("Sci-Fi"),
  ) = LibraryItem(
    id = id,
    media =
      Media(
        numChapters = 3,
        metadata =
          LibraryMetadata(
            title = title,
            subtitle = null,
            seriesName = seriesName,
            authorName = "Frank Herbert",
            narratorName = "Scott Brick",
            genres = genres,
            publishedYear = "1965",
            publisher = "Chilton",
            description = "Desert planet",
          ),
        duration = 600.0,
      ),
    collapsedSeries = collapsed,
    libraryId = "lib-1",
    addedAt = 100L,
    updatedAt = 200L,
  )

  @Test
  fun `maps a list item`() {
    val entity = converter.fromLibraryItem(item(), seriesId = "ser-1", now = 999L)!!
    assertEquals("b1", entity.id)
    assertEquals("Dune", entity.title)
    assertEquals("Frank Herbert", entity.author)
    assertEquals("Scott Brick", entity.narrator)
    assertEquals("Chilton", entity.publisher)
    assertEquals("1965", entity.year)
    assertEquals("Desert planet", entity.description)
    assertEquals(600.0, entity.duration)
    assertEquals("lib-1", entity.libraryId)
    assertEquals("ser-1", entity.seriesId)
    assertEquals("Dune #01", entity.seriesNames)
    assertEquals("""["Sci-Fi"]""", entity.genresJson)
    assertEquals(100L, entity.addedAt)
    assertEquals(200L, entity.updatedAt)
    assertEquals(999L, entity.syncedAt)
  }

  @Test
  fun `skips items without a title`() {
    assertNull(converter.fromLibraryItem(item(title = null), seriesId = null, now = 1L))
    assertNull(converter.fromLibraryItem(item(title = " "), seriesId = null, now = 1L))
  }

  @Test
  fun `maps a collapsed series with its cover item ids and description`() {
    val collapsed =
      CollapsedSeries(
        id = "ser-1",
        name = "Dune",
        numBooks = 2,
        libraryItemIds = listOf("b1", "b2"),
      )
    val source =
      item(collapsed = collapsed).copy(
        media = item().media.copy(metadata = item().media.metadata.copy(description = "Arrakis")),
      )

    val series = converter.fromCollapsedSeries(source, now = 1L)!!

    assertEquals("ser-1", series.id)
    assertEquals("Dune", series.name)
    assertEquals(2, series.bookCount)
    assertEquals("""["b1","b2"]""", series.coverItemIds)
    assertEquals("Arrakis", series.description)
  }

  @Test
  fun `returns null for collapsed series when missing`() {
    assertNull(converter.fromCollapsedSeries(item(collapsed = null), now = 1L))
  }

  @Test
  fun `maps an entity back to a Book`() {
    val entity = converter.fromLibraryItem(item(), seriesId = "ser-1", now = 1L)!!
    val book = converter.toBook(entity)
    assertEquals("b1", book.id)
    assertEquals("Dune", book.title)
    assertEquals("Frank Herbert", book.author)
    assertEquals("Dune #01", book.series)
    assertEquals("1965", book.publishedYear)
    assertEquals(100L, book.createdAt)
    assertEquals(200L, book.updatedAt)
  }

  @Test
  fun `maps a detailed item with file duration fallback and multi-series links`() {
    // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — Night Fall (aaf3c755-4065-42ea-8538-32c7e97754c4)
    // is the dual-series crossover book in Secret Histories (Eddie Drood) #12 and Nightside #13;
    // 291/1,943 books in the collection have 0 chapters with valid audioFiles duration.
    val detailed =
      DetailedItem(
        id = "nf",
        title = "Night Fall",
        subtitle = null,
        author = "Simon R. Green",
        narrator = "Gideon Emery",
        genres = listOf("Urban Fantasy"),
        publisher = "Roc",
        series =
          listOf(
            BookSeries(serialNumber = "12", name = "Secret Histories (Eddie Drood)", id = "ser-sh"),
            BookSeries(serialNumber = "13", name = "Nightside", id = "ser-ns"),
          ),
        year = "2018",
        abstract = "Crossover finale",
        files = listOf(BookFile(id = "f1", name = "01.mp3", duration = 420.0, size = 100L, mimeType = "audio/mpeg")),
        chapters = emptyList(),
        progress = null,
        libraryId = "lib-1",
        localProvided = false,
        createdAt = 50L,
        updatedAt = 80L,
      )

    val entity = converter.fromDetailedItem(detailed, seriesId = null, now = 500L)
    val links = converter.bookSeriesLinksFromDetailedItem(detailed)

    assertEquals("ser-sh", entity.seriesId)
    assertEquals(420.0, entity.duration)
    assertEquals("Secret Histories (Eddie Drood) #12, Nightside #13", entity.seriesNames)
    assertEquals(2, links.size)
    assertEquals("12", links[0].sequence)
    assertEquals("ser-sh", links[0].seriesId)
    assertEquals("13", links[1].sequence)
    assertEquals("ser-ns", links[1].seriesId)
  }

  @Test
  fun `maps series entity to domain and ignores malformed cover ids json`() {
    val entity =
      CatalogSeriesEntity(
        id = "ser-1",
        libraryId = "lib-1",
        name = "Dune",
        author = "Frank Herbert",
        bookCount = 2,
        coverItemIds = """["b1","b2"]""",
        description = "Arrakis",
        addedAt = 1L,
        updatedAt = 2L,
      )
    val series = converter.toSeries(entity)
    assertEquals(listOf("b1", "b2"), series.coverItemIds)

    val malformed = converter.toSeries(entity.copy(coverItemIds = "not-json"))
    assertEquals(emptyList<String>(), malformed.coverItemIds)
  }

  @Test
  fun `maps a zero-chapter library item with valid audio duration and comma-in-name series`() {
    // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — 291/1,943 books have numChapters = 0
    // with positive media.duration, and 3 series (19 books) contain ", " in the series name
    // including "Fred, the Vampire Accountant" (9 books).
    val zeroChapterFred =
      LibraryItem(
        id = "fred-1",
        libraryId = "lib-1",
        media =
          Media(
            numChapters = 0,
            metadata =
              LibraryMetadata(
                title = "The Utterly Uninteresting and Unadventurous Tales of Fred, the Vampire Accountant",
                subtitle = null,
                seriesName = "Fred, the Vampire Accountant #01",
                authorName = "Drew Hayes",
                narratorName = "Kirby Heyborne",
                genres = listOf("Urban Fantasy"),
              ),
            duration = 36_420.5,
          ),
        addedAt = 100L,
        updatedAt = 200L,
      )

    val entity = converter.fromLibraryItem(zeroChapterFred, seriesId = "ser-fred", now = 1000L)!!
    val decodedSeries = converter.decodeSeriesDtos(entity.seriesJson)

    assertEquals(36_420.5, entity.duration)
    assertEquals("Fred, the Vampire Accountant #01", entity.seriesNames)
    assertEquals(1, decodedSeries.size)
    assertEquals("Fred, the Vampire Accountant", decodedSeries.single().title)
    assertEquals("01", decodedSeries.single().sequence)
  }

  @Test
  fun `fromLibraryItem prefers structured metadata series over flattened seriesName`() {
    val structuredItem =
      LibraryItem(
        id = "multi-1",
        libraryId = "lib-1",
        media =
          Media(
            numChapters = 5,
            metadata =
              LibraryMetadata(
                title = "Crossover Book",
                subtitle = null,
                seriesName = "Series A, Series B #2",
                authorName = "Author",
                series =
                  listOf(
                    LibrarySeriesResponse(id = "ser-a", name = "Series A", sequence = null),
                    LibrarySeriesResponse(id = "ser-b", name = "Series B", sequence = "2"),
                  ),
              ),
            duration = 500.0,
          ),
      )

    val entity = converter.fromLibraryItem(structuredItem, seriesId = null, now = 100L)!!
    assertEquals("ser-a", entity.seriesId)
    assertEquals(
      listOf(
        BookSeriesDto(title = "Series A", sequence = null, id = "ser-a"),
        BookSeriesDto(title = "Series B", sequence = "2", id = "ser-b"),
      ),
      converter.decodeSeriesDtos(entity.seriesJson),
    )
  }

  @Test
  fun `fromLibraryItem splits known unnumbered series in flattened seriesName while preserving comma series`() {
    val known = setOf("Series A", "Series B", "Fred, the Vampire Accountant")
    val flattenedMulti = item(id = "multi-2", seriesName = "Series A, Series B #2")
    val flattenedFred = item(id = "fred-1", seriesName = "Fred, the Vampire Accountant #01")

    val multiEntity = converter.fromLibraryItem(flattenedMulti, seriesId = "ser-a", now = 100L, knownSeriesNames = known)!!
    assertEquals(
      listOf(
        BookSeriesDto(title = "Series A", sequence = null, id = null),
        BookSeriesDto(title = "Series B", sequence = "2", id = null),
      ),
      converter.decodeSeriesDtos(multiEntity.seriesJson),
    )

    val fredEntity = converter.fromLibraryItem(flattenedFred, seriesId = "ser-fred", now = 100L, knownSeriesNames = known)!!
    assertEquals(
      listOf(
        BookSeriesDto(title = "Fred, the Vampire Accountant", sequence = "01", id = null),
      ),
      converter.decodeSeriesDtos(fredEntity.seriesJson),
    )
  }

  @Test
  fun `LibrarySeriesListAdapter parses array single-object and omitted metadata series payloads`() {
    val adapter =
      Moshi
        .Builder()
        .add(LibrarySeriesListAdapter())
        .build()
        .adapter(LibraryItemsResponse::class.java)

    val parsed =
      adapter.fromJson(
        """
        {
          "results": [
            {
              "id": "b-arr",
              "media": {
                "numChapters": 1,
                "metadata": {
                  "title": "Array Item",
                  "subtitle": null,
                  "seriesName": "Series A, Series B #2",
                  "authorName": "Author",
                  "series": [
                    {"id": "ser-a", "name": "Series A", "sequence": null},
                    {"id": "ser-b", "name": "Series B", "sequence": "2"}
                  ]
                }
              }
            },
            {
              "id": "b-obj",
              "media": {
                "numChapters": 1,
                "metadata": {
                  "title": "Filtered Minified Item",
                  "subtitle": null,
                  "seriesName": "Star Wars: The New Jedi Order #01",
                  "authorName": "R. A. Salvatore",
                  "series": {"id": "ser-njo", "name": "Star Wars: The New Jedi Order", "sequence": "01"}
                }
              }
            },
            {
              "id": "b-null",
              "media": {
                "numChapters": 1,
                "metadata": {
                  "title": "Minified Item",
                  "subtitle": null,
                  "seriesName": "Fred, the Vampire Accountant #01",
                  "authorName": "Drew Hayes"
                }
              }
            }
          ],
          "page": 0,
          "total": 3
        }
        """.trimIndent(),
      )!!

    assertEquals(
      2,
      parsed.results[0]
        .media.metadata.series
        ?.size,
    )
    assertEquals(
      "ser-a",
      parsed.results[0]
        .media.metadata.series
        ?.get(0)
        ?.id,
    )
    assertEquals(
      listOf(LibrarySeriesResponse("ser-njo", "Star Wars: The New Jedi Order", "01")),
      parsed.results[1]
        .media.metadata.series,
    )
    assertNull(
      parsed.results[2]
        .media.metadata.series,
    )
  }
}
