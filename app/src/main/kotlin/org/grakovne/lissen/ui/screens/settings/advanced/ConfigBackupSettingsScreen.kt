package org.grakovne.lissen.ui.screens.settings.advanced

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.R
import org.grakovne.lissen.common.restartApplication
import org.grakovne.lissen.common.shareFile
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.logging.MIME_TYPE_JSON
import org.grakovne.lissen.ui.screens.settings.composable.SettingsInfoBanner
import org.grakovne.lissen.ui.screens.settings.composable.SettingsTopAppBar
import org.grakovne.lissen.viewmodel.DiagnosticsSettingsViewModel
import timber.log.Timber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigBackupSettingsScreen(onBack: () -> Unit) {
  val viewModel: DiagnosticsSettingsViewModel = hiltViewModel()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()

  val exportFolderUri by viewModel.exportFolderUri.collectAsState()
  val exportFolderName by viewModel.exportFolderName.collectAsState()
  val isUploading by viewModel.isUploading.collectAsState()
  val configExportState by viewModel.configExportState.collectAsState()

  var importSucceeded by remember { mutableStateOf(false) }

  val importFailedToast = stringResource(R.string.import_config_failed_toast)
  val exportFailedToast = stringResource(R.string.export_config_failed_toast)
  val exportChooserTitle = stringResource(R.string.export_config_title)
  val appName = stringResource(R.string.app_name)

  LaunchedEffect(configExportState) {
    val state = configExportState ?: return@LaunchedEffect
    val message =
      when (state) {
        is ExportResult.Success -> {
          val folderLabel = exportFolderName?.takeIf { it.isNotBlank() }
          if (folderLabel != null) {
            context.getString(R.string.export_config_saved_to_folder, folderLabel)
          } else {
            context.getString(R.string.export_config_saved)
          }
        }

        ExportResult.Busy -> {
          context.getString(R.string.export_busy)
        }

        ExportResult.NoDestination -> {
          context.getString(R.string.export_no_folder)
        }

        is ExportResult.Failure -> {
          Timber.w("Configuration export failed: %s", state.message)
          context.getString(R.string.export_config_failed_toast)
        }
      }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    viewModel.clearConfigExportState()
  }

  val openConfigContract = remember { OpenConfigDocumentContract() }
  val importLauncher =
    rememberLauncherForActivityResult(openConfigContract) { uri ->
      viewModel.onDocumentPickerClosed()
      uri ?: return@rememberLauncherForActivityResult
      scope.launch {
        val imported =
          withContext(Dispatchers.IO) {
            val json =
              runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                  readBoundedUtf8Text(stream)
                }
              }.onFailure { Timber.w(it, "Unable to read selected configuration file") }
                .getOrNull()
            json != null && viewModel.importSettingsJson(json)
          }
        importSucceeded = imported
        if (!imported) {
          Toast.makeText(context, importFailedToast, Toast.LENGTH_SHORT).show()
        }
      }
    }

  val onShare = {
    viewModel
      .provideConfigArchive()
      ?.let { context.shareFile(it, MIME_TYPE_JSON, exportChooserTitle, "$appName settings") }
      ?: Toast.makeText(context, exportFailedToast, Toast.LENGTH_SHORT).show()
  }

  Scaffold(
    topBar = {
      SettingsTopAppBar(
        title = stringResource(R.string.config_backup_title),
        onBack = onBack,
      )
    },
    modifier =
      Modifier
        .systemBarsPadding()
        .fillMaxHeight(),
    content = { innerPadding ->
      ConfigBackupContent(
        modifier = Modifier.padding(innerPadding),
        exportFolderUri = exportFolderUri,
        exportFolderName = exportFolderName,
        isUploading = isUploading,
        importSucceeded = importSucceeded,
        onImport = {
          val initialUri = exportFolderUri?.let(Uri::parse)
          viewModel.onDocumentPickerOpened()
          runCatching { importLauncher.launch(initialUri) }
            .onFailure {
              viewModel.onDocumentPickerClosed()
              Timber.w(it, "Unable to open configuration document picker")
            }
        },
        onExportToFolder = { viewModel.exportConfigToFolder() },
        onShare = { onShare() },
        onRestart = { context.restartApplication() },
      )
    },
  )
}

@Composable
internal fun ConfigBackupContent(
  exportFolderUri: String?,
  exportFolderName: String?,
  isUploading: Boolean,
  importSucceeded: Boolean,
  onImport: () -> Unit,
  onExportToFolder: () -> Unit,
  onShare: () -> Unit,
  onRestart: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val hasExportFolder = exportFolderUri != null
  val nonBlankName = exportFolderName?.takeIf { it.isNotBlank() }

  val importDescription =
    if (hasExportFolder) {
      nonBlankName?.let { stringResource(R.string.import_config_description_folder, it) }
        ?: stringResource(R.string.import_config_description_folder_fallback)
    } else {
      stringResource(R.string.import_config_description)
    }

  val exportDescription =
    if (hasExportFolder) {
      nonBlankName?.let { stringResource(R.string.export_config_description_folder, it) }
        ?: stringResource(R.string.export_config_description_folder_fallback)
    } else {
      stringResource(R.string.export_config_description)
    }

  Column(
    modifier = modifier.fillMaxSize(),
    verticalArrangement = Arrangement.SpaceBetween,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .weight(1f)
          .verticalScroll(rememberScrollState()),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      AdvancedSettingsSimpleItemComposable(
        title = stringResource(R.string.import_config_title),
        description = importDescription,
        descriptionMaxLines = 2,
        onclick = onImport,
      )

      AdvancedSettingsSimpleItemComposable(
        title = stringResource(R.string.export_config_title),
        description = exportDescription,
        enabled = !hasExportFolder || !isUploading,
        descriptionMaxLines = 2,
        onclick = if (hasExportFolder) onExportToFolder else onShare,
      )

      if (hasExportFolder) {
        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.share_config_title),
          description = stringResource(R.string.export_config_description),
          onclick = onShare,
        )
      }
    }

    if (importSucceeded) {
      SettingsInfoBanner(
        icon = Icons.Outlined.Description,
        text = stringResource(R.string.restart_the_app_to_apply_settings_title),
        ctaText = stringResource(R.string.restart_the_app_to_apply_settings_cta),
        onAction = onRestart,
      )
    }
  }
}
