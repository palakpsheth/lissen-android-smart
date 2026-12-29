package org.grakovne.lissen.content.cache.persistent.api

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.parsePublishedYear
import org.grakovne.lissen.common.parseSeriesLabels
import org.grakovne.lissen.common.seriesSequence
import org.grakovne.lissen.common.seriesSequenceValue
import org.grakovne.lissen.content.cache.persistent.CatalogBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.dao.CachedBookDao
import org.grakovne.lissen.content.cache.persistent.dao.CachedFinishedMarkDao
import org.grakovne.lissen.content.cache.persistent.dao.CatalogDao
import org.grakovne.lissen.content.cache.persistent.entity.BookSeriesDto
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogBookSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogProgressRow
import org.grakovne.lissen.content.cache.persistent.entity.CatalogSeriesEntity
import org.grakovne.lissen.content.cache.persistent.entity.CatalogStateEntity
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.CatalogSeries
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.domain.page
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

private const val CATALOG_SQLITE_VARIABLES_LIMIT = 999
private const val CATALOG_BULK_UPSERT_CHUNK_SIZE = 500
private const val GROUPING_CACHE_MAX_ENTRIES = 8

@Singleton
class CatalogRepository
  private constructor(
    private val dao: CatalogDao,
    private val converter: CatalogBookEntityConverter,
    private val cachedBookDao: CachedBookDao,
    private val database: LocalCacheStorage?,
    private val cachedFinishedMarkDao: CachedFinishedMarkDao?,
    private val outboxGate: OutboxGate,
  ) {
    @Inject
    constructor(
      dao: CatalogDao,
      converter: CatalogBookEntityConverter,
      cachedBookDao: CachedBookDao,
      outboxGate: OutboxGate,
      cachedFinishedMarkDao: CachedFinishedMarkDao,
      database: LocalCacheStorage,
    ) : this(
      dao,
      converter,
      cachedBookDao,
      database,
      cachedFinishedMarkDao,
      outboxGate,
    )

    constructor(
      dao: CatalogDao,
      converter: CatalogBookEntityConverter,
      cachedBookDao: CachedBookDao,
    ) : this(
      dao,
      converter,
      cachedBookDao,
      null,
      null,
      OutboxGate(),
    )

    constructor(
      dao: CatalogDao,
      converter: CatalogBookEntityConverter,
      cachedBookDao: CachedBookDao,
      cachedFinishedMarkDao: CachedFinishedMarkDao,
      database: LocalCacheStorage? = null,
      outboxGate: OutboxGate = OutboxGate(),
    ) : this(
      dao,
      converter,
      cachedBookDao,
      database,
      cachedFinishedMarkDao,
      outboxGate,
    )

    private val groupingCacheLock = Any()
    private val groupingCache =
      LinkedHashMap<GroupingCacheKey, List<LibraryEntry>>(GROUPING_CACHE_MAX_ENTRIES + 1, 0.75f, true)
    private val catalogCacheEpoch = AtomicLong(0L)
    private val progressCacheEpoch = AtomicLong(0L)

    fun invalidateGroupingCache(libraryId: String? = null) {
      catalogCacheEpoch.incrementAndGet()
      synchronized(groupingCacheLock) {
        if (libraryId.isNullOrBlank()) {
          groupingCache.clear()
        } else {
          groupingCache.keys.removeAll { it.libraryId == libraryId }
        }
      }
    }

    private fun invalidateHideCompletedGroupingCache(libraryId: String?) {
      progressCacheEpoch.incrementAndGet()
      synchronized(groupingCacheLock) {
        if (libraryId.isNullOrBlank()) {
          groupingCache.keys.removeAll { it.hideCompleted }
        } else {
          groupingCache.keys.removeAll { it.libraryId == libraryId && it.hideCompleted }
        }
      }
    }

    suspend fun replaceCatalog(
      libraryId: String,
      items: List<LibraryItem>,
      collapsedSeriesItems: List<LibraryItem>,
      now: Long,
    ) {
      val seriesEntities =
        collapsedSeriesItems
          .mapNotNull { item ->
            converter
              .fromCollapsedSeries(item, now)
              ?.let { entity -> if (entity.libraryId == null) entity.copy(libraryId = libraryId) else entity }
          }.distinctBy { it.id }

      val seriesNameById = seriesEntities.associate { it.id to it.name }
      val knownSeriesNames = seriesEntities.mapTo(linkedSetOf()) { it.name }
      val seriesIdsByBookId = linkedMapOf<String, LinkedHashSet<String>>()

      for (collapsedItem in collapsedSeriesItems) {
        val collapsed = collapsedItem.collapsedSeries ?: continue
        collapsed.libraryItemIds
          .orEmpty()
          .forEach { bookId ->
            seriesIdsByBookId.getOrPut(bookId) { linkedSetOf() }.add(collapsed.id)
          }
      }

      for (item in items) {
        item.media.metadata.series.orEmpty().forEach { entry ->
          val structuredId = entry.id.trim()
          if (structuredId.isNotEmpty() && structuredId in seriesNameById) {
            seriesIdsByBookId.getOrPut(item.id) { linkedSetOf() }.add(structuredId)
          }
        }
      }

      val bookEntities =
        items
          .mapNotNull { item ->
            converter
              .fromLibraryItem(
                item = item,
                seriesId = seriesIdsByBookId[item.id]?.firstOrNull(),
                now = now,
                knownSeriesNames = knownSeriesNames,
              )?.let { entity -> if (entity.libraryId == null) entity.copy(libraryId = libraryId) else entity }
          }.distinctBy { it.id }

      val validBookIds = bookEntities.map { it.id }.toSet()
      val itemsById = items.associateBy { it.id }

      val bookSeriesRows = mutableListOf<CatalogBookSeriesEntity>()
      for ((bookId, seriesIds) in seriesIdsByBookId) {
        if (bookId !in validBookIds) continue
        val sourceItem = itemsById[bookId]
        val rawSeriesName = sourceItem?.media?.metadata?.seriesName
        val structuredSeries = sourceItem?.media?.metadata?.series
        for (seriesId in seriesIds) {
          val seriesName = seriesNameById[seriesId]
          val structuredSequence =
            structuredSeries
              ?.firstOrNull { entry ->
                entry.id.trim() == seriesId ||
                  (seriesName != null && entry.name.trim().equals(seriesName.trim(), ignoreCase = true))
              }?.sequence
              ?.trim()
              ?.takeIf { it.isNotEmpty() }
          bookSeriesRows +=
            CatalogBookSeriesEntity(
              bookId = bookId,
              seriesId = seriesId,
              sequence = structuredSequence ?: resolveSequenceForSeries(rawSeriesName, seriesName, knownSeriesNames),
            )
        }
      }

      dao.replaceLibrary(
        libraryId = libraryId,
        books = bookEntities,
        bookSeries = bookSeriesRows,
        series = seriesEntities,
        now = now,
      )
      invalidateGroupingCache(libraryId)
    }

    suspend fun upsertBooks(
      books: List<Book>,
      libraryId: String,
      now: Long,
      seriesId: String? = null,
    ) {
      if (books.isEmpty()) return

      val uniqueBooks = books.distinctBy { it.id }
      val existingById =
        uniqueBooks
          .map { it.id }
          .chunked(CATALOG_SQLITE_VARIABLES_LIMIT)
          .flatMap { chunk -> dao.fetchBooksByIds(chunk) }
          .associateBy { it.id }

      val needsKnownSeriesNames =
        !seriesId.isNullOrBlank() ||
          uniqueBooks.any { book ->
            val incomingSeries = book.series?.trim()?.takeIf { it.isNotEmpty() }
            val existing = existingById[book.id]
            incomingSeries != null && (incomingSeries != existing?.seriesNames || existing.seriesJson.isNullOrBlank())
          }
      val knownSeriesNames =
        if (needsKnownSeriesNames) {
          dao.fetchSeriesOfLibrary(libraryId).mapTo(linkedSetOf()) { it.name }
        } else {
          emptySet()
        }

      val mergedEntities =
        uniqueBooks.map { book ->
          val existing = existingById[book.id]
          val incomingSeries = book.series?.trim()?.takeIf { it.isNotEmpty() }
          val resolvedSeriesNames = incomingSeries ?: existing?.seriesNames
          val resolvedSeriesJson =
            when {
              incomingSeries == null -> {
                existing?.seriesJson
              }

              incomingSeries == existing?.seriesNames && !existing.seriesJson.isNullOrBlank() -> {
                existing.seriesJson
              }

              else -> {
                converter.encodeSeriesDtos(
                  parseSeriesLabels(incomingSeries, knownSeriesNames).map {
                    BookSeriesDto(title = it.name, sequence = it.sequence, id = null)
                  },
                )
              }
            }

          CatalogBookEntity(
            id = book.id,
            title = book.title,
            subtitle = book.subtitle ?: existing?.subtitle,
            author = book.author ?: existing?.author,
            narrator = existing?.narrator,
            publisher = existing?.publisher,
            year = book.publishedYear?.takeIf { it.isNotBlank() } ?: existing?.year,
            description = existing?.description,
            duration = existing?.duration ?: 0.0,
            libraryId = existing?.libraryId ?: libraryId,
            seriesJson = resolvedSeriesJson,
            seriesNames = resolvedSeriesNames,
            seriesId = seriesId ?: existing?.seriesId,
            genresJson = existing?.genresJson ?: "[]",
            addedAt = book.createdAt?.takeIf { it > 0L } ?: existing?.addedAt ?: 0L,
            updatedAt = book.updatedAt?.takeIf { it > 0L } ?: existing?.updatedAt ?: 0L,
            syncedAt = now,
          )
        }

      mergedEntities.chunked(CATALOG_BULK_UPSERT_CHUNK_SIZE).forEach { chunk ->
        dao.upsertBooks(chunk)
      }

      if (!seriesId.isNullOrBlank()) {
        val seriesName = dao.fetchSeriesById(seriesId)?.name
        val effectiveKnownSeries =
          if (!seriesName.isNullOrBlank()) knownSeriesNames + seriesName else knownSeriesNames
        val links =
          uniqueBooks.map { book ->
            CatalogBookSeriesEntity(
              bookId = book.id,
              seriesId = seriesId,
              sequence = resolveSequenceForSeries(book.series, seriesName, effectiveKnownSeries),
            )
          }
        links.chunked(CATALOG_BULK_UPSERT_CHUNK_SIZE).forEach { chunk ->
          dao.upsertBookSeries(chunk)
        }
      }
      invalidateGroupingCache(libraryId)
    }

    suspend fun upsertLibraryEntries(
      entries: List<LibraryEntry>,
      libraryId: String,
      now: Long,
    ) {
      if (entries.isEmpty()) return

      val books = entries.filterIsInstance<LibraryEntry.BookEntry>().map { it.book }
      if (books.isNotEmpty()) {
        upsertBooks(books, libraryId, now)
      }

      val seriesEntries = entries.filterIsInstance<LibraryEntry.SeriesEntry>().distinctBy { it.id }
      if (seriesEntries.isNotEmpty()) {
        val existingSeriesById = dao.fetchSeriesOfLibrary(libraryId).associateBy { it.id }
        val mergedSeries =
          seriesEntries.map { entry ->
            val existing = existingSeriesById[entry.id]
            val coverIdsJson =
              entry.coverItemIds
                .takeIf { it.isNotEmpty() }
                ?.let(converter::encodeStringList)
                ?: existing?.coverItemIds
                ?: "[]"
            CatalogSeriesEntity(
              id = entry.id,
              libraryId = existing?.libraryId ?: libraryId,
              name = entry.title,
              author = entry.author ?: existing?.author,
              bookCount = entry.bookCount,
              coverItemIds = coverIdsJson,
              description = existing?.description,
              addedAt = existing?.addedAt ?: 0L,
              updatedAt = existing?.updatedAt ?: now,
            )
          }
        mergedSeries.chunked(CATALOG_BULK_UPSERT_CHUNK_SIZE).forEach { chunk ->
          dao.upsertSeries(chunk)
        }
      }
      invalidateGroupingCache(libraryId)
    }

    suspend fun upsertDetailedItem(
      item: DetailedItem,
      now: Long,
    ) {
      val existing = dao.fetchBookById(item.id)
      val converted =
        converter.fromDetailedItem(
          item = item,
          seriesId = item.series.firstOrNull { !it.id.isNullOrBlank() }?.id ?: existing?.seriesId,
          now = now,
        )

      val merged =
        converted.copy(
          subtitle = converted.subtitle ?: existing?.subtitle,
          author = converted.author ?: existing?.author,
          narrator = converted.narrator ?: existing?.narrator,
          publisher = converted.publisher ?: existing?.publisher,
          year = converted.year ?: existing?.year,
          description = converted.description ?: existing?.description,
          duration = if (converted.duration > 0.0) converted.duration else existing?.duration ?: 0.0,
          libraryId = converted.libraryId ?: existing?.libraryId,
          seriesJson = if (item.series.isNotEmpty()) converted.seriesJson else existing?.seriesJson ?: converted.seriesJson,
          seriesNames = converted.seriesNames ?: existing?.seriesNames,
          seriesId = converted.seriesId ?: existing?.seriesId,
          genresJson = if (item.genres.isNotEmpty()) converted.genresJson else existing?.genresJson ?: converted.genresJson,
          addedAt = if (converted.addedAt > 0L) converted.addedAt else existing?.addedAt ?: 0L,
          updatedAt = if (converted.updatedAt > 0L) converted.updatedAt else existing?.updatedAt ?: 0L,
        )

      dao.upsertBook(merged)

      val links = converter.bookSeriesLinksFromDetailedItem(item)
      if (links.isNotEmpty()) {
        dao.upsertBookSeries(links)
      }
      invalidateGroupingCache(merged.libraryId)
    }

    suspend fun upsertContinueListening(
      continueListening: ContinueListening,
      libraryId: String,
      now: Long,
    ) {
      val recentBooks =
        (continueListening.books + continueListening.series.map { it.book })
          .distinctBy { it.id }
          .map { recent ->
            Book(
              id = recent.id,
              subtitle = recent.subtitle,
              series = recent.seriesName,
              title = recent.title,
              author = recent.author,
            )
          }

      if (recentBooks.isNotEmpty()) {
        upsertBooks(recentBooks, libraryId, now)
      }

      val links =
        continueListening.series.mapNotNull { entry ->
          val seriesId = entry.seriesId?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
          CatalogBookSeriesEntity(
            bookId = entry.book.id,
            seriesId = seriesId,
            sequence = entry.sequence?.trim()?.takeIf { it.isNotEmpty() },
          )
        }
      if (links.isNotEmpty()) {
        dao.upsertBookSeries(links)
        invalidateGroupingCache(libraryId)
      }
    }

    suspend fun fetchSeriesBooks(seriesId: String): List<Book> {
      val entities =
        dao
          .fetchBooksBySeries(seriesId)
          .ifEmpty {
            dao.fetchBooksRaw(
              SimpleSQLiteQuery(
                "SELECT * FROM catalog_books WHERE seriesId = ?",
                arrayOf<Any>(seriesId),
              ),
            )
          }

      if (entities.isEmpty()) return emptyList()

      val linksByBookId = dao.fetchBookSeriesLinks(seriesId).associateBy { it.bookId }
      val seriesEntity = dao.fetchSeriesById(seriesId)
      val seriesName = seriesEntity?.name
      val knownSeriesNames =
        seriesEntity
          ?.libraryId
          ?.let { libId -> dao.fetchSeriesOfLibrary(libId).mapTo(linkedSetOf()) { it.name } }
          .orEmpty()
          .let { names -> if (!seriesName.isNullOrBlank()) names + seriesName else names }

      return entities
        .distinctBy { it.id }
        .map { entity ->
          val book = converter.toBook(entity)
          val rawSeq =
            linksByBookId[entity.id]?.sequence?.trim()?.takeIf { it.isNotEmpty() }
              ?: converter
                .decodeSeriesDtos(entity.seriesJson)
                .firstOrNull { dto ->
                  dto.id == seriesId ||
                    (seriesName != null && dto.title.trim().equals(seriesName.trim(), ignoreCase = true))
                }?.sequence
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
              ?: resolveSequenceForSeries(entity.seriesNames, seriesName, knownSeriesNames)
          val seqValue = seriesSequenceValue(rawSeq)
          val isRange = seqValue != null && rawSeq?.contains('-') == true
          Triple(book, seqValue, isRange)
        }.sortedWith(
          compareBy<Triple<Book, Double?, Boolean>, Double?>(nullsLast()) { it.second }
            .thenBy { it.third }
            .thenBy { it.first.title.lowercase(Locale.ROOT) }
            .thenBy { it.first.id },
        ).map { it.first }
    }

    suspend fun fetchSeries(seriesId: String): CatalogSeries? =
      dao
        .fetchSeriesById(seriesId)
        ?.let(converter::toSeries)

    suspend fun fetchDurations(bookIds: List<String>): Map<String, Double> {
      if (bookIds.isEmpty()) return emptyMap()
      return bookIds
        .distinct()
        .chunked(CATALOG_SQLITE_VARIABLES_LIMIT)
        .flatMap { chunk -> dao.fetchBooksByIds(chunk) }
        .associate { it.id to it.duration }
    }

    suspend fun fetchLibraryPage(
      libraryId: String,
      grouping: LibraryGrouping,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> =
      when (grouping) {
        LibraryGrouping.NONE -> fetchBooksPage(libraryId, ordering, hideCompleted, page, pageSize)
        LibraryGrouping.SERIES -> fetchSeriesPage(libraryId, ordering, hideCompleted, page, pageSize)
        LibraryGrouping.AUTHOR -> fetchAuthorsPage(libraryId, ordering, hideCompleted, page, pageSize)
        LibraryGrouping.GENRE -> fetchGenresPage(libraryId, ordering, hideCompleted, page, pageSize)
        LibraryGrouping.NARRATOR -> fetchNarratorsPage(libraryId, ordering, hideCompleted, page, pageSize)
        LibraryGrouping.PLAYLIST -> PagedItems(items = emptyList(), currentPage = page, totalItems = 0)
      }

    private suspend fun cachedGroupingPage(
      libraryId: String,
      grouping: LibraryGrouping,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
      compute: suspend () -> List<LibraryEntry>,
    ): PagedItems<LibraryEntry> {
      val lastSyncedAt = dao.fetchLastSyncedAt(libraryId)
      val key =
        GroupingCacheKey(
          libraryId = libraryId,
          lastSyncedAt = lastSyncedAt,
          grouping = grouping,
          ordering = ordering,
          hideCompleted = hideCompleted,
        )
      val cached = synchronized(groupingCacheLock) { groupingCache[key] }
      if (cached != null) {
        return cached.page(pageSize = pageSize, pageNumber = page)
      }

      val catEpoch = catalogCacheEpoch.get()
      val progEpoch = progressCacheEpoch.get()
      val computed = compute()
      synchronized(groupingCacheLock) {
        if (catalogCacheEpoch.get() == catEpoch && (!hideCompleted || progressCacheEpoch.get() == progEpoch)) {
          if (groupingCache.keys.any { it.libraryId != libraryId }) {
            groupingCache.clear()
          } else if (groupingCache.size >= GROUPING_CACHE_MAX_ENTRIES && key !in groupingCache) {
            val oldestKey = groupingCache.keys.firstOrNull()
            if (oldestKey != null) {
              groupingCache.remove(oldestKey)
            }
          }
          groupingCache[key] = computed
        }
      }
      return computed.page(pageSize = pageSize, pageNumber = page)
    }

    private suspend fun fetchBooksPage(
      libraryId: String,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> {
      val hideFilter =
        if (hideCompleted) {
          " AND NOT EXISTS (SELECT 1 FROM media_progress mp WHERE mp.bookId = catalog_books.id AND mp.isFinished = 1)"
        } else {
          ""
        }

      val countSql = "SELECT COUNT(*) FROM catalog_books WHERE libraryId = ?$hideFilter"
      val total = dao.countRaw(SimpleSQLiteQuery(countSql, arrayOf<Any>(libraryId)))
      if (total == 0) {
        return PagedItems(items = emptyList(), currentPage = page, totalItems = 0)
      }

      val field =
        when (ordering.option) {
          LibraryOrderingOption.TITLE,
          LibraryOrderingOption.SERIES,
          -> "title"

          LibraryOrderingOption.AUTHOR -> "author"

          LibraryOrderingOption.PUBLISHED_YEAR -> "year"

          LibraryOrderingOption.CREATED_AT -> "createdAt"

          LibraryOrderingOption.UPDATED_AT -> "updatedAt"
        }
      val dir =
        when (ordering.direction) {
          LibraryOrderingDirection.ASCENDING -> "ASC"
          LibraryOrderingDirection.DESCENDING -> "DESC"
        }
      val orderBy = buildOrderByClause(columnPrefix = "", field = field, direction = dir, createdAtColumn = "addedAt")

      val pageSql =
        """
        SELECT * FROM catalog_books
        WHERE libraryId = ?$hideFilter
        ORDER BY $orderBy, id ASC
        LIMIT ? OFFSET ?
        """.trimIndent()

      val items =
        dao
          .fetchBooksRaw(SimpleSQLiteQuery(pageSql, arrayOf<Any>(libraryId, pageSize, page * pageSize)))
          .map { LibraryEntry.BookEntry(converter.toBook(it)) }

      return PagedItems(items = items, currentPage = page, totalItems = total)
    }

    private suspend fun fetchSeriesPage(
      libraryId: String,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> =
      cachedGroupingPage(
        libraryId = libraryId,
        grouping = LibraryGrouping.SERIES,
        ordering = ordering,
        hideCompleted = hideCompleted,
        page = page,
        pageSize = pageSize,
      ) {
        val allSeries = dao.fetchSeriesOfLibrary(libraryId)
        val allStandalone = dao.fetchStandaloneBooksOfLibrary(libraryId)
        val finishedIds =
          if (hideCompleted) {
            dao.fetchFinishedBookIdsForLibrary(libraryId).toSet()
          } else {
            emptySet()
          }

        val needsLinksAndDirectBooks =
          allSeries.isNotEmpty() &&
            (finishedIds.isNotEmpty() || ordering.option == LibraryOrderingOption.PUBLISHED_YEAR)
        val linksBySeriesId =
          if (needsLinksAndDirectBooks) {
            dao.fetchBookSeriesLinksOfLibrary(libraryId).groupBy { it.seriesId }
          } else {
            emptyMap()
          }
        val directBooks =
          if (needsLinksAndDirectBooks) {
            dao.fetchSeriesBooksOfLibrary(libraryId)
          } else {
            emptyList()
          }
        val directBooksBySeriesId = directBooks.groupBy { it.seriesId }

        val visibleSeries =
          if (finishedIds.isEmpty()) {
            allSeries
          } else {
            allSeries.filterNot { series ->
              val knownMemberIds =
                buildSet {
                  linksBySeriesId[series.id].orEmpty().forEach { add(it.bookId) }
                  directBooksBySeriesId[series.id].orEmpty().forEach { add(it.id) }
                }
              val effectiveMemberIds =
                knownMemberIds.ifEmpty {
                  val coverIds = converter.decodeStringList(series.coverItemIds)
                  if (series.bookCount > 0 && coverIds.size >= series.bookCount) coverIds.toSet() else emptySet()
                }
              effectiveMemberIds.isNotEmpty() && effectiveMemberIds.all { it in finishedIds }
            }
          }

        val visibleStandalone =
          if (finishedIds.isEmpty()) {
            allStandalone
          } else {
            allStandalone.filterNot { it.id in finishedIds }
          }

        val seriesYearById =
          if (ordering.option == LibraryOrderingOption.PUBLISHED_YEAR && visibleSeries.isNotEmpty()) {
            computeSeriesPublishedYears(
              seriesEntities = visibleSeries,
              knownSeriesNames = allSeries.mapTo(linkedSetOf()) { it.name },
              linksBySeriesId = linksBySeriesId,
              directBooks = directBooks,
              fallbackBySeriesId = directBooksBySeriesId,
            )
          } else {
            emptyMap()
          }

        val unifiedEntries =
          ArrayList<UnifiedSeriesEntry>(visibleSeries.size + visibleStandalone.size).apply {
            visibleSeries.forEach { entity ->
              add(
                UnifiedSeriesEntry(
                  id = entity.id,
                  title = entity.name,
                  author = entity.author,
                  year = seriesYearById[entity.id],
                  addedAt = entity.addedAt,
                  updatedAt = entity.updatedAt,
                  entry =
                    LibraryEntry.SeriesEntry(
                      id = entity.id,
                      title = entity.name,
                      author = entity.author,
                      bookCount = entity.bookCount,
                      coverItemIds = converter.decodeStringList(entity.coverItemIds),
                    ),
                ),
              )
            }
            visibleStandalone.forEach { entity ->
              add(
                UnifiedSeriesEntry(
                  id = entity.id,
                  title = entity.title,
                  author = entity.author,
                  year = parsePublishedYear(entity.year),
                  addedAt = entity.addedAt,
                  updatedAt = entity.updatedAt,
                  entry = LibraryEntry.BookEntry(converter.toBook(entity)),
                ),
              )
            }
          }

        val comparator =
          catalogItemComparator<UnifiedSeriesEntry>(
            ordering = ordering,
            idOf = { it.id },
            titleOf = { it.title },
            authorOf = { it.author },
            yearOf = { it.year },
            addedAtOf = { it.addedAt },
            updatedAtOf = { it.updatedAt },
          )

        unifiedEntries.sortedWith(comparator).map { it.entry }
      }

    private suspend fun computeSeriesPublishedYears(
      seriesEntities: List<CatalogSeriesEntity>,
      knownSeriesNames: Set<String>,
      linksBySeriesId: Map<String, List<CatalogBookSeriesEntity>>,
      directBooks: List<CatalogBookEntity>,
      fallbackBySeriesId: Map<String?, List<CatalogBookEntity>>,
    ): Map<String, Int?> {
      val booksById = directBooks.associateByTo(linkedMapOf()) { it.id }

      val missingLinkedIds =
        linksBySeriesId.values
          .asSequence()
          .flatten()
          .map { it.bookId }
          .filter { it !in booksById }
          .distinct()
          .toList()
      missingLinkedIds.chunked(CATALOG_SQLITE_VARIABLES_LIMIT).forEach { chunk ->
        dao.fetchBooksByIds(chunk).forEach { book -> booksById[book.id] = book }
      }

      val result = HashMap<String, Int?>(seriesEntities.size)

      for (series in seriesEntities) {
        val members = linkedMapOf<String, Triple<CatalogBookEntity, Double?, Boolean>>()
        linksBySeriesId[series.id].orEmpty().forEach { link ->
          val book = booksById[link.bookId] ?: return@forEach
          val rawSeq =
            link.sequence?.trim()?.takeIf { it.isNotEmpty() }
              ?: resolveSequenceForSeries(book.seriesNames, series.name, knownSeriesNames)
          val seqVal = seriesSequenceValue(rawSeq)
          members[book.id] = Triple(book, seqVal, seqVal != null && rawSeq?.contains('-') == true)
        }
        fallbackBySeriesId[series.id].orEmpty().forEach { book ->
          if (book.id in members) return@forEach
          val rawSeq = resolveSequenceForSeries(book.seriesNames, series.name, knownSeriesNames)
          val seqVal = seriesSequenceValue(rawSeq)
          members[book.id] = Triple(book, seqVal, seqVal != null && rawSeq?.contains('-') == true)
        }

        val firstSequencedYear =
          members.values
            .filter { it.second != null }
            .minWithOrNull(
              compareBy<Triple<CatalogBookEntity, Double?, Boolean>, Double?>(nullsLast()) { it.second }
                .thenBy { it.third }
                .thenBy { it.first.title.lowercase(Locale.ROOT) }
                .thenBy { it.first.id },
            )?.let { parsePublishedYear(it.first.year) }

        result[series.id] =
          firstSequencedYear
            ?: members.values.mapNotNull { parsePublishedYear(it.first.year) }.minOrNull()
      }

      return result
    }

    private suspend fun fetchProjectedGroupingRows(
      libraryId: String,
      hideCompleted: Boolean = false,
    ): List<CatalogBookEntity> {
      val hideFilter =
        if (hideCompleted) {
          " AND NOT EXISTS (SELECT 1 FROM media_progress mp WHERE mp.bookId = catalog_books.id AND mp.isFinished = 1)"
        } else {
          ""
        }
      val sql =
        """
        SELECT id,
               '' AS title,
               NULL AS subtitle,
               author,
               narrator,
               NULL AS publisher,
               NULL AS year,
               NULL AS description,
               0.0 AS duration,
               libraryId,
               NULL AS seriesJson,
               NULL AS seriesNames,
               NULL AS seriesId,
               genresJson,
               0 AS addedAt,
               0 AS updatedAt,
               0 AS syncedAt
        FROM catalog_books
        WHERE libraryId = ?$hideFilter
        """.trimIndent()

      return dao.fetchBooksRaw(SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId)))
    }

    private suspend fun fetchAuthorsPage(
      libraryId: String,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> =
      cachedGroupingPage(
        libraryId = libraryId,
        grouping = LibraryGrouping.AUTHOR,
        ordering = ordering,
        hideCompleted = hideCompleted,
        page = page,
        pageSize = pageSize,
      ) {
        val canonicalByLower = linkedMapOf<String, String>()
        val counts = linkedMapOf<String, Int>()
        for (row in fetchProjectedGroupingRows(libraryId, hideCompleted)) {
          val seenInBook = hashSetOf<String>()
          row.author
            ?.split(",")
            ?.forEach { raw ->
              val segment = raw.trim().takeIf { it.isNotEmpty() } ?: return@forEach
              val lower = segment.lowercase(Locale.ROOT)
              if (seenInBook.add(lower)) {
                val canonical = canonicalByLower.getOrPut(lower) { segment }
                counts[canonical] = (counts[canonical] ?: 0) + 1
              }
            }
        }

        sortByName(counts.entries.toList())
          .map { (name, count) -> LibraryEntry.AuthorEntry(id = name, name = name, bookCount = count) }
      }

    suspend fun fetchAuthorBooks(
      libraryId: String,
      authorName: String,
    ): List<Book> {
      val target = authorName.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
      val escaped = escapeLikeQuery(target)
      return dao
        .fetchBooksByAuthorLike(libraryId = libraryId, pattern = "%$escaped%")
        .filter { entity ->
          entity.author
            ?.split(",")
            ?.any { segment -> segment.trim().equals(target, ignoreCase = true) } == true
        }.map(converter::toBook)
    }

    suspend fun fetchGenreBooks(
      libraryId: String,
      genre: String,
    ): List<Book> {
      val target = genre.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
      val jsonToken = converter.encodeStringList(listOf(target)).removePrefix("[\"").removeSuffix("\"]")
      val escaped = escapeLikeQuery(jsonToken)
      return dao
        .fetchBooksByGenreLike(libraryId = libraryId, pattern = "%$escaped%")
        .filter { entity ->
          converter
            .decodeStringList(entity.genresJson)
            .any { candidate -> candidate.trim().equals(target, ignoreCase = true) }
        }.map(converter::toBook)
    }

    suspend fun fetchNarratorBooks(
      libraryId: String,
      narrator: String,
    ): List<Book> {
      val target = narrator.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
      val escaped = escapeLikeQuery(target)
      return dao
        .fetchBooksByNarratorLike(libraryId = libraryId, pattern = "%$escaped%")
        .filter { entity ->
          entity.narrator
            ?.split(",")
            ?.any { segment -> segment.trim().equals(target, ignoreCase = true) } == true
        }.map(converter::toBook)
    }

    private suspend fun fetchGenresPage(
      libraryId: String,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> =
      cachedGroupingPage(
        libraryId = libraryId,
        grouping = LibraryGrouping.GENRE,
        ordering = ordering,
        hideCompleted = hideCompleted,
        page = page,
        pageSize = pageSize,
      ) {
        val canonicalByLower = linkedMapOf<String, String>()
        val counts = linkedMapOf<String, Int>()
        for (row in fetchProjectedGroupingRows(libraryId, hideCompleted)) {
          val seenInBook = hashSetOf<String>()
          converter
            .decodeStringList(row.genresJson)
            .forEach { raw ->
              val genre = raw.trim().takeIf { it.isNotEmpty() } ?: return@forEach
              val lower = genre.lowercase(Locale.ROOT)
              if (seenInBook.add(lower)) {
                val canonical = canonicalByLower.getOrPut(lower) { genre }
                counts[canonical] = (counts[canonical] ?: 0) + 1
              }
            }
        }

        sortByName(counts.entries.toList())
          .map { (name, count) -> LibraryEntry.GenreEntry(id = name, name = name, bookCount = count) }
      }

    private suspend fun fetchNarratorsPage(
      libraryId: String,
      ordering: LibraryOrderingConfiguration,
      hideCompleted: Boolean,
      page: Int,
      pageSize: Int,
    ): PagedItems<LibraryEntry> =
      cachedGroupingPage(
        libraryId = libraryId,
        grouping = LibraryGrouping.NARRATOR,
        ordering = ordering,
        hideCompleted = hideCompleted,
        page = page,
        pageSize = pageSize,
      ) {
        val canonicalByLower = linkedMapOf<String, String>()
        val counts = linkedMapOf<String, Int>()
        for (row in fetchProjectedGroupingRows(libraryId, hideCompleted)) {
          val seenInBook = hashSetOf<String>()
          row.narrator
            ?.split(",")
            ?.forEach { raw ->
              val segment = raw.trim().takeIf { it.isNotEmpty() } ?: return@forEach
              val lower = segment.lowercase(Locale.ROOT)
              if (seenInBook.add(lower)) {
                val canonical = canonicalByLower.getOrPut(lower) { segment }
                counts[canonical] = (counts[canonical] ?: 0) + 1
              }
            }
        }

        sortByName(counts.entries.toList())
          .map { (name, count) -> LibraryEntry.NarratorEntry(id = name, name = name, bookCount = count) }
      }

    private fun <T> catalogItemComparator(
      ordering: LibraryOrderingConfiguration,
      idOf: (T) -> String,
      titleOf: (T) -> String,
      authorOf: (T) -> String?,
      yearOf: (T) -> Int?,
      addedAtOf: (T) -> Long,
      updatedAtOf: (T) -> Long,
    ): Comparator<T> {
      val asc = ordering.direction == LibraryOrderingDirection.ASCENDING
      val yearNullsLast: Comparator<Int?> = if (asc) nullsLast() else nullsLast(reverseOrder())
      val longNullsLast: Comparator<Long?> = if (asc) nullsLast() else nullsLast(reverseOrder())
      return when (ordering.option) {
        LibraryOrderingOption.TITLE,
        LibraryOrderingOption.SERIES,
        -> {
          if (asc) {
            compareBy<T> { titleOf(it).lowercase(Locale.ROOT) }.thenBy(idOf)
          } else {
            compareByDescending<T> { titleOf(it).lowercase(Locale.ROOT) }.thenBy(idOf)
          }
        }

        LibraryOrderingOption.AUTHOR -> {
          if (asc) {
            compareBy<T> { authorOf(it).orEmpty().lowercase(Locale.ROOT) }
              .thenBy { titleOf(it).lowercase(Locale.ROOT) }
              .thenBy(idOf)
          } else {
            compareByDescending<T> { authorOf(it).orEmpty().lowercase(Locale.ROOT) }
              .thenByDescending { titleOf(it).lowercase(Locale.ROOT) }
              .thenBy(idOf)
          }
        }

        LibraryOrderingOption.PUBLISHED_YEAR -> {
          compareBy<T, Int?>(yearNullsLast, yearOf)
            .thenBy { titleOf(it).lowercase(Locale.ROOT) }
            .thenBy(idOf)
        }

        LibraryOrderingOption.CREATED_AT -> {
          compareBy<T, Long?>(longNullsLast) { addedAtOf(it).takeIf { ts -> ts > 0L } }
            .thenBy { titleOf(it).lowercase(Locale.ROOT) }
            .thenBy(idOf)
        }

        LibraryOrderingOption.UPDATED_AT -> {
          compareBy<T, Long?>(longNullsLast) { updatedAtOf(it).takeIf { ts -> ts > 0L } }
            .thenBy { titleOf(it).lowercase(Locale.ROOT) }
            .thenBy(idOf)
        }
      }
    }

    private fun sortByName(entries: List<Map.Entry<String, Int>>): List<Map.Entry<String, Int>> =
      entries.sortedWith(compareBy<Map.Entry<String, Int>> { it.key.lowercase(Locale.ROOT) }.thenBy { it.key })

    suspend fun searchBooks(
      libraryId: String,
      query: String,
      limit: Int,
    ): List<Book> {
      val trimmed = query.trim()
      if (trimmed.isEmpty() || limit <= 0) return emptyList()
      val escaped = escapeLikeQuery(trimmed)
      return dao
        .searchBooks(libraryId = libraryId, pattern = "%$escaped%", limit = limit)
        .map(converter::toBook)
    }

    suspend fun fetchRecentBooks(
      libraryId: String,
      limit: Int = 10,
    ): List<RecentBook> {
      if (limit <= 0) return emptyList()

      return dao
        .fetchRecentProgressForLibrary(libraryId = libraryId, limit = limit)
        .map { row ->
          val percentage =
            if (row.duration.isFinite() && row.duration > 0.0 && row.currentTime.isFinite()) {
              ((row.currentTime / row.duration) * 100.0).coerceIn(0.0, 100.0).roundToInt()
            } else {
              0
            }
          RecentBook(
            id = row.bookId,
            title = row.title,
            subtitle = row.subtitle,
            author = row.author,
            listenedPercentage = percentage,
            listenedLastUpdate = row.lastUpdate,
            seriesName = row.seriesNames?.trim()?.takeIf { it.isNotEmpty() },
          )
        }
    }

    suspend fun fetchFinishedBookIds(libraryId: String): Set<String> = dao.fetchFinishedBookIdsForLibrary(libraryId).toSet()

    suspend fun fetchSeriesInProgress(
      libraryId: String,
      limit: Int = 10,
    ): List<SeriesInProgress> {
      if (limit <= 0) return emptyList()

      val seriesEntities = dao.fetchSeriesOfLibrary(libraryId)
      if (seriesEntities.isEmpty()) return emptyList()
      val knownSeriesNames = seriesEntities.mapTo(linkedSetOf()) { it.name }

      val progressByBookId = dao.fetchProgressForLibrary(libraryId).associateBy { it.bookId }
      val linksBySeriesId = dao.fetchBookSeriesLinksOfLibrary(libraryId).groupBy { it.seriesId }
      val fallbackBooksBySeriesId = dao.fetchSeriesBooksOfLibrary(libraryId).groupBy { it.seriesId }

      val candidates = mutableListOf<Pair<SeriesInProgress, Long>>()

      for (series in seriesEntities) {
        val membersByBookId = linkedMapOf<String, Pair<CatalogProgressRow, String?>>()

        linksBySeriesId[series.id].orEmpty().forEach { link ->
          val row = progressByBookId[link.bookId] ?: return@forEach
          val sequence =
            link.sequence?.trim()?.takeIf { it.isNotEmpty() }
              ?: resolveSequenceForSeries(row.seriesNames, series.name, knownSeriesNames)
          membersByBookId[link.bookId] = row to sequence
        }

        fallbackBooksBySeriesId[series.id].orEmpty().forEach { book ->
          if (book.id in membersByBookId) return@forEach
          val row = progressByBookId[book.id] ?: return@forEach
          val sequence = resolveSequenceForSeries(row.seriesNames, series.name, knownSeriesNames)
          membersByBookId[book.id] = row to sequence
        }

        val members = membersByBookId.values.toList()
        if (members.isEmpty()) continue

        val maxLastUpdate = members.maxOfOrNull { it.first.lastUpdate } ?: 0L
        val inProgress = members.filter { (row, _) -> !row.isFinished && row.currentTime > 0.0 }

        if (inProgress.isNotEmpty()) {
          val (row, sequence) =
            inProgress.maxWith(
              compareBy<Pair<CatalogProgressRow, String?>> { it.first.lastUpdate }
                .thenByDescending { seriesSequenceValue(it.second) ?: Double.MAX_VALUE }
                .thenByDescending { it.first.title.lowercase(Locale.ROOT) }
                .thenByDescending { it.first.bookId },
            )
          val percentage =
            if (row.duration.isFinite() && row.duration > 0.0 && row.currentTime.isFinite()) {
              ((row.currentTime / row.duration) * 100.0).coerceIn(0.0, 100.0).roundToInt()
            } else {
              0
            }
          val recentBook =
            RecentBook(
              id = row.bookId,
              title = row.title,
              subtitle = row.subtitle,
              author = row.author,
              listenedPercentage = percentage,
              listenedLastUpdate = row.lastUpdate,
              seriesName = formatSeriesLabel(series.name, sequence),
            )
          candidates +=
            SeriesInProgress(
              seriesId = series.id,
              seriesName = series.name,
              sequence = sequence,
              book = recentBook,
              kind = SeriesInProgressKind.CURRENT,
            ) to maxLastUpdate
        } else {
          val hasFinished = members.any { it.first.isFinished }
          val unfinished = members.filter { !it.first.isFinished }
          if (hasFinished && unfinished.isNotEmpty()) {
            val (row, sequence) =
              unfinished.minWith(
                compareBy<Pair<CatalogProgressRow, String?>, Double?>(nullsLast()) { seriesSequenceValue(it.second) }
                  .thenBy { seriesSequenceValue(it.second) != null && it.second?.contains('-') == true }
                  .thenBy { it.first.title.lowercase(Locale.ROOT) }
                  .thenBy { it.first.bookId },
              )
            val recentBook =
              RecentBook(
                id = row.bookId,
                title = row.title,
                subtitle = row.subtitle,
                author = row.author,
                listenedPercentage = null,
                listenedLastUpdate = maxLastUpdate,
                seriesName = formatSeriesLabel(series.name, sequence),
              )
            candidates +=
              SeriesInProgress(
                seriesId = series.id,
                seriesName = series.name,
                sequence = sequence,
                book = recentBook,
                kind = SeriesInProgressKind.NEXT,
              ) to maxLastUpdate
          }
        }
      }

      return candidates
        .sortedWith(
          compareByDescending<Pair<SeriesInProgress, Long>> { it.second }
            .thenBy { it.first.kind != SeriesInProgressKind.CURRENT }
            .thenBy { it.first.seriesName.lowercase(Locale.ROOT) }
            .thenBy { it.first.seriesId.orEmpty() },
        ).take(limit)
        .map { it.first }
    }

    suspend fun applyRemoteProgress(
      libraryId: String,
      progress: List<BookProgress>,
      pendingBookIds: Set<String>,
      fetchStartedAt: Long = Long.MAX_VALUE,
    ) {
      val remoteBookIds =
        progress
          .asSequence()
          .map { it.libraryItemId }
          .filter { it.isNotBlank() }
          .toSet()

      val candidates =
        progress
          .asSequence()
          .filter { it.libraryItemId.isNotBlank() && it.libraryItemId !in pendingBookIds }
          .groupBy { it.libraryItemId }
          .mapValues { (_, entries) -> entries.maxBy { it.lastUpdate } }
          .values
          .toList()

      outboxGate.withDbLock {
        val applyBlock: suspend () -> Unit = {
          val toUpsert =
            if (candidates.isEmpty()) {
              emptyList()
            } else {
              val existingById =
                candidates
                  .map { it.libraryItemId }
                  .chunked(CATALOG_SQLITE_VARIABLES_LIMIT)
                  .flatMap { chunk -> cachedBookDao.fetchMediaProgress(chunk) }
                  .associateBy { it.bookId }

              candidates.mapNotNull { remote ->
                val existing = existingById[remote.libraryItemId]
                if (existing == null || remote.lastUpdate >= existing.lastUpdate) {
                  MediaProgressEntity(
                    bookId = remote.libraryItemId,
                    currentTime = remote.currentTime,
                    isFinished = remote.isFinished,
                    lastUpdate = remote.lastUpdate,
                    progressId = remote.progressId ?: existing?.progressId,
                  )
                } else {
                  null
                }
              }
            }

          toUpsert.chunked(CATALOG_BULK_UPSERT_CHUNK_SIZE).forEach { chunk ->
            cachedBookDao.upsertMediaProgress(chunk)
          }

          val staleIds =
            if (libraryId.isBlank()) {
              emptyList()
            } else {
              val knownLibraryBookIds =
                buildSet {
                  addAll(dao.fetchBookIdsForLibrary(libraryId))
                  addAll(cachedBookDao.fetchBookIdsForLibrary(libraryId))
                }
              val candidateStaleIds =
                knownLibraryBookIds.filter { bookId ->
                  bookId !in remoteBookIds && bookId !in pendingBookIds
                }
              if (candidateStaleIds.isEmpty() || fetchStartedAt == Long.MAX_VALUE) {
                candidateStaleIds
              } else {
                val protectedByTimestamp =
                  candidateStaleIds
                    .chunked(CATALOG_SQLITE_VARIABLES_LIMIT)
                    .flatMap { chunk -> cachedBookDao.fetchMediaProgress(chunk) }
                    .filter { it.lastUpdate >= fetchStartedAt }
                    .mapTo(hashSetOf()) { it.bookId }
                candidateStaleIds.filterNot { it in protectedByTimestamp }
              }
            }

          staleIds.chunked(CATALOG_SQLITE_VARIABLES_LIMIT).forEach { chunk ->
            cachedBookDao.deleteMediaProgress(chunk)
          }

          val clearedFinishedMarkIds =
            buildSet {
              toUpsert.forEach { entity ->
                if (!entity.isFinished) add(entity.bookId)
              }
              addAll(staleIds)
            }
          clearedFinishedMarkIds.chunked(CATALOG_BULK_UPSERT_CHUNK_SIZE).forEach { chunk ->
            cachedFinishedMarkDao?.deleteSyncedByIds(chunk)
          }

          Timber.d("Applied ${toUpsert.size} remote progress row(s) and cleared ${staleIds.size} stale row(s) for library $libraryId")
        }

        if (database != null) {
          database.withTransaction { applyBlock() }
        } else {
          applyBlock()
        }
      }
      invalidateHideCompletedGroupingCache(libraryId)
    }

    suspend fun findSeriesIdByName(
      libraryId: String,
      name: String,
    ): String? = dao.findSeriesIdByName(libraryId, name)

    suspend fun hasCatalog(libraryId: String): Boolean = dao.fetchLastSyncedAt(libraryId) != null

    suspend fun lastSyncedAt(libraryId: String): Long? = dao.fetchLastSyncedAt(libraryId)

    suspend fun markSynced(
      libraryId: String,
      now: Long,
    ) {
      dao.upsertState(CatalogStateEntity(libraryId = libraryId, lastSyncedAt = now))
      invalidateGroupingCache(libraryId)
    }

    suspend fun clearAll() {
      dao.clearAll()
      invalidateGroupingCache()
    }

    private fun resolveSequenceForSeries(
      rawSeriesNames: String?,
      seriesName: String?,
      knownSeriesNames: Set<String> = emptySet(),
    ): String? {
      if (rawSeriesNames.isNullOrBlank()) return null
      val labels = parseSeriesLabels(rawSeriesNames, knownSeriesNames)
      val trimmedTarget = seriesName?.trim()?.takeIf { it.isNotEmpty() }

      if (trimmedTarget != null) {
        val matched =
          labels
            .firstOrNull { it.name.trim().equals(trimmedTarget, ignoreCase = true) }
            ?.sequence
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (matched != null) return matched

        val regexMatched =
          Book(id = "", subtitle = null, series = rawSeriesNames, title = "", author = null)
            .seriesSequence(trimmedTarget)
        if (regexMatched != null) return regexMatched
      }

      return labels
        .singleOrNull()
        ?.sequence
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    }

    private fun formatSeriesLabel(
      seriesName: String,
      sequence: String?,
    ): String = if (sequence.isNullOrBlank()) seriesName else "$seriesName #$sequence"

    private fun escapeLikeQuery(raw: String): String =
      buildString(raw.length) {
        for (ch in raw) {
          if (ch == '\\' || ch == '%' || ch == '_') {
            append('\\')
          }
          append(ch)
        }
      }

    private data class GroupingCacheKey(
      val libraryId: String,
      val lastSyncedAt: Long?,
      val grouping: LibraryGrouping,
      val ordering: LibraryOrderingConfiguration,
      val hideCompleted: Boolean,
    )

    private data class UnifiedSeriesEntry(
      val id: String,
      val title: String,
      val author: String?,
      val year: Int?,
      val addedAt: Long,
      val updatedAt: Long,
      val entry: LibraryEntry,
    )
  }
