package org.grakovne.lissen.content.cache.persistent.entity

import androidx.annotation.Keep
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Keep
@Entity(
  tableName = "pending_actions",
  indices = [
    Index(value = ["type"], name = "index_pending_actions_type"),
    Index(value = ["state"], name = "index_pending_actions_state"),
  ],
)
data class PendingActionEntity(
  @PrimaryKey val id: String,
  val type: String,
  val payload: String,
  val createdAt: Long,
  val updatedAt: Long,
  val attempts: Int,
  val lastError: String?,
  val state: String,
)
