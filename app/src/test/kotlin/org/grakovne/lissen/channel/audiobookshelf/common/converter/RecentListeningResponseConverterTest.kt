package org.grakovne.lissen.channel.audiobookshelf.common.converter

import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemMediaResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemMetadataResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedSeriesResponse
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RecentListeningResponseConverterTest {
  private val converter = RecentListeningResponseConverter()

  private val continueLabel = "LabelContinueListening"

  private fun feedItem(
    id: String,
    title: String = "Title",
    author: String? = null,
    podcastAuthor: String? = null,
    subtitle: String? = null,
    hasMedia: Boolean = true,
    hasMetadata: Boolean = true,
    seriesName: String? = null,
    series: PersonalizedFeedSeriesResponse? = null,
  ) = PersonalizedFeedItemResponse(
    id = id,
    libraryId = "lib-1",
    media =
      if (hasMedia) {
        PersonalizedFeedItemMediaResponse(
          id = "media-$id",
          metadata =
            if (hasMetadata) {
              PersonalizedFeedItemMetadataResponse(
                title = title,
                subtitle = subtitle,
                authorName = author,
                author = podcastAuthor,
                seriesName = seriesName,
                series = series,
              )
            } else {
              null
            },
        )
      } else {
        null
      },
  )

  private fun feed(
    label: String,
    items: List<PersonalizedFeedItemResponse>,
  ) = PersonalizedFeedResponse(id = "feed-1", labelStringKey = label, entities = items)

  @Test
  fun `empty feed list returns empty result`() {
    assertTrue(converter.apply(emptyList(), emptyMap()).isEmpty())
  }

  @Test
  fun `only LabelContinueListening section is processed`() {
    val response =
      listOf(
        feed("LabelRecentlyAdded", listOf(feedItem("1"))),
        feed(continueLabel, listOf(feedItem("2"))),
      )
    val result = converter.apply(response, emptyMap())
    assertEquals(1, result.size)
    assertEquals("2", result[0].id)
  }

  @Test
  fun `missing LabelContinueListening returns empty result`() {
    val response = listOf(feed("LabelSomethingElse", listOf(feedItem("1"))))
    assertTrue(converter.apply(response, emptyMap()).isEmpty())
  }

  @Test
  fun `duplicate ids are deduplicated`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("same-id"), feedItem("same-id"))),
      )
    val result = converter.apply(response, emptyMap())
    assertEquals(1, result.size)
  }

  @Test
  fun `items with null media are filtered out`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("1", hasMedia = true), feedItem("2", hasMedia = false))),
      )
    val result = converter.apply(response, emptyMap())
    assertEquals(1, result.size)
    assertEquals("1", result[0].id)
  }

  @Test
  fun `progress percentage is calculated from fractional value`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("1"))))
    val progress = mapOf("1" to (1000L to 0.75))
    val result = converter.apply(response, progress)
    assertEquals(75, result[0].listenedPercentage)
  }

  @Test
  fun `progress last update is set from map`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("1"))))
    val progress = mapOf("1" to (9999L to 0.5))
    val result = converter.apply(response, progress)
    assertEquals(9999L, result[0].listenedLastUpdate)
  }

  @Test
  fun `missing progress gives null percentage and null update`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("1"))))
    val result = converter.apply(response, emptyMap())
    assertNull(result[0].listenedPercentage)
    assertNull(result[0].listenedLastUpdate)
  }

  @Test
  fun `podcast author falls back to the author field when authorName is absent`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("1", author = null, podcastAuthor = "Podcast Host"))),
      )

    val book = converter.apply(response, emptyMap()).single()

    assertEquals("Podcast Host", book.author)
  }

  @Test
  fun `authorName wins over the podcast author field`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("1", author = "Book Author", podcastAuthor = "Podcast Host"))),
      )

    val book = converter.apply(response, emptyMap()).single()

    assertEquals("Book Author", book.author)
  }

  @Test
  fun `book fields are mapped from media metadata`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("1", title = "My Book", author = "Author A", subtitle = "Sub"))),
      )
    val book = converter.apply(response, emptyMap()).single()
    assertEquals("My Book", book.title)
    assertEquals("Author A", book.author)
    assertEquals("Sub", book.subtitle)
  }

  @Test
  fun `books in progress carry the raw series name`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("1", seriesName = "Expeditionary Force #04"))))

    val book = converter.apply(response, emptyMap()).single()

    assertEquals("Expeditionary Force #04", book.seriesName)
  }

  @Test
  fun `series in progress combines a current series and a next unread series`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("cur", title = "Black Ops", seriesName = "Expeditionary Force #04"))),
        feed(
          "LabelContinueSeries",
          listOf(
            feedItem(
              "next",
              title = "Trigger Mortis",
              series = PersonalizedFeedSeriesResponse("s-bond", "James Bond", "01"),
            ),
          ),
        ),
      )

    val result = converter.applyContinueListening(response, mapOf("cur" to (1000L to 0.35)))

    assertEquals(listOf("cur"), result.books.map { it.id })
    assertEquals(listOf("Expeditionary Force", "James Bond"), result.series.map { it.seriesName })
    assertEquals(listOf(SeriesInProgressKind.CURRENT, SeriesInProgressKind.NEXT), result.series.map { it.kind })
    assertEquals("cur", result.series[0].book.id)
    assertEquals("s-bond", result.series[1].seriesId)
    assertEquals("01", result.series[1].sequence)
    assertNull(result.series[1].book.listenedPercentage)
  }

  @Test
  fun `a series with two in-progress books picks the most recently updated one`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("older", seriesName = "Expeditionary Force #03"),
            feedItem("newer", seriesName = "Expeditionary Force #04"),
          ),
        ),
      )

    val result = converter.applyContinueListening(response, mapOf("older" to (1000L to 0.1), "newer" to (3000L to 0.4)))

    assertEquals(1, result.series.size)
    assertEquals(
      "newer",
      result.series
        .single()
        .book.id,
    )
  }

  @Test
  fun `a series present in both shelves is shown once as current`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("cur", seriesName = "Expeditionary Force #04"))),
        feed(
          "LabelContinueSeries",
          listOf(feedItem("next", series = PersonalizedFeedSeriesResponse("s-ef", "Expeditionary Force", "05"))),
        ),
      )

    val result = converter.applyContinueListening(response, emptyMap())

    assertEquals(1, result.series.size)
    assertEquals(SeriesInProgressKind.CURRENT, result.series.single().kind)
    assertEquals(
      "cur",
      result.series
        .single()
        .book.id,
    )
  }

  @Test
  fun `standalone books are not in the series row`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("standalone", seriesName = ""))))

    val result = converter.applyContinueListening(response, emptyMap())

    assertEquals(1, result.books.size)
    assertTrue(result.series.isEmpty())
  }

  @Test
  fun `current series are sorted by last update descending before next series`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("a", seriesName = "Alpha #1"),
            feedItem("b", seriesName = "Beta #1"),
          ),
        ),
        feed("LabelContinueSeries", listOf(feedItem("n", series = PersonalizedFeedSeriesResponse("s-g", "Gamma", "1")))),
      )

    val result = converter.applyContinueListening(response, mapOf("a" to (1000L to 0.1), "b" to (3000L to 0.2)))

    assertEquals(listOf("Beta", "Alpha", "Gamma"), result.series.map { it.seriesName })
  }

  @Test
  fun `comma-containing series merge across volumes while editions stay separate`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("fred-1", seriesName = "Fred, the Vampire Accountant #01"),
            feedItem("fred-2", seriesName = "Fred, the Vampire Accountant #02"),
            feedItem("fred-ga", seriesName = "Fred, the Vampire Accountant (GraphicAudio) #01"),
          ),
        ),
      )

    val result =
      converter.applyContinueListening(
        response,
        mapOf(
          "fred-1" to (1000L to 0.2),
          "fred-2" to (2000L to 0.3),
          "fred-ga" to (1500L to 0.1),
        ),
      )

    assertEquals(
      listOf("Fred, the Vampire Accountant", "Fred, the Vampire Accountant (GraphicAudio)"),
      result.series.map { it.seriesName },
    )
    assertEquals("fred-2", result.series[0].book.id)
    assertEquals("02", result.series[0].sequence)
    assertEquals("fred-ga", result.series[1].book.id)
  }

  @Test
  fun `unknown shelves, missing media and null metadata are skipped cleanly`() {
    val response =
      listOf(
        feed("LabelRecentSeries", listOf(feedItem("ser-1", hasMedia = false))),
        feed("LabelNewestAuthors", listOf(feedItem("auth-1", hasMedia = false))),
        feed(
          continueLabel,
          listOf(
            feedItem("no-media", hasMedia = false),
            feedItem("no-meta", hasMedia = true, hasMetadata = false),
            feedItem("ok", seriesName = "Dune #01"),
          ),
        ),
        feed(
          "LabelContinueSeries",
          listOf(
            feedItem("next-no-media", hasMedia = false),
            feedItem("next-no-meta", hasMedia = true, hasMetadata = false),
            feedItem("next-fallback", seriesName = "Foundation #02"),
          ),
        ),
      )

    val books = converter.apply(response, emptyMap())
    val continueListening = converter.applyContinueListening(response, emptyMap())

    assertEquals(listOf("ok"), books.map { it.id })
    assertEquals(listOf("ok"), continueListening.books.map { it.id })
    assertEquals(listOf("Dune", "Foundation"), continueListening.series.map { it.seriesName })
    assertEquals(listOf("01", "02"), continueListening.series.map { it.sequence })
  }

  @Test
  fun `current series prefers dated progress over null lastUpdate`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("undated", seriesName = "Dune #01"),
            feedItem("dated", seriesName = "Dune #02"),
          ),
        ),
      )

    val result = converter.applyContinueListening(response, mapOf("dated" to (0L to 0.1)))

    assertEquals(
      "dated",
      result.series
        .single()
        .book.id,
    )
  }
}
