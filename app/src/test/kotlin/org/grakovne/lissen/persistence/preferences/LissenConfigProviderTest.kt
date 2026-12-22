package org.grakovne.lissen.persistence.preferences

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LissenConfigProviderTest {
  private val context = mockk<Context>(relaxed = true)
  private val backupManager = mockk<SettingsBackupManager>(relaxed = true)
  private lateinit var provider: LissenConfigProvider

  @BeforeEach
  fun setup() {
    provider = LissenConfigProvider(context, backupManager)
  }

  @Nested
  inner class Export {
    @Test
    fun `exportConfigFile writes serialized settings to cache`(
      @TempDir cacheDir: File,
    ) {
      every { context.cacheDir } returns cacheDir
      every { backupManager.exportSettings() } returns SettingsBackup(colorScheme = "DARK", playbackSpeed = 1.5f)

      val file = provider.exportConfigFile()

      assertNotNull(file)
      val json = file!!.readText()
      assertTrue(json.contains("\"colorScheme\":\"DARK\""))
      assertTrue(json.contains("\"playbackSpeed\":1.5"))
    }

    @Test
    fun `exportConfigToTempFile writes into noBackupFilesDir export_tmp outside cacheDir and sweeps stale temp files`(
      @TempDir rootDir: File,
    ) {
      val cacheDir = File(rootDir, "cache").apply { mkdirs() }
      val noBackupDir = File(rootDir, "no_backup").apply { mkdirs() }
      val exportTmpDir = File(noBackupDir, "export_tmp").apply { mkdirs() }
      val staleTemp = File(exportTmpDir, "lissen_config_stale123.json").apply { writeText("stale") }
      val unrelatedFile = File(exportTmpDir, "keep.txt").apply { writeText("keep") }

      every { context.cacheDir } returns cacheDir
      every { context.noBackupFilesDir } returns noBackupDir
      every { backupManager.exportSettings() } returns SettingsBackup(colorScheme = "BLACK", playbackSpeed = 1.25f)

      val exported = provider.exportConfigToTempFile()

      assertTrue(exported.isFile)
      assertEquals(exportTmpDir.canonicalPath, exported.parentFile?.canonicalPath)
      assertTrue(exported.name.startsWith("lissen_config_"))
      assertTrue(exported.name.endsWith(".json"))
      assertFalse(staleTemp.exists())
      assertTrue(unrelatedFile.exists())
      assertEquals(emptyList<File>(), cacheDir.listFiles()?.toList().orEmpty())

      val json = exported.readText()
      assertTrue(json.contains("\"colorScheme\":\"BLACK\""))
      assertTrue(json.contains("\"playbackSpeed\":1.25"))
      assertEquals("lissen-settings.json", LissenConfigProvider.FILE_CONFIG_NAME)
    }

    @Test
    fun `exportConfigToTempFile deletes partial temp file and rethrows when serialization fails`(
      @TempDir noBackupDir: File,
    ) {
      every { context.noBackupFilesDir } returns noBackupDir
      every { backupManager.exportSettings() } throws IllegalStateException("prefs read failure")

      val failure = assertThrows(IllegalStateException::class.java) { provider.exportConfigToTempFile() }

      assertEquals("prefs read failure", failure.message)
      val leftovers = File(noBackupDir, "export_tmp").listFiles()?.toList().orEmpty()
      assertEquals(emptyList<File>(), leftovers)
    }

    @Test
    fun `clearTempFiles sweeps lissen_config temp files while preserving unrelated files`(
      @TempDir noBackupDir: File,
    ) {
      val exportTmpDir = File(noBackupDir, "export_tmp").apply { mkdirs() }
      val temp1 = File(exportTmpDir, "lissen_config_1.json").apply { writeText("{}") }
      val temp2 = File(exportTmpDir, "lissen_config_2.json").apply { writeText("{}") }
      val unrelated = File(exportTmpDir, "other.txt").apply { writeText("keep") }
      every { context.noBackupFilesDir } returns noBackupDir

      provider.clearTempFiles()

      assertFalse(temp1.exists())
      assertFalse(temp2.exists())
      assertTrue(unrelated.exists())
    }
  }

  @Nested
  inner class Import {
    @Test
    fun `importConfig parses valid json with optional UTF-8 BOM and imports it`() {
      val result = provider.importConfig("\uFEFF{\"schemaVersion\":1,\"colorScheme\":\"DARK\"}")

      assertTrue(result)
      verify { backupManager.importSettings(match { it.colorScheme == "DARK" }) }
    }

    @Test
    fun `importConfig passes the nested rewind on pause settings through`() {
      provider.importConfig("""{"schemaVersion":1,"rewindOnPause":{"enabled":true,"seconds":10}}""")

      verify { backupManager.importSettings(match { it.rewindOnPause == RewindOnPauseSettings(enabled = true, seconds = 10) }) }
    }

    @Test
    fun `a backup from a release without the setting leaves it alone`() {
      provider.importConfig("""{"schemaVersion":1}""")

      verify { backupManager.importSettings(match { it.rewindOnPause == null }) }
    }

    @Test
    fun `importConfig returns false for malformed json`() {
      val result = provider.importConfig("not valid json")

      assertFalse(result)
      verify(exactly = 0) { backupManager.importSettings(any()) }
    }

    @Test
    fun `importConfig returns false for json that does not match the schema`() {
      val result = provider.importConfig("""{"schemaVersion":"not-a-number"}""")

      assertFalse(result)
      verify(exactly = 0) { backupManager.importSettings(any()) }
    }

    @Test
    fun `importConfig returns false for empty string`() {
      val result = provider.importConfig("")

      assertFalse(result)
      verify(exactly = 0) { backupManager.importSettings(any()) }
    }
  }
}
