package org.grakovne.lissen.ui.screens.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.SeriesActionTarget
import org.grakovne.lissen.ui.components.LissenModalBottomSheet

private enum class SeriesConfirmation {
  MARK_COMPLETED,
  MARK_NEW,
  REMOVE_DOWNLOADS,
}

@Composable
fun SeriesActionSheet(
  target: SeriesActionTarget,
  isForceCache: Boolean = false,
  onDismissRequest: () -> Unit,
  onOpenSeries: () -> Unit = {},
  onDownloadSeries: () -> Unit = {},
  onPauseDownloads: () -> Unit = {},
  onResumeDownloads: () -> Unit = {},
  onStopDownloads: () -> Unit = {},
  onRemoveDownloads: () -> Unit = {},
  onMarkCompleted: () -> Unit = {},
  onMarkNew: () -> Unit = {},
  showOpenSeries: Boolean = true,
  bookCount: Int = target.bookIds.size,
) {
  var pendingConfirmation by remember(target.seriesId, target.seriesName) { mutableStateOf<SeriesConfirmation?>(null) }

  LissenModalBottomSheet(
    onDismissRequest = onDismissRequest,
    containerColor = colorScheme.surface,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .testTag("seriesActionSheet"),
    ) {
      when (pendingConfirmation) {
        null -> {
          SeriesActionListContent(
            target = target,
            bookCount = bookCount,
            isForceCache = isForceCache,
            showOpenSeries = showOpenSeries,
            onDismissRequest = onDismissRequest,
            onOpenSeries = onOpenSeries,
            onDownloadSeries = onDownloadSeries,
            onPauseDownloads = onPauseDownloads,
            onResumeDownloads = onResumeDownloads,
            onStopDownloads = onStopDownloads,
            onRequestConfirmation = { pendingConfirmation = it },
          )
        }

        SeriesConfirmation.MARK_COMPLETED -> {
          SeriesConfirmationContent(
            message =
              if (bookCount > 0) {
                stringResource(R.string.action_confirm_mark_series_completed, bookCount)
              } else {
                stringResource(R.string.action_mark_series_completed)
              },
            confirmLabel = stringResource(R.string.action_mark_series_completed),
            confirmTestTag = "actionConfirmMarkSeriesCompleted",
            onConfirm = {
              pendingConfirmation = null
              onMarkCompleted()
              onDismissRequest()
            },
            onCancel = { pendingConfirmation = null },
          )
        }

        SeriesConfirmation.MARK_NEW -> {
          SeriesConfirmationContent(
            message =
              if (bookCount > 0) {
                stringResource(R.string.action_confirm_mark_series_new, bookCount)
              } else {
                stringResource(R.string.action_mark_series_new)
              },
            confirmLabel = stringResource(R.string.action_mark_series_new),
            confirmTestTag = "actionConfirmMarkSeriesNew",
            onConfirm = {
              pendingConfirmation = null
              onMarkNew()
              onDismissRequest()
            },
            onCancel = { pendingConfirmation = null },
          )
        }

        SeriesConfirmation.REMOVE_DOWNLOADS -> {
          SeriesConfirmationContent(
            message = stringResource(R.string.action_confirm_remove_series_downloads),
            confirmLabel = stringResource(R.string.action_remove_series_downloads),
            confirmTestTag = "actionConfirmRemoveSeriesDownloads",
            onConfirm = {
              pendingConfirmation = null
              onRemoveDownloads()
              onDismissRequest()
            },
            onCancel = { pendingConfirmation = null },
          )
        }
      }
    }
  }
}

