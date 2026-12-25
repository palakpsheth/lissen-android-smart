package org.grakovne.lissen.ui.navigation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import org.grakovne.lissen.domain.LibraryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

// Real-data provenance: live ABS 2.37.1 collection (265 series; audited 2026-12-24) contains
// 3 ',', 3 '&' ("Carter & Lovecraft"), 15 ''', 44 '(...)', 41 ':' ("Star Wars: The New Jedi Order"),
// and 1 non-ASCII series ("Portal to Xibalbá").
class SeriesRouteTest {
  @get:Rule
  val composeRule = createComposeRule()

  @Test
  fun seriesRouteEncodesEveryArgument() {
    val route = seriesRoute("id/1", "Dune & more", "lib-1", LibraryType.LIBRARY)

    assertTrue(route, route.startsWith("series_screen/id%2F1?"))
    assertTrue(route, route.contains("seriesName=Dune%20%26%20more"))
    assertTrue(route, route.contains("seriesLibraryId=lib-1"))
    assertTrue(route, route.contains("seriesLibraryType=LIBRARY"))
  }

  @Test
  fun seriesRouteHandlesNullLibrary() {
    val route = seriesRoute("ser-1", "Dune", null, null)

    assertTrue(route, route.contains("seriesLibraryId="))
    assertTrue(route, route.contains("seriesLibraryType="))
  }

  @Test
  fun seriesRouteRoundTripsUnicodeAndSpecialCharactersThroughNavHost() {
    var receivedId: String? = null
    var receivedName: String? = null
    var receivedLibraryId: String? = null
    var receivedLibraryType: LibraryType? = null
    lateinit var navService: AppNavigationService

    composeRule.setContent {
      val navController = rememberNavController()
      navService = AppNavigationService(navController)
      TestNavHost(
        navController = navController,
        onSeriesArgs = { id, name, libraryId, libraryType ->
          receivedId = id
          receivedName = name
          receivedLibraryId = libraryId
          receivedLibraryType = libraryType
        },
      )
    }

    val cases =
      listOf(
        Triple("ser/1", "Portal to Xibalbá", LibraryType.LIBRARY),
        Triple("ser-2", "Carter & Lovecraft", LibraryType.LIBRARY),
        Triple("ser-3", "Fred, the Vampire Accountant (GraphicAudio)", LibraryType.PODCAST),
        Triple("ser-4", "Star Wars: The New Jedi Order", LibraryType.LIBRARY),
        Triple("ser-5", "Ender's Saga", LibraryType.LIBRARY),
      )

    cases.forEach { (id, name, libraryType) ->
      composeRule.runOnIdle {
        navService.showSeries(id, name, "lib-1", libraryType)
      }
      composeRule.waitForIdle()

      assertEquals(id, receivedId)
      assertEquals(name, receivedName)
      assertEquals("lib-1", receivedLibraryId)
      assertEquals(libraryType, receivedLibraryType)

      composeRule.runOnIdle {
        navService.goBack()
      }
      composeRule.waitForIdle()
    }
  }

  @Test
  fun showSeriesIgnoresBlankSeriesId() {
    lateinit var navController: NavHostController
    lateinit var navService: AppNavigationService

    composeRule.setContent {
      navController = rememberNavController()
      navService = AppNavigationService(navController)
      TestNavHost(navController = navController)
    }

    composeRule.runOnIdle {
      navService.showSeries("   ", "Dune", "lib-1", LibraryType.LIBRARY)
    }
    composeRule.waitForIdle()

    assertEquals(ROUTE_LIBRARY, navController.currentBackStackEntry?.destination?.route)
  }

  @Test
  fun showPlayerFromSeriesReplacesPriorPlayerAndPreservesSeriesBackStack() {
    lateinit var navController: NavHostController
    lateinit var navService: AppNavigationService
    var currentBookId: String? = null

    composeRule.setContent {
      navController = rememberNavController()
      navService = AppNavigationService(navController)
      TestNavHost(
        navController = navController,
        onPlayerBookId = { currentBookId = it },
      )
    }

    val sRoute = seriesRoute("ser-1", "Dune", "lib-1", LibraryType.LIBRARY)

    composeRule.runOnIdle {
      navService.showPlayer("book-a", "Dune", null)
      navService.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY)
      navService.showPlayerFromSeries(sRoute, "book-b", "Dune Messiah", null)
    }
    composeRule.waitForIdle()

