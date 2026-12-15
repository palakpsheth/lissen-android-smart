package org.grakovne.lissen.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.ui.activity.AppActivity
import org.grakovne.lissen.ui.screens.common.makeText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CacheSettingsE2ETest {
  @get:Rule(order = 0)
  val grantPermissionsRule: GrantPermissionRule =
    GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

  @get:Rule(order = 1)
  val hiltRule = HiltAndroidRule(this)

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var playbackTeardown: PlaybackGraphTeardown

  @Inject
  lateinit var downloadPreferences: DownloadPreferences

  @Inject
  lateinit var libraryPreferences: LibraryPreferences

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        preferencesReset.clearAll()
        E2ESession.restore()
      }

      override fun after() {
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  private fun expectedEntireBookHeader(): String =
    AllItemsDownloadOption.makeText(
      InstrumentationRegistry.getInstrumentation().targetContext,
      libraryPreferences.getPreferredLibraryType(),
    )

  private fun entireBookHeaderMatcher(): SemanticsMatcher =
    SemanticsMatcher.expectValue(
      SemanticsProperties.StateDescription,
      expectedEntireBookHeader(),
    )

  @After
  fun clearDownloadOption() {
    downloadPreferences.saveAutoDownloadOption(null)
  }

  private fun navigateToCacheSettings() {
    composeRule.loginToLibrary()
    composeRule.onNodeWithContentDescription("Menu").performClick()
    composeRule.onNodeWithText("Application settings").performClick()
    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("settingsScreen"),
      timeoutMillis = TIMEOUT_MS,
    )
    composeRule.onNodeWithText("Downloads").performScrollTo().performClick()
    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Storage location"),
      timeoutMillis = TIMEOUT_MS,
    )
  }

  @Test
  fun cacheSettings_screenIsReachableFromSettings() {
    navigateToCacheSettings()

    composeRule.onNodeWithText("Storage location").assertExists()
    composeRule.onNodeWithText("Manage saved content").assertExists()
  }

  @Test
  fun cacheSettings_delayedAutodownloadSectionIsVisible() {
    navigateToCacheSettings()

    composeRule.onNodeWithText("Wait a short time before starting download").assertExists()
  }

  @Test
  fun autoDownloadSheet_allPresetPersistsEntireBook() {
    downloadPreferences.saveAutoDownloadOption(null)
    navigateToCacheSettings()

    composeRule.onNodeWithTag("autoDownloadOptionRow").performClick()
    composeRule.waitUntilAtLeastOneExists(matcher = hasText("All"), timeoutMillis = TIMEOUT_MS)
    composeRule.onNodeWithText("All").performClick()
    composeRule.waitForIdle()

    assertEquals(AllItemsDownloadOption, downloadPreferences.getAutoDownloadOption())
    composeRule.onNode(entireBookHeaderMatcher()).assertExists()
  }

  @Test
  fun autoDownloadSheet_reflectsSavedEntireBookOption() {
    downloadPreferences.saveAutoDownloadOption(AllItemsDownloadOption)
    navigateToCacheSettings()

    composeRule.onNodeWithTag("autoDownloadOptionRow").performClick()
    composeRule.waitUntilAtLeastOneExists(matcher = entireBookHeaderMatcher(), timeoutMillis = TIMEOUT_MS)
  }

  @Test
  fun autoDownloadSheet_openingDoesNotRewriteSavedOption() {
    downloadPreferences.saveAutoDownloadOption(RemainingItemsDownloadOption)
    navigateToCacheSettings()

    composeRule.onNodeWithTag("autoDownloadOptionRow").performClick()
    composeRule.waitUntilAtLeastOneExists(matcher = hasText("All"), timeoutMillis = TIMEOUT_MS)
    composeRule.waitForIdle()

    assertEquals(RemainingItemsDownloadOption, downloadPreferences.getAutoDownloadOption())
  }

  @Test
  fun autoDownloadSheet_legacyNumberItems999StaysIntactWhenTappingAll() {
    downloadPreferences.saveAutoDownloadOption(NumberItemDownloadOption(999))
    navigateToCacheSettings()

    composeRule.onNodeWithTag("autoDownloadOptionRow").performClick()
    composeRule.waitUntilAtLeastOneExists(matcher = entireBookHeaderMatcher(), timeoutMillis = TIMEOUT_MS)
    composeRule.onNode(hasText("All") and hasClickAction()).performClick()
    composeRule.waitForIdle()

    assertEquals(
      999,
      (downloadPreferences.getAutoDownloadOption() as NumberItemDownloadOption).itemsNumber,
    )
  }
}
