package org.grakovne.lissen.common

import java.util.Locale

data class SeriesLabel(
  val name: String,
  val sequence: String?,
)

private val LABELED_SEGMENT = Regex("""(.+?)\s+#([^\s,]+)(?:,\s+|$)""")

fun parseSeriesLabels(
  raw: String?,
  knownSeriesNames: Set<String> = emptySet(),
): List<SeriesLabel> {
  val trimmed = raw?.trim().orEmpty()
  if (trimmed.isEmpty()) return emptyList()
  val knownLower =
    knownSeriesNames
      .asSequence()
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) }

  val matches = LABELED_SEGMENT.findAll(trimmed).toList()
  if (matches.isEmpty()) return splitUnnumberedKnownSeries(trimmed, knownLower)

  val labels = mutableListOf<SeriesLabel>()
  for (match in matches) {
    labels += splitKnownSeriesPrefixes(match.groupValues[1].trim(), match.groupValues[2].trim(), knownLower)
  }

  val tail =
    trimmed
      .substring(matches.last().range.last + 1)
      .trim()
      .removePrefix(",")
      .trim()
  if (tail.isNotEmpty()) {
    labels += splitUnnumberedKnownSeries(tail, knownLower)
  }
  return labels
}

private fun splitKnownSeriesPrefixes(
  segmentName: String,
  sequence: String,
  knownLower: Set<String>,
): List<SeriesLabel> {
  if (knownLower.isEmpty() || !segmentName.contains(", ") || segmentName.lowercase(Locale.ROOT) in knownLower) {
    return listOf(SeriesLabel(segmentName, sequence))
  }

  val result = mutableListOf<SeriesLabel>()
  var remaining = segmentName
  while (remaining.contains(", ") && remaining.lowercase(Locale.ROOT) !in knownLower) {
    val parts = remaining.split(", ")
    val matchedPrefixCount = findLongestKnownPrefixCount(parts, knownLower) ?: break
    val prefix = parts.subList(0, matchedPrefixCount).joinToString(", ").trim()
    val rest = parts.subList(matchedPrefixCount, parts.size).joinToString(", ").trim()
    if (prefix.isEmpty() || rest.isEmpty()) break
    result += SeriesLabel(prefix, null)
    remaining = rest
  }
  result += SeriesLabel(remaining, sequence)
  return result
}

private fun splitUnnumberedKnownSeries(
  segmentName: String,
  knownLower: Set<String>,
): List<SeriesLabel> {
  if (knownLower.isEmpty() || !segmentName.contains(", ") || segmentName.lowercase(Locale.ROOT) in knownLower) {
    return listOf(SeriesLabel(segmentName, null))
  }

  val result = mutableListOf<SeriesLabel>()
  var remaining = segmentName
  while (remaining.contains(", ") && remaining.lowercase(Locale.ROOT) !in knownLower) {
    val parts = remaining.split(", ")
    val matchedPrefixCount = findLongestKnownPrefixCount(parts, knownLower) ?: break
    val prefix = parts.subList(0, matchedPrefixCount).joinToString(", ").trim()
    val rest = parts.subList(matchedPrefixCount, parts.size).joinToString(", ").trim()
    if (prefix.isEmpty() || rest.isEmpty()) break
    result += SeriesLabel(prefix, null)
    remaining = rest
  }

  return if (result.isNotEmpty() && remaining.lowercase(Locale.ROOT) in knownLower) {
    result + SeriesLabel(remaining, null)
  } else {
    listOf(SeriesLabel(segmentName, null))
  }
}

private fun findLongestKnownPrefixCount(
  parts: List<String>,
  knownLower: Set<String>,
): Int? {
  for (count in (parts.size - 1) downTo 1) {
    val candidate = parts.subList(0, count).joinToString(", ").trim()
    if (candidate.lowercase(Locale.ROOT) in knownLower) {
      return count
    }
  }
  return null
}
