package org.grakovne.lissen.common

import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryType
import java.util.Locale

private const val MIN_VALID_YEAR = 1
private const val MAX_VALID_YEAR = 9999

private val PUBLISHED_YEAR_REGEX =
  Regex("""^\s*(\d{1,4})(?:[^0-9A-Za-z].*)?$""", RegexOption.DOT_MATCHES_ALL)

fun parsePublishedYear(raw: String?): Int? {
  val text = raw ?: return null
  val match = PUBLISHED_YEAR_REGEX.matchEntire(text) ?: return null
  return match.groupValues[1].toIntOrNull()?.takeIf { it in MIN_VALID_YEAR..MAX_VALID_YEAR }
}

fun List<Book>.sortedForAuthorGroup(ordering: LibraryOrderingConfiguration): List<Book> {
  if (size <= 1) return toList()
  val effective = ordering.effectiveIn(LibraryGrouping.AUTHOR, LibraryType.LIBRARY)

  return when (effective.option) {
    LibraryOrderingOption.PUBLISHED_YEAR,
    LibraryOrderingOption.AUTHOR,
    -> sortAuthorBooksByPublishedYear(effective.direction)

    LibraryOrderingOption.SERIES -> sortAuthorBooksBySeries(effective.direction)

    LibraryOrderingOption.TITLE -> sortBooksByTitle(effective.direction)

    LibraryOrderingOption.CREATED_AT -> sortAuthorBooksByTimestamp(effective.direction) { it.createdAt }

    LibraryOrderingOption.UPDATED_AT -> sortAuthorBooksByTimestamp(effective.direction) { it.updatedAt }
  }
}

fun List<Book>.sortedForSeriesGroup(
  seriesName: String?,
  ordering: LibraryOrderingConfiguration,
): List<Book> {
  if (size <= 1) return toList()

  return when (ordering.option) {
    LibraryOrderingOption.SERIES -> {
      when (ordering.direction) {
        LibraryOrderingDirection.ASCENDING -> sortedBySeriesPosition(seriesName)
        LibraryOrderingDirection.DESCENDING -> sortSeriesBooksBySequenceDesc(seriesName)
      }
    }

    LibraryOrderingOption.AUTHOR -> {
      sortedBySeriesPosition(seriesName)
    }

    LibraryOrderingOption.PUBLISHED_YEAR -> {
      sortSeriesBooksByPublishedYear(seriesName, ordering.direction)
    }

    LibraryOrderingOption.TITLE -> {
      sortBooksByTitle(ordering.direction)
    }

    LibraryOrderingOption.CREATED_AT -> {
      sortSeriesBooksByTimestamp(seriesName, ordering.direction) { it.createdAt }
    }

    LibraryOrderingOption.UPDATED_AT -> {
      sortSeriesBooksByTimestamp(seriesName, ordering.direction) { it.updatedAt }
    }
  }
}

private data class AuthorYearKey(
  val book: Book,
  val year: Int?,
  val primarySeriesLower: String?,
  val seqValue: Double?,
  val isRange: Boolean,
  val titleLower: String,
)

private data class AuthorSeriesBucket(
  val orderedBooks: List<Book>,
  val anchorYear: Int?,
  val displayNameLower: String,
  val firstBookId: String,
)

private data class SeriesGroupBookKey(
  val book: Book,
  val year: Int?,
  val seqValue: Double?,
  val isRange: Boolean,
  val titleLower: String,
)

private fun <T : Comparable<T>> directionAwareNullsLast(direction: LibraryOrderingDirection): Comparator<T?> =
  when (direction) {
    LibraryOrderingDirection.ASCENDING -> nullsLast()
    LibraryOrderingDirection.DESCENDING -> nullsLast(reverseOrder())
  }

private fun positiveTimestamp(value: Long?): Long? = value?.takeIf { it > 0L }

private fun List<Book>.sortAuthorBooksByPublishedYear(direction: LibraryOrderingDirection): List<Book> =
  map { book ->
    val primary = parseSeriesLabels(book.series).firstOrNull()
    val seriesLower =
      primary
        ?.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.lowercase(Locale.ROOT)
    val rawSeq = primary?.sequence?.trim()?.takeIf { it.isNotEmpty() }
    val seqValue = seriesSequenceValue(rawSeq)
    AuthorYearKey(
      book = book,
      year = parsePublishedYear(book.publishedYear),
      primarySeriesLower = seriesLower,
      seqValue = seqValue,
      isRange = seqValue != null && rawSeq?.contains('-') == true,
      titleLower = book.title.lowercase(Locale.ROOT),
    )
  }.sortedWith(
    compareBy<AuthorYearKey, Int?>(directionAwareNullsLast(direction)) { it.year }
      .thenBy(nullsLast()) { it.primarySeriesLower }
      .thenBy(nullsLast()) { it.seqValue }
      .thenBy { it.isRange }
      .thenBy { it.titleLower }
      .thenBy { it.book.id },
  ).map { it.book }

