package org.grakovne.lissen.logging

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SafExportFileSinkTest {
  @Test
  fun `nothing is pruned while the folder holds no more than the newest kept`() {
    assertEquals(emptyList<String>(), documentsToPrune(emptyList()))
    assertEquals(
      emptyList<String>(),
      documentsToPrune(
        listOf(
          "lissen_diagnostics_20261219_061500_000.zip",
          "lissen_diagnostics_20261219_121500_000.zip",
        ),
      ),
    )
  }

  @Test
  fun `only finished diagnostics bundles are pruned`() {
    assertEquals(
      emptyList<String>(),
      documentsToPrune(
        listOf(
          "lissen_diagnostics_20261219_121500_000.zip",
          "lissen_diagnostics_20261219_121500_00.zip",
          "holiday_photo.zip",
          "notes.txt",
          "lissen_diagnostics_20261219_121500_000.zip.part",
          "lissen_diagnostics_2025_archive.zip",
          "backup_lissen_diagnostics_20260101_000000_000.zip",
        ),
      ),
    )

    assertEquals(
      listOf("lissen_diagnostics_20261218_061500_000.zip"),
      documentsToPrune(
        listOf(
          "lissen_diagnostics_20261219_121500_000.zip",
          "holiday_photo.zip",
          "lissen_diagnostics_20261218_121500_000.zip",
          "lissen_diagnostics_20261218_061500_000.zip",
        ),
      ),
    )
  }

  @Test
  fun `the newest bundles are kept by the timestamp in the name`() {
    assertEquals(
      listOf(
        "lissen_diagnostics_20261218_121500_000.zip",
        "lissen_diagnostics_20261218_061500_000.zip",
      ),
      documentsToPrune(
        listOf(
          "lissen_diagnostics_20261218_121500_000.zip",
          "lissen_diagnostics_20261219_121500_000.zip",
          "lissen_diagnostics_20261218_061500_000.zip",
          "lissen_diagnostics_20261219_061500_000.zip",
        ),
      ),
    )
  }

  @Test
  fun `the bundle just uploaded is kept even when its timestamp sorts oldest`() {
    val justUploaded = "lissen_diagnostics_20261218_061500_000.zip"

    assertEquals(
      listOf("lissen_diagnostics_20261218_121500_000.zip"),
      documentsToPrune(
        listOf(
          justUploaded,
          "lissen_diagnostics_20261219_121500_000.zip",
          "lissen_diagnostics_20261219_061500_000.zip",
          "lissen_diagnostics_20261218_121500_000.zip",
        ),
        keepName = justUploaded,
      ),
    )
  }

  @Test
  fun `protecting an already newest bundle does not shrink the pruning`() {
    val newest = "lissen_diagnostics_20261219_121500_000.zip"

    assertEquals(
      listOf(
        "lissen_diagnostics_20261218_121500_000.zip",
        "lissen_diagnostics_20261218_061500_000.zip",
      ),
      documentsToPrune(
        listOf(
          newest,
          "lissen_diagnostics_20261219_061500_000.zip",
          "lissen_diagnostics_20261218_121500_000.zip",
          "lissen_diagnostics_20261218_061500_000.zip",
        ),
        keepName = newest,
      ),
    )
  }

  @Test
  fun `lissen-settings json and its staging files are never selected by documentsToPrune`() {
    assertEquals(
      listOf("lissen_diagnostics_20261218_061500_000.zip"),
      documentsToPrune(
        listOf(
          "lissen-settings.json",
          "lissen-settings.json.bak",
          "lissen-settings.json.part",
          "lissen_diagnostics_20261219_121500_000.zip",
          "lissen_diagnostics_20261219_061500_000.zip",
          "lissen_diagnostics_20261218_061500_000.zip",
        ),
      ),
    )
  }
}
