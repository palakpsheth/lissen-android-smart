package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadNotificationContentTest {
  private val formatter = DownloadNotificationFormatter()

  private fun item(
    id: String = "b1",
    title: String = "Black Ops",
  ) = DetailedItem(
    id = id,
    title = title,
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

  @Test
  fun `active download exposes percent speed eta and pause action`() {
    val content =
      formatter.format(
        listOf(
          item() to
            CacheState(
              CacheStatus.Caching,
              progress = 0.42,
              bytesDone = 420,
              bytesTotal = 1_000,
              bytesPerSecond = 3_200_000,
              etaSeconds = 725,
            ),
        ),
      )

    assertEquals("Black Ops", content.title)
    assertEquals(42, content.percent)
    assertFalse(content.indeterminate)
    assertEquals("3.2 MB/s", content.speedText)
    assertEquals("12 min 05 s", content.etaText)
    assertEquals(DownloadNotificationAction.PAUSE, content.action)
    assertFalse(content.paused)
    assertFalse(content.error)
    assertEquals(1, content.activeIndex)
    assertEquals(1, content.totalCount)
    assertNull(content.errorMessage)
  }

  @Test
  fun `paused download offers resume`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Paused, progress = 0.42)))
    assertTrue(content.paused)
    assertFalse(content.indeterminate)
    assertEquals(DownloadNotificationAction.RESUME, content.action)
    assertEquals(42, content.percent)
  }

  @Test
  fun `paused download with unknown progress leaves percent null`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Paused)))
    assertTrue(content.paused)
    assertFalse(content.indeterminate)
    assertNull(content.percent)
  }

  @Test
  fun `failed download offers retry and preserves error message`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Error, message = "HTTP 500")))
    assertTrue(content.error)
    assertFalse(content.indeterminate)
    assertEquals(DownloadNotificationAction.RETRY, content.action)
    assertEquals("HTTP 500", content.errorMessage)
  }

  @Test
  fun `active queue aggregates bytes and reports the count`() {
    val content =
      formatter.format(
        listOf(
          item("b1") to CacheState(CacheStatus.Caching, progress = 0.5, bytesDone = 100, bytesTotal = 200, bytesPerSecond = 500),
          item("b2", "Dune") to CacheState(CacheStatus.Caching, progress = 0.5, bytesDone = 100, bytesTotal = 200, bytesPerSecond = 500),
        ),
      )

    assertEquals(50, content.percent)
    assertEquals(2, content.titleCount)
    assertEquals(1, content.activeIndex)
    assertEquals(2, content.totalCount)
    assertEquals("1 KB/s", content.speedText)
  }

  @Test
  fun `completed items advance activeIndex within totalCount`() {
    val content =
      formatter.format(
        listOf(
          item("b1", "Book 1") to CacheState(CacheStatus.Completed, progress = 1.0),
          item("b2", "Book 2") to
            CacheState(
              CacheStatus.Caching,
              progress = 0.25,
              bytesDone = 25,
              bytesTotal = 100,
              bytesPerSecond = 1_000,
            ),
          item("b3", "Book 3") to CacheState(CacheStatus.Caching, progress = 0.0, bytesDone = 0, bytesTotal = 100),
        ),
      )

    assertEquals("Book 2", content.title)
    assertEquals(2, content.titleCount)
    assertEquals(2, content.activeIndex)
    assertEquals(3, content.totalCount)
  }

  @Test
  fun `unknown totals is indeterminate`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Caching, bytesDone = 0, bytesTotal = 0)))
    assertTrue(content.indeterminate)
    assertNull(content.percent)
  }

  @Test
  fun `speed and eta formatting`() {
    assertEquals("500 B/s", formatter.formatSpeed(500))
    assertEquals("512 KB/s", formatter.formatSpeed(512_000))
    assertEquals("3.2 MB/s", formatter.formatSpeed(3_200_000))
    assertEquals("1.5 GB/s", formatter.formatSpeed(1_500_000_000))
    assertEquals("< 1 min", formatter.formatEta(30))
    assertEquals("12 min 05 s", formatter.formatEta(725))
    assertEquals("1 h 05 min", formatter.formatEta(3_900))
  }

  @Test
  fun `29_51 GB 77-book aggregate percent and 5_75 GB single-book ETA avoid 32-bit overflow`() {
    // Real-data provenance: user ABS library largest series = 77 books totaling 29.51 GB (31,686,123,520 bytes);
    // largest single audiobook = 5.75 GB (6,174,015,488 bytes), both exceeding 32-bit Int.MAX_VALUE (2,147,483,647).
    val totalSeriesBytes = 31_686_123_520L
    val perBookBytes = totalSeriesBytes / 77L
    val remainderBytes = totalSeriesBytes - (perBookBytes * 76L)
    val items =
      (1..77).map { idx ->
        val bookTotal = if (idx == 77) remainderBytes else perBookBytes
        val bookDone =
          when {
            idx <= 38 -> bookTotal
            idx == 39 -> bookTotal / 2L
            else -> 0L
          }
        item("book-$idx", "Series Book $idx") to
          CacheState(
            status = CacheStatus.Paused,
            progress = bookDone.toDouble() / bookTotal.toDouble(),
            bytesDone = bookDone,
            bytesTotal = bookTotal,
          )
      }

    val seriesContent = formatter.format(items)
    assertEquals(77, seriesContent.totalCount)
    assertEquals(50, seriesContent.percent)
    assertTrue(seriesContent.paused)
    assertEquals(DownloadNotificationAction.RESUME, seriesContent.action)

    val giantBookBytes = 6_174_015_488L
    val speedBytesPerSec = 1_500_000L // 1.5 MB/s mobile LTE
    val etaSec = giantBookBytes / speedBytesPerSec // 4,116 s = 1 h 08 min
    val singleBookContent =
      formatter.format(
        listOf(
          item("giant", "5.75 GB Omnibus") to
            CacheState(
              status = CacheStatus.Caching,
              progress = 0.0,
              bytesDone = 0L,
              bytesTotal = giantBookBytes,
              bytesPerSecond = speedBytesPerSec,
              etaSeconds = etaSec,
            ),
        ),
      )

    assertEquals(0, singleBookContent.percent)
    assertEquals("1.5 MB/s", singleBookContent.speedText)
    assertEquals("1 h 08 min", singleBookContent.etaText)
  }
}
