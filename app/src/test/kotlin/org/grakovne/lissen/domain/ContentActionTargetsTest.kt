package org.grakovne.lissen.domain

import org.grakovne.lissen.content.cache.persistent.CacheState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ContentActionTargetsTest {
  @Test
  fun `BookActionTarget defaults optional metadata to null`() {
    val target = BookActionTarget("b1", "Dune", libraryId = "lib-1")

    assertEquals("b1", target.bookId)
    assertEquals("Dune", target.title)
    assertNull(target.author)
    assertEquals("lib-1", target.libraryId)
    assertNull(target.libraryType)
    assertNull(target.seriesId)
    assertNull(target.seriesName)
    assertNull(target.seriesSequence)
  }

  @Test
  fun `SeriesActionTarget defaults optional fields cleanly`() {
    val target = SeriesActionTarget("s1", "Dune Chronicles")

    assertEquals("s1", target.seriesId)
    assertEquals("Dune Chronicles", target.seriesName)
    assertNull(target.libraryId)
    assertNull(target.libraryType)
    assertEquals(emptyList<String>(), target.bookIds)
  }

  @Test
  fun `BookActionState defaults to not started and idle`() {
    val state = BookActionState()

    assertEquals(BookProgressState.NotStarted, state.progressState)
    assertEquals(CacheState(CacheStatus.Idle), state.downloadState)
    assertFalse(state.isDownloaded)
    assertNull(state.queueState)
    assertFalse(state.pendingSync)
  }
}
