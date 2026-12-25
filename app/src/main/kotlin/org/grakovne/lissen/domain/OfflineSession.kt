package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

/** Recorded while the server was unreachable and uploaded in a batch once it is back. Rows belong to the account that was logged in at the time. */
@Keep
@JsonClass(generateAdapter = true)
data class OfflineSession(
  val id: String,
  val libraryItemId: String,
  val episodeId: String?,
  val libraryType: LibraryType,
  val displayTitle: String,
  val displayAuthor: String?,
  val duration: Double,
  val startTime: Double,
  val currentTime: Double,
  val timeListening: Double,
  val startedAt: Long,
  val updatedAt: Long,
)

@Keep
data class OfflineSessionSyncResult(
  val id: String,
  val success: Boolean,
  val error: String?,
)
