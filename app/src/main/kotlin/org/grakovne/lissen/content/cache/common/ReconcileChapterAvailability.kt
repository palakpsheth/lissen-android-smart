package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.PlayingChapter

/**
 * A chapter is available when every file it plays from is available. A chapter that maps to no
 * file (a zero-duration mark on a boundary, or a mark at the very end) keeps its flag: there is
 * nothing that proves it unplayable.
 */
fun List<PlayingChapter>.withFileAvailability(
  files: List<BookFile>,
  minOverlap: Double = 0.0,
  isFileAvailable: (String) -> Boolean,
): List<PlayingChapter> =
  when (files.isEmpty()) {
    true -> {
      this
    }

    false -> {
      map { chapter ->
        val related = findRelatedFiles(chapter, files, minOverlap)
        when (related.isEmpty()) {
          true -> chapter
          false -> chapter.copy(available = related.all { isFileAvailable(it.id) })
        }
      }
    }
  }
