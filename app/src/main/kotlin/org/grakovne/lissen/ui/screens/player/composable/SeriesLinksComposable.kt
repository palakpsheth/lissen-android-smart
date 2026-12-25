package org.grakovne.lissen.ui.screens.player.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.domain.BookSeries

data class SeriesLink(
  val id: String?,
  val name: String,
  val label: String = name,
)

fun seriesLinks(series: List<BookSeries>): List<SeriesLink> =
  series.mapNotNull { item ->
    val cleanName = item.name.trim()
    if (cleanName.isEmpty()) return@mapNotNull null

    val cleanSequence = item.serialNumber?.trim()?.takeIf { it.isNotEmpty() }
    val cleanId = item.id?.trim()?.takeIf { it.isNotEmpty() }
    val label = if (cleanSequence != null) "$cleanName #$cleanSequence" else cleanName

    SeriesLink(
      id = cleanId,
      name = cleanName,
      label = label,
    )
  }

@Composable
fun SeriesLinksComposable(
  series: List<BookSeries>,
  onSeriesClick: (SeriesLink) -> Unit,
  modifier: Modifier = Modifier,
) {
  val links = remember(series) { seriesLinks(series) }
  if (links.isEmpty()) return

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = modifier.fillMaxWidth(),
  ) {
    links.forEachIndexed { index, link ->
      Text(
        text = link.label,
        style = typography.bodyMedium,
        color = colorScheme.onBackground.copy(alpha = 0.6f),
        textDecoration = TextDecoration.Underline,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .testTag("playerSeriesLink_$index")
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable(
              interactionSource = remember { MutableInteractionSource() },
              indication = null,
              role = Role.Button,
            ) { onSeriesClick(link) },
      )
    }
  }
}
