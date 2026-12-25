package org.grakovne.lissen.ui.screens.series.composables

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Downloading
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PauseCircleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.request.ImageRequest
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.ui.components.AsyncShimmeringImage
import org.grakovne.lissen.ui.components.BookCoverKey
import org.grakovne.lissen.ui.screens.library.composables.LibraryItemCoverSize
import org.grakovne.lissen.ui.screens.series.SeriesBookUi

@Composable
fun SeriesBookRowComposable(
  item: SeriesBookUi,
  sequenceReserve: String,
  imageLoader: ImageLoader,
  onClick: () -> Unit,
  onLongClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val openLabel = stringResource(R.string.a11y_open)

  val imageRequest =
    remember(item.book.id) {
      ImageRequest
        .Builder(context)
        .data(BookCoverKey(item.book.id))
        .build()
    }

  val stateLabel =
    when (val progressState = item.progressState) {
      is BookProgressState.Finished -> stringResource(R.string.series_book_state_finished)
      is BookProgressState.InProgress -> "${progressState.percentage}%"
      is BookProgressState.NotStarted -> stringResource(R.string.series_book_state_not_started)
    }

  val stateColor =
    when (item.progressState) {
      is BookProgressState.Finished,
      is BookProgressState.InProgress,
      -> colorScheme.primary

      is BookProgressState.NotStarted -> colorScheme.onSurfaceVariant
    }

  Row(
    modifier =
      modifier
        .fillMaxWidth()
        .testTag("seriesBook_${item.book.id}")
        .combinedClickable(
          onClickLabel = openLabel,
          role = Role.Button,
          onClick = onClick,
          onLongClick = onLongClick,
        ).padding(horizontal = 16.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    item.sequence?.let { seq ->
      SeriesSequenceLabel(
        number = seq,
        widthReserve = sequenceReserve,
      )
    }

    AsyncShimmeringImage(
      imageRequest = imageRequest,
      imageLoader = imageLoader,
      contentDescription = null,
      contentScale = ContentScale.FillBounds,
      modifier =
        Modifier
          .size(LibraryItemCoverSize)
          .aspectRatio(1f)
          .clip(RoundedCornerShape(4.dp)),
      error = painterResource(R.drawable.cover_fallback),
    )

    Spacer(modifier = Modifier.width(16.dp))

    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = item.book.title,
        style =
          typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            color = colorScheme.onBackground,
          ),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      item.book.author
        ?.takeIf { it.isNotBlank() }
        ?.let { author ->
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = author,
            style =
              typography.bodyMedium.copy(
                color = colorScheme.onBackground.copy(alpha = 0.6f),
              ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

      Spacer(modifier = Modifier.height(4.dp))

      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = stateLabel,
          style = typography.bodySmall.copy(fontWeight = FontWeight.Medium),
          color = stateColor,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier =
            Modifier
              .semantics(mergeDescendants = true) {}
              .testTag("seriesBookState_${item.book.id}"),
        )

        if (item.isDownloaded || item.downloadState.status !is CacheStatus.Idle) {
          Spacer(modifier = Modifier.width(8.dp))
          SeriesBookDownloadBadge(
            bookId = item.book.id,
            isDownloaded = item.isDownloaded,
            status = item.downloadState.status,
          )
        }
      }

      if (item.progressState is BookProgressState.InProgress) {
        Spacer(modifier = Modifier.height(6.dp))
        Box(
          modifier =
            Modifier
              .fillMaxWidth()
              .height(3.dp),
        ) {
          Box(
            modifier =
              Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(8.dp))
                .background(colorScheme.onBackground.copy(alpha = 0.2f)),
          )
          Box(
            modifier =
              Modifier
                .fillMaxWidth(item.progress.toFloat().coerceIn(0f, 1f))
                .fillMaxHeight()
                .clip(RoundedCornerShape(8.dp))
                .background(colorScheme.primary),
          )
        }
      }
    }
  }
}

@Composable
private fun SeriesBookDownloadBadge(
  bookId: String,
  isDownloaded: Boolean,
  status: CacheStatus,
) {
  val (icon, tint, contentDescription) =
    when {
      status is CacheStatus.Caching -> {
        Triple(
          Icons.Outlined.Downloading,
          colorScheme.primary,
          stringResource(R.string.download_state_queued),
        )
      }

      status is CacheStatus.Paused -> {
        Triple(
          Icons.Outlined.PauseCircleOutline,
          colorScheme.onSurfaceVariant,
          stringResource(R.string.download_state_paused),
        )
      }

      status is CacheStatus.Error -> {
        Triple(
          Icons.Outlined.ErrorOutline,
          colorScheme.error,
          stringResource(R.string.download_state_error),
        )
      }

      isDownloaded || status is CacheStatus.Completed -> {
        Triple(
          ImageVector.vectorResource(id = R.drawable.available_offline_filled),
          colorScheme.onBackground.copy(alpha = 0.6f),
          stringResource(R.string.a11y_available_offline),
        )
      }

      else -> {
        return
      }
    }

  Icon(
    imageVector = icon,
    contentDescription = contentDescription,
    tint = tint,
    modifier =
      Modifier
        .semantics(mergeDescendants = true) {}
        .testTag("seriesBookDownloadBadge_$bookId")
        .size(16.dp),
  )
}

@Composable
private fun SeriesSequenceLabel(
  number: String,
  widthReserve: String,
) {
  val style =
    typography.bodyMedium.copy(
      fontWeight = FontWeight.Medium,
      color = colorScheme.onBackground.copy(alpha = 0.5f),
    )

  Box(
    modifier = Modifier.padding(end = 10.dp),
    contentAlignment = Alignment.CenterEnd,
  ) {
    Text(text = widthReserve, style = style, maxLines = 1, modifier = Modifier.alpha(0f))
    Text(text = number, style = style, maxLines = 1)
  }
}