    assertEquals(ROUTE_PLAYER_PATTERN, navController.currentBackStackEntry?.destination?.route)
    assertEquals("book-b", currentBookId)

    composeRule.runOnIdle { navService.goBack() }
    composeRule.waitForIdle()
    assertEquals(ROUTE_SERIES_PATTERN, navController.currentBackStackEntry?.destination?.route)

    composeRule.runOnIdle { navService.goBack() }
    composeRule.waitForIdle()
    assertEquals(ROUTE_LIBRARY, navController.currentBackStackEntry?.destination?.route)
    assertNull(navController.previousBackStackEntry)
  }

  @Test
  fun goBackOrShowLibraryFallsBackToLibraryWhenSeriesIsRootAfterPlayerReplacement() {
    lateinit var navController: NavHostController
    lateinit var navService: AppNavigationService

    composeRule.setContent {
      navController = rememberNavController()
      navService = AppNavigationService(navController)
      TestNavHost(navController = navController)
    }

    val sRoute = seriesRoute("ser-1", "Dune", "lib-1", LibraryType.LIBRARY)

    composeRule.runOnIdle {
      navController.navigate(playerRoute("book-a", "Dune", null, startInstantly = true)) {
        popUpTo(ROUTE_LIBRARY) { inclusive = true }
      }
      navService.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY)
      navService.showPlayerFromSeries(sRoute, "book-b", "Dune Messiah", null)
      navService.goBack()
    }
    composeRule.waitForIdle()

    assertEquals(ROUTE_SERIES_PATTERN, navController.currentBackStackEntry?.destination?.route)
    assertNull(navController.previousBackStackEntry)

    composeRule.runOnIdle { navService.goBackOrShowLibrary() }
    composeRule.waitForIdle()

    assertEquals(ROUTE_LIBRARY, navController.currentBackStackEntry?.destination?.route)
    assertNull(navController.previousBackStackEntry)
  }
}

@androidx.compose.runtime.Composable
private fun TestNavHost(
  navController: NavHostController,
  onSeriesArgs: (String?, String?, String?, LibraryType?) -> Unit = { _, _, _, _ -> },
  onPlayerBookId: (String?) -> Unit = {},
) {
  NavHost(navController = navController, startDestination = ROUTE_LIBRARY) {
    composable(ROUTE_LIBRARY) {}

    composable(
      route = ROUTE_PLAYER_PATTERN,
      arguments =
        listOf(
          navArgument(ARG_BOOK_ID) { type = NavType.StringType },
          navArgument(ARG_BOOK_TITLE) {
            type = NavType.StringType
            nullable = true
          },
          navArgument(ARG_BOOK_SUBTITLE) {
            type = NavType.StringType
            nullable = true
          },
          navArgument(ARG_START_INSTANTLY) {
            type = NavType.BoolType
            nullable = false
          },
          navArgument(ARG_CHAPTER_ID) {
            type = NavType.StringType
            nullable = true
          },
        ),
    ) { entry ->
      onPlayerBookId(entry.arguments?.getString(ARG_BOOK_ID))
    }

    composable(
      route = ROUTE_SERIES_PATTERN,
      arguments =
        listOf(
          navArgument(ARG_SERIES_ID) { type = NavType.StringType },
          navArgument(ARG_SERIES_NAME) {
            type = NavType.StringType
            nullable = true
          },
          navArgument(ARG_SERIES_LIBRARY_ID) {
            type = NavType.StringType
            nullable = true
          },
          navArgument(ARG_SERIES_LIBRARY_TYPE) {
            type = NavType.StringType
            nullable = true
          },
        ),
    ) { entry ->
      val id = entry.arguments?.getString(ARG_SERIES_ID)
      val name = entry.arguments?.getString(ARG_SERIES_NAME)
      val libraryId = entry.arguments?.getString(ARG_SERIES_LIBRARY_ID)?.takeIf { it.isNotBlank() }
      val libraryType =
        entry.arguments?.getString(ARG_SERIES_LIBRARY_TYPE)?.let {
          runCatching { LibraryType.valueOf(it) }.getOrNull()
        }
      onSeriesArgs(id, name, libraryId, libraryType)
    }
  }
}
