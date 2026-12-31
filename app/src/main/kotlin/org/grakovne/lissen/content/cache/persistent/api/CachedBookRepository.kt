package org.grakovne.lissen.content.cache.persistent.api

import android.net.Uri
import androidx.core.net.toUri
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.effectiveIn
import org.grakovne.lissen.common.mergeAuthorNames
import org.grakovne.lissen.common.seriesSequenceValue
import org.grakovne.lissen.common.supportsOrdering
import org.grakovne.lissen.content.cache.persistent.OfflineBookStorageProperties
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityDetailedConverter
import org.grakovne.lissen.content.cache.persistent.converter.CachedBookEntityRecentConverter
import org.grakovne.lissen.content.cache.persistent.converter.MediaProgressEntityConverter
import org.grakovne.lissen.content.cache.persistent.dao.CachedBookDao
import org.grakovne.lissen.content.cache.persistent.entity.BookEntity
import org.grakovne.lissen.content.cache.persistent.entity.BookSeriesDto
import org.grakovne.lissen.content.cache.persistent.entity.CachedBookEntity
import org.grakovne.lissen.content.cache.persistent.entity.MediaProgressEntity
import org.grakovne.lissen.content.cache.persistent.entity.NameGroupEntry
import org.grakovne.lissen.content.cache.persistent.entity.PlaylistMemberEntry
import org.grakovne.lissen.content.ordering.ChapterOrdering
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PagedItems
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.PlaylistItem
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import java.io.File
import java.time.Instant
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

internal const val FINISHED_POSITION_EPSILON = 1.0

private const val SQLITE_VARIABLES_LIMIT = 999

private const val BULK_UPSERT_CHUNK_SIZE = 500

private const val PLAYLIST_MEMBERS_FROM =
  """book_playlists
        JOIN detailed_books ON detailed_books.id = book_playlists.bookId
        LEFT JOIN book_chapters ON book_chapters.bookId = book_playlists.bookId AND book_chapters.bookChapterId = book_playlists.episodeId"""

private const val PLAYLIST_MEMBER_IS_DOWNLOADED = "(book_playlists.episodeId IS NULL OR book_chapters.isCached = 1)"

private fun firstOfJoined(column: String) =
  "TRIM(CASE WHEN instr($column, ',') > 0 THEN substr($column, 1, instr($column, ',') - 1) ELSE $column END)"

private enum class NameGrouping(
  val fromClause: String,
  val nameExpression: String,
  val libraryGrouping: LibraryGrouping,
) {
  AUTHOR("detailed_books", firstOfJoined("author"), LibraryGrouping.AUTHOR),
  NARRATOR("detailed_books", firstOfJoined("narrator"), LibraryGrouping.NARRATOR),
  GENRE("detailed_books JOIN book_genres ON book_genres.bookId = detailed_books.id", "book_genres.genre", LibraryGrouping.GENRE),
}

