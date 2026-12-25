package org.grakovne.lissen.channel.audiobookshelf.common.model

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class MediaProgressResponse(
  val libraryItemId: String? = null,
  val episodeId: String? = null,
  val currentTime: Double = 0.0,
  val isFinished: Boolean = false,
  val lastUpdate: Long = 0L,
  val progress: Double = 0.0,
  val id: String? = null,
)
