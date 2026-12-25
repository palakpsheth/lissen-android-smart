package org.grakovne.lissen.channel.audiobookshelf.common.model.user

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedResponse(
  val id: String,
  val labelStringKey: String,
  val entities: List<PersonalizedFeedItemResponse> = emptyList(),
)

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedItemResponse(
  val id: String,
  val libraryId: String? = null,
  val media: PersonalizedFeedItemMediaResponse? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedItemMediaResponse(
  val id: String? = null,
  val metadata: PersonalizedFeedItemMetadataResponse? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedItemMetadataResponse(
  val title: String = "",
  val subtitle: String? = null,
  val authorName: String? = null,
  val author: String? = null,
  val seriesName: String? = null,
  val series: PersonalizedFeedSeriesResponse? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedSeriesResponse(
  val id: String? = null,
  val name: String? = null,
  val sequence: String? = null,
)