@Singleton
class CachedBookRepository
  @Inject
  constructor(
    private val bookDao: CachedBookDao,
    private val properties: OfflineBookStorageProperties,
    private val cachedBookEntityConverter: CachedBookEntityConverter,
    private val cachedBookEntityDetailedConverter: CachedBookEntityDetailedConverter,
    private val cachedBookEntityRecentConverter: CachedBookEntityRecentConverter,
    private val mediaProgressEntityConverter: MediaProgressEntityConverter,
    private val cachedLibraryRepository: CachedLibraryRepository,
    private val preferences: LibraryPreferences,
  ) {
    fun provideFileUri(
      bookId: String,
      fileId: String,
    ): Uri =
      properties
        .provideMediaCachePatch(bookId, fileId)
        .toUri()

    fun provideBookCover(bookId: String): File = properties.provideBookCoverPath(bookId)

    fun provideAuthorCover(authorName: String): File = properties.provideAuthorImagePath(authorName)

    suspend fun removeBook(bookId: String) {
      bookDao
        .fetchBook(bookId)
        ?.let {
          if (!bookDao.isInCatalog(it.id)) {
            bookDao.deleteMediaProgress(it.id)
          }
          bookDao.deleteBook(it)
        }
    }

    suspend fun dropCache() = bookDao.dropCache()

    suspend fun dropAllMediaProgress() = bookDao.deleteAllMediaProgress()

    suspend fun cacheBook(
      book: DetailedItem,
      fetchedChapters: List<PlayingChapter>,
      droppedChapters: List<PlayingChapter>,
    ) {
      bookDao.upsertCachedBook(ChapterOrdering.canonical(book), fetchedChapters, droppedChapters)
    }

    suspend fun markChaptersCached(
      bookId: String,
      chapterIds: List<String>,
    ) {
      if (chapterIds.isEmpty()) return
      // Reserve 1 bind parameter for :bookId so total variables stay within SQLite's 999 limit on API 28-30.
      chapterIds
        .distinct()
        .chunked(SQLITE_VARIABLES_LIMIT - 1)
        .forEach { chunk -> bookDao.markChaptersCached(bookId, chunk) }
    }

    fun provideCacheState(bookId: String) = bookDao.isBookCached(bookId)

    fun provideCacheState(
      bookId: String,
      chapterId: String,
    ) = bookDao.isBookChapterCached(bookId, chapterId)

    fun provideCachedChapterIds(bookId: String) = bookDao.cachedChapterIds(bookId)

    suspend fun fetchCachedItems(): List<DetailedItem> = convertEntities(bookDao.fetchCachedItems())

    suspend fun fetchCachedItems(
      pageSize: Int,
      pageNumber: Int,
    ): List<DetailedItem> = convertEntities(bookDao.fetchCachedItems(pageSize = pageSize, pageNumber = pageNumber))

    private suspend fun convertEntities(entities: List<CachedBookEntity>): List<DetailedItem> {
      val libraryTypes = cachedLibraryRepository.fetchLibraryTypes()

      return entities.map { entity ->
        cachedBookEntityDetailedConverter.apply(
          entity = entity,
          libraryType = entity.detailedBook.libraryId?.let { libraryTypes[it] ?: activeLibraryTypeIfMatches(it) },
        )
      }
    }

    suspend fun countCachedItems(): Int = bookDao.fetchCachedItemsCount()

    suspend fun fetchLatestUpdate(libraryId: String) = bookDao.fetchLatestUpdate(libraryId)

    suspend fun fetchBooks(
      libraryId: String,
      pageNumber: Int,
      pageSize: Int,
      libraryType: LibraryType?,
      extraFilter: Pair<String, String>? = null,
    ): List<Book> {
      val (option, direction) = buildOrdering(LibraryGrouping.NONE, libraryType)

      val request =
        fetchRequest(libraryId, libraryType, extraFilter)
          .pageNumber(pageNumber)
          .pageSize(pageSize)
          .orderField(option)
          .orderDirection(direction)
          .build()

      return bookDao
        .fetchCachedBooks(request)
        .map { cachedBookEntityConverter.apply(it) }
    }

    suspend fun countBooks(
      libraryId: String,
      libraryType: LibraryType?,
      extraFilter: Pair<String, String>? = null,
    ): Int = bookDao.countRaw(fetchRequest(libraryId, libraryType, extraFilter).buildCount())

    private fun fetchRequest(
      libraryId: String,
      libraryType: LibraryType?,
      extraFilter: Pair<String, String>? = null,
    ): FetchRequestBuilder =
      FetchRequestBuilder()
        .libraryId(libraryId)
        .libraryType(libraryType)
        .hideCompleted(preferences.getHideCompleted())
        .extraFilter(extraFilter)

    private fun hideCompletedClauses(libraryType: LibraryType?): Pair<String, String> =
      hideCompletedSql(hideCompletedApplies(preferences.getHideCompleted(), libraryType), "detailed_books.id")

    suspend fun fetchLibraryGrouped(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): PagedItems<LibraryEntry> {
      val total = bookDao.countRaw(buildGroupedCountQuery(libraryId, libraryType))

      if (total == 0) {
        return PagedItems(items = emptyList(), currentPage = pageNumber, totalItems = 0)
      }

      val headers = bookDao.fetchGroupedEntries(buildGroupedPageQuery(libraryId, pageSize, pageNumber, libraryType))

      val standaloneBooks =
        headers
          .filter { it.seriesId == null }
          .map { it.groupKey }
          .takeIf { it.isNotEmpty() }
          ?.let { ids -> bookDao.fetchBooksByIds(ids).associateBy { it.id } }
          .orEmpty()

      val seriesMembers =
        headers
          .mapNotNull { it.seriesId }
          .takeIf { it.isNotEmpty() }
          ?.let { ids -> bookDao.fetchBooksBySeriesIds(ids).groupBy { it.seriesId } }
          .orEmpty()

      val items =
        headers.mapNotNull { header ->
          when (val seriesId = header.seriesId) {
            null -> {
              standaloneBooks[header.groupKey]
                ?.let { LibraryEntry.BookEntry(cachedBookEntityConverter.apply(it)) }
            }

            else -> {
              val members = seriesMembers[seriesId].orEmpty().sortedBy { it.id }

              LibraryEntry.SeriesEntry(
                id = seriesId,
                title = members.firstNotNullOfOrNull { it.primarySeriesName() } ?: seriesId,
                author = mergeAuthorNames(members.map { it.author }),
                bookCount = header.bookCount,
                coverItemIds = members.map { it.id },
              )
            }
          }
        }

      return PagedItems(items = items, currentPage = pageNumber, totalItems = total)
    }

    suspend fun fetchSeriesItems(
      libraryId: String,
      seriesId: String,
      libraryType: LibraryType?,
      includeFinished: Boolean = false,
    ): List<Book> {
      val (join, filter) =
        when (includeFinished) {
          true -> "" to ""
          false -> hideCompletedClauses(libraryType)
        }

      val escapedSeriesId = escapeLikePattern(seriesId)
      val sql =
        """
        SELECT detailed_books.* FROM detailed_books
        $join
        WHERE (seriesId = ? OR seriesJson LIKE ? ESCAPE '\') $filter
        """.trimIndent()

      return bookDao
        .fetchCachedBooks(SimpleSQLiteQuery(sql, arrayOf<Any>(seriesId, "%$escapedSeriesId%")))
        .filter { entity ->
          entity.seriesId == seriesId || entity.decodedSeries().any { it.id == seriesId }
        }.map { cachedBookEntityConverter.apply(it) }
    }

    private fun buildGroupedPageQuery(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): SupportSQLiteQuery {
      val (option, direction) = buildOrdering(LibraryGrouping.SERIES, LibraryType.LIBRARY)

      val field = resolveOrderField(option)
      val descending = resolveOrderDirection(direction) == "DESC"
      val aggregate = if (descending) "MAX" else "MIN"
      val sortDirection = if (descending) "DESC" else "ASC"
      val (join, filter) = hideCompletedClauses(libraryType)
      val orderBy =
        when (field) {
          "year" -> {
            val validYear = validYearSqlExpr("year")
            "CASE WHEN MIN($validYear) IS NULL THEN 1 ELSE 0 END ASC, MIN($validYear) $sortDirection, MIN(title COLLATE NOCASE) ASC"
          }

          "title", "author" -> {
            "$aggregate($field COLLATE NOCASE) $sortDirection"
          }

          else -> {
            "$aggregate($field) $sortDirection"
          }
        }

      val sql =
        """
        SELECT COALESCE(seriesId, id) AS groupKey, seriesId AS seriesId, COUNT(*) AS bookCount
        FROM detailed_books
        $join
        WHERE libraryId = ? $filter
        GROUP BY COALESCE(seriesId, id)
        ORDER BY $orderBy
        LIMIT ? OFFSET ?
        """.trimIndent()

      return SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId, pageSize, pageNumber * pageSize))
    }

    private fun buildGroupedCountQuery(
      libraryId: String,
      libraryType: LibraryType?,
    ): SupportSQLiteQuery {
      val (join, filter) = hideCompletedClauses(libraryType)

      val sql =
        """
        SELECT COUNT(DISTINCT COALESCE(seriesId, id))
        FROM detailed_books
        $join
        WHERE libraryId = ? $filter
        """.trimIndent()

      return SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId))
    }

    suspend fun fetchAuthorsGrouped(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): PagedItems<LibraryEntry> =
      fetchNameGroups(NameGrouping.AUTHOR, libraryId, pageSize, pageNumber, libraryType) {
        LibraryEntry.AuthorEntry(id = it.name, name = it.name, bookCount = it.bookCount)
      }

    suspend fun fetchNarratorsGrouped(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): PagedItems<LibraryEntry> =
      fetchNameGroups(NameGrouping.NARRATOR, libraryId, pageSize, pageNumber, libraryType) {
        LibraryEntry.NarratorEntry(id = it.name, name = it.name, bookCount = it.bookCount)
      }

    suspend fun fetchGenresGrouped(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): PagedItems<LibraryEntry> =
      fetchNameGroups(NameGrouping.GENRE, libraryId, pageSize, pageNumber, libraryType) {
        LibraryEntry.GenreEntry(id = it.name, name = it.name, bookCount = it.bookCount)
      }

    suspend fun fetchAuthorItems(
      libraryId: String,
      authorId: String,
      libraryType: LibraryType?,
    ): List<Book> = fetchNameGroupItems(NameGrouping.AUTHOR, libraryId, authorId, libraryType)

    suspend fun fetchNarratorItems(
      libraryId: String,
      narrator: String,
      libraryType: LibraryType?,
    ): List<Book> = fetchNameGroupItems(NameGrouping.NARRATOR, libraryId, narrator, libraryType)

    suspend fun fetchGenreItems(
      libraryId: String,
      genre: String,
      libraryType: LibraryType?,
    ): List<Book> = fetchNameGroupItems(NameGrouping.GENRE, libraryId, genre, libraryType)

    suspend fun fetchPlaylistsGrouped(
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): PagedItems<LibraryEntry> {
      val (join, filter) = hideCompletedClauses(libraryType)

      val countSql =
        """
        SELECT COUNT(DISTINCT book_playlists.playlistId)
        FROM $PLAYLIST_MEMBERS_FROM
        $join
        WHERE detailed_books.libraryId = ? AND $PLAYLIST_MEMBER_IS_DOWNLOADED $filter
        """.trimIndent()

      val total = bookDao.countRaw(SimpleSQLiteQuery(countSql, arrayOf<Any>(libraryId)))

      if (total == 0) {
        return PagedItems(items = emptyList(), currentPage = pageNumber, totalItems = 0)
      }

      val pageSql =
        """
        SELECT book_playlists.playlistId AS id, MAX(book_playlists.playlistName) AS name
        FROM $PLAYLIST_MEMBERS_FROM
        $join
        WHERE detailed_books.libraryId = ? AND $PLAYLIST_MEMBER_IS_DOWNLOADED $filter
        GROUP BY book_playlists.playlistId
        ORDER BY LOWER(name) ASC
        LIMIT ? OFFSET ?
        """.trimIndent()

      val headers = bookDao.fetchPlaylistGroupEntries(SimpleSQLiteQuery(pageSql, arrayOf<Any>(libraryId, pageSize, pageNumber * pageSize)))

      val members = fetchPlaylistMembers(libraryId, headers.map { it.id }, libraryType)

      val books =
        members
          .map { it.bookId }
          .distinct()
          .chunked(SQLITE_VARIABLES_LIMIT)
          .flatMap { ids -> bookDao.fetchBooksByIds(ids) }
          .associate { it.id to cachedBookEntityConverter.apply(it) }

      val rows =
        members
          .groupBy { it.playlistId }
          .mapValues { (_, playlistMembers) -> playlistMembers.mapNotNull { it.toPlaylistItem(books) } }

      val items =
        headers.map { header ->
          LibraryEntry.PlaylistEntry(
            id = header.id,
            name = header.name,
            items = rows[header.id].orEmpty(),
          )
        }

      return PagedItems(items = items, currentPage = pageNumber, totalItems = total)
    }

    private fun PlaylistMemberEntry.toPlaylistItem(books: Map<String, Book>): PlaylistItem? {
      val book = books[bookId] ?: return null

      return when (episodeId) {
        null -> PlaylistItem.BookItem(book)
        else -> episodeTitle?.let { PlaylistItem.EpisodeItem(book = book, episodeId = episodeId, title = it) }
      }
    }

    private suspend fun fetchPlaylistMembers(
      libraryId: String,
      playlistIds: List<String>,
      libraryType: LibraryType?,
    ): List<PlaylistMemberEntry> {
      if (playlistIds.isEmpty()) return emptyList()

      val (join, filter) = hideCompletedClauses(libraryType)
      val placeholders = playlistIds.joinToString(", ") { "?" }

      val sql =
        """
        SELECT book_playlists.playlistId AS playlistId, book_playlists.bookId AS bookId, book_playlists.episodeId AS episodeId,
          book_chapters.title AS episodeTitle, book_playlists.position AS position
        FROM $PLAYLIST_MEMBERS_FROM
        $join
        WHERE detailed_books.libraryId = ? AND book_playlists.playlistId IN ($placeholders) AND $PLAYLIST_MEMBER_IS_DOWNLOADED $filter
        ORDER BY book_playlists.playlistId ASC, book_playlists.position ASC
        """.trimIndent()

      return bookDao.fetchPlaylistMemberEntries(SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId, *playlistIds.toTypedArray())))
    }

    private suspend fun fetchNameGroups(
      grouping: NameGrouping,
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
      toEntry: (NameGroupEntry) -> LibraryEntry,
    ): PagedItems<LibraryEntry> {
      val total = bookDao.countRaw(buildNameGroupCountQuery(grouping, libraryId, libraryType))

      if (total == 0) {
        return PagedItems(items = emptyList(), currentPage = pageNumber, totalItems = 0)
      }

      val items =
        bookDao
          .fetchNameGroupEntries(buildNameGroupPageQuery(grouping, libraryId, pageSize, pageNumber, libraryType))
          .map(toEntry)

      return PagedItems(items = items, currentPage = pageNumber, totalItems = total)
    }

    private suspend fun fetchNameGroupItems(
      grouping: NameGrouping,
      libraryId: String,
      name: String,
      libraryType: LibraryType?,
    ): List<Book> {
      val (option, direction) = buildOrdering(grouping.libraryGrouping, libraryType)
      val orderBy = buildOrderByClause(columnPrefix = "", field = option, direction = direction)
      val (join, filter) = hideCompletedClauses(libraryType)

      val sql =
        """
        SELECT detailed_books.* FROM ${grouping.fromClause}
        $join
        WHERE libraryId = ? AND ${grouping.nameExpression} = ? $filter
        ORDER BY $orderBy
        """.trimIndent()

      return bookDao
        .fetchCachedBooks(SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId, name)))
        .map { cachedBookEntityConverter.apply(it) }
    }

    private fun buildNameGroupPageQuery(
      grouping: NameGrouping,
      libraryId: String,
      pageSize: Int,
      pageNumber: Int,
      libraryType: LibraryType?,
    ): SupportSQLiteQuery {
      val (join, filter) = hideCompletedClauses(libraryType)

      val sql =
        """
        SELECT ${grouping.nameExpression} AS name, COUNT(*) AS bookCount
        FROM ${grouping.fromClause}
        $join
        WHERE libraryId = ? AND ${grouping.nameExpression} IS NOT NULL AND ${grouping.nameExpression} != '' $filter
        GROUP BY ${grouping.nameExpression}
        ORDER BY LOWER(${grouping.nameExpression}) ASC
        LIMIT ? OFFSET ?
        """.trimIndent()

      return SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId, pageSize, pageNumber * pageSize))
    }

    private fun buildNameGroupCountQuery(
      grouping: NameGrouping,
      libraryId: String,
      libraryType: LibraryType?,
    ): SupportSQLiteQuery {
      val (join, filter) = hideCompletedClauses(libraryType)

      val sql =
        """
        SELECT COUNT(DISTINCT ${grouping.nameExpression})
        FROM ${grouping.fromClause}
        $join
        WHERE libraryId = ? AND ${grouping.nameExpression} IS NOT NULL AND ${grouping.nameExpression} != '' $filter
        """.trimIndent()

      return SimpleSQLiteQuery(sql, arrayOf<Any>(libraryId))
    }

    private fun BookEntity.decodedSeries(): List<BookSeriesDto> =
      seriesJson
        ?.let { runCatching { CachedBookDao.adapter.fromJson(it) }.getOrNull() }
        .orEmpty()

    private fun BookEntity.primarySeriesName(): String? =
      decodedSeries()
        .firstOrNull()
        ?.title

    private fun BookEntity.primarySeriesLabel(): String? {
      val entry = decodedSeries().firstOrNull()
      if (entry != null) {
        val title = entry.title.trim().takeIf { it.isNotEmpty() } ?: return null
        val sequence = entry.sequence?.trim()?.takeIf { it.isNotEmpty() }
        return if (sequence != null) "$title #$sequence" else title
      }
      return seriesNames?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun searchBooks(
      libraryId: String,
      query: String,
      limit: Int,
    ): List<Book> {
      val (option, direction) = buildOrdering(LibraryGrouping.NONE, resolveLibraryType(libraryId))

      val request =
        SearchRequestBuilder()
          .searchQuery(query)
          .libraryId(libraryId)
          .orderField(option)
          .orderDirection(direction)
          .limit(limit)
          .build()

      return bookDao
        .searchBooks(request)
        .map { cachedBookEntityConverter.apply(it) }
    }

    suspend fun fetchRecentBooks(libraryId: String): List<RecentBook> {
      val recentBooks =
        bookDao.fetchRecentlyListenedCachedBooks(
          libraryId = libraryId,
        )

      if (recentBooks.isEmpty()) return emptyList()

      val progress =
        bookDao
          .fetchMediaProgress(recentBooks.map { it.id })
          .associate { it.bookId to (it.lastUpdate to it.currentTime) }

      return recentBooks
        .map { entity ->
          val recent = cachedBookEntityRecentConverter.apply(entity, progress[entity.id])
          val seriesLabel = entity.primarySeriesLabel()
          if (seriesLabel != null) recent.copy(seriesName = seriesLabel) else recent
        }
    }

    suspend fun fetchDownloadedSeriesProgress(
      libraryId: String,
      limit: Int = 10,
    ): List<SeriesInProgress> {
      if (limit <= 0) return emptyList()

      val books = bookDao.fetchSeriesBooksOfLibrary(libraryId)
      if (books.isEmpty()) return emptyList()

      val progressById =
        books
          .map { it.id }
          .distinct()
          .chunked(SQLITE_VARIABLES_LIMIT)
          .flatMap { chunk -> bookDao.fetchMediaProgress(chunk) }
          .associateBy { it.bookId }

      val membersBySeries = linkedMapOf<String, MutableList<Triple<BookEntity, String, String?>>>()
      for (book in books) {
        val decoded = book.decodedSeries()
        val withIds = decoded.filter { !it.id.isNullOrBlank() }
        if (withIds.isNotEmpty()) {
          for (series in withIds) {
            val seriesId = series.id!!
            val seriesName = series.title.trim().ifEmpty { seriesId }
            val sequence = series.sequence?.trim()?.takeIf { it.isNotEmpty() }
            membersBySeries.getOrPut(seriesId) { mutableListOf() } += Triple(book, seriesName, sequence)
          }
        } else {
          val seriesId = book.seriesId ?: continue
          val primary = decoded.firstOrNull()
          val seriesName = primary?.title?.trim()?.takeIf { it.isNotEmpty() } ?: seriesId
          val sequence = primary?.sequence?.trim()?.takeIf { it.isNotEmpty() }
          membersBySeries.getOrPut(seriesId) { mutableListOf() } += Triple(book, seriesName, sequence)
        }
      }

      val candidates = mutableListOf<Pair<SeriesInProgress, Long>>()
      for ((seriesId, rawMembers) in membersBySeries) {
        val members = rawMembers.distinctBy { it.first.id }
        val seriesName = members.firstNotNullOfOrNull { it.second.takeIf(String::isNotBlank) } ?: seriesId
        val maxLastUpdate = members.mapNotNull { progressById[it.first.id]?.lastUpdate }.maxOrNull() ?: 0L

        val inProgress =
          members.mapNotNull { member ->
            val progress = progressById[member.first.id] ?: return@mapNotNull null
            if (!progress.isFinished && progress.currentTime > 0.0) member to progress else null
          }

        if (inProgress.isNotEmpty()) {
          val (chosen, progress) =
            inProgress.maxWith(
              compareBy<Pair<Triple<BookEntity, String, String?>, MediaProgressEntity>> { it.second.lastUpdate }
                .thenByDescending { seriesSequenceValue(it.first.third) ?: Double.MAX_VALUE }
                .thenByDescending {
                  it.first.first.title
                    .lowercase(Locale.ROOT)
                }.thenByDescending { it.first.first.id },
            )
          val book = chosen.first
          val sequence = chosen.third
          val percentage =
            if (book.duration > 0 && progress.currentTime.isFinite()) {
              ((progress.currentTime / book.duration.toDouble()) * 100.0).coerceIn(0.0, 100.0).roundToInt()
            } else {
              0
            }
          val recentBook =
            RecentBook(
              id = book.id,
              title = book.title,
              subtitle = book.subtitle,
              author = book.author,
              listenedPercentage = percentage,
              listenedLastUpdate = progress.lastUpdate,
              seriesName = formatSeriesLabel(seriesName, sequence),
            )
          candidates +=
            SeriesInProgress(
              seriesId = seriesId,
              seriesName = seriesName,
              sequence = sequence,
              book = recentBook,
              kind = SeriesInProgressKind.CURRENT,
            ) to maxLastUpdate
        } else {
          val hasFinished = members.any { progressById[it.first.id]?.isFinished == true }
          val unfinished = members.filter { progressById[it.first.id]?.isFinished != true }
          if (hasFinished && unfinished.isNotEmpty()) {
            val next =
              unfinished.minWith(
                compareBy<Triple<BookEntity, String, String?>, Double?>(nullsLast()) { seriesSequenceValue(it.third) }
                  .thenBy { seriesSequenceValue(it.third) != null && it.third?.contains('-') == true }
                  .thenBy { it.first.title.lowercase(Locale.ROOT) }
                  .thenBy { it.first.id },
              )
            val book = next.first
            val sequence = next.third
            val recentBook =
              RecentBook(
                id = book.id,
                title = book.title,
                subtitle = book.subtitle,
                author = book.author,
                listenedPercentage = null,
                listenedLastUpdate = maxLastUpdate,
                seriesName = formatSeriesLabel(seriesName, sequence),
              )
            candidates +=
              SeriesInProgress(
                seriesId = seriesId,
                seriesName = seriesName,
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

    private fun formatSeriesLabel(
      seriesName: String,
      sequence: String?,
    ): String = if (sequence.isNullOrBlank()) seriesName else "$seriesName #$sequence"

    suspend fun fetchBook(bookId: String): DetailedItem? =
      bookDao
        .fetchCachedBook(bookId)
        ?.let { entity ->
          cachedBookEntityDetailedConverter.apply(
            entity = entity,
            libraryType = resolveLibraryType(entity.detailedBook.libraryId),
          )
        }

    private suspend fun resolveLibraryType(libraryId: String?): LibraryType? {
      if (libraryId == null) return null

      return cachedLibraryRepository.fetchLibraryType(libraryId) ?: activeLibraryTypeIfMatches(libraryId)
    }

    private fun activeLibraryTypeIfMatches(libraryId: String): LibraryType? =
      preferences.getPreferredLibrary().takeIf { it?.id == libraryId }?.type

    suspend fun fetchMediaProgress(playingItemId: String) =
      bookDao
        .fetchMediaProgress(playingItemId)
        ?.let { mediaProgressEntityConverter.apply(it) }

    fun observeMediaProgress(bookId: String): Flow<MediaProgress?> =
      bookDao
        .observeMediaProgress(bookId)
        .map { entity -> entity?.let(mediaProgressEntityConverter::apply) }

    suspend fun fetchDownloadedIds(ids: List<String>): Set<String> {
      if (ids.isEmpty()) return emptySet()
      return ids
        .distinct()
        .chunked(SQLITE_VARIABLES_LIMIT)
        .flatMap { chunk -> bookDao.fetchBookIds(chunk) }
        .toSet()
    }

    suspend fun fetchBookProgressMap(ids: List<String>): Map<String, BookProgress> {
      if (ids.isEmpty()) return emptyMap()
      return ids
        .distinct()
        .chunked(SQLITE_VARIABLES_LIMIT)
        .flatMap { chunk -> bookDao.fetchMediaProgress(chunk) }
        .associate { entity ->
          entity.bookId to
            BookProgress(
              libraryItemId = entity.bookId,
              currentTime = entity.currentTime,
              progress = 0.0,
              isFinished = entity.isFinished,
              lastUpdate = entity.lastUpdate,
              progressId = entity.progressId,
            )
        }
    }

    suspend fun applyMediaProgress(
      bookIds: List<String>,
      currentTime: Double,
      isFinished: Boolean,
      lastUpdate: Long,
    ) {
      if (bookIds.isEmpty()) return
      val distinctIds = bookIds.distinct()
      val existingProgressIdByBookId =
        if (!isFinished && currentTime <= 0.0) {
          emptyMap()
        } else {
          distinctIds
            .chunked(SQLITE_VARIABLES_LIMIT)
            .flatMap { chunk -> bookDao.fetchMediaProgress(chunk) }
            .associate { it.bookId to it.progressId?.takeIf(String::isNotBlank) }
        }

      distinctIds
        .map { bookId ->
          MediaProgressEntity(
            bookId = bookId,
            currentTime = currentTime,
            isFinished = isFinished,
            lastUpdate = lastUpdate,
            progressId = existingProgressIdByBookId[bookId],
          )
        }.chunked(BULK_UPSERT_CHUNK_SIZE)
        .forEach { chunk -> bookDao.upsertMediaProgress(chunk) }
    }

    suspend fun fetchFinishedBookIds(bookIds: List<String>): Set<String> =
      bookIds
        .chunked(SQLITE_VARIABLES_LIMIT)
        .flatMap { chunk -> bookDao.fetchMediaProgress(chunk) }
        .filter { it.isFinished }
        .map { it.bookId }
        .toSet()

    suspend fun adoptProgress(
      bookId: String,
      progress: MediaProgress,
    ) = bookDao.adoptMediaProgress(
      MediaProgressEntity(
        bookId = bookId,
        currentTime = progress.currentTime,
        isFinished = progress.isFinished,
        lastUpdate = progress.lastUpdate,
      ),
    )

    suspend fun clearFinished(bookId: String) = bookDao.updateFinished(bookId, finished = false)

    /** Returns whether the item is finished now. */
    suspend fun syncProgress(
      playingItem: DetailedItem,
      progress: PlaybackProgress,
      markedFinished: Boolean = false,
    ): Boolean {
      val totalDuration =
        playingItem.chapters
          .sumOf { it.duration }
          .takeIf { it.isFinite() && it > 0.0 }
          ?: playingItem.files
            .sumOf { it.duration }
            .takeIf { it.isFinite() && it > 0.0 }
          ?: 0.0
      val canonicalTime = ChapterOrdering.toCanonicalPosition(playingItem, progress.currentTotalTime)
      val existingProgressId =
        bookDao
          .fetchMediaProgress(playingItem.id)
          ?.progressId
          ?.takeIf(String::isNotBlank)

      val entity =
        MediaProgressEntity(
          bookId = playingItem.id,
          currentTime = canonicalTime,
          isFinished =
            markedFinished ||
              (totalDuration > 0.0 && progress.currentTotalTime >= totalDuration - FINISHED_POSITION_EPSILON),
          lastUpdate = Instant.now().toEpochMilli(),
          progressId = existingProgressId,
        )

      bookDao.upsertMediaProgress(entity)
      return entity.isFinished
    }

    private fun escapeLikePattern(raw: String): String =
      buildString(raw.length) {
        for (ch in raw) {
          if (ch == '\\' || ch == '%' || ch == '_') {
            append('\\')
          }
          append(ch)
        }
      }

    private fun buildOrdering(
      grouping: LibraryGrouping = LibraryGrouping.NONE,
      libraryType: LibraryType? = null,
    ): Pair<String, String> {
      val effectiveType = if (libraryType == LibraryType.PODCAST) LibraryType.PODCAST else LibraryType.LIBRARY
      val config =
        if (grouping.supportsOrdering()) {
          preferences.getLibraryOrdering(grouping).effectiveIn(grouping, effectiveType)
        } else {
          LibraryOrderingConfiguration.default
        }
      val option =
        when (config.option) {
          LibraryOrderingOption.TITLE,
          LibraryOrderingOption.SERIES,
          -> "title"

          LibraryOrderingOption.AUTHOR -> "author"

          LibraryOrderingOption.PUBLISHED_YEAR -> "year"

          LibraryOrderingOption.CREATED_AT -> "createdAt"

          LibraryOrderingOption.UPDATED_AT -> "updatedAt"
        }

      val direction =
        when (config.direction) {
          LibraryOrderingDirection.ASCENDING -> "asc"
          LibraryOrderingDirection.DESCENDING -> "desc"
        }

      return option to direction
    }
  }
