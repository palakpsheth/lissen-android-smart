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

    fun exportConfigFile(): File? =
      runCatching {
        File(context.cacheDir, FILE_CONFIG_NAME)
          .apply { writeText(adapter.toJson(backupManager.exportSettings())) }
      }.getOrNull()

    fun exportConfigToTempFile(): File {
      val tmpDir = File(context.noBackupFilesDir, EXPORT_TMP_DIR_NAME)
      if (!tmpDir.exists() && !tmpDir.mkdirs() && !tmpDir.isDirectory) {
        throw IOException("Unable to create config export temp directory")
      }
      tmpDir
        .listFiles { file ->
          file.isFile && file.name.startsWith(TEMP_FILE_PREFIX) && file.name.endsWith(TEMP_FILE_SUFFIX)
        }?.forEach { it.delete() }

      val tempFile = File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, tmpDir)
      try {
        tempFile.writeText(adapter.toJson(backupManager.exportSettings()))
        return tempFile
      } catch (ex: Exception) {
        tempFile.delete()
        throw ex
      }
    }

    fun importConfig(json: String): Boolean =
      runCatching { adapter.fromJson(json) }
        .getOrNull()
        ?.also(backupManager::importSettings)
        ?.let { true }
        ?: false

    companion object {
      const val FILE_CONFIG_NAME = "lissen-settings.json"
      private const val EXPORT_TMP_DIR_NAME = "export_tmp"
      private const val TEMP_FILE_PREFIX = "lissen_config_"
      private const val TEMP_FILE_SUFFIX = ".json"
    }
  }
