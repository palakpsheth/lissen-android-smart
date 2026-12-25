package org.grakovne.lissen.ui.navigation

import android.net.Uri
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.navOptions
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AppNavigationServiceTest {
  private val host = mockk<NavHostController>(relaxed = true)
  private val service = AppNavigationService(host)

  @BeforeEach
  fun setUp() {
    mockkStatic(Uri::class)
    every { Uri.encode(any()) } answers { firstArg<String>() }
  }

  @AfterEach
  fun tearDown() {
    unmockkStatic(Uri::class)
  }

  @Test
  fun `showSeries ignores blank seriesId`() {
    service.showSeries("   ", "Dune", "lib-1", LibraryType.LIBRARY)

    verify(exactly = 0) { host.navigate(any<String>(), any<NavOptionsBuilder.() -> Unit>()) }
  }

  @Test
  fun `showSeries navigates with encoded route when seriesId is present`() {
    service.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY)

    verify(exactly = 1) {
      host.navigate(
        "series_screen/ser-1?seriesName=Dune&seriesLibraryId=lib-1&seriesLibraryType=LIBRARY",
        any<NavOptionsBuilder.() -> Unit>(),
      )
    }
  }

  @Test
  fun `showPlayerFromSeries skips pop when no player is on back stack`() {
    every { host.getBackStackEntry(ROUTE_PLAYER_PATTERN) } throws IllegalArgumentException("not found")

    service.showPlayerFromSeries("series_screen/ser-1?seriesName=Dune&seriesLibraryId=&seriesLibraryType=", "b2", "Book 2", null)

    verify(exactly = 1) {
      host.navigate(
        "player_screen/b2?bookTitle=Book 2&bookSubtitle=&startInstantly=false",
        any<NavOptionsBuilder.() -> Unit>(),
      )
    }
    verify(exactly = 0) {
      host.navigate(
        match<String> { it.startsWith("$ROUTE_SERIES/") },
        any<NavOptionsBuilder.() -> Unit>(),
      )
    }
  }

  @Test
  fun `showPlayerFromSeries re-anchors series before opening player when player is on back stack`() {
    every { host.getBackStackEntry(ROUTE_PLAYER_PATTERN) } returns mockk<NavBackStackEntry>()
    val seriesRoute = "series_screen/ser-1?seriesName=Dune&seriesLibraryId=lib-1&seriesLibraryType=LIBRARY"

    service.showPlayerFromSeries(seriesRoute, "b2", "Book 2", "Sub")

    verifyOrder {
      host.navigate(seriesRoute, any<NavOptionsBuilder.() -> Unit>())
      host.navigate(
        "player_screen/b2?bookTitle=Book 2&bookSubtitle=Sub&startInstantly=false",
        any<NavOptionsBuilder.() -> Unit>(),
      )
    }
  }

  @Test
  fun `goBackOrShowLibrary pops when previous entry exists`() {
    every { host.previousBackStackEntry } returns mockk<NavBackStackEntry>()

    service.goBackOrShowLibrary()

    verify(exactly = 1) { host.popBackStack() }
    verify(exactly = 0) { host.navigate(ROUTE_LIBRARY, any<NavOptionsBuilder.() -> Unit>()) }
  }

  @Test
  fun `goBackOrShowLibrary falls back to library when no previous entry exists`() {
    val startDestination = mockk<NavDestination>(relaxed = true) { every { id } returns 1 }
    val graph =
      mockk<NavGraph>(relaxed = true) {
        every { startDestinationId } returns 1
        every { findNode(1) } returns startDestination
      }
    every { host.previousBackStackEntry } returns null
    every { host.currentBackStackEntry } returns null
    every { host.graph } returns graph

    service.goBackOrShowLibrary()

    verify(exactly = 0) { host.popBackStack() }
    verify(exactly = 1) { host.navigate(ROUTE_LIBRARY, any<NavOptionsBuilder.() -> Unit>()) }
  }

  @Test
  fun `showLogin pops the entire nav graph inclusively`() {
    val startDestination = mockk<NavDestination>(relaxed = true) { every { id } returns 1 }
    val graph =
      mockk<NavGraph>(relaxed = true) {
        every { id } returns 99
        every { startDestinationId } returns 1
        every { findNode(1) } returns startDestination
      }
    val optionsSlot = slot<NavOptionsBuilder.() -> Unit>()
    every { host.graph } returns graph
    every { host.navigate(ROUTE_LOGIN, capture(optionsSlot)) } just runs

    service.showLogin()

    val options = navOptions(optionsSlot.captured)
    assertEquals(99, options.popUpToId)
    assertTrue(options.isPopUpToInclusive())
    assertTrue(options.shouldLaunchSingleTop())
  }

  @Test
  fun `showLibrary with clearHistory pops the entire nav graph inclusively`() {
    val startDestination = mockk<NavDestination>(relaxed = true) { every { id } returns 1 }
    val graph =
      mockk<NavGraph>(relaxed = true) {
        every { id } returns 77
        every { startDestinationId } returns 1
        every { findNode(1) } returns startDestination
      }
    val optionsSlot = slot<NavOptionsBuilder.() -> Unit>()
    every { host.graph } returns graph
    every { host.previousBackStackEntry } returns mockk<NavBackStackEntry>()
    every { host.navigate(ROUTE_LIBRARY, capture(optionsSlot)) } just runs

    service.showLibrary(clearHistory = true)

    val options = navOptions(optionsSlot.captured)
    assertEquals(77, options.popUpToId)
    assertTrue(options.isPopUpToInclusive())
    assertFalse(options.shouldRestoreState())
    assertTrue(options.shouldLaunchSingleTop())
  }

  @Test
  fun `showLibrary without clearHistory pops to start destination and preserves state`() {
    val startDestination = mockk<NavDestination>(relaxed = true) { every { id } returns 1 }
    val graph =
      mockk<NavGraph>(relaxed = true) {
        every { id } returns 77
        every { startDestinationId } returns 1
        every { findNode(1) } returns startDestination
      }
    val optionsSlot = slot<NavOptionsBuilder.() -> Unit>()
    every { host.graph } returns graph
    every { host.navigate(ROUTE_LIBRARY, capture(optionsSlot)) } just runs

    service.showLibrary(clearHistory = false)

    val options = navOptions(optionsSlot.captured)
    assertEquals(1, options.popUpToId)
    assertFalse(options.isPopUpToInclusive())
    assertTrue(options.shouldRestoreState())
    assertTrue(options.shouldLaunchSingleTop())
  }
}
