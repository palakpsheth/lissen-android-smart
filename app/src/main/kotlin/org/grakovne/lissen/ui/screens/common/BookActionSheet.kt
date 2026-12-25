package org.grakovne.lissen.ui.screens.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.ui.components.LissenModalBottomSheet

internal data class BookActionVisibility(
  val showMarkCompleted: Boolean,
  val showMarkNew: Boolean,
  val showDownload: Boolean,
  val showPauseDownload: Boolean,
  val showResumeDownload: Boolean,
  val showStopDownload: Boolean,
  val showRemoveDownload: Boolean,
  val showRetryDownload: Boolean,
  val showOpenSeries: Boolean,
  val showRetrySync: Boolean,
)

internal fun resolveBookActionVisibility(
  target: BookActionTarget,
  state: BookActionState,
  isForceCache: Boolean,
  hasOpenSeriesHandler: Boolean,
  hasRetrySyncHandler: Boolean,
): BookActionVisibility {
  val isActive =
    state.queueState == DownloadQueueState.ACTIVE ||
      (state.queueState == null && state.downloadState.status is CacheStatus.Caching)
  val isQueued = state.queueState == DownloadQueueState.QUEUED
  val isPaused =
    state.queueState == DownloadQueueState.PAUSED ||
      (state.queueState == null && state.downloadState.status is CacheStatus.Paused)
  val isError =
    state.queueState == DownloadQueueState.ERROR ||
      (state.queueState == null && state.downloadState.status is CacheStatus.Error)
  val isDownloaded = state.isDownloaded || state.downloadState.status is CacheStatus.Completed

  val hasSeriesReference = !target.seriesId.isNullOrBlank() || !target.seriesName.isNullOrBlank()

  return BookActionVisibility(
    showMarkCompleted = state.progressState !is BookProgressState.Finished,
    showMarkNew = state.progressState !is BookProgressState.NotStarted,
    showDownload = !isForceCache && !isDownloaded && !isActive && !isQueued && !isPaused && !isError,
    showPauseDownload = !isForceCache && isActive,
    showResumeDownload = !isForceCache && isPaused,
    showStopDownload = !isForceCache && (isActive || isQueued || isPaused || isError),
    showRemoveDownload = !isForceCache && isDownloaded,
    showRetryDownload = !isForceCache && isError,
    showOpenSeries = hasOpenSeriesHandler && hasSeriesReference,
    showRetrySync = hasRetrySyncHandler && (state.pendingSync || state.syncFailed),
  )
}

