package org.grakovne.lissen.content.cache.persistent

import com.squareup.moshi.Types
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.common.parseSeriesLabels
import org.grakovne.lissen.content.cache.persistent.entity.BookSeriesDto
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.CatalogSeries
import org.grakovne.lissen.domain.DetailedItem
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogBookEntityConverter
  @Inject
  constructor() {
    fun fromLibraryItem(
      item: LibraryItem,
      seriesId: String?,
      now: Long,
      knownSeriesNames: Set<String> = emptySet(),
    ): CatalogBookEntity? {
      val metadata = item.media.metadata
      val title = metadata.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
      val structuredSeriesDtos =
        metadata.series
          ?.mapNotNull { entry ->
            val name = entry.name.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            BookSeriesDto(
              title = name,
              sequence = entry.sequence?.trim()?.takeIf { it.isNotEmpty() },
              id = entry.id.trim().takeIf { it.isNotEmpty() },
            )
          }?.takeIf { it.isNotEmpty() }
      val rawSeriesNames = metadata.seriesName?.trim()?.takeIf { it.isNotEmpty() }
      val seriesNames =
        rawSeriesNames
          ?: structuredSeriesDtos?.joinToString(", ") { dto ->
            buildString {
              append(dto.title)
              dto.sequence?.let { append(" #$it") }
            }
          }
      val seriesDtos =
        structuredSeriesDtos
          ?: parseSeriesLabels(seriesNames, knownSeriesNames)
            .map { BookSeriesDto(title = it.name, sequence = it.sequence, id = null) }
      val resolvedSeriesId = seriesId ?: structuredSeriesDtos?.firstOrNull { !it.id.isNullOrBlank() }?.id

      return CatalogBookEntity(
        id = item.id,
        title = title,
        subtitle = metadata.subtitle,
        author = metadata.authorName,
        narrator = metadata.narratorName,
        publisher = metadata.publisher,
        year = metadata.publishedYear,
        description = metadata.description,
        duration = item.media.duration ?: 0.0,
        libraryId = item.libraryId,
        seriesJson = encodeSeriesDtos(seriesDtos),
        seriesNames = seriesNames,
        seriesId = resolvedSeriesId,
        genresJson = encodeStringList(metadata.genres.orEmpty()),
        addedAt = item.addedAt ?: 0L,
        updatedAt = item.updatedAt ?: item.mtimeMs ?: item.ctimeMs ?: 0L,
        syncedAt = now,
      )
    }

    fun fromDetailedItem(
      item: DetailedItem,
      seriesId: String?,
      now: Long,
    ): CatalogBookEntity {
      val resolvedSeriesId = seriesId ?: item.series.firstOrNull { !it.id.isNullOrBlank() }?.id
      val seriesDtos =
        item.series.map {
          BookSeriesDto(
            title = it.name,
            sequence = it.serialNumber,
            id = it.id,
          )
        }
      val seriesNames =
        item.series
          .takeIf { it.isNotEmpty() }
          ?.joinToString(", ") { series ->
            buildString {
              append(series.name)
              series.serialNumber
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { append(" #$it") }
            }
          }
      val duration =
        item.chapters
          .sumOf { it.duration }
          .takeIf { it > 0.0 }
          ?: item.files.sumOf { it.duration }

      return CatalogBookEntity(
        id = item.id,
        title = item.title,
        subtitle = item.subtitle,
        author = item.author,
        narrator = item.narrator,
        publisher = item.publisher,
        year = item.year,
        description = item.abstract,
        duration = duration,
        libraryId = item.libraryId,
        seriesJson = encodeSeriesDtos(seriesDtos),
        seriesNames = seriesNames,
        seriesId = resolvedSeriesId,
        genresJson = encodeStringList(item.genres),
        addedAt = item.createdAt,
        updatedAt = item.updatedAt,
        syncedAt = now,
      )
    }

    fun bookSeriesLinksFromDetailedItem(item: DetailedItem): List<CatalogBookSeriesEntity> =
      item.series
        .mapNotNull { series ->
          val seriesId = series.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
          CatalogBookSeriesEntity(
            bookId = item.id,
            seriesId = seriesId,
            sequence = series.serialNumber?.trim()?.takeIf { it.isNotEmpty() },
          )
        }.distinctBy { it.seriesId }

    fun fromCollapsedSeries(
      item: LibraryItem,
      now: Long,
    ): CatalogSeriesEntity? {
      val collapsed = item.collapsedSeries ?: return null
      val metadata = item.media.metadata
      val coverIds = collapsed.libraryItemIds.orEmpty()

      return CatalogSeriesEntity(
        id = collapsed.id,
        libraryId = item.libraryId,
        name = collapsed.name,
        author = metadata.authorName,
        bookCount = collapsed.numBooks ?: coverIds.size,
        coverItemIds = encodeStringList(coverIds),
        description = metadata.description,
        addedAt = item.addedAt ?: 0L,
        updatedAt = item.updatedAt ?: item.ctimeMs ?: now,
      )
    }

    fun toBook(entity: CatalogBookEntity): Book =
      Book(
        id = entity.id,
        subtitle = entity.subtitle,
        series = entity.seriesNames,
        title = entity.title,
        author = entity.author,
        publishedYear = entity.year,
        createdAt = entity.addedAt.takeIf { it > 0L },
        updatedAt = entity.updatedAt.takeIf { it > 0L },
      )

    fun toSeries(entity: CatalogSeriesEntity): CatalogSeries =
      CatalogSeries(
        id = entity.id,
        name = entity.name,
        author = entity.author,
        bookCount = entity.bookCount,
        coverItemIds = decodeStringList(entity.coverItemIds),
        description = entity.description,
      )

    fun encodeStringList(values: List<String>): String = stringListAdapter.toJson(values)

    fun decodeStringList(json: String?): List<String> =
      json
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { stringListAdapter.fromJson(it) }.getOrNull() }
        .orEmpty()

    fun encodeSeriesDtos(values: List<BookSeriesDto>): String = seriesListAdapter.toJson(values)

    fun decodeSeriesDtos(json: String?): List<BookSeriesDto> =
      json
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { seriesListAdapter.fromJson(it) }.getOrNull() }
        .orEmpty()

    private companion object {
      val stringListType = Types.newParameterizedType(List::class.java, String::class.java)
      val stringListAdapter = moshi.adapter<List<String>>(stringListType)
      val seriesListType = Types.newParameterizedType(List::class.java, BookSeriesDto::class.java)
      val seriesListAdapter = moshi.adapter<List<BookSeriesDto>>(seriesListType)
    }
  }
