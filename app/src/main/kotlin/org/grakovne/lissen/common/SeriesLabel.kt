package org.grakovne.lissen.common

data class SeriesLabel(
  val name: String,
  val sequence: String?,
)

private val LABELED_SEGMENT = Regex("""(.+?)\s+#([^\s,]+)(?:,\s+|$)""")

fun parseSeriesLabels(raw: String?): List<SeriesLabel> {
  val trimmed = raw?.trim().orEmpty()
  if (trimmed.isEmpty()) return emptyList()
  val matches = LABELED_SEGMENT.findAll(trimmed).toList()
  if (matches.isEmpty()) return listOf(SeriesLabel(trimmed, null))
  val labels =
    matches
      .map { SeriesLabel(it.groupValues[1].trim(), it.groupValues[2].trim()) }
      .toMutableList()
  val tail =
    trimmed
      .substring(matches.last().range.last + 1)
      .trim()
      .removePrefix(",")
      .trim()
  if (tail.isNotEmpty()) {
    labels += SeriesLabel(tail, null)
  }
  return labels
}
