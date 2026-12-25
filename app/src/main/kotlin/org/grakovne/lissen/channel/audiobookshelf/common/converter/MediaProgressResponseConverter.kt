package org.grakovne.lissen.channel.audiobookshelf.common.converter

import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.domain.BookProgress
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MediaProgressResponseConverter
  @Inject
  constructor() {
    fun apply(response: MediaProgressResponse): BookProgress =
      BookProgress(
        libraryItemId = response.libraryItemId.orEmpty(),
        currentTime = response.currentTime,
        progress = response.progress,
        isFinished = response.isFinished,
        lastUpdate = response.lastUpdate,
        progressId = response.id,
      )
  }
