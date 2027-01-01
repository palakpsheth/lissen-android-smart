package org.grakovne.lissen.ui.screens.settings.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.grakovne.lissen.BuildConfig
import org.grakovne.lissen.R
import timber.log.Timber

private const val DEBUG_SUFFIX = " (DEBUG)"

internal fun formatAppVersionLine(
  appName: String,
  versionName: String,
): String {
  val normalizedAppName =
    if (appName.endsWith(DEBUG_SUFFIX) && versionName.endsWith(DEBUG_SUFFIX)) {
      appName.removeSuffix(DEBUG_SUFFIX)
    } else {
      appName
    }
  return "$normalizedAppName $versionName"
}

@Composable
fun LicenseFooterComposable() {
  val uriHandler = LocalUriHandler.current

  Column(
    modifier =
      Modifier
        .testTag("settingsFooter")
        .fillMaxWidth()
        .padding(16.dp),
  ) {
    HorizontalDivider(
      modifier = Modifier.padding(horizontal = 12.dp),
      color = colorScheme.onSurface.copy(alpha = 0.2f),
    )

    Text(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(top = 16.dp)
          .align(Alignment.CenterHorizontally),
      text = formatAppVersionLine(stringResource(R.string.app_name), BuildConfig.VERSION_NAME),
      style =
        TextStyle(
          fontFamily = FontFamily.Monospace,
          textAlign = TextAlign.Center,
        ),
    )
    Text(
      modifier =
        Modifier
          .fillMaxWidth()
          .clickable {
            try {
              uriHandler.openUri("https://github.com/GrakovNe/lissen-android")
            } catch (ex: Exception) {
              Timber.d("Unable to open upstream repository link due to ${ex.message}")
            }
          }.padding(top = 6.dp)
          .align(Alignment.CenterHorizontally),
      text = stringResource(R.string.fork_attribution_footer),
      style =
        TextStyle(
          fontFamily = FontFamily.Monospace,
          textAlign = TextAlign.Center,
          color = colorScheme.primary,
        ),
    )
    Text(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(top = 8.dp)
          .align(Alignment.CenterHorizontally),
      text = "© 2024-2027 Max Grakov. MIT License",
      style =
        TextStyle(
          fontFamily = FontFamily.Monospace,
          textAlign = TextAlign.Center,
        ),
    )
  }
}
