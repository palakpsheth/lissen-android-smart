package org.grakovne.lissen.ui.screens.player.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.R
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.content.cache.persistent.DownloadNotificationFormatter
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.grakovne.lissen.ui.components.LissenModalBottomSheet
import org.grakovne.lissen.ui.screens.common.ChaptersCountStepper
import org.grakovne.lissen.ui.screens.common.makeText
import kotlin.math.roundToInt

private val downloadFormatter = DownloadNotificationFormatter()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsComposable(
  isForceCache: Boolean,
  libraryType: LibraryType,
  hasCachedEpisodes: Boolean,
  cachingInProgress: Boolean,
  chaptersCount: Int,
  maxChaptersCount: Int,
  onChaptersCountChanged: (Int) -> Unit,
  onRequestedDownload: (DownloadOption) -> Unit,
  onRequestedStop: () -> Unit,
  onRequestedDrop: () -> Unit,
  onDismissRequest: () -> Unit,
  seriesAvailable: Boolean = false,
  onRequestedSeriesDownload: () -> Unit = {},
  downloadState: CacheState = CacheState(CacheStatus.Idle),
  onRequestedPause: () -> Unit = {},
  onRequestedResume: () -> Unit = {},
  onRequestedRetry: () -> Unit = onRequestedResume,
) {
  val context = LocalContext.current

  val maxCount = maxChaptersCount.coerceAtLeast(1)
  var count by rememberSaveable { mutableIntStateOf(chaptersCount.coerceIn(1, maxCount)) }

  val effectiveStatus: CacheStatus =
    when {
      downloadState.status !is CacheStatus.Idle -> downloadState.status
      cachingInProgress -> CacheStatus.Caching
      else -> CacheStatus.Idle
    }

  val optionColor =
    when (isForceCache) {
      true -> colorScheme.onBackground.copy(alpha = 0.4f)
      false -> colorScheme.onBackground
    }

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    scrollable = false,
    onDismissRequest = onDismissRequest,
    content = {
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp)
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(
          text =
            when (libraryType) {
              LibraryType.LIBRARY -> stringResource(R.string.downloads_menu_download_book)
              LibraryType.PODCAST -> stringResource(R.string.downloads_menu_download_podcast)
            },
          style = typography.bodyLarge,
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
          if (effectiveStatus !is CacheStatus.Idle) {
            item {
              DownloadStatusControlsSection(
                downloadState = downloadState,
                effectiveStatus = effectiveStatus,
                isForceCache = isForceCache,
                hasCachedEpisodes = hasCachedEpisodes,
                onRequestedPause = onRequestedPause,
                onRequestedResume = onRequestedResume,
                onRequestedRetry = onRequestedRetry,
                onRequestedStop = onRequestedStop,
                onRequestedDrop = onRequestedDrop,
                onDismissRequest = onDismissRequest,
              )
              HorizontalDivider()
            }
          }

          item {
            DownloadOptionItem(
              text = CurrentItemDownloadOption.makeText(context, libraryType),
              color = optionColor,
              enabled = isForceCache.not(),
            ) {
              onRequestedDownload(CurrentItemDownloadOption)
              onDismissRequest()
            }
            HorizontalDivider()
          }

          item {
            ListItem(
              trailingContent = {
                ChaptersCountStepper(
                  count = count,
                  maxCount = maxCount,
                  enabled = isForceCache.not(),
                  numberColor = optionColor,
                  onCountChanged = {
                    count = it
                    onChaptersCountChanged(it)
                  },
                )
              },
              modifier =
                Modifier
                  .fillMaxWidth()
                  .clickable(enabled = isForceCache.not()) {
                    onRequestedDownload(NumberItemDownloadOption(count.coerceAtMost(maxCount)))
                    onDismissRequest()
                  },
            ) {
              Text(
                text =
                  when (libraryType) {
                    LibraryType.LIBRARY -> stringResource(R.string.downloads_menu_download_option_next_chapters_label)
                    LibraryType.PODCAST -> stringResource(R.string.downloads_menu_download_option_next_episodes_label)
                  },
                style = typography.bodyMedium,
                color = optionColor,
              )
            }
            HorizontalDivider()
          }

          item {
            DownloadOptionItem(
              text = RemainingItemsDownloadOption.makeText(context, libraryType),
              color = optionColor,
              enabled = isForceCache.not(),
            ) {
              onRequestedDownload(RemainingItemsDownloadOption)
              onDismissRequest()
            }
            HorizontalDivider()
          }

          item {
            DownloadOptionItem(
              text = AllItemsDownloadOption.makeText(context, libraryType),
              color = optionColor,
              enabled = isForceCache.not(),
            ) {
              onRequestedDownload(AllItemsDownloadOption)
              onDismissRequest()
            }
          }

          if (seriesAvailable && libraryType == LibraryType.LIBRARY) {
            item {
              HorizontalDivider()

              DownloadOptionItem(
                text = stringResource(R.string.downloads_menu_download_option_entire_series),
                color = optionColor,
                enabled = isForceCache.not(),
                modifier = Modifier.testTag("downloadOptionEntireSeries"),
              ) {
                onRequestedSeriesDownload()
                onDismissRequest()
              }
            }
          }

          if (effectiveStatus is CacheStatus.Caching) {
            item {
              HorizontalDivider()

              DownloadOptionItem(
                text = stringResource(R.string.downloads_menu_download_option_stop_downloads),
                color = colorScheme.error,
                enabled = true,
              ) {
                onRequestedStop()
                onDismissRequest()
              }
            }
          }

          if (hasCachedEpisodes) {
            item {
              HorizontalDivider()

              DownloadOptionItem(
                text =
                  when (libraryType) {
                    LibraryType.LIBRARY -> stringResource(R.string.downloads_menu_download_option_clear_chapters)
                    LibraryType.PODCAST -> stringResource(R.string.downloads_menu_download_option_clear_episodes)
                  },
                color = colorScheme.error,
                enabled = true,
              ) {
                onRequestedDrop()
                onDismissRequest()
              }
            }
          }
        }
      }
    },
  )
}

