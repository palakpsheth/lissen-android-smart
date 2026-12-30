package org.grakovne.lissen.domain

/**
 * Merges a sync snapshot into session [sessionId]. The first snapshot with listening (or when
 * [allowZeroListening] is enabled, e.g. mandatory chapter-end reports) creates the row; later
 * ones advance it. Podcast episodes are reported per episode, like the online sync does.
 */
fun accumulateOfflineSession(
  existing: OfflineSession?,
  sessionId: String,
  item: DetailedItem,
  libraryType: LibraryType,
  chapterIndex: Int,
  progress: PlaybackProgress,
  timeListened: Double,
  now: Long,
  allowZeroListening: Boolean = false,
): OfflineSession? {
  val episode =
    item.chapters
      .getOrNull(chapterIndex)
      ?.takeIf { libraryType == LibraryType.PODCAST }

  val currentTime =
    when (episode) {
      null -> progress.currentTotalTime
      else -> progress.currentChapterTime
    }

  val safeTimeListened = timeListened.coerceAtLeast(0.0)

  return when {
    existing != null -> {
      existing.copy(
        currentTime = currentTime,
        timeListening = existing.timeListening + safeTimeListened,
        updatedAt = now,
      )
    }

    timeListened <= 0.0 && !allowZeroListening -> {
      null
    }

    else -> {
      OfflineSession(
        id = sessionId,
        libraryItemId = item.id,
        episodeId = episode?.id,
        libraryType = libraryType,
        displayTitle = episode?.title ?: item.title,
        displayAuthor = item.author,
        duration = episode?.duration ?: item.chapters.sumOf { it.duration },
        startTime = currentTime,
        currentTime = currentTime,
        timeListening = safeTimeListened,
        startedAt = now,
        updatedAt = now,
      )
    }
  }
}
