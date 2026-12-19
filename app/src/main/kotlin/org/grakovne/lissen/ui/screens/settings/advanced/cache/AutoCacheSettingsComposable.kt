package org.grakovne.lissen.ui.screens.settings.advanced.cache

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.R
import org.grakovne.lissen.common.withHaptic
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.makeId
import org.grakovne.lissen.ui.components.LissenModalBottomSheet
import org.grakovne.lissen.ui.components.slider.CommonSlider
import org.grakovne.lissen.ui.screens.common.DOWNLOAD_OPTION_ALL
import org.grakovne.lissen.ui.screens.common.DOWNLOAD_OPTION_OFF
import org.grakovne.lissen.ui.screens.common.makeText
import org.grakovne.lissen.ui.screens.common.toDownloadOption
import org.grakovne.lissen.ui.screens.common.toSliderValue
import org.grakovne.lissen.ui.screens.settings.composable.CommonSettingsItem
import org.grakovne.lissen.viewmodel.DownloadSettingsViewModel
import kotlin.math.roundToInt

private val presetCounts = listOf(1, 3, 5, 10)
private val presetButtons = listOf<Int?>(null) + presetCounts + DOWNLOAD_OPTION_ALL
private val sliderLabeledIndexes = (listOf(DOWNLOAD_OPTION_OFF, 1) + (5..DOWNLOAD_OPTION_ALL step 5) + DOWNLOAD_OPTION_ALL).distinct()

@Composable
fun AutoCacheSettingsComposable(
  viewModel: DownloadSettingsViewModel,
  libraryType: LibraryType,
) {
  val context = LocalContext.current
  var autoCacheExpanded by rememberSaveable { mutableStateOf(false) }
  val preferredDownloadOption by viewModel.preferredAutoDownloadOption.collectAsState()

  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .clickable { autoCacheExpanded = true }
        .testTag("autoDownloadOptionRow")
        .padding(horizontal = 24.dp, vertical = 12.dp),
  ) {
    Column(
      modifier = Modifier.weight(1f),
    ) {
      Text(
        text = stringResource(R.string.settings_download_automatically_title),
        style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(bottom = 4.dp),
      )
      Text(
        text = preferredDownloadOption.toSettingsItem(context, libraryType).name,
        style = typography.bodyMedium,
        color = colorScheme.onSurfaceVariant,
      )
    }
  }

  if (autoCacheExpanded) {
    AutoCacheOptionsSheet(
      selectedOption = preferredDownloadOption,
      libraryType = libraryType,
      onOptionSelected = { viewModel.preferAutoDownloadOption(it) },
      onDismissRequest = { autoCacheExpanded = false },
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutoCacheOptionsSheet(
  selectedOption: DownloadOption?,
  libraryType: LibraryType,
  onOptionSelected: (DownloadOption?) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val context = LocalContext.current
  val view = LocalView.current
  val allPresetLabel = stringResource(R.string.settings_download_automatically_all)

  var value by rememberSaveable { mutableIntStateOf(selectedOption.toSliderValue()) }
  // the exact saved option, so tapping the preset that maps to the same slider value
  // (e.g. remaining chapters vs All) does not silently rewrite it to a different option
  var currentOption by remember { mutableStateOf(selectedOption) }

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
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
          text = stringResource(R.string.settings_download_automatically_title),
          style = typography.bodyLarge,
        )

        CommonSlider(
          internalValue = value,
          range = DOWNLOAD_OPTION_OFF..DOWNLOAD_OPTION_ALL,
          formatHeader = { current ->
            current
              .roundToInt()
              .coerceIn(DOWNLOAD_OPTION_OFF, DOWNLOAD_OPTION_ALL)
              .toDownloadOption()
              .makeText(context, libraryType)
          },
          formatIndex = { index ->
            when {
              index <= DOWNLOAD_OPTION_OFF -> Icons.Outlined.Close
              index >= DOWNLOAD_OPTION_ALL -> allPresetLabel
              else -> index
            }
          },
          labeledIndexes = sliderLabeledIndexes,
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 16.dp),
          onUpdate = {
            val rounded = it.roundToInt().coerceIn(DOWNLOAD_OPTION_OFF, DOWNLOAD_OPTION_ALL)
            if (rounded != value) {
              value = rounded
              currentOption = rounded.toDownloadOption()
              onOptionSelected(currentOption)
            }
          },
        )

        Row(
          modifier = Modifier.widthIn(max = 336.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          presetButtons.forEach { preset ->
            val selected =
              when (preset) {
                null -> currentOption == null
                else -> currentOption.toSliderValue() == preset
              }

            FilledTonalButton(
              onClick = {
                withHaptic(view) {
                  val target = preset ?: DOWNLOAD_OPTION_OFF
                  value = target
                  currentOption =
                    if (target == currentOption.toSliderValue()) {
                      currentOption
                    } else {
                      target.toDownloadOption()
                    }
                  onOptionSelected(currentOption)
                }
              },
              modifier = Modifier.weight(1f).aspectRatio(1f),
              shape = CircleShape,
              colors =
                ButtonDefaults.filledTonalButtonColors(
                  containerColor =
                    if (selected) colorScheme.primary else colorScheme.surfaceContainer,
                  contentColor =
                    if (selected) colorScheme.onPrimary else colorScheme.onSurfaceVariant,
                ),
              contentPadding = PaddingValues(0.dp),
            ) {
              if (preset == null) {
                val fontSize = typography.labelMedium.fontSize
                val iconSize = with(LocalDensity.current) { fontSize.toDp() } * 1.5f

                Icon(
                  imageVector = Icons.Outlined.Close,
                  contentDescription = null,
                  modifier = Modifier.size(iconSize),
                )
              } else {
                Text(
                  text = if (preset == DOWNLOAD_OPTION_ALL) allPresetLabel else "$preset",
                  style =
                    if (selected) {
                      typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                    } else {
                      typography.labelMedium
                    },
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }
            }
          }
        }
      }
    },
  )
}

private fun DownloadOption?.toSettingsItem(
  context: Context,
  libraryType: LibraryType,
): CommonSettingsItem =
  CommonSettingsItem(
    id = this.makeId(),
    name = this.makeText(context, libraryType),
    icon = null,
  )