@Composable
private fun SeriesActionListContent(
  target: SeriesActionTarget,
  bookCount: Int,
  isForceCache: Boolean,
  showOpenSeries: Boolean,
  onDismissRequest: () -> Unit,
  onOpenSeries: () -> Unit,
  onDownloadSeries: () -> Unit,
  onPauseDownloads: () -> Unit,
  onResumeDownloads: () -> Unit,
  onStopDownloads: () -> Unit,
  onRequestConfirmation: (SeriesConfirmation) -> Unit,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(bottom = 24.dp),
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
      Text(
        text = target.seriesName,
        style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      if (bookCount > 0) {
        Spacer(modifier = Modifier.height(2.dp))
        Text(
          text = pluralStringResource(R.plurals.series_books_count, bookCount, bookCount),
          style = typography.bodySmall,
          color = colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }

    HorizontalDivider(
      color = colorScheme.outlineVariant.copy(alpha = 0.5f),
      modifier = Modifier.padding(vertical = 8.dp),
    )

    if (showOpenSeries) {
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

    if (!isForceCache) {
      ActionSheetRow(
        label = stringResource(R.string.action_download_series),
        icon = Icons.Outlined.Download,
        testTag = "actionDownloadSeries",
        onClick = {
          onDownloadSeries()
          onDismissRequest()
        },
      )

      ActionSheetRow(
        label = stringResource(R.string.action_pause_series_downloads),
        icon = Icons.Outlined.Pause,
        testTag = "actionPauseSeriesDownloads",
        onClick = {
          onPauseDownloads()
          onDismissRequest()
        },
      )

      ActionSheetRow(
        label = stringResource(R.string.action_resume_series_downloads),
        icon = Icons.Outlined.PlayArrow,
        testTag = "actionResumeSeriesDownloads",
        onClick = {
          onResumeDownloads()
          onDismissRequest()
        },
      )

      ActionSheetRow(
        label = stringResource(R.string.action_stop_series_downloads),
        icon = Icons.Outlined.Stop,
        testTag = "actionStopSeriesDownloads",
        onClick = {
          onStopDownloads()
          onDismissRequest()
        },
      )

      ActionSheetRow(
        label = stringResource(R.string.action_remove_series_downloads),
        icon = Icons.Outlined.DeleteOutline,
        testTag = "actionRemoveSeriesDownloads",
        contentColor = colorScheme.error,
        onClick = { onRequestConfirmation(SeriesConfirmation.REMOVE_DOWNLOADS) },
      )
    }

    ActionSheetRow(
      label = stringResource(R.string.action_mark_series_completed),
      icon = Icons.Outlined.CheckCircle,
      testTag = "actionMarkSeriesCompleted",
      onClick = { onRequestConfirmation(SeriesConfirmation.MARK_COMPLETED) },
    )

    ActionSheetRow(
      label = stringResource(R.string.action_mark_series_new),
      icon = Icons.Outlined.RadioButtonUnchecked,
      testTag = "actionMarkSeriesNew",
      onClick = { onRequestConfirmation(SeriesConfirmation.MARK_NEW) },
    )
  }
}

@Composable
private fun SeriesConfirmationContent(
  message: String,
  confirmLabel: String,
  confirmTestTag: String,
  onConfirm: () -> Unit,
  onCancel: () -> Unit,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 24.dp)
        .padding(bottom = 32.dp),
  ) {
    Text(
      text = message,
      style = typography.bodyMedium,
      color = colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth(),
    )

    Spacer(modifier = Modifier.height(24.dp))

    Text(
      text = confirmLabel,
      style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
      color = colorScheme.error,
      textAlign = TextAlign.Center,
      modifier =
        Modifier
          .fillMaxWidth()
          .testTag(confirmTestTag)
          .clickable(role = Role.Button, onClick = onConfirm)
          .padding(vertical = 12.dp),
    )

    Text(
      text = stringResource(android.R.string.cancel),
      style = typography.bodyLarge,
      color = colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      modifier =
        Modifier
          .fillMaxWidth()
          .testTag("actionCancelConfirmation")
          .clickable(role = Role.Button, onClick = onCancel)
          .padding(vertical = 12.dp),
    )
  }
}