private fun List<Book>.sortAuthorBooksBySeries(direction: LibraryOrderingDirection): List<Book> {
  val seriesGroups = linkedMapOf<String, Pair<String, MutableList<Book>>>()
  val buckets = mutableListOf<AuthorSeriesBucket>()

  for (book in this) {
    val primarySeries =
      parseSeriesLabels(book.series)
        .firstOrNull()
        ?.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    if (primarySeries == null) {
      buckets +=
        AuthorSeriesBucket(
          orderedBooks = listOf(book),
          anchorYear = parsePublishedYear(book.publishedYear),
          displayNameLower = book.title.lowercase(Locale.ROOT),
          firstBookId = book.id,
        )
    } else {
      val key = primarySeries.lowercase(Locale.ROOT)
      seriesGroups.getOrPut(key) { primarySeries to mutableListOf() }.second += book
    }
  }

  for ((seriesLower, pair) in seriesGroups) {
    val (canonicalName, members) = pair
    val ordered = members.sortedBySeriesPosition(canonicalName)
    buckets +=
      AuthorSeriesBucket(
        orderedBooks = ordered,
        anchorYear = ordered.mapNotNull { parsePublishedYear(it.publishedYear) }.minOrNull(),
        displayNameLower = seriesLower,
        firstBookId = ordered.first().id,
      )
  }

  return buckets
    .sortedWith(
      compareBy<AuthorSeriesBucket, Int?>(directionAwareNullsLast(direction)) { it.anchorYear }
        .thenBy { it.displayNameLower }
        .thenBy { it.firstBookId },
    ).flatMap { it.orderedBooks }
}

private fun List<Book>.sortBooksByTitle(direction: LibraryOrderingDirection): List<Book> {
  val comparator =
    when (direction) {
      LibraryOrderingDirection.ASCENDING -> compareBy<Book> { it.title.lowercase(Locale.ROOT) }
      LibraryOrderingDirection.DESCENDING -> compareByDescending<Book> { it.title.lowercase(Locale.ROOT) }
    }.thenBy { it.id }

  return sortedWith(comparator)
}

private fun List<Book>.sortAuthorBooksByTimestamp(
  direction: LibraryOrderingDirection,
  selector: (Book) -> Long?,
): List<Book> =
  sortedWith(
    compareBy<Book, Long?>(directionAwareNullsLast(direction)) { positiveTimestamp(selector(it)) }
      .thenBy { it.title.lowercase(Locale.ROOT) }
      .thenBy { it.id },
  )

private fun List<Book>.toSeriesGroupKeys(seriesName: String?): List<SeriesGroupBookKey> =
  map { book ->
    val rawSeq = book.seriesSequence(seriesName)
    val seqValue = seriesSequenceValue(rawSeq)
    SeriesGroupBookKey(
      book = book,
      year = parsePublishedYear(book.publishedYear),
      seqValue = seqValue,
      isRange = seqValue != null && rawSeq?.contains('-') == true,
      titleLower = book.title.lowercase(Locale.ROOT),
    )
  }

private fun List<Book>.sortSeriesBooksBySequenceDesc(seriesName: String?): List<Book> =
  toSeriesGroupKeys(seriesName)
    .sortedWith(
      compareBy<SeriesGroupBookKey, Double?>(nullsLast(reverseOrder())) { it.seqValue }
        .thenBy { it.isRange }
        .thenBy { it.titleLower }
        .thenBy { it.book.id },
    ).map { it.book }

private fun List<Book>.sortSeriesBooksByPublishedYear(
  seriesName: String?,
  direction: LibraryOrderingDirection,
): List<Book> =
  toSeriesGroupKeys(seriesName)
    .sortedWith(
      compareBy<SeriesGroupBookKey, Int?>(directionAwareNullsLast(direction)) { it.year }
        .thenBy(nullsLast()) { it.seqValue }
        .thenBy { it.isRange }
        .thenBy { it.titleLower }
        .thenBy { it.book.id },
    ).map { it.book }

private fun List<Book>.sortSeriesBooksByTimestamp(
  seriesName: String?,
  direction: LibraryOrderingDirection,
  selector: (Book) -> Long?,
): List<Book> =
  toSeriesGroupKeys(seriesName)
    .sortedWith(
      compareBy<SeriesGroupBookKey, Long?>(directionAwareNullsLast(direction)) { positiveTimestamp(selector(it.book)) }
        .thenBy(nullsLast()) { it.seqValue }
        .thenBy { it.isRange }
        .thenBy { it.titleLower }
        .thenBy { it.book.id },
    ).map { it.book }
