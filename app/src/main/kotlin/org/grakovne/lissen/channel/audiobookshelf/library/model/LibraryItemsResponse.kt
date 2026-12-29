package org.grakovne.lissen.channel.audiobookshelf.library.model

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class LibraryItemsResponse(
  val results: List<LibraryItem>,
  val page: Int,
  val total: Int,
)

@Keep
@JsonClass(generateAdapter = true)
data class LibraryItem(
  val id: String,
  val media: Media,
  val collapsedSeries: CollapsedSeries? = null,
  val libraryId: String? = null,
  val addedAt: Long? = null,
  val updatedAt: Long? = null,
  val ctimeMs: Long? = null,
  val mtimeMs: Long? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class CollapsedSeries(
  val id: String,
  val name: String,
  val numBooks: Int?,
  val libraryItemIds: List<String>? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class Media(
  val numChapters: Int?,
  val metadata: LibraryMetadata,
  val duration: Double? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class LibraryMetadata(
  val title: String?,
  val subtitle: String?,
  val seriesName: String?,
  val authorName: String?,
  val narratorName: String? = null,
  val genres: List<String>? = null,
  val publishedYear: String? = null,
  val publisher: String? = null,
  val description: String? = null,
  val series: List<LibrarySeriesResponse>? = null,
)