@Composable
fun BookActionSheet(
  target: BookActionTarget,
  state: BookActionState,
  isForceCache: Boolean = false,
  onDismissRequest: () -> Unit,
  onMarkCompleted: () -> Unit = {},
  onMarkNew: () -> Unit = {},
  onDownload: () -> Unit = {},
  onPauseDownload: () -> Unit = {},
  onResumeDownload: () -> Unit = {},
  onStopDownload: () -> Unit = {},
  onRemoveDownload: () -> Unit = {},
  onRetryDownload: () -> Unit = {},
  onOpenSeries: (() -> Unit)? = null,
  onRetrySync: (() -> Unit)? = null,
) {
  val visibility =
    resolveBookActionVisibility(
      target = target,
      state = state,
      isForceCache = isForceCache,
      hasOpenSeriesHandler = onOpenSeries != null,
      hasRetrySyncHandler = onRetrySync != null,
    )

  LissenModalBottomSheet(
    onDismissRequest = onDismissRequest,
    containerColor = colorScheme.surface,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .testTag("bookActionSheet")
          .padding(bottom = 24.dp),
    ) {
      BookActionSheetHeader(target = target, state = state)

      HorizontalDivider(
        color = colorScheme.outlineVariant.copy(alpha = 0.5f),
        modifier = Modifier.padding(vertical = 8.dp),
      )

      if (visibility.showMarkCompleted) {
        ActionSheetRow(
          label = stringResource(R.string.action_mark_completed),
          icon = Icons.Outlined.CheckCircle,
          testTag = "actionMarkCompleted",
          onClick = {
            onMarkCompleted()
            onDismissRequest()
          },
        )
      }

      if (visibility.showMarkNew) {
        ActionSheetRow(
          label = stringResource(R.string.action_mark_new),
          icon = Icons.Outlined.RadioButtonUnchecked,
          testTag = "actionMarkNew",
          onClick = {
            onMarkNew()
            onDismissRequest()
          },
        )
      }

      if (visibility.showDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_download_book),
          icon = Icons.Outlined.Download,
          testTag = "actionDownload",
          onClick = {
            onDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showPauseDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_pause_download),
          icon = Icons.Outlined.Pause,
          testTag = "actionPauseDownload",
          onClick = {
            onPauseDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showResumeDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_resume_download),
          icon = Icons.Outlined.PlayArrow,
          testTag = "actionResumeDownload",
          onClick = {
            onResumeDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showRetryDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_retry_download),
          icon = Icons.Outlined.Refresh,
          testTag = "actionRetryDownload",
          onClick = {
            onRetryDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showStopDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_stop_download),
          icon = Icons.Outlined.Stop,
          testTag = "actionStopDownload",
          onClick = {
            onStopDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showRemoveDownload) {
        ActionSheetRow(
          label = stringResource(R.string.action_remove_download),
          icon = Icons.Outlined.DeleteOutline,
          testTag = "actionRemoveDownload",
          contentColor = colorScheme.error,
          onClick = {
            onRemoveDownload()
            onDismissRequest()
          },
        )
      }

      if (visibility.showOpenSeries && onOpenSeries != null) {
        ActionSheetRow(
          label = stringResource(R.string.action_open_series),
          icon = Icons.AutoMirrored.Outlined.LibraryBooks,
          testTag = "actionOpenSeries",
          onClick = {
            onOpenSeries()
            onDismissRequest()
          },
        )
      }

      if (visibility.showRetrySync && onRetrySync != null) {
        ActionSheetRow(
          label = stringResource(R.string.action_retry_sync),
          icon = Icons.Outlined.Refresh,
          testTag = "actionRetrySync",
          onClick = {
            onRetrySync()
            onDismissRequest()
          },
        )
      }
    }
  }
}

@Composable
private fun BookActionSheetHeader(
  target: BookActionTarget,
  state: BookActionState,
) {
  val statusParts =
    buildList {
      when (val progress = state.progressState) {
        is BookProgressState.Finished -> add(stringResource(R.string.series_book_state_finished))
        is BookProgressState.InProgress -> add("${progress.percentage}%")
        is BookProgressState.NotStarted -> Unit
      }

      when {
        state.queueState == DownloadQueueState.ERROR || state.downloadState.status is CacheStatus.Error -> {
          add(state.downloadState.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.download_state_error))
        }

        state.queueState == DownloadQueueState.PAUSED || state.downloadState.status is CacheStatus.Paused -> {
          add(stringResource(R.string.download_state_paused))
        }

        state.queueState == DownloadQueueState.QUEUED -> {
          add(stringResource(R.string.download_state_queued))
        }
      }

      when {
        state.syncFailed -> add(stringResource(R.string.action_sync_failed))
        state.pendingSync -> add(stringResource(R.string.action_pending_sync))
      }
    }

  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 20.dp, vertical = 4.dp),
  ) {
    Text(
      text = target.title,
      style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
      color = colorScheme.onSurface,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )

    target.author
      ?.takeIf { it.isNotBlank() }
      ?.let { author ->
        Spacer(modifier = Modifier.height(2.dp))
        Text(
          text = author,
          style = typography.bodyMedium,
          color = colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }

    if (statusParts.isNotEmpty()) {
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = statusParts.joinToString(" · "),
        style = typography.bodySmall,
        color = colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
internal fun ActionSheetRow(
  label: String,
  icon: ImageVector,
  testTag: String,
  onClick: () -> Unit,
  contentColor: Color = colorScheme.onSurface,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .testTag(testTag)
        .clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 20.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      modifier = Modifier.size(22.dp),
      tint = contentColor,
    )
    Spacer(modifier = Modifier.width(16.dp))
    Text(
      text = label,
      style = typography.bodyLarge,
      color = contentColor,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
