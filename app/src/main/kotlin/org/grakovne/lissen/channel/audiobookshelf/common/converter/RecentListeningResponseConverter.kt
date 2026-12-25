package org.grakovne.lissen.channel.audiobookshelf.common.converter

import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedResponse
import org.grakovne.lissen.common.SeriesLabel
import org.grakovne.lissen.common.parseSeriesLabels
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RecentListeningResponseConverter
  @Inject
  constructor() {
    fun apply(
      response: List<PersonalizedFeedResponse>,
      progress: Map<String, Pair<Long, Double>>,
    ): List<RecentBook> =
      response
        .find { it.labelStringKey == LABEL_CONTINUE_LISTENING }
        ?.entities
        ?.distinctBy { it.id }
        ?.mapNotNull { mapEntity(it, progress) } ?: emptyList()

    fun applyContinueListening(
      response: List<PersonalizedFeedResponse>,
      progress: Map<String, Pair<Long, Double>>,
    ): ContinueListening {
      val books = apply(response, progress)

      val currentByKey = linkedMapOf<String, MutableList<Pair<SeriesLabel, RecentBook>>>()
      for (book in books) {
        val label = parseSeriesLabels(book.seriesName).firstOrNull() ?: continue
        val key = label.name.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) continue
        currentByKey.getOrPut(key) { mutableListOf() } += label to book
      }

      val currentSeries =
        currentByKey.values
          .map { entries ->
            val (label, chosen) =
              entries.maxWith(
                compareBy<Pair<SeriesLabel, RecentBook>> { it.second.listenedLastUpdate != null }
                  .thenBy { it.second.listenedLastUpdate ?: Long.MIN_VALUE },
              )
            SeriesInProgress(
              seriesId = null,
              seriesName = label.name,
              sequence = label.sequence,
              book = chosen,
              kind = SeriesInProgressKind.CURRENT,
            )
          }.sortedWith(
            compareByDescending<SeriesInProgress> { it.book.listenedLastUpdate != null }
              .thenByDescending { it.book.listenedLastUpdate ?: 0L },
          )

      val seenSeries = currentByKey.keys.toMutableSet()
      val nextSeries =
        response
          .find { it.labelStringKey == LABEL_CONTINUE_SERIES }
          ?.entities
          ?.distinctBy { it.id }
          ?.mapNotNull { entity ->
            val metadata = entity.media?.metadata ?: return@mapNotNull null
            val book = mapEntity(entity, progress) ?: return@mapNotNull null
            val metadataSeriesName =
              metadata.series
                ?.name
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val fallbackLabel = parseSeriesLabels(metadata.seriesName).firstOrNull()
            val seriesId = metadata.series?.id?.takeIf { it.isNotBlank() }
            val seriesName =
              metadataSeriesName
                ?: fallbackLabel?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val sequence =
              if (metadataSeriesName != null) {
                metadata.series.sequence
                  ?.trim()
                  ?.takeIf { it.isNotEmpty() }
              } else {
                fallbackLabel?.sequence?.trim()?.takeIf { it.isNotEmpty() }
              }
            val key = seriesName.lowercase(Locale.ROOT)
            if (!seenSeries.add(key)) return@mapNotNull null
            SeriesInProgress(
              seriesId = seriesId,
              seriesName = seriesName,
              sequence = sequence,
              book = book,
              kind = SeriesInProgressKind.NEXT,
            )
          } ?: emptyList()

      return ContinueListening(
        books = books,
        series = currentSeries + nextSeries,
      )
    }

    private fun mapEntity(
      item: PersonalizedFeedItemResponse,
      progress: Map<String, Pair<Long, Double>>,
    ): RecentBook? {
      val metadata = item.media?.metadata ?: return null
      return RecentBook(
        id = item.id,
        title = metadata.title,
        subtitle = metadata.subtitle,
        author = metadata.authorName ?: metadata.author,
        listenedPercentage = progress[item.id]?.second?.let { it * 100 }?.toInt(),
        listenedLastUpdate = progress[item.id]?.first,
        seriesName = metadata.seriesName?.takeIf { it.isNotBlank() },
      )
    }

    companion object {
      private const val LABEL_CONTINUE_LISTENING = "LabelContinueListening"
      private const val LABEL_CONTINUE_SERIES = "LabelContinueSeries"
    }
  }
