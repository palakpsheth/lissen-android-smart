package org.grakovne.lissen.ui.screens.visual

import android.content.pm.ActivityInfo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.ui.captureUiAuditScreenshot
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.screens.library.composables.AuthorComposable
import org.grakovne.lissen.ui.screens.library.composables.LibraryGridSpacing
import org.grakovne.lissen.ui.screens.library.composables.QuickSettingsComposable
import org.grakovne.lissen.ui.screens.library.composables.expandedGroup
import org.grakovne.lissen.ui.screens.library.composables.gridExpansion
import org.grakovne.lissen.ui.screens.library.composables.libraryGridColumns
import org.grakovne.lissen.ui.screens.library.composables.rememberGroupRevealState
import org.grakovne.lissen.ui.setSystemFontScale
import org.grakovne.lissen.ui.switchAuditScheme
import org.grakovne.lissen.ui.withThemedAuditActivity
import org.grakovne.lissen.viewmodel.CachingModelView
import org.grakovne.lissen.viewmodel.LibraryGroupsState
import org.grakovne.lissen.viewmodel.LibrarySettingsViewModel
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AuthorOrderingUxVisualAndroidTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  private val targetContext
    get() = InstrumentationRegistry.getInstrumentation().targetContext

  private val imageLoader by lazy { ImageLoader.Builder(targetContext).build() }

  @After
  fun resetDeviceDisplayState() {
    setSystemFontScale(1.0f)
  }

  private fun provenanceAuthorEntries(): List<LibraryEntry.AuthorEntry> =
    listOf(
      LibraryEntry.AuthorEntry("aut-tchaikovsky", "Adrian Tchaikovsky", 4),
      LibraryEntry.AuthorEntry("aut-mccaffrey", "Anne McCaffrey", 3),
      LibraryEntry.AuthorEntry("aut-herbert", "Frank Herbert", 6),
    )

  private fun provenanceAuthorBooks(): List<Book> =
    listOf(
      Book(
        id = "b-sota2",
        subtitle = null,
        series = "Shadows of the Apt #02",
        title = "Dragonfly Falling",
        author = "Adrian Tchaikovsky",
        publishedYear = "2009",
      ),
      Book(
        id = "b-cot1",
        subtitle = null,
        series = "Children of Time #01",
        title = "Children of Time",
        author = "Adrian Tchaikovsky",
        publishedYear = "2017",
      ),
      Book(
        id = "b-wta",
        subtitle = null,
        series = null,
        title = "Walking to Aldebaran",
        author = "Adrian Tchaikovsky",
        publishedYear = "2019",
      ),
      Book(
        id = "b-sota1",
        subtitle = null,
        series = "Shadows of the Apt #01",
        title = "Empire in Black and Gold",
        author = "Adrian Tchaikovsky",
        publishedYear = "2020",
      ),
    )

  @Test
  fun audit28_expandedAuthorList_lightDarkBlackFont130AndLandscape() {
    val navController = mockk<AppNavigationService>(relaxed = true)
    val authors = provenanceAuthorEntries()
    val books = provenanceAuthorBooks()
    val listView = LibraryViewSettings(LibraryViewType.LIST)
    val content: @Composable () -> Unit = {
      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
      ) {
        AuthorComposable(
          author = authors[0],
          expanded = true,
          loading = false,
          books = books,
          imageLoader = imageLoader,
          navController = navController,
          onToggle = {},
          onPrefetch = {},
          viewSettings = listView,
        )
        Spacer(modifier = Modifier.height(4.dp))
        AuthorComposable(
          author = authors[1],
          expanded = false,
          loading = false,
          books = emptyList(),
          imageLoader = imageLoader,
          navController = navController,
          onToggle = {},
          onPrefetch = {},
          viewSettings = listView,
        )
      }
    }

    fun assertAuthorListLayout() {
      composeRule.onNodeWithTag("authorItem_aut-tchaikovsky").assertIsDisplayed()
      val row0 = composeRule.onNodeWithTag("bookItem_b-sota2").assertIsDisplayed().getUnclippedBoundsInRoot()
      val row1 = composeRule.onNodeWithTag("bookItem_b-cot1").assertIsDisplayed().getUnclippedBoundsInRoot()
      composeRule.onNodeWithText("2009 · Shadows of the Apt #02").assertIsDisplayed()
      composeRule.onNodeWithText("2017 · Children of Time #01").assertIsDisplayed()
      assertTrue("Author list book rows overlap: row0=$row0 row1=$row1", row0.bottom <= row1.top + 1.dp)
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "28_author_expanded_list_light",
        ColorScheme.DARK to "28_author_expanded_list_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        assertAuthorListLayout()
        composeRule.onNodeWithText("2019").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      assertAuthorListLayout()
      composeRule.onNodeWithText("2019").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("28_author_expanded_list_black_font130")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      assertAuthorListLayout()
      composeRule.captureUiAuditScreenshot("28_author_expanded_list_landscape_black_font130")
    }
  }

  @Test
  fun audit29_expandedAuthorGrid_lightDarkBlackFont130AndLandscape() {
    val navController = mockk<AppNavigationService>(relaxed = true)
    val authors: List<LibraryEntry> = provenanceAuthorEntries()
    val books = provenanceAuthorBooks()
    val gridView = LibraryViewSettings(LibraryViewType.GRID)
    val groups =
      LibraryGroupsState(
        expanded = setOf("aut-tchaikovsky"),
        books = mapOf("aut-tchaikovsky" to books),
      )

    val content: @Composable () -> Unit = {
      val pager = remember { flowOf(PagingData.from(authors)) }
      val library = pager.collectAsLazyPagingItems()
      val state = rememberLazyGridState()
      val reveal = rememberGroupRevealState()
      val columns = libraryGridColumns()
      val expansion = library.gridExpansion("aut-tchaikovsky", columns, groups)

      LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = state,
        modifier =
          Modifier
            .testTag("libraryGrid")
            .fillMaxSize()
            .systemBarsPadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(LibraryGridSpacing),
      ) {
        val rowEnd = expansion?.rowEnd ?: library.itemCount
        items(count = rowEnd, key = { "author_grid_$it" }) { index ->
          val entry = library[index] as? LibraryEntry.AuthorEntry ?: return@items
          AuthorComposable(
            author = entry,
            expanded = entry.id in groups.expanded,
            loading = false,
            books = groups.books[entry.id].orEmpty(),
            imageLoader = imageLoader,
            navController = navController,
            onToggle = {},
            onPrefetch = {},
            viewSettings = gridView,
          )
        }
        expansion?.let {
          expandedGroup(
            expansion = it,
            columns = columns,
            groups = groups,
            state = state,
            reveal = reveal,
            imageLoader = imageLoader,
            navController = navController,
            onCollapse = {},
          )
        }
      }
    }

    fun assertAuthorGridLayout() {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("bookItem_b-sota2"), WAIT_MS)
      composeRule.onNodeWithTag("authorItem_aut-tchaikovsky").assertIsDisplayed()
      composeRule.onNodeWithTag("collapseGroup_aut-tchaikovsky").assertIsDisplayed()
      composeRule.onNodeWithTag("bookItem_b-sota2").assertIsDisplayed()
      composeRule.onNodeWithTag("bookItem_b-cot1").assertIsDisplayed()
      composeRule.onNodeWithText("2009").assertIsDisplayed()
      composeRule.onNodeWithText("2017").assertIsDisplayed()
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "29_author_expanded_grid_light",
        ColorScheme.DARK to "29_author_expanded_grid_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        assertAuthorGridLayout()
        composeRule.onNodeWithText("2019").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      assertAuthorGridLayout()
      composeRule.onNodeWithText("2019").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("29_author_expanded_grid_black_font130")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      assertAuthorGridLayout()
      composeRule.captureUiAuditScreenshot("29_author_expanded_grid_landscape_black_font130")
    }
  }

  @Test
  fun audit30_quickSettingsAuthorSortSheet_lightDarkBlackFont130AndLandscape() {
    val navController = mockk<AppNavigationService>(relaxed = true)
    val cachingModelView =
      mockk<CachingModelView>(relaxed = true) {
        every { forceCache } returns MutableStateFlow(false)
      }
    val librarySettingsViewModel =
      mockk<LibrarySettingsViewModel>(relaxed = true) {
        every { hideCompleted } returns MutableStateFlow(false)
        every { libraryViewSettings } returns MutableStateFlow(LibraryViewSettings(LibraryViewType.LIST))
        every { libraryGrouping } returns MutableStateFlow(LibraryGrouping.AUTHOR)
        every { preferredLibraryOrdering } returns
          MutableStateFlow(
            LibraryOrderingConfiguration(
              option = LibraryOrderingOption.PUBLISHED_YEAR,
              direction = LibraryOrderingDirection.ASCENDING,
            ),
          )
      }
    val libraryViewModel =
      mockk<LibraryViewModel>(relaxed = true) {
        every { fetchPreferredLibraryType() } returns LibraryType.LIBRARY
      }

    val content: @Composable () -> Unit = {
      QuickSettingsComposable(
        cachingModelView = cachingModelView,
        onDismissRequest = {},
        onForceLocalToggled = {},
        onHideCompletedToggled = {},
        onViewSettingsChanged = {},
        onGroupingSelected = {},
        onSortingChanged = {},
        navController = navController,
        librarySettingsViewModel = librarySettingsViewModel,
        libraryViewModel = libraryViewModel,
      )
    }

    fun expandAndAssertSortOptions() {
      composeRule.waitUntilAtLeastOneExists(hasTestTag("libraryQuickSettingsSortPicker"), WAIT_MS)
      composeRule.onNodeWithTag("libraryQuickSettingsSortPicker").performScrollTo().performClick()
      composeRule.waitUntilAtLeastOneExists(hasTestTag("sortOption_PUBLISHED_YEAR"), WAIT_MS)
      composeRule.onNodeWithTag("sortOption_SERIES").performScrollTo()
      composeRule
        .onNodeWithTag("sortOption_PUBLISHED_YEAR")
        .assertIsDisplayed()
        .assertIsEnabled()
        .assertIsSelected()
      composeRule.onNodeWithTag("sortOption_AUTHOR").assertIsNotEnabled()
      composeRule.onNodeWithTag("sortOption_SERIES").assertIsEnabled()
      val sheetBounds = composeRule.onNodeWithTag("bottomSheetContent").getUnclippedBoundsInRoot()
      val yearOptionBounds = composeRule.onNodeWithTag("sortOption_PUBLISHED_YEAR").getUnclippedBoundsInRoot()
      assertTrue(
        "Published year sort option overflowed sheet: option=$yearOptionBounds sheet=$sheetBounds",
        yearOptionBounds.right <= sheetBounds.right + 1.dp,
      )
    }

    composeRule.withThemedAuditActivity(fontScale = 1.0f, content = content) { schemeState ->
      expandAndAssertSortOptions()
      composeRule.captureUiAuditScreenshot("30_quick_settings_author_sort_light")

      composeRule.switchAuditScheme(schemeState, ColorScheme.DARK)
      composeRule.onNodeWithTag("sortOption_PUBLISHED_YEAR").assertIsDisplayed().assertIsSelected()
      composeRule.captureUiAuditScreenshot("30_quick_settings_author_sort_dark")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      expandAndAssertSortOptions()
      composeRule.captureUiAuditScreenshot("30_quick_settings_author_sort_black_font130")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = content,
    ) {
      expandAndAssertSortOptions()
      composeRule.captureUiAuditScreenshot("30_quick_settings_author_sort_landscape_black_font130")
    }
  }

  private companion object {
    const val WAIT_MS = 10_000L
  }
}
