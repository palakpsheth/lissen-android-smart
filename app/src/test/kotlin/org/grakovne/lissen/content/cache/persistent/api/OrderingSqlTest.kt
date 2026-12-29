package org.grakovne.lissen.content.cache.persistent.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OrderingSqlTest {
  @Test
  fun `maps every library ordering option to its own column`() {
    assertEquals("title", resolveOrderField("title"))
    assertEquals("author", resolveOrderField("author"))
    assertEquals("year", resolveOrderField("year"))
    assertEquals("createdAt", resolveOrderField("createdAt"))
    assertEquals("updatedAt", resolveOrderField("updatedAt"))
  }

  @Test
  fun `falls back to title for unknown fields`() {
    assertEquals("title", resolveOrderField("duration"))
    assertEquals("title", resolveOrderField("nonsense"))
  }

  @Test
  fun `normalizes direction and rejects garbage`() {
    assertEquals("ASC", resolveOrderDirection("asc"))
    assertEquals("DESC", resolveOrderDirection("desc"))
    assertEquals("ASC", resolveOrderDirection("sideways"))
  }

  @Test
  fun `validYearSqlExpr trims ASCII whitespace including tabs and newlines and rejects invalid years`() {
    val expr = validYearSqlExpr("b.year")
    val trimmed = "LTRIM(b.year, ' ' || char(9) || char(10) || char(13))"
    assertTrue(expr.contains("$trimmed GLOB '[0-9]*'"))
    assertTrue(expr.contains("NOT ($trimmed GLOB '[0-9][0-9][0-9][0-9][0-9]*')"))
    assertTrue(expr.contains("NOT ($trimmed GLOB '[0-9][A-Za-z]*')"))
    assertTrue(expr.contains("CAST($trimmed AS INTEGER) BETWEEN 1 AND 9999"))
  }

  @Test
  fun `buildOrderByClause adds title tie-breaker for author and nulls-last guard for year`() {
    assertEquals(
      "b.author COLLATE NOCASE DESC, b.title COLLATE NOCASE DESC",
      buildOrderByClause(columnPrefix = "b.", field = "author", direction = "desc"),
    )

    val yearAsc = buildOrderByClause(columnPrefix = "b.", field = "year", direction = "asc")
    assertTrue(yearAsc.startsWith("CASE WHEN "))
    assertTrue(yearAsc.contains("IS NOT NULL THEN 0 ELSE 1 END ASC"))
    assertTrue(yearAsc.endsWith(" ASC, b.title COLLATE NOCASE ASC"))

    val yearDesc = buildOrderByClause(columnPrefix = "", field = "year", direction = "DESC")
    assertTrue(yearDesc.contains("IS NOT NULL THEN 0 ELSE 1 END ASC"))
    assertTrue(yearDesc.endsWith(" DESC, title COLLATE NOCASE ASC"))

    assertEquals(
      "addedAt DESC",
      buildOrderByClause(columnPrefix = "", field = "createdAt", direction = "DESC", createdAtColumn = "addedAt"),
    )
  }
}
