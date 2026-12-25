package org.grakovne.lissen.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class BackupRulesTest {
  @Test
  fun `backup_rules excludes local cache sqlite files`() {
    val document = parseXml("src/main/res/xml/backup_rules.xml")
    val root = document.documentElement
    assertEquals("full-backup-content", root.tagName)

    val excludedDatabases = excludedDatabasePaths(root)
    for (expected in REQUIRED_DATABASE_EXCLUSIONS) {
      assertTrue(
        expected in excludedDatabases,
        "backup_rules.xml missing database exclusion for $expected",
      )
    }
  }

  @Test
  fun `data_extraction_rules excludes local cache sqlite files for cloud backup and device transfer`() {
    val document = parseXml("src/main/res/xml/data_extraction_rules.xml")

    for (sectionTag in listOf("cloud-backup", "device-transfer")) {
      val sections = document.getElementsByTagName(sectionTag)
      assertEquals(1, sections.length, "data_extraction_rules.xml must contain a single <$sectionTag> block")
      val excludedDatabases = excludedDatabasePaths(sections.item(0) as Element)
      for (expected in REQUIRED_DATABASE_EXCLUSIONS) {
        assertTrue(
          expected in excludedDatabases,
          "data_extraction_rules.xml <$sectionTag> missing database exclusion for $expected",
        )
      }
    }
  }

  private fun parseXml(path: String): Document {
    val factory =
      DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
      }
    return factory.newDocumentBuilder().parse(File(path))
  }

  private fun excludedDatabasePaths(container: Element): Set<String> {
    val nodes = container.getElementsByTagName("exclude")
    return (0 until nodes.length)
      .asSequence()
      .map { nodes.item(it) as Element }
      .filter { it.getAttribute("domain") == "database" }
      .map { it.getAttribute("path") }
      .toSet()
  }

  private companion object {
    val REQUIRED_DATABASE_EXCLUSIONS =
      listOf(
        "lissen_local_cache_storage",
        "lissen_local_cache_storage-wal",
        "lissen_local_cache_storage-shm",
        "lissen_local_cache_storage-journal",
      )
  }
}
