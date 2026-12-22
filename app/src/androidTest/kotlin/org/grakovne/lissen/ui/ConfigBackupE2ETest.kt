package org.grakovne.lissen.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.logging.TestExportDocumentsProvider
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.persistence.preferences.SettingsBackup
import org.grakovne.lissen.ui.activity.AppActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import javax.inject.Inject

@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ConfigBackupE2ETest {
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
  lateinit var diagnosticsPreferences: DiagnosticsPreferences

  @Inject
  lateinit var playbackPreferences: PlaybackPreferences

  private val testProviderUri: Uri = Uri.parse("content://${TestExportDocumentsProvider.AUTHORITY}")

  private fun resetTestExportProvider() {
    InstrumentationRegistry
      .getInstrumentation()
      .targetContext
      .contentResolver
      .call(testProviderUri, TestExportDocumentsProvider.METHOD_RESET, null, null)
  }

  private fun listTestProviderFiles(): List<String> =
    InstrumentationRegistry
      .getInstrumentation()
      .targetContext
      .contentResolver
      .call(testProviderUri, TestExportDocumentsProvider.METHOD_LIST_FILES, null, null)
      ?.getStringArrayList(TestExportDocumentsProvider.EXTRA_NAMES)
      .orEmpty()

  private fun readTestProviderFileText(name: String): String =
    InstrumentationRegistry
      .getInstrumentation()
      .targetContext
      .contentResolver
      .call(testProviderUri, TestExportDocumentsProvider.METHOD_READ_FILE, name, null)
      ?.getByteArray(TestExportDocumentsProvider.EXTRA_BYTES)!!
      .toString(Charsets.UTF_8)

  @get:Rule(order = 2)
  val setupRule =
    object : ExternalResource() {
      override fun before() {
        hiltRule.inject()
        preferencesReset.clearAll()
        E2ESession.restore()
        diagnosticsPreferences.saveExportFolder(null)
        diagnosticsPreferences.saveActiveSyncEnabled(false)
        resetTestExportProvider()
      }

      override fun after() {
        diagnosticsPreferences.saveExportFolder(null)
        diagnosticsPreferences.saveActiveSyncEnabled(false)
        resetTestExportProvider()
        playbackTeardown.run()
      }
    }

  @get:Rule(order = 3)
  val composeRule = createAndroidComposeRule<AppActivity>()

  private fun login() {
    composeRule.loginToLibrary()
  }

  private fun navigateToGeneralAdvancedSettings(afterLogin: () -> Unit = {}) {
    login()
    afterLogin()
    composeRule.onNodeWithContentDescription("Menu").performClick()
    composeRule.onNodeWithText("Application settings").performClick()
    composeRule.waitUntilAtLeastOneExists(
      matcher = hasTestTag("settingsScreen"),
      timeoutMillis = TIMEOUT_MS,
    )
    composeRule.onNodeWithText("Advanced").performClick()
    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Clear thumbnail cache"),
      timeoutMillis = TIMEOUT_MS,
    )
  }

  private fun navigateToConfigBackup(afterLogin: () -> Unit = {}) {
    navigateToGeneralAdvancedSettings(afterLogin = afterLogin)
    composeRule.onNodeWithText("Backup & Restore").performClick()
    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Import configuration"),
      timeoutMillis = TIMEOUT_MS,
    )
  }

  @Test
  fun advancedSettings_configBackupItemIsVisible() {
    navigateToGeneralAdvancedSettings()

    composeRule.onNodeWithText("Backup & Restore").assertIsDisplayed()
    composeRule.onNodeWithText("Export or import your app preferences").assertIsDisplayed()
  }

  @Test
  fun configBackup_screenIsReachableFromAdvancedSettings() {
    navigateToConfigBackup()

    composeRule.onNodeWithText("Import configuration").assertIsDisplayed()
  }

  @Test
  fun configBackup_importAndExportItemsAreDisplayed() {
    navigateToConfigBackup()

    composeRule.onNodeWithText("Import configuration").assertIsDisplayed()
    composeRule.onNodeWithText("Restore app preferences from a file").assertIsDisplayed()

    composeRule.onNodeWithText("Export configuration").assertIsDisplayed()
    composeRule.onNodeWithText("Share your app preferences as a file").assertIsDisplayed()
    composeRule.onNodeWithText("Share configuration").assertDoesNotExist()
  }

  @Test
  fun configBackup_whenExportFolderConfigured_showsFolderSaveAndExportsJsonWithoutMutatingLastSynced() {
    val realTreeUri =
      DocumentsContract
        .buildTreeDocumentUri(
          TestExportDocumentsProvider.AUTHORITY,
          TestExportDocumentsProvider.ROOT_DOC_ID,
        ).toString()

    navigateToConfigBackup {
      playbackPreferences.savePlaybackSpeed(1.45f)
      diagnosticsPreferences.saveExportFolder(
        ExportFolder(
          uri = realTreeUri,
          name = "Lissen Sync",
        ),
      )
    }

    composeRule.onNodeWithText("Import configuration").assertIsDisplayed()
    composeRule.onNodeWithText("Restore from Lissen Sync or another file").assertIsDisplayed()
    composeRule.onNodeWithText("Export configuration").assertIsDisplayed()
    composeRule.onNodeWithText("Save to Lissen Sync").assertIsDisplayed()
    composeRule.onNodeWithText("Share configuration").assertIsDisplayed()
    composeRule.onNodeWithText("Share your app preferences as a file").assertIsDisplayed()

    composeRule.onNodeWithText("Export configuration").performClick()
    composeRule.waitUntil(TIMEOUT_MS) { LissenConfigProvider.FILE_CONFIG_NAME in listTestProviderFiles() }

    val exportedJson = readTestProviderFileText(LissenConfigProvider.FILE_CONFIG_NAME)
    val parsedBackup = moshi.adapter(SettingsBackup::class.java).fromJson(exportedJson)
    assertNotNull(parsedBackup)
    assertEquals(1.45f, parsedBackup!!.playbackSpeed)
    assertEquals(0L, diagnosticsPreferences.getLastExportAt())
    assertEquals(0L, diagnosticsPreferences.getLastSuccessfulExportAt())
  }

  @Test
  fun configBackup_noRestartBannerBeforeAnyImport() {
    navigateToConfigBackup()

    composeRule.onNodeWithText("Restart the app to apply settings").assertDoesNotExist()
  }

  @Test
  fun configBackup_backNavigatesToAdvancedSettings() {
    navigateToConfigBackup()

    composeRule.onNodeWithContentDescription("Back").performClick()

    composeRule.waitUntilAtLeastOneExists(
      matcher = hasText("Clear thumbnail cache"),
      timeoutMillis = TIMEOUT_MS,
    )

    composeRule.onNodeWithText("Clear thumbnail cache").assertIsDisplayed()
  }
}
