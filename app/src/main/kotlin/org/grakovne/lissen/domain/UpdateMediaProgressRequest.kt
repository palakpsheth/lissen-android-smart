package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
@JsonClass(generateAdapter = true)
data class UpdateMediaProgressRequest(
  val libraryItemId: String? = null,
  val isFinished: Boolean? = null,
  val currentTime: Double? = null,
  val progress: Double? = null,
  val finishedAt: Long? = null,
  val duration: Double? = null,
)
