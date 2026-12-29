package org.grakovne.lissen.content.cache.persistent.api

fun resolveOrderField(field: String): String =
  when (field) {
    "author", "year", "createdAt", "updatedAt" -> field
    else -> "title"
  }

fun resolveOrderDirection(direction: String): String =
  when (direction.uppercase()) {
    "ASC", "DESC" -> direction.uppercase()
    else -> "ASC"
  }

fun validYearSqlExpr(columnRef: String): String {
  val trimmed = "LTRIM($columnRef, ' ' || char(9) || char(10) || char(13))"
  return buildString {
    append("CASE WHEN $columnRef IS NOT NULL ")
    append("AND $trimmed GLOB '[0-9]*' ")
    append("AND NOT ($trimmed GLOB '[0-9][0-9][0-9][0-9][0-9]*') ")
    append("AND NOT ($trimmed GLOB '[0-9][A-Za-z]*') ")
    append("AND NOT ($trimmed GLOB '[0-9][0-9][A-Za-z]*') ")
    append("AND NOT ($trimmed GLOB '[0-9][0-9][0-9][A-Za-z]*') ")
    append("AND NOT ($trimmed GLOB '[0-9][0-9][0-9][0-9][A-Za-z]*') ")
    append("AND CAST($trimmed AS INTEGER) BETWEEN 1 AND 9999 ")
    append("THEN CAST($trimmed AS INTEGER) END")
  }
}

fun buildOrderByClause(
  columnPrefix: String,
  field: String,
  direction: String,
  createdAtColumn: String = "createdAt",
): String {
  val p = columnPrefix
  val resolved = resolveOrderField(field)
  val dir = resolveOrderDirection(direction)

  return when (resolved) {
    "author" -> {
      "${p}author COLLATE NOCASE $dir, ${p}title COLLATE NOCASE $dir"
    }

    "year" -> {
      val yearExpr = validYearSqlExpr("${p}year")
      "CASE WHEN $yearExpr IS NOT NULL THEN 0 ELSE 1 END ASC, $yearExpr $dir, ${p}title COLLATE NOCASE ASC"
    }

    "createdAt" -> {
      "${p}$createdAtColumn $dir"
    }

    "title" -> {
      "${p}title COLLATE NOCASE $dir"
    }

    else -> {
      "${p}$resolved $dir"
    }
  }
}
