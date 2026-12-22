package org.grakovne.lissen.persistence.preferences

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.grakovne.lissen.common.moshi
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LissenConfigProvider
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val backupManager: SettingsBackupManager,
  ) {
    private val adapter = moshi.adapter(SettingsBackup::class.java)
    private val tempFileLock = Any()

    fun exportConfigFile(): File? =
      runCatching {
        File(context.cacheDir, FILE_CONFIG_NAME)
          .apply { writeText(adapter.toJson(backupManager.exportSettings())) }
      }.getOrNull()

    /**
     * Stages a fresh configuration backup under `noBackupFilesDir/export_tmp` (outside
     * `FileProvider` `cacheDir` paths and cloud backup). Callers are serialized by
     * `LogExportManager`'s single-flight mutex; [tempFileLock] guards `export_tmp` sweeps.
     */
    internal fun exportConfigToTempFile(): File =
      synchronized(tempFileLock) {
        val tmpDir = File(context.noBackupFilesDir, EXPORT_TMP_DIR_NAME)
        if (!tmpDir.exists() && !tmpDir.mkdirs() && !tmpDir.isDirectory) {
          throw IOException("Unable to create config export temp directory")
        }
        sweepTempFilesLocked(tmpDir)

        val tempFile = File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, tmpDir)
        try {
          tempFile.writeText(adapter.toJson(backupManager.exportSettings()))
          tempFile
        } catch (ex: Exception) {
          tempFile.delete()
          throw ex
        }
      }

    internal fun clearTempFiles() =
      synchronized(tempFileLock) {
        val tmpDir = File(context.noBackupFilesDir, EXPORT_TMP_DIR_NAME)
        if (tmpDir.isDirectory) {
          sweepTempFilesLocked(tmpDir)
        }
      }

    private fun sweepTempFilesLocked(tmpDir: File) {
      tmpDir
        .listFiles { file ->
          file.isFile && file.name.startsWith(TEMP_FILE_PREFIX) && file.name.endsWith(TEMP_FILE_SUFFIX)
        }?.forEach { it.delete() }
    }

    fun importConfig(json: String): Boolean =
      runCatching { adapter.fromJson(json.removePrefix(UTF8_BOM)) }
        .getOrNull()
        ?.also(backupManager::importSettings)
        ?.let { true }
        ?: false

    companion object {
      const val FILE_CONFIG_NAME = "lissen-settings.json"
      private const val EXPORT_TMP_DIR_NAME = "export_tmp"
      private const val TEMP_FILE_PREFIX = "lissen_config_"
      private const val TEMP_FILE_SUFFIX = ".json"
      private const val UTF8_BOM = "\uFEFF"
    }
  }
