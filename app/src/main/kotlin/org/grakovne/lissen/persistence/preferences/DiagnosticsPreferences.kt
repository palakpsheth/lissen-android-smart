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
    private val folderLock = Any()

    fun getAcraEnabled(): Boolean = store.getBoolean(ACRA.PREF_ENABLE_ACRA, false)

    fun saveAcraEnabled(enabled: Boolean) = store.putBoolean(ACRA.PREF_ENABLE_ACRA, enabled)

    fun isActivityLoggingEnabled(): Boolean = store.getBoolean(KEY_ACTIVITY_LOGGING, true)

    fun saveActivityLoggingEnabled(value: Boolean) = store.putBoolean(KEY_ACTIVITY_LOGGING, value)

    fun getExportFolder(): ExportFolder? =
      synchronized(folderLock) {
        readExportFolderLocked()
      }

    fun saveExportFolder(value: ExportFolder?) =
      synchronized(folderLock) {
        saveExportFolderLocked(value)
      }

    /** Emits on every change, including the invalidation done by the export manager. */
    fun exportFolderFlow(): Flow<ExportFolder?> = store.asFlow(KEY_EXPORT_FOLDER) { getExportFolder() }

    fun isActiveSyncEnabled(): Boolean = store.getBoolean(KEY_ACTIVE_SYNC, false)

    fun saveActiveSyncEnabled(value: Boolean) = store.putBoolean(KEY_ACTIVE_SYNC, value)

    fun getLastExportAt(): Long =
      synchronized(folderLock) {
        store.getString(KEY_LAST_EXPORT_AT)?.toLongOrNull() ?: 0L
      }

    fun saveLastExportAt(value: Long) =
      synchronized(folderLock) {
        store.putString(KEY_LAST_EXPORT_AT, value.toString())
      }

    fun getLastSuccessfulExportAt(): Long =
      synchronized(folderLock) {
        store.getString(KEY_LAST_SUCCESSFUL_EXPORT_AT)?.toLongOrNull() ?: 0L
      }

    fun saveLastSuccessfulExportAt(value: Long) =
      synchronized(folderLock) {
        store.putString(KEY_LAST_SUCCESSFUL_EXPORT_AT, value.toString())
      }

    fun lastSuccessfulExportAtFlow(): Flow<Long> = store.asFlow(KEY_LAST_SUCCESSFUL_EXPORT_AT) { getLastSuccessfulExportAt() }

    fun recordSuccessfulExportIfUriMatches(
      expectedUri: String,
      completedAt: Long,
    ): Boolean =
      synchronized(folderLock) {
        if (readExportFolderLocked()?.uri != expectedUri) return@synchronized false
        store.putString(KEY_LAST_EXPORT_AT, completedAt.toString())
        store.putString(KEY_LAST_SUCCESSFUL_EXPORT_AT, completedAt.toString())
        true
      }

    fun recordAttemptIfUriMatches(
      expectedUri: String,
      attemptedAt: Long,
    ): Boolean =
      synchronized(folderLock) {
        if (readExportFolderLocked()?.uri != expectedUri) return@synchronized false
        store.putString(KEY_LAST_EXPORT_AT, attemptedAt.toString())
        true
      }

    fun clearExportFolderIfUriMatches(expectedUri: String): Boolean =
      synchronized(folderLock) {
        if (readExportFolderLocked()?.uri != expectedUri) return@synchronized false
        saveExportFolderLocked(null)
        true
      }

    fun updateExportFolderNameIfUriMatches(
      expectedUri: String,
      displayName: String,
    ): Boolean =
      synchronized(folderLock) {
        if (readExportFolderLocked()?.uri != expectedUri) return@synchronized false
        saveExportFolderLocked(ExportFolder(uri = expectedUri, name = displayName))
        true
      }

    private fun readExportFolderLocked(): ExportFolder? =
      store
        .getString(KEY_EXPORT_FOLDER)
        ?.let { runCatching { moshi.adapter(ExportFolder::class.java).fromJson(it) }.getOrNull() }

    private fun saveExportFolderLocked(value: ExportFolder?) {
      val previousUri = readExportFolderLocked()?.uri
      if (value == null || previousUri != value.uri) {
        store.remove(listOf(KEY_LAST_SUCCESSFUL_EXPORT_AT, KEY_LAST_EXPORT_AT))
      }
      when (value) {
        null -> store.remove(KEY_EXPORT_FOLDER)
        else -> store.putString(KEY_EXPORT_FOLDER, moshi.adapter(ExportFolder::class.java).toJson(value))
      }
    }

    companion object {
      private const val KEY_ACTIVITY_LOGGING = "activity_logging_enabled"
      private const val KEY_EXPORT_FOLDER = "export_folder"
      private const val KEY_ACTIVE_SYNC = "active_sync_enabled"
      private const val KEY_LAST_EXPORT_AT = "last_export_at"
      private const val KEY_LAST_SUCCESSFUL_EXPORT_AT = "last_successful_export_at"
    }
  }
