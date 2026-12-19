package org.grakovne.lissen.ui.screens.settings.advanced

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.BuildConfig
import org.grakovne.lissen.R
import org.grakovne.lissen.common.restartApplication
import org.grakovne.lissen.common.shareFile
import org.grakovne.lissen.logging.ExportResult
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.settings.composable.SettingsInfoBanner
import org.grakovne.lissen.ui.screens.settings.composable.SettingsToggleItem
import org.grakovne.lissen.ui.screens.settings.composable.SettingsTopAppBar
import org.grakovne.lissen.viewmodel.CachingModelView
import org.grakovne.lissen.viewmodel.DiagnosticsSettingsViewModel
import timber.log.Timber

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsComposable(
  onBack: () -> Unit,
  navController: AppNavigationService,
) {
  val cachingModelView: CachingModelView = hiltViewModel()
  val viewModel: DiagnosticsSettingsViewModel = hiltViewModel()

  val activityLoggingEnabled by viewModel.activityLoggingEnabled.collectAsState()
  val activityLoggingEnabledOnStart = viewModel.activityLoggingEnabledOnStart

  val exportFolderName by viewModel.exportFolderName.collectAsState()
  val exportFolderUri by viewModel.exportFolderUri.collectAsState()
  val activeSyncEnabled by viewModel.activeSyncEnabled.collectAsState()
  val uploadState by viewModel.uploadState.collectAsState()

  val context = LocalContext.current
  val resolver = context.contentResolver
  val scope = rememberCoroutineScope()
  val exportFolderNoPermission = stringResource(R.string.export_folder_no_permission)

  LaunchedEffect(uploadState) {
    val state = uploadState ?: return@LaunchedEffect
    val message =
      when (state) {
        is ExportResult.Success -> context.getString(R.string.export_now_success)
        ExportResult.NoDestination -> context.getString(R.string.export_no_folder)
        ExportResult.Busy -> context.getString(R.string.export_busy)
        ExportResult.Empty -> context.getString(R.string.export_empty)
        is ExportResult.Failure -> state.message.ifBlank { context.getString(R.string.export_failed) }
      }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    viewModel.clearUploadState()
  }

  val exportFolderLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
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
        previous?.let { releasePersistedGrant(resolver, Uri.parse(it)) }
        // a remote provider answers the display-name query over a slow binder call
        scope.launch {
          val name = resolveTreeDisplayName(resolver, uri)
          viewModel.updateExportFolderName(uriString, name)
        }
      } else {
        Toast.makeText(context, exportFolderNoPermission, Toast.LENGTH_SHORT).show()
      }
    }

  Scaffold(
    topBar = {
      SettingsTopAppBar(
        title = stringResource(R.string.settings_screen_advanced_preferences_title),
        onBack = onBack,
      )
    },
    modifier =
      Modifier
        .systemBarsPadding()
        .fillMaxHeight(),
    content = { innerPadding ->
      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .padding(innerPadding),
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
          if (BuildConfig.ACRA_URI.isNotBlank()) {
            val crashReporting by viewModel.crashReporting.collectAsState()
            SettingsToggleItem(
              title = stringResource(R.string.settings_screen_crash_report_title),
              description = stringResource(R.string.settings_screen_crash_report_description),
              initialState = crashReporting,
            ) { viewModel.preferCrashReporting(it) }
          }

          SettingsToggleItem(
            title = stringResource(R.string.settings_screen_activity_logging_title),
            description = stringResource(R.string.settings_screen_activity_logging_description),
            initialState = activityLoggingEnabled,
          ) { viewModel.preferActivityLoggingEnabled(it) }

          AdvancedSettingsSimpleItemComposable(
            title = stringResource(R.string.export_logs_title),
            description = stringResource(R.string.export_logs_description),
            enabled = activityLoggingEnabledOnStart,
            onclick = { shareLogs(context, viewModel) },
          )

          AdvancedSettingsSimpleItemComposable(
            title = stringResource(R.string.export_folder_title),
            description = exportFolderName ?: stringResource(R.string.export_folder_none),
            onclick = { exportFolderLauncher.launch(null) },
          )

          exportFolderUri?.let { folderUri ->
            AdvancedSettingsSimpleItemComposable(
              title = stringResource(R.string.export_folder_remove),
              description = exportFolderName.orEmpty(),
              onclick = {
                releasePersistedGrant(resolver, Uri.parse(folderUri))
                viewModel.clearExportFolder()
              },
            )
          }

          AdvancedSettingsSimpleItemComposable(
            title = stringResource(R.string.export_now_title),
            description = exportFolderName ?: stringResource(R.string.export_folder_none),
            // telemetry can be exported without activity logging, so only the destination gates this
            enabled = exportFolderUri != null,
            onclick = { viewModel.uploadNow() },
          )

          SettingsToggleItem(
            title = stringResource(R.string.active_sync_title),
            description = stringResource(R.string.active_sync_description),
            initialState = activeSyncEnabled,
          ) { viewModel.setActiveSyncEnabled(it) }

          AdvancedSettingsNavigationItemComposable(
            title = stringResource(R.string.config_backup_title),
            description = stringResource(R.string.config_backup_description),
            onclick = { navController.showConfigBackupSettings() },
          )

          ClearThumbnailCacheComposable(cachingModelView = cachingModelView)
        }

        val loggingChanged = activityLoggingEnabledOnStart != activityLoggingEnabled

        if (loggingChanged) {
          ActivityLoggingPreferenceBanner()
        }
      }
    },
  )
}

@Composable
fun ActivityLoggingPreferenceBanner(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  SettingsInfoBanner(
    icon = Icons.Outlined.Description,
    text = stringResource(R.string.restart_the_app_to_apply_logging_changes_title),
    ctaText = stringResource(R.string.restart_the_app_to_apply_logging_changes_cta),
    onAction = { context.restartApplication() },
    modifier = modifier,
  )
}

private fun shareLogs(
  context: Context,
  viewModel: DiagnosticsSettingsViewModel,
) {
  viewModel
    .provideLogArchive()
    ?.let { context.shareFile(it, "application/zip", "Export logs", "${context.getString(R.string.app_name)} logs") }
    ?: Toast.makeText(context, context.getString(R.string.export_logs_no_logs), Toast.LENGTH_SHORT).show()
}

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
