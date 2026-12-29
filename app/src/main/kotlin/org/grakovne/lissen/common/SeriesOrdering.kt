package org.grakovne.lissen.common

import org.grakovne.lissen.domain.Book
import java.util.Locale

private val SEQUENCE_VALUE = Regex("""^(\d+(?:\.\d+)?)(?:-\d+(?:\.\d+)?)?$""")

fun seriesSequenceValue(sequence: String?): Double? {
  val trimmed = sequence?.trim() ?: return null
  val match = SEQUENCE_VALUE.matchEntire(trimmed) ?: return null
  return match.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() }
}

private fun seriesSequenceMatcher(seriesName: String?): Regex? =
  seriesName
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { Regex("(?:^|, )${Regex.escape(it)} #([^,]+)", RegexOption.IGNORE_CASE) }

private fun sequenceOf(
  book: Book,
  matcher: Regex?,
): String? {
  val line = book.series ?: return null
  // a book in several series has a line like "Ryanverse #7, Jack Ryan #6"
  val sequence =
    when (matcher) {
      null -> parseSeriesLabels(line).lastOrNull { it.sequence != null }?.sequence
      else -> matcher.find(line)?.groupValues?.get(1)
    }
  return sequence?.trim()?.takeIf { it.isNotEmpty() }
}

fun Book.seriesSequence(seriesName: String? = null): String? = sequenceOf(this, seriesSequenceMatcher(seriesName))

fun List<Book>.sortedBySeriesPosition(seriesName: String? = null): List<Book> {
  val matcher = seriesSequenceMatcher(seriesName)
  return map { book ->
    val rawSeq = sequenceOf(book, matcher)
    val value = seriesSequenceValue(rawSeq)
    Triple(book, value, value != null && rawSeq?.contains('-') == true)
  }.sortedWith(
    compareBy<Triple<Book, Double?, Boolean>, Double?>(nullsLast()) { it.second }
      .thenBy { it.third }
      .thenBy { it.first.title.lowercase(Locale.ROOT) }
      .thenBy { it.first.id },
  ).map { it.first }
}
