package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.grakovne.lissen.playback.service.calculateChapterIndex

fun calculateRequestedChapters(
  book: DetailedItem,
  option: DownloadOption,
  currentTotalPosition: Double,
): List<PlayingChapter> {
  val chapterIndex = calculateChapterIndex(book, currentTotalPosition)

  return when (option) {
    AllItemsDownloadOption -> {
      book.chapters
    }

    CurrentItemDownloadOption -> {
      listOfNotNull(book.chapters.getOrNull(chapterIndex))
    }

    is NumberItemDownloadOption -> {
      if (book.chapters.isEmpty()) {
        emptyList()
      } else {
        val start = chapterIndex.coerceIn(0, book.chapters.size)
        val count = option.itemsNumber.coerceAtLeast(0)
        val end = (start.toLong() + count.toLong()).coerceAtMost(book.chapters.size.toLong()).toInt()
        book.chapters.subList(start, end)
      }
    }

    RemainingItemsDownloadOption -> {
      book.chapters.subList(
        chapterIndex.coerceIn(0, book.chapters.size),
        book.chapters.size,
      )
    }
  }
}
