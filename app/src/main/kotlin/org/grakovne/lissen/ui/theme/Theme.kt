package org.grakovne.lissen.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import org.grakovne.lissen.common.ColorScheme

private val LightColorScheme =
  lightColorScheme(
    primary = FoxOrange,
    onPrimary = Color.White,
    secondary = Dark,
    secondaryContainer = Color(0xFFE6E6E6),
    onSecondaryContainer = Dark,
    tertiary = FoxOrange,
    tertiaryContainer = LightBackground,
    background = LightBackground,
    surface = LightBackground,
    surfaceContainerLow = Color(0xFFF3F3F3),
    surfaceContainer = Color(0xFFEEEEEE),
    surfaceContainerHigh = Color(0xFFEEEEEE),
  )

private val DarkColorScheme =
  darkColorScheme(
    primary = FoxOrangeDimmed,
    onPrimary = Color.White,
    secondaryContainer = Color(0xFF2B2B2F),
    onSecondaryContainer = Color(0xFFECECEC),
    tertiaryContainer = Color(0xFF1A1A1A),
    surfaceContainerLow = Color(0xFF1F1E22),
    surfaceContainer = Color(0xFF26252A),
    surfaceContainerHigh = Color(0xFF2B2B2F),
  )

private val BlackColorScheme =
  darkColorScheme(
    primary = FoxOrangeDimmed,
    onPrimary = Color.White,
    secondaryContainer = Color(0xFF1E1E1E),
    onSecondaryContainer = Color(0xFFECECEC),
    background = Black,
    surface = Black,
    tertiaryContainer = Black,
    surfaceContainerLow = Color(0xFF121212),
    surfaceContainer = Color(0xFF1A1A1A),
    surfaceContainerHigh = Color(0xFF1E1E1E),
  )

@Composable
fun LissenTheme(
  colorSchemePreference: ColorScheme,
  materialYouEnabled: Boolean,
  content: @Composable () -> Unit,
) {
  val view = LocalView.current
  val window = (view.context as? Activity)?.window

  val isDarkTheme =
    when (colorSchemePreference) {
      ColorScheme.FOLLOW_SYSTEM -> isSystemInDarkTheme()
      ColorScheme.LIGHT -> false
      ColorScheme.DARK -> true
      ColorScheme.BLACK -> true
    }

  SideEffect {
    window?.let {
      WindowCompat.getInsetsController(it, view).isAppearanceLightStatusBars = !isDarkTheme
    }
  }

  val context = LocalContext.current

  val materialYouPreferred = Build.VERSION.SDK_INT > Build.VERSION_CODES.S && materialYouEnabled

  val colors =
    when {
      materialYouPreferred -> {
        if (isDarkTheme) {
          dynamicDarkColorScheme(context)
        } else {
          dynamicLightColorScheme(context)
        }
      }

      isDarkTheme && colorSchemePreference == ColorScheme.BLACK -> {
        BlackColorScheme
      }

      isDarkTheme -> {
        DarkColorScheme
      }

      else -> {
        LightColorScheme
      }
    }

  MaterialTheme(
    colorScheme = colors,
    content = content,
  )
}