@Composable
private fun DownloadStatusControlsSection(
  downloadState: CacheState,
  effectiveStatus: CacheStatus,
  isForceCache: Boolean,
  hasCachedEpisodes: Boolean,
  onRequestedPause: () -> Unit,
  onRequestedResume: () -> Unit,
  onRequestedRetry: () -> Unit,
  onRequestedStop: () -> Unit,
  onRequestedDrop: () -> Unit,
  onDismissRequest: () -> Unit,
) {
  val percent = resolveDownloadPercent(downloadState)
  val statusText = formatDownloadStatusText(downloadState, effectiveStatus, percent)
  val statusColor =
    when (effectiveStatus) {
      is CacheStatus.Error -> colorScheme.error
      else -> colorScheme.onSurfaceVariant
    }

  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = statusText,
      style = typography.bodyMedium,
      color = statusColor,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.testTag("downloadProgressText"),
    )

    when (effectiveStatus) {
      is CacheStatus.Caching -> {
        if (percent != null) {
          LinearProgressIndicator(
            progress = { percent / 100f },
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }

      is CacheStatus.Paused -> {
        if (percent != null) {
          LinearProgressIndicator(
            progress = { percent / 100f },
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }

      is CacheStatus.Completed, is CacheStatus.Error, is CacheStatus.Idle -> {}
    }

    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      when (effectiveStatus) {
        is CacheStatus.Caching -> {
          OutlinedButton(
            onClick = onRequestedPause,
            modifier = Modifier.testTag("downloadPauseButton"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Pause,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.notification_action_pause),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        is CacheStatus.Paused -> {
          OutlinedButton(
            onClick = onRequestedResume,
            enabled = isForceCache.not(),
            modifier = Modifier.testTag("downloadResumeButton"),
          ) {
            Icon(
              imageVector = Icons.Outlined.PlayArrow,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.notification_action_resume),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          DownloadDeleteControlButton(
            onClick = {
              if (hasCachedEpisodes) {
                onRequestedDrop()
              } else {
                onRequestedStop()
              }
              onDismissRequest()
            },
          )
        }

        is CacheStatus.Error -> {
          OutlinedButton(
            onClick = onRequestedRetry,
            enabled = isForceCache.not(),
            modifier = Modifier.testTag("downloadRetryButton"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Refresh,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.notification_action_retry),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }

          DownloadDeleteControlButton(
            onClick = {
              if (hasCachedEpisodes) {
                onRequestedDrop()
              } else {
                onRequestedStop()
              }
              onDismissRequest()
            },
          )
        }

        is CacheStatus.Completed -> {
          DownloadDeleteControlButton(
            onClick = {
              onRequestedDrop()
              onDismissRequest()
            },
          )
        }

        is CacheStatus.Idle -> {}
      }
    }
  }
}

@Composable
private fun DownloadDeleteControlButton(onClick: () -> Unit) {
  OutlinedButton(
    onClick = onClick,
    colors = ButtonDefaults.outlinedButtonColors(contentColor = colorScheme.error),
    modifier = Modifier.testTag("downloadDeleteButton"),
  ) {
    Icon(
      imageVector = Icons.Outlined.DeleteOutline,
      contentDescription = null,
      modifier = Modifier.size(18.dp),
    )
    Spacer(modifier = Modifier.width(6.dp))
    Text(
      text = stringResource(R.string.notification_action_delete),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
internal fun formatDownloadStatusText(
  downloadState: CacheState,
  effectiveStatus: CacheStatus = downloadState.status,
  percent: Int? = resolveDownloadPercent(downloadState),
): String =
  when (effectiveStatus) {
    is CacheStatus.Caching -> {
      val speedText = downloadState.bytesPerSecond.takeIf { it > 0L }?.let(downloadFormatter::formatSpeed)
      val etaText =
        downloadState.etaSeconds
          ?.takeIf { speedText != null }
          ?.let(downloadFormatter::formatEta)

      when {
        percent != null && speedText != null && etaText != null -> {
          stringResource(R.string.notification_download_progress, percent, speedText, etaText)
        }

        percent != null && speedText != null -> {
          stringResource(R.string.notification_download_progress_no_eta, percent, speedText)
        }

        percent != null -> {
          stringResource(R.string.notification_download_progress_percent, percent)
        }

        else -> {
          stringResource(R.string.download_state_queued)
        }
      }
    }

    is CacheStatus.Paused -> {
      if (percent != null) {
        stringResource(R.string.notification_download_paused, percent)
      } else {
        stringResource(R.string.download_state_paused)
      }
    }

    is CacheStatus.Error -> {
      downloadState.message?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.download_state_error)
    }

    is CacheStatus.Completed -> {
      stringResource(R.string.notification_download_progress_percent, 100)
    }

    is CacheStatus.Idle -> {
      ""
    }
  }

internal fun resolveDownloadPercent(state: CacheState): Int? =
  when {
    state.bytesTotal > 0L -> {
      ((state.bytesDone.coerceAtLeast(0L).toDouble() / state.bytesTotal.toDouble()) * 100.0)
        .roundToInt()
        .coerceIn(0, 100)
    }

    state.progress > 0.0 -> {
      (state.progress.coerceIn(0.0, 1.0) * 100.0)
        .roundToInt()
        .coerceIn(0, 100)
    }

    else -> {
      null
    }
  }

@Composable
private fun DownloadOptionItem(
  text: String,
  color: Color,
  enabled: Boolean,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  ListItem(
    modifier =
      modifier
        .fillMaxWidth()
        .clickable(enabled = enabled, onClick = onClick),
  ) {
    Row {
      Text(
        text = text,
        style = typography.bodyMedium,
        color = color,
      )
    }
  }
}
