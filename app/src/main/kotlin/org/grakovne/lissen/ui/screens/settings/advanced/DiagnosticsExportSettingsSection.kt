package org.grakovne.lissen.ui.screens.settings.advanced

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.R
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.ui.screens.settings.composable.SettingsToggleItem
import org.grakovne.lissen.viewmodel.DiagnosticsSettingsViewModel
import timber.log.Timber

@Composable
fun DiagnosticsExportSettingsSection(viewModel: DiagnosticsSettingsViewModel) {
  val exportFolderName by viewModel.exportFolderName.collectAsState()
  val exportFolderUri by viewModel.exportFolderUri.collectAsState()
  val lastSuccessfulExportAt by viewModel.lastSuccessfulExportAt.collectAsState()
  val activeSyncEnabled by viewModel.activeSyncEnabled.collectAsState()
  val isUploading by viewModel.isUploading.collectAsState()
  val uploadState by viewModel.uploadState.collectAsState()

  val context = LocalContext.current
  val resolver = context.contentResolver
  val appResolver = context.applicationContext.contentResolver
  val scope = rememberCoroutineScope()
  val exportFolderNoPermission = stringResource(R.string.export_folder_no_permission)

  LaunchedEffect(uploadState) {
    val state = uploadState ?: return@LaunchedEffect
    val message =
      when (state) {
        is ExportResult.Success -> {
          context.getString(R.string.export_now_success)
        }

        ExportResult.NoDestination -> {
          context.getString(R.string.export_no_folder)
        }

        ExportResult.Busy -> {
          context.getString(R.string.export_busy)
        }

        is ExportResult.Failure -> {
          Timber.w("Diagnostics upload failed: %s", state.message)
          context.getString(R.string.export_failed)
        }
      }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    viewModel.clearUploadState()
  }

  val exportFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      viewModel.onDocumentPickerClosed()
      uri ?: return@rememberLauncherForActivityResult

      // the sink creates and renames documents, so a read-only grant is not a usable destination
      val granted =
        runCatching {
          resolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
          )
        }.isSuccess

      if (granted) {
        val uriString = uri.toString()
        val previous = exportFolderUri?.takeIf { it != uriString }
        // save the destination before releasing the old grant: leaving the screen cancels the
        // name lookup below, and the folder must still be usable
        viewModel.selectExportFolder(uriString, uri.lastPathSegment.orEmpty())
        previous?.let { oldUriString ->
          val oldUri = Uri.parse(oldUriString)
          viewModel.releaseGrantWhenIdle { releasePersistedGrant(appResolver, oldUri) }
        }
        // a remote provider answers the display-name query over a slow binder call
        scope.launch {
          val name = resolveTreeDisplayName(resolver, uri)
          viewModel.updateExportFolderName(uriString, name)
        }
      } else {
        Toast.makeText(context, exportFolderNoPermission, Toast.LENGTH_SHORT).show()
      }
    }

  DiagnosticsExportSettingsSectionContent(
    exportFolderUri = exportFolderUri,
    exportFolderName = exportFolderName,
    lastSuccessfulExportAt = lastSuccessfulExportAt,
    activeSyncEnabled = activeSyncEnabled,
    isUploading = isUploading,
    onPickFolder = {
      viewModel.onDocumentPickerOpened()
      runCatching { exportFolderLauncher.launch(null) }
        .onFailure {
          viewModel.onDocumentPickerClosed()
          Timber.w(it, "Unable to open folder picker")
        }
    },
    onClearFolder = {
      val previous = exportFolderUri
      viewModel.clearExportFolder()
      previous?.let { oldUriString ->
        val oldUri = Uri.parse(oldUriString)
        viewModel.releaseGrantWhenIdle { releasePersistedGrant(appResolver, oldUri) }
      }
    },
    onUploadNow = { viewModel.uploadNow() },
    onActiveSyncChanged = { viewModel.setActiveSyncEnabled(it) },
  )
}

@Composable
internal fun DiagnosticsExportSettingsSectionContent(
  exportFolderUri: String?,
  exportFolderName: String?,
  lastSuccessfulExportAt: Long,
  activeSyncEnabled: Boolean,
  isUploading: Boolean,
  onPickFolder: () -> Unit,
  onClearFolder: () -> Unit,
  onUploadNow: () -> Unit,
  onActiveSyncChanged: (Boolean) -> Unit,
) {
  val context = LocalContext.current
  val folderDescription =
    if (exportFolderUri == null) {
      stringResource(R.string.export_folder_none)
    } else {
      exportFolderName?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.export_folder_selected_fallback)
    }

  val formattedLastSynced =
    if (exportFolderUri != null && !isUploading) {
      formatLocalizedLastSyncedTimestamp(context, lastSuccessfulExportAt)
    } else {
      null
    }

  val uploadDescription =
    when {
      exportFolderUri == null -> stringResource(R.string.export_no_folder)
      isUploading -> stringResource(R.string.export_now_uploading)
      formattedLastSynced != null -> stringResource(R.string.export_now_last_synced, formattedLastSynced)
      else -> stringResource(R.string.export_now_description)
    }

  AdvancedSettingsSimpleItemComposable(
    title = stringResource(R.string.export_folder_title),
    description = folderDescription,
    enabled = !isUploading,
    trailingContent =
      if (exportFolderUri != null) {
        {
          IconButton(
            onClick = onClearFolder,
            enabled = !isUploading,
            modifier = Modifier.size(48.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Close,
              contentDescription = stringResource(R.string.export_folder_remove),
            )
          }
        }
      } else {
        null
      },
    onclick = onPickFolder,
  )

  AdvancedSettingsSimpleItemComposable(
    title = stringResource(R.string.export_now_title),
    description = uploadDescription,
    // telemetry and configuration can be exported without activity logging, so only the destination gates this
    enabled = exportFolderUri != null && !isUploading,
    descriptionMaxLines = 2,
    onclick = onUploadNow,
  )

  SettingsToggleItem(
    title = stringResource(R.string.active_sync_title),
    description = stringResource(R.string.active_sync_description),
    initialState = activeSyncEnabled,
  ) { onActiveSyncChanged(it) }
}

internal fun formatLocalizedLastSyncedTimestamp(
  context: Context,
  epochMs: Long,
): String? =
  formatLastSyncedTimestamp(
    epochMs = epochMs,
    is24Hour = DateFormat.is24HourFormat(context),
    patternResolver = DateFormat::getBestDateTimePattern,
  )

private fun releasePersistedGrant(
  resolver: ContentResolver,
  uri: Uri,
) {
  val released =
    runCatching {
      resolver.releasePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
      )
    }.recoverCatching {
      resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
  if (released.isFailure) Timber.w(released.exceptionOrNull(), "Unable to release the export folder grant")
}

internal suspend fun resolveTreeDisplayName(
  resolver: ContentResolver,
  uri: Uri,
  io: CoroutineDispatcher = Dispatchers.IO,
): String = withContext(io) { treeDisplayName(resolver, uri) }

private fun treeDisplayName(
  resolver: ContentResolver,
  uri: Uri,
): String {
  val documentUri =
    runCatching {
      DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    }.getOrDefault(uri)

  return runCatching {
    resolver
      .query(documentUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
      ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }.getOrNull() ?: uri.lastPathSegment.orEmpty()
}
