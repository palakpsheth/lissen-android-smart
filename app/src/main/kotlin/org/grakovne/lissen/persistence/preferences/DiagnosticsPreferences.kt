package org.grakovne.lissen.persistence.preferences

import androidx.annotation.Keep
import com.squareup.moshi.JsonClass
import kotlinx.coroutines.flow.Flow
import org.acra.ACRA
import org.grakovne.lissen.common.moshi
import javax.inject.Inject
import javax.inject.Singleton

@Keep
@JsonClass(generateAdapter = true)
data class ExportFolder(
  val uri: String,
  val name: String,
)

@Singleton
class DiagnosticsPreferences
  @Inject
  constructor(
    private val store: SecurePreferenceStore,
  ) {
    fun getAcraEnabled(): Boolean = store.getBoolean(ACRA.PREF_ENABLE_ACRA, false)

    fun saveAcraEnabled(enabled: Boolean) = store.putBoolean(ACRA.PREF_ENABLE_ACRA, enabled)

    fun isActivityLoggingEnabled(): Boolean = store.getBoolean(KEY_ACTIVITY_LOGGING, true)

    fun saveActivityLoggingEnabled(value: Boolean) = store.putBoolean(KEY_ACTIVITY_LOGGING, value)

    fun getExportFolder(): ExportFolder? =
      store
        .getString(KEY_EXPORT_FOLDER)
        ?.let { runCatching { moshi.adapter(ExportFolder::class.java).fromJson(it) }.getOrNull() }

    fun saveExportFolder(value: ExportFolder?) {
      val previousUri = getExportFolder()?.uri
      if (value == null || previousUri != value.uri) {
        store.remove(listOf(KEY_LAST_SUCCESSFUL_EXPORT_AT, KEY_LAST_EXPORT_AT))
      }
      when (value) {
        null -> store.remove(KEY_EXPORT_FOLDER)
        else -> store.putString(KEY_EXPORT_FOLDER, moshi.adapter(ExportFolder::class.java).toJson(value))
      }
    }

    /** Emits on every change, including the invalidation done by the export manager. */
    fun exportFolderFlow(): Flow<ExportFolder?> = store.asFlow(KEY_EXPORT_FOLDER) { getExportFolder() }

    fun isActiveSyncEnabled(): Boolean = store.getBoolean(KEY_ACTIVE_SYNC, false)

    fun saveActiveSyncEnabled(value: Boolean) = store.putBoolean(KEY_ACTIVE_SYNC, value)

    fun getLastExportAt(): Long = store.getString(KEY_LAST_EXPORT_AT)?.toLongOrNull() ?: 0L

    fun saveLastExportAt(value: Long) = store.putString(KEY_LAST_EXPORT_AT, value.toString())

    fun getLastSuccessfulExportAt(): Long = store.getString(KEY_LAST_SUCCESSFUL_EXPORT_AT)?.toLongOrNull() ?: 0L

    fun saveLastSuccessfulExportAt(value: Long) = store.putString(KEY_LAST_SUCCESSFUL_EXPORT_AT, value.toString())

    fun lastSuccessfulExportAtFlow(): Flow<Long> = store.asFlow(KEY_LAST_SUCCESSFUL_EXPORT_AT) { getLastSuccessfulExportAt() }

    companion object {
      private const val KEY_ACTIVITY_LOGGING = "activity_logging_enabled"
      private const val KEY_EXPORT_FOLDER = "export_folder"
      private const val KEY_ACTIVE_SYNC = "active_sync_enabled"
      private const val KEY_LAST_EXPORT_AT = "last_export_at"
      private const val KEY_LAST_SUCCESSFUL_EXPORT_AT = "last_successful_export_at"
    }
  }
