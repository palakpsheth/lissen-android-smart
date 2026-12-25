package org.grakovne.lissen.ui.screens.series.composables

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import org.grakovne.lissen.R
import org.grakovne.lissen.ui.screens.library.composables.GroupCoverStack

@Composable
fun SeriesHeaderComposable(
  seriesId: String,
  title: String,
  author: String?,
  coverItemIds: List<String>,
  totalCount: Int,
  finishedCount: Int,
  imageLoader: ImageLoader,
  onLongClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier =
      modifier
        .fillMaxWidth()
        .testTag("seriesHeader")
        .combinedClickable(
          onLongClickLabel = stringResource(R.string.a11y_menu),
          onClick = {},
          onLongClick = onLongClick,
        ).padding(horizontal = 16.dp, vertical = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    GroupCoverStack(
      groupId = seriesId,
      coverItemIds = coverItemIds,
      imageLoader = imageLoader,
      modifier = Modifier.size(72.dp),
    )

    Spacer(modifier = Modifier.width(16.dp))

    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = title,
        style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .semantics(mergeDescendants = true) {}
            .testTag("seriesHeaderTitle"),
      )

      author
        ?.takeIf { it.isNotBlank() }
        ?.let { authorName ->
          Spacer(modifier = Modifier.height(2.dp))
          Text(
            text = authorName,
            style = typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
              Modifier
                .semantics(mergeDescendants = true) {}
                .testTag("seriesHeaderAuthor"),
          )
        }

      Spacer(modifier = Modifier.height(4.dp))

      Text(
        text = pluralStringResource(R.plurals.series_books_count, totalCount, totalCount),
        style = typography.bodySmall,
        color = colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .semantics(mergeDescendants = true) {}
            .testTag("seriesHeaderBookCount"),
      )

      Spacer(modifier = Modifier.height(2.dp))

      Text(
        text = stringResource(R.string.series_progress_summary, finishedCount, totalCount),
        style = typography.bodySmall,
        color = colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .semantics(mergeDescendants = true) {}
            .testTag("seriesHeaderSummary"),
      )
    }
  }
}
