package org.grakovne.lissen.domain

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass

@Keep
enum class PendingActionType {
  PROGRESS_UPDATE,
  BOOKMARK_CREATE,
  BOOKMARK_DELETE,
  OFFLINE_SESSION,
}

@Keep
enum class PendingActionState {
  PENDING,
  BLOCKED,
}

@Keep
data class PendingAction(
  val id: String,
  val type: PendingActionType,
  val payload: String,
  val createdAt: Long,
  val updatedAt: Long,
  val attempts: Int,
  val lastError: String?,
  val state: PendingActionState,
)

@Keep
@JsonClass(generateAdapter = true)
data class ProgressUpdatePayload(
  val libraryItemId: String,
  val isFinished: Boolean? = null,
  val currentTime: Double? = null,
  val progress: Double? = null,
  val deleteProgressId: String? = null,
  val duration: Double? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class BookmarkPayload(
  val libraryItemId: String,
  val title: String,
  val totalPosition: Double,
  val createdAt: Long,
)
