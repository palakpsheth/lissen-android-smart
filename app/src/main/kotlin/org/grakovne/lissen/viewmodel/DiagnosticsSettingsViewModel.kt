package org.grakovne.lissen.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.logging.LissenLogProvider
import org.grakovne.lissen.logging.LogExportManager
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.ui.screens.settings.advanced.readBoundedUtf8Text
import timber.log.Timber
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Named

@HiltViewModel
class DiagnosticsSettingsViewModel
  @Inject
  constructor(
    private val diagnostics: DiagnosticsPreferences,
    private val logProvider: LissenLogProvider,
    private val configProvider: LissenConfigProvider,
    private val exportManager: LogExportManager,
    @param:Named("logExportScope") private val cleanupScope: CoroutineScope,
  ) : ViewModel() {
    internal constructor(
      diagnostics: DiagnosticsPreferences,
      logProvider: LissenLogProvider,
      configProvider: LissenConfigProvider,
      exportManager: LogExportManager,
    ) : this(
      diagnostics = diagnostics,
      logProvider = logProvider,
      configProvider = configProvider,
      exportManager = exportManager,
      cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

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

    private val _lastSuccessfulExportAt = MutableStateFlow(diagnostics.getLastSuccessfulExportAt())
    val lastSuccessfulExportAt: StateFlow<Long> = _lastSuccessfulExportAt.asStateFlow()

    private val _activeSyncEnabled = MutableStateFlow(diagnostics.isActiveSyncEnabled())
    val activeSyncEnabled: StateFlow<Boolean> = _activeSyncEnabled.asStateFlow()

    val isUploading: StateFlow<Boolean> = exportManager.isExporting

    private val _uploadState = MutableStateFlow<ExportResult?>(null)
    val uploadState: StateFlow<ExportResult?> = _uploadState.asStateFlow()

    private val _configExportState = MutableStateFlow<ExportResult?>(null)
    val configExportState: StateFlow<ExportResult?> = _configExportState.asStateFlow()

    private val _importSucceeded = MutableStateFlow(false)
    val importSucceeded: StateFlow<Boolean> = _importSucceeded.asStateFlow()

    private val _importFailed = MutableStateFlow(false)
    val importFailed: StateFlow<Boolean> = _importFailed.asStateFlow()

    init {
      // the export manager clears a revoked folder; the screen must follow that invalidation
      viewModelScope.launch {
        diagnostics.exportFolderFlow().collect { folder ->
          _exportFolderName.value = folder?.name
          _exportFolderUri.value = folder?.uri
        }
      }
      viewModelScope.launch {
        diagnostics.lastSuccessfulExportAtFlow().collect { timestamp ->
          _lastSuccessfulExportAt.value = timestamp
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
      val uriChanged = _exportFolderUri.value != uri
      diagnostics.saveExportFolder(ExportFolder(uri = uri, name = displayName))
      _exportFolderName.value = displayName
      _exportFolderUri.value = uri
      if (uriChanged) {
        _lastSuccessfulExportAt.value = 0L
      }
    }

    fun clearExportFolder() {
      Timber.d("User action: clearExportFolder")
      diagnostics.saveExportFolder(null)
      configProvider.clearTempFiles()
      _exportFolderName.value = null
      _exportFolderUri.value = null
      _lastSuccessfulExportAt.value = 0L
    }

    /** Applies a resolved display name only when the user has not picked another folder meanwhile. */
    fun updateExportFolderName(
      uri: String,
      name: String,
    ) {
      // atomic persisted-URI check: the export manager may have revoked it concurrently on IO
      diagnostics.updateExportFolderNameIfUriMatches(uri, name)
    }

    fun onDocumentPickerOpened() {
      exportManager.setDocumentPickerOpen(true)
    }

    fun onDocumentPickerClosed() {
      exportManager.setDocumentPickerOpen(false)
    }

    fun releaseGrantWhenIdle(releaseAction: () -> Unit) {
      cleanupScope.launch {
        exportManager.isExporting.first { !it }
        releaseAction()
      }
    }

    fun setActiveSyncEnabled(value: Boolean) {
      Timber.d("User action: setActiveSyncEnabled $value")
      _activeSyncEnabled.value = value
      diagnostics.saveActiveSyncEnabled(value)
    }

    fun uploadNow() {
      Timber.d("User action: uploadNow")
      runExport(
        target = _uploadState,
        failureLog = "Upload failed",
        fallbackMessage = "Unable to export the logs",
        block = { exportManager.export() },
      )
    }

    fun clearUploadState() {
      _uploadState.value = null
    }

    fun exportConfigToFolder() {
      Timber.d("User action: exportConfigToFolder")
      runExport(
        target = _configExportState,
        failureLog = "Config export failed",
        fallbackMessage = "Unable to export the configuration",
        block = exportManager::exportConfig,
      )
    }

    fun clearConfigExportState() {
      _configExportState.value = null
    }

    private fun runExport(
      target: MutableStateFlow<ExportResult?>,
      failureLog: String,
      fallbackMessage: String,
      block: suspend () -> ExportResult,
    ) {
      viewModelScope.launch {
        target.value =
          runCatching { block() }
            .getOrElse { ex ->
              if (ex is CancellationException) throw ex
              // an unexpected provider or preferences exception must never crash the app
              Timber.w(ex, failureLog)
              ExportResult.Failure(ex.message ?: fallbackMessage)
            }
      }
    }

    fun provideLogArchive(): File? = logProvider.archiveLogFile()

    fun provideConfigArchive(): File? {
      Timber.d("User action: provideConfigArchive")
      return configProvider.exportConfigFile()
    }

    fun importSettingsJson(json: String): Boolean {
      Timber.d("User action: importSettingsJson")
      return configProvider.importConfig(json).also { imported ->
        if (imported) _importSucceeded.value = true
      }
    }

    fun importConfigStream(
      ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
      openStream: () -> InputStream?,
    ) {
      Timber.d("User action: importConfigStream")
      viewModelScope.launch {
        val imported =
          withContext(ioDispatcher) {
            runCatching {
              withTimeout(CONFIG_IMPORT_TIMEOUT_MS) {
                val json = openStream()?.use { stream -> readBoundedUtf8Text(stream) }
                json != null && configProvider.importConfig(json)
              }
            }.onFailure { ex ->
              if (ex is CancellationException && ex !is TimeoutCancellationException) throw ex
              Timber.w(ex, "Unable to read or import selected configuration file")
            }.getOrDefault(false)
          }
        if (imported) {
          _importSucceeded.value = true
        } else {
          _importFailed.value = true
        }
      }
    }

    fun clearImportFailed() {
      _importFailed.value = false
    }

    private companion object {
      const val CONFIG_IMPORT_TIMEOUT_MS = 15_000L
    }
  }
