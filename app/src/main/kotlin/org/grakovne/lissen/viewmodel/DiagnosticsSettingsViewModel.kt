package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.logging.LissenLogProvider
import org.grakovne.lissen.logging.LogExportManager
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import timber.log.Timber
import java.io.File
import javax.inject.Inject

@HiltViewModel
class DiagnosticsSettingsViewModel
  @Inject
  constructor(
    private val diagnostics: DiagnosticsPreferences,
    private val logProvider: LissenLogProvider,
    private val configProvider: LissenConfigProvider,
    private val exportManager: LogExportManager,
  ) : ViewModel() {
    private val _crashReporting = MutableStateFlow(diagnostics.getAcraEnabled())
    val crashReporting: StateFlow<Boolean> = _crashReporting.asStateFlow()

    private val _activityLoggingEnabled = MutableStateFlow(diagnostics.isActivityLoggingEnabled())
    val activityLoggingEnabled: StateFlow<Boolean> = _activityLoggingEnabled.asStateFlow()
    val activityLoggingEnabledOnStart: Boolean = diagnostics.isActivityLoggingEnabled()

    private val initialExportFolder = diagnostics.getExportFolder()

    private val _exportFolderName = MutableStateFlow(initialExportFolder?.name)
    val exportFolderName: StateFlow<String?> = _exportFolderName.asStateFlow()

    private val _exportFolderUri = MutableStateFlow(initialExportFolder?.uri)
    val exportFolderUri: StateFlow<String?> = _exportFolderUri.asStateFlow()

    private val _activeSyncEnabled = MutableStateFlow(diagnostics.isActiveSyncEnabled())
    val activeSyncEnabled: StateFlow<Boolean> = _activeSyncEnabled.asStateFlow()

    private val _uploadState = MutableStateFlow<ExportResult?>(null)
    val uploadState: StateFlow<ExportResult?> = _uploadState.asStateFlow()

    init {
      // the export manager clears a revoked folder; the screen must follow that invalidation
      viewModelScope.launch {
        diagnostics.exportFolderFlow().collect { folder ->
          _exportFolderName.value = folder?.name
          _exportFolderUri.value = folder?.uri
        }
      }
    }

    fun preferCrashReporting(value: Boolean) {
      Timber.d("User action: preferCrashReporting $value")
      _crashReporting.value = value
      diagnostics.saveAcraEnabled(value)
    }

    fun preferActivityLoggingEnabled(value: Boolean) {
      Timber.d("User action: preferActivityLoggingEnabled $value")
      _activityLoggingEnabled.value = value
      if (value) logProvider.enableLogging() else logProvider.disableLogging()
    }

    fun selectExportFolder(
      uri: String,
      displayName: String,
    ) {
      Timber.d("User action: selectExportFolder")
      diagnostics.saveExportFolder(ExportFolder(uri = uri, name = displayName))
      _exportFolderName.value = displayName
      _exportFolderUri.value = uri
    }

    fun clearExportFolder() {
      Timber.d("User action: clearExportFolder")
      diagnostics.saveExportFolder(null)
      _exportFolderName.value = null
      _exportFolderUri.value = null
    }

    /** Applies a resolved display name only when the user has not picked another folder meanwhile. */
    fun updateExportFolderName(
      uri: String,
      name: String,
    ) {
      // the persisted folder, not the cached flow: the export manager may have revoked it on IO
      if (diagnostics.getExportFolder()?.uri != uri) return
      diagnostics.saveExportFolder(ExportFolder(uri = uri, name = name))
    }

    fun setActiveSyncEnabled(value: Boolean) {
      Timber.d("User action: setActiveSyncEnabled $value")
      _activeSyncEnabled.value = value
      diagnostics.saveActiveSyncEnabled(value)
    }

    fun uploadNow() {
      Timber.d("User action: uploadNow")
      viewModelScope.launch {
        _uploadState.value =
          runCatching { exportManager.export() }
            .getOrElse { ex ->
              if (ex is CancellationException) throw ex
              // an unexpected provider or preferences exception must never crash the app
              Timber.w(ex, "Upload failed")
              ExportResult.Failure(ex.message ?: "Unable to export the logs")
            }
      }
    }

    fun clearUploadState() {
      _uploadState.value = null
    }

    fun provideLogArchive(): File? = logProvider.archiveLogFile()

    fun provideConfigArchive(): File? {
      Timber.d("User action: provideConfigArchive")
      return configProvider.exportConfigFile()
    }

    fun importSettingsJson(json: String): Boolean {
      Timber.d("User action: importSettingsJson")
      return configProvider.importConfig(json)
    }
  }
