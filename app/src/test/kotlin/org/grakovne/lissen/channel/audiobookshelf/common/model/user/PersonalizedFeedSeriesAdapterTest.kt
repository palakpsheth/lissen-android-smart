package org.grakovne.lissen.channel.audiobookshelf.common.model.user

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PersonalizedFeedSeriesAdapterTest {
  private val moshi = Moshi.Builder().add(PersonalizedFeedSeriesAdapter()).build()
  private val adapter = moshi.adapter(PersonalizedFeedResponse::class.java)
  private val listAdapter =
    moshi.adapter<List<PersonalizedFeedResponse>>(
      Types.newParameterizedType(List::class.java, PersonalizedFeedResponse::class.java),
    )

  private fun parse(seriesJson: String): PersonalizedFeedResponse =
    adapter.fromJson(
      """{"id":"shelf","labelStringKey":"LabelContinueSeries","entities":[{"id":"b1","libraryId":"lib","media":{"id":"m1","metadata":{"title":"Trigger Mortis","subtitle":null,"authorName":"Author","author":null,"series":$seriesJson}}}]}""",
    )!!

  @Test
  fun `reads the series object`() {
    assertEquals(
      PersonalizedFeedSeriesResponse("s1", "James Bond", "01"),
      parse("""{"id":"s1","name":"James Bond","sequence":"01"}""")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
  }

  @Test
  fun `reads the first entry of a series array`() {
    assertEquals(
      PersonalizedFeedSeriesResponse("s1", "James Bond", "01"),
      parse("""[{"id":"s1","name":"James Bond","sequence":"01"},{"id":"s2","name":"Other","sequence":"2"}]""")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
  }

  @Test
  fun `reads a string series and tolerates null`() {
    assertEquals(
      PersonalizedFeedSeriesResponse(name = "James Bond"),
      parse(""""James Bond"""")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
    assertNull(
      parse("null")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
  }

  @Test
  fun `handles empty array, unknown fields, null fields and round-trip serialization`() {
    assertNull(
      parse("[]")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
    assertNull(
      parse("123")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
    assertEquals(
      PersonalizedFeedSeriesResponse(id = "s1", name = "Dune", sequence = null),
      parse("""{"id":"s1","name":"Dune","sequence":null,"extra":{"nested":true}}""")
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )

    val seriesAdapter = moshi.adapter(PersonalizedFeedSeriesResponse::class.java)
    val value = PersonalizedFeedSeriesResponse("s1", "James Bond", "01")
    val roundTripped = seriesAdapter.fromJson(seriesAdapter.toJson(value))
    assertEquals(value, roundTripped)
    assertEquals("null", seriesAdapter.toJson(null))
  }

  @Test
  fun `tolerates LabelRecentSeries and LabelNewestAuthors media-less entities`() {
    val json =
      """
      [
        {
          "id": "recent-series",
          "labelStringKey": "LabelRecentSeries",
          "entities": [
            {"id": "ser-1", "name": "Expeditionary Force", "books": [{"id": "b1"}]}
          ]
        },
        {
          "id": "newest-authors",
          "labelStringKey": "LabelNewestAuthors",
          "entities": [
            {"id": "auth-1", "name": "Craig Alanson", "libraryId": "lib-1", "numBooks": 18}
          ]
        },
        {
          "id": "continue-series",
          "labelStringKey": "LabelContinueSeries",
          "entities": [
            {
              "id": "b2",
              "libraryId": "lib-1",
              "media": {
                "id": "m2",
                "metadata": {
                  "title": "Trigger Mortis",
                  "authorName": "Anthony Horowitz",
                  "seriesName": "",
                  "series": {"id": "s-bond", "name": "James Bond", "sequence": "01"}
                }
              }
            }
          ]
        }
      ]
      """.trimIndent()

    val shelves = listAdapter.fromJson(json)!!

    assertEquals(3, shelves.size)
    assertNull(shelves[0].entities.single().media)
    assertNull(shelves[1].entities.single().media)
    assertEquals(
      PersonalizedFeedSeriesResponse("s-bond", "James Bond", "01"),
      shelves[2]
        .entities
        .single()
        .media
        ?.metadata
        ?.series,
    )
  }
}
