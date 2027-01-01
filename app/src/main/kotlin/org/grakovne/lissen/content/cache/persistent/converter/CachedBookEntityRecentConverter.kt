package org.grakovne.lissen.content.cache.persistent.converter

import org.grakovne.lissen.content.cache.persistent.entity.BookEntity
import org.grakovne.lissen.domain.RecentBook
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CachedBookEntityRecentConverter
  @Inject
  constructor() {
    fun apply(
      entity: BookEntity,
      currentTime: Pair<Long, Double>?,
    ): RecentBook =
      RecentBook(
        id = entity.id,
        title = entity.title,
        subtitle = entity.subtitle,
        author = entity.author,
        listenedLastUpdate = currentTime?.first ?: 0,
        listenedPercentage =
          currentTime
            ?.second
            ?.takeIf { it.isFinite() && entity.duration > 0 }
            ?.let { ((it / entity.duration) * 100.0).coerceIn(0.0, 100.0).toInt() },
      )
  }
