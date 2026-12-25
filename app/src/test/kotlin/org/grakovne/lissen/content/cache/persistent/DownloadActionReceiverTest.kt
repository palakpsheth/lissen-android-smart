package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import android.content.Intent
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DownloadActionReceiverTest {
  private val coordinator = mockk<DownloadCoordinator>(relaxed = true)
  private val notificationService = mockk<ContentCachingNotificationService>(relaxed = true)

  @Test
  fun `ContentCachingService requestStart catches SecurityException on Android 14-16 without crashing`() {
    ContentCachingService.dataSyncTimeoutExhausted = false
    val context = mockk<Context>(relaxed = true)
    val intent = mockk<Intent>(relaxed = true)
    every { context.startForegroundService(intent) } throws SecurityException("Starting FGS with type dataSync not allowed")

    val started = ContentCachingService.requestStart(context, intent)

    assertFalse(started)
  }

  @Test
  fun `ContentCachingService gates requestStart when dataSync timeout quota is exhausted in background until foregrounded`() {
    val context = mockk<Context>(relaxed = true)
    val intent = mockk<Intent>(relaxed = true)
    ContentCachingService.dataSyncTimeoutExhausted = true

    assertFalse(ContentCachingService.canRequestForegroundStart { false })
    assertFalse(ContentCachingService.requestStart(context, intent))
    verify(exactly = 0) { context.startForegroundService(any()) }

    ContentCachingService.onAppForegrounded()
    org.junit.jupiter.api.Assertions
      .assertTrue(ContentCachingService.canRequestForegroundStart { true })
  }

  @Test
  fun `pause broadcast pauses target and refreshes detached notification`() =
    runBlocking {
      val pausedItem =
        sampleItem("book-1") to CacheState(CacheStatus.Paused, progress = 0.5)
      every { coordinator.hasNotificationWork() } returns true
      every { coordinator.notificationItems() } returns listOf(pausedItem)

      DownloadActionReceiver.handleAction(
        action = ContentCachingService.ACTION_PAUSE_DOWNLOADS,
        itemId = "book-1",
        seriesId = null,
        coordinator = coordinator,
        notificationService = notificationService,
      )

      coVerify { coordinator.pause("book-1") }
      verify { notificationService.updateCachingNotification(listOf(pausedItem), force = true) }
    }

  @Test
  fun `delete broadcast cancels detached notification when no work remains`() =
    runBlocking {
      every { coordinator.hasNotificationWork() } returns false

      DownloadActionReceiver.handleAction(
        action = ContentCachingService.ACTION_DELETE_DOWNLOADS,
        itemId = null,
        seriesId = null,
        coordinator = coordinator,
        notificationService = notificationService,
      )

      coVerify { coordinator.stopAll() }
      verify { notificationService.cancel() }
    }

  @Test
  fun `resume broadcast refreshes detached notification when background FGS start is denied`() =
    runBlocking {
      val pausedItem =
        sampleItem("book-1") to CacheState(CacheStatus.Paused, progress = 0.42)
      every { coordinator.isTransferring() } returns false
      every { coordinator.hasNotificationWork() } returns true
      every { coordinator.notificationItems() } returns listOf(pausedItem)

      DownloadActionReceiver.handleAction(
        action = ContentCachingService.ACTION_RESUME_DOWNLOADS,
        itemId = null,
        seriesId = null,
        coordinator = coordinator,
        notificationService = notificationService,
      )

      coVerify { coordinator.resumeAll() }
      verify { notificationService.updateCachingNotification(listOf(pausedItem), force = true) }
    }

  private fun sampleItem(id: String) =
    DetailedItem(
      id = id,
      title = "Book $id",
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "lib-1",
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )
}
