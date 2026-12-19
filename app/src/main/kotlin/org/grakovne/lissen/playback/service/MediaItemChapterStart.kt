package org.grakovne.lissen.playback.service

import androidx.media3.common.MediaItem

private const val ABSENT_CHAPTER_START_MS = -1L

/**
 * The chapter start this media item was built from, or null when the extra is absent.
 * `Bundle.getLong(key)` returns 0 for a missing key, which would read as chapter start 0,
 * so the lookup uses an impossible sentinel instead.
 */
fun MediaItem.chapterStartMs(): Long? =
  mediaMetadata
    .extras
    ?.getLong(PlaybackService.CHAPTER_START_MS, ABSENT_CHAPTER_START_MS)
    ?.takeIf { it >= 0 }
