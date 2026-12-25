package org.grakovne.lissen.ui.navigation

import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import org.grakovne.lissen.domain.LibraryType

class AppNavigationService(
  private val host: NavHostController,
) {
  fun showLibrary(clearHistory: Boolean = false) {
    host.navigate(ROUTE_LIBRARY) {
      val startId = host.graph.findStartDestination().id
      val popTargetId =
        if (clearHistory && host.previousBackStackEntry == null) {
          host.currentBackStackEntry?.destination?.id ?: startId
        } else {
          startId
        }
      popUpTo(popTargetId) {
        inclusive = clearHistory
        saveState = !clearHistory
      }

      launchSingleTop = true
      restoreState = !clearHistory
    }
  }

  fun showLinkedSearch(token: String) {
    host.navigate(libraryRoute(token)) { launchSingleTop = true }
  }

  fun goBack() {
    if (host.previousBackStackEntry != null) {
      host.popBackStack()
    }
  }

  fun goBackOrShowLibrary() {
    if (host.previousBackStackEntry != null) {
      host.popBackStack()
    } else {
      showLibrary(clearHistory = true)
    }
  }

  fun showSeries(
    seriesId: String,
    seriesName: String,
    libraryId: String?,
    libraryType: LibraryType?,
  ) {
    if (seriesId.isBlank()) return

    host.navigate(seriesRoute(seriesId, seriesName, libraryId, libraryType)) {
      launchSingleTop = true
    }
  }

  fun showPlayerFromSeries(
    seriesRoute: String,
    bookId: String,
    bookTitle: String,
    bookSubtitle: String?,
  ) {
    val hasPlayerOnBackStack =
      runCatching { host.getBackStackEntry(ROUTE_PLAYER_PATTERN) }.isSuccess

    if (hasPlayerOnBackStack && seriesRoute.isNotBlank()) {
      host.navigate(seriesRoute) {
        popUpTo(ROUTE_PLAYER_PATTERN) { inclusive = true }
        launchSingleTop = true
      }
    }

    host.navigate(playerRoute(bookId, bookTitle, bookSubtitle)) {
      launchSingleTop = true
    }
  }

  fun showPlayer(
    bookId: String,
    bookTitle: String,
    bookSubtitle: String?,
    startInstantly: Boolean = false,
    chapterId: String? = null,
  ) {
    host.navigate(playerRoute(bookId, bookTitle, bookSubtitle, startInstantly, chapterId)) {
      launchSingleTop = true
    }
  }

  fun showSettings() = host.navigate(ROUTE_SETTINGS)

  fun showCustomHeadersSettings() = host.navigate(ROUTE_SETTINGS_CUSTOM_HEADERS)

  fun showConnectionSettings() = host.navigate(ROUTE_SETTINGS_CONNECTION)

  fun showClientCertificateSettings() = host.navigate(ROUTE_SETTINGS_CLIENT_CERTIFICATE)

  fun showSeekSettings() = host.navigate(ROUTE_SETTINGS_SEEK)

  fun showSleepTimerSettings() = host.navigate(ROUTE_SETTINGS_SLEEP_TIMER)

  fun showCachedItemsSettings() = host.navigate(ROUTE_SETTINGS_CACHED_ITEMS)

  fun showCacheSettings() = host.navigate(ROUTE_SETTINGS_CACHE)

  fun showAdvancedSettings() = host.navigate(ROUTE_SETTINGS_ADVANCED)

  fun showConfigBackupSettings() = host.navigate(ROUTE_SETTINGS_CONFIG_BACKUP)

  fun showPlaybackPreferences() = host.navigate(ROUTE_SETTINGS_PLAYBACK)

  fun showAppearancePreferences() = host.navigate(ROUTE_SETTINGS_APPEARANCE)

  fun showLogin() {
    host.navigate(ROUTE_LOGIN) {
      val startId = host.graph.findStartDestination().id
      popUpTo(startId) { inclusive = true }

      launchSingleTop = true
    }
  }
}
