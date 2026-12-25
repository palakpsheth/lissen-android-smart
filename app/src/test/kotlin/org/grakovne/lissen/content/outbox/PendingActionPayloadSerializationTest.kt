package org.grakovne.lissen.content.outbox

import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PendingActionPayloadSerializationTest {
  @Test
  fun `progress payload round-trips through common moshi`() {
    val adapter = moshi.adapter(ProgressUpdatePayload::class.java)
    val completed = ProgressUpdatePayload("b1", isFinished = true)
    val reset = ProgressUpdatePayload("b1", currentTime = 0.0, progress = 0.0, deleteProgressId = "prog-1")

    assertEquals(completed, adapter.fromJson(adapter.toJson(completed)))
    assertEquals(reset, adapter.fromJson(adapter.toJson(reset)))
  }

  @Test
  fun `bookmark payload round-trips through common moshi`() {
    val adapter = moshi.adapter(BookmarkPayload::class.java)
    val payload = BookmarkPayload("b1", "Mark", 42.0, 1000L)

    assertEquals(payload, adapter.fromJson(adapter.toJson(payload)))
  }

  @Test
  fun `offline session round-trips through common moshi`() {
    val adapter = moshi.adapter(OfflineSession::class.java)
    val session =
      OfflineSession(
        id = "s1",
        libraryItemId = "b1",
        episodeId = null,
        libraryType = LibraryType.LIBRARY,
        displayTitle = "Title",
        displayAuthor = "Author",
        duration = 300.0,
        startTime = 10.0,
        currentTime = 55.0,
        timeListening = 45.0,
        startedAt = 1000L,
        updatedAt = 2000L,
      )

    assertEquals(session, adapter.fromJson(adapter.toJson(session)))
  }
}
