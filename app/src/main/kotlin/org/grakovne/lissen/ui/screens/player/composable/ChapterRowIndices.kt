package org.grakovne.lissen.ui.screens.player.composable

import org.grakovne.lissen.domain.PlayingChapter

/**
 * Indices into the full chapter list for the rows a search shows. The search filters rows,
 * never the list they point into: keys, selection, labels and taps must all use the same
 * full-list index, or a filtered queue highlights and plays the wrong chapter.
 */
fun chapterRowIndices(
  chapters: List<PlayingChapter>,
  searchToken: String,
): List<Int> =
  chapters.indices.filter { index ->
    searchToken.isEmpty() || chapters[index].title.contains(searchToken, ignoreCase = true)
  }
