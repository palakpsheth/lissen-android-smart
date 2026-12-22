package org.grakovne.lissen.ui.screens.settings.advanced

import android.content.pm.ActivityInfo
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.ui.captureUiAuditScreenshot
import org.grakovne.lissen.ui.screens.settings.composable.SettingsTopAppBar
import org.grakovne.lissen.ui.setSystemFontScale
import org.grakovne.lissen.ui.switchAuditScheme
import org.grakovne.lissen.ui.withThemedAuditActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class, ExperimentalMaterial3Api::class)
@RunWith(AndroidJUnit4::class)
class AdvancedExportUiAndroidTest {
  @get:Rule
  val composeRule = createEmptyComposeRule()

  @After
  fun resetDeviceDisplayState() {
    setSystemFontScale(1.0f)
  }

  @Test
  fun diagnosticsSection_folderConfigured_rendersOnceAndClearsViaTrailingIconWithoutPicking() {
    var pickClicks = 0
    var clearClicks = 0
    var uploadClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        Column(modifier = Modifier.fillMaxWidth()) {
          DiagnosticsExportSettingsSectionContent(
            exportFolderUri = SAMPLE_TREE_URI,
            exportFolderName = SAMPLE_FOLDER_NAME,
            lastSuccessfulExportAt = 0L,
            activeSyncEnabled = true,
            isUploading = false,
            onPickFolder = { pickClicks++ },
            onClearFolder = { clearClicks++ },
            onUploadNow = { uploadClicks++ },
            onActiveSyncChanged = {},
          )
        }
      },
    ) {
      composeRule.onAllNodesWithText(SAMPLE_FOLDER_NAME).assertCountEquals(1)
      composeRule.onNodeWithText("Remove").assertDoesNotExist()
      composeRule.onNodeWithText("Upload diagnostics and configuration now").assertIsDisplayed()
      composeRule.onNodeWithText("Sync diagnostics and configuration at most every 6 hours on Wi-Fi").assertIsDisplayed()

      val clearButton = composeRule.onNodeWithContentDescription("Remove export folder")
      clearButton.assertIsDisplayed()
      clearButton.assertIsEnabled()
      clearButton.assertWidthIsAtLeast(48.dp)
      clearButton.assertHeightIsAtLeast(48.dp)
      clearButton.performClick()

      assertEquals(1, clearClicks)
      assertEquals(0, pickClicks)

      composeRule.onNodeWithText("Export folder").performClick()
      assertEquals(1, pickClicks)
      assertEquals(1, clearClicks)

      composeRule.onNodeWithText("Upload now").performClick()
      assertEquals(1, uploadClicks)
    }
  }

  @Test
  fun diagnosticsSection_folderUnset_showsNoFolderCopyAndDisablesUploadNow() {
    var uploadClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        Column(modifier = Modifier.fillMaxWidth()) {
          DiagnosticsExportSettingsSectionContent(
            exportFolderUri = null,
            exportFolderName = null,
            lastSuccessfulExportAt = 0L,
            activeSyncEnabled = false,
            isUploading = false,
            onPickFolder = {},
            onClearFolder = {},
            onUploadNow = { uploadClicks++ },
            onActiveSyncChanged = {},
          )
        }
      },
    ) {
      composeRule.onNodeWithText("No folder selected").assertIsDisplayed()
      composeRule.onNodeWithText("Select an export folder first").assertIsDisplayed()
      composeRule.onNodeWithContentDescription("Remove export folder").assertDoesNotExist()
      composeRule.onNodeWithText("Remove").assertDoesNotExist()

      val uploadNode = composeRule.onNodeWithText("Upload now")
      uploadNode.assertIsNotEnabled()
      uploadNode.performClick()
      assertEquals(0, uploadClicks)
    }
  }

  @Test
  fun diagnosticsSection_blankFolderNameWithUri_showsFallbackNeverNoFolderSelected() {
    composeRule.withThemedAuditActivity(
      content = {
        Column(modifier = Modifier.fillMaxWidth()) {
          DiagnosticsExportSettingsSectionContent(
            exportFolderUri = SAMPLE_TREE_URI,
            exportFolderName = "   ",
            lastSuccessfulExportAt = 0L,
            activeSyncEnabled = false,
            isUploading = false,
            onPickFolder = {},
            onClearFolder = {},
            onUploadNow = {},
            onActiveSyncChanged = {},
          )
        }
      },
    ) {
      composeRule.onNodeWithText("Selected folder").assertIsDisplayed()
      composeRule.onNodeWithText("No folder selected").assertDoesNotExist()
      composeRule.onNodeWithContentDescription("Remove export folder").assertIsDisplayed()
    }
  }

  @Test
  fun diagnosticsSection_lastSyncedTimestamp_displaysFormattedLastSyncedCopy() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val expectedFormatted =
      requireNotNull(formatLastSyncedTimestamp(SAMPLE_SYNCED_EPOCH_MS, DateFormat.is24HourFormat(context)))

    composeRule.withThemedAuditActivity(
      content = {
        Column(modifier = Modifier.fillMaxWidth()) {
          DiagnosticsExportSettingsSectionContent(
            exportFolderUri = SAMPLE_TREE_URI,
            exportFolderName = SAMPLE_FOLDER_NAME,
            lastSuccessfulExportAt = SAMPLE_SYNCED_EPOCH_MS,
            activeSyncEnabled = true,
            isUploading = false,
            onPickFolder = {},
            onClearFolder = {},
            onUploadNow = {},
            onActiveSyncChanged = {},
          )
        }
      },
    ) {
      composeRule.onNodeWithText("Last synced $expectedFormatted").assertIsDisplayed()
      composeRule.onNodeWithText("Upload diagnostics and configuration now").assertDoesNotExist()
    }
  }

  @Test
  fun diagnosticsSection_whileUploading_showsUploadingAndDisablesAllExportControls() {
    var pickClicks = 0
    var clearClicks = 0
    var uploadClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        Column(modifier = Modifier.fillMaxWidth()) {
          DiagnosticsExportSettingsSectionContent(
            exportFolderUri = SAMPLE_TREE_URI,
            exportFolderName = SAMPLE_FOLDER_NAME,
            lastSuccessfulExportAt = SAMPLE_SYNCED_EPOCH_MS,
            activeSyncEnabled = true,
            isUploading = true,
            onPickFolder = { pickClicks++ },
            onClearFolder = { clearClicks++ },
            onUploadNow = { uploadClicks++ },
            onActiveSyncChanged = {},
          )
        }
      },
    ) {
      composeRule.onNodeWithText("Uploading…").assertIsDisplayed()
      composeRule.onNodeWithText("Upload now").assertIsNotEnabled()
      composeRule.onNodeWithText("Export folder").assertIsNotEnabled()
      composeRule.onNodeWithContentDescription("Remove export folder").assertIsNotEnabled()

      composeRule.onNodeWithText("Upload now").performClick()
      composeRule.onNodeWithText("Export folder").performClick()
      composeRule.onNodeWithContentDescription("Remove export folder").performClick()

      assertEquals(0, uploadClicks)
      assertEquals(0, pickClicks)
      assertEquals(0, clearClicks)
    }
  }

  @Test
  fun configBackup_folderConfigured_routesExportToFolderAndShowsShareOption() {
    var importClicks = 0
    var exportToFolderClicks = 0
    var shareClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        ConfigBackupContent(
          exportFolderUri = SAMPLE_TREE_URI,
          exportFolderName = SAMPLE_FOLDER_NAME,
          isUploading = false,
          importSucceeded = false,
          onImport = { importClicks++ },
          onExportToFolder = { exportToFolderClicks++ },
          onShare = { shareClicks++ },
          onRestart = {},
        )
      },
    ) {
      composeRule.onNodeWithText("Restore from $SAMPLE_FOLDER_NAME or another file").assertIsDisplayed()
      composeRule.onNodeWithText("Save to $SAMPLE_FOLDER_NAME").assertIsDisplayed()
      composeRule.onNodeWithText("Share configuration").assertIsDisplayed()
      composeRule.onNodeWithText("Share your app preferences as a file").assertIsDisplayed()

      composeRule.onNodeWithText("Import configuration").performClick()
      assertEquals(1, importClicks)

      composeRule.onNodeWithText("Export configuration").performClick()
      assertEquals(1, exportToFolderClicks)
      assertEquals(0, shareClicks)

      composeRule.onNodeWithText("Share configuration").performClick()
      assertEquals(1, shareClicks)
      assertEquals(1, exportToFolderClicks)
    }
  }

  @Test
  fun configBackup_folderUnset_preservesLegacyCopyAndRoutesExportToShare() {
    var exportToFolderClicks = 0
    var shareClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        ConfigBackupContent(
          exportFolderUri = null,
          exportFolderName = null,
          isUploading = false,
          importSucceeded = false,
          onImport = {},
          onExportToFolder = { exportToFolderClicks++ },
          onShare = { shareClicks++ },
          onRestart = {},
        )
      },
    ) {
      composeRule.onNodeWithText("Restore app preferences from a file").assertIsDisplayed()
      composeRule.onNodeWithText("Share your app preferences as a file").assertIsDisplayed()
      composeRule.onNodeWithText("Share configuration").assertDoesNotExist()

      composeRule.onNodeWithText("Export configuration").performClick()
      assertEquals(1, shareClicks)
      assertEquals(0, exportToFolderClicks)
    }
  }

  @Test
  fun configBackup_blankFolderNameAndUploading_usesFallbackCopyAndDisablesExport() {
    var exportToFolderClicks = 0
    var shareClicks = 0

    composeRule.withThemedAuditActivity(
      content = {
        ConfigBackupContent(
          exportFolderUri = SAMPLE_TREE_URI,
          exportFolderName = "",
          isUploading = true,
          importSucceeded = false,
          onImport = {},
          onExportToFolder = { exportToFolderClicks++ },
          onShare = { shareClicks++ },
          onRestart = {},
        )
      },
    ) {
      composeRule.onNodeWithText("Restore from your export folder or another file").assertIsDisplayed()
      composeRule.onNodeWithText("Save to your export folder").assertIsDisplayed()
      composeRule.onNodeWithText("Export configuration").assertIsNotEnabled()
      composeRule.onNodeWithText("Share configuration").assertIsEnabled()

      composeRule.onNodeWithText("Export configuration").performClick()
      assertEquals(0, exportToFolderClicks)

      composeRule.onNodeWithText("Share configuration").performClick()
      assertEquals(1, shareClicks)
    }
  }

  @Test
  fun audit16_advancedExportSection_lightDarkCompact320dpAndLandscape() {
    composeRule.withThemedAuditActivity(
      fontScale = 1.0f,
      initialScheme = ColorScheme.LIGHT,
      content = {
        Scaffold(
          topBar = { SettingsTopAppBar(title = "Advanced", onBack = {}) },
          modifier = Modifier.systemBarsPadding().fillMaxSize(),
        ) { innerPadding ->
          Column(
            modifier =
              Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
          ) {
            DiagnosticsExportSettingsSectionContent(
              exportFolderUri = SAMPLE_TREE_URI,
              exportFolderName = SAMPLE_FOLDER_NAME,
              lastSuccessfulExportAt = SAMPLE_SYNCED_EPOCH_MS,
              activeSyncEnabled = true,
              isUploading = false,
              onPickFolder = {},
              onClearFolder = {},
              onUploadNow = {},
              onActiveSyncChanged = {},
            )
          }
        }
      },
    ) { schemeState ->
      listOf(
        ColorScheme.LIGHT to "16_advanced_export_light",
        ColorScheme.DARK to "16_advanced_export_dark",
      ).forEach { (scheme, filename) ->
        composeRule.switchAuditScheme(schemeState, scheme)
        composeRule.onAllNodesWithText(SAMPLE_FOLDER_NAME).assertCountEquals(1)
        composeRule.onNodeWithContentDescription("Remove export folder").assertIsDisplayed()
        composeRule.captureUiAuditScreenshot(filename)
      }
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = {
        Box(
          modifier =
            Modifier
              .width(320.dp)
              .fillMaxHeight()
              .testTag("compactContainer"),
        ) {
          Scaffold(
            topBar = { SettingsTopAppBar(title = "Advanced", onBack = {}) },
            modifier = Modifier.systemBarsPadding().fillMaxSize(),
          ) { innerPadding ->
            Column(
              modifier =
                Modifier
                  .fillMaxSize()
                  .padding(innerPadding)
                  .verticalScroll(rememberScrollState()),
            ) {
              DiagnosticsExportSettingsSectionContent(
                exportFolderUri = SAMPLE_TREE_URI,
                exportFolderName = LONG_FOLDER_NAME,
                lastSuccessfulExportAt = SAMPLE_SYNCED_EPOCH_MS,
                activeSyncEnabled = true,
                isUploading = false,
                onPickFolder = {},
                onClearFolder = {},
                onUploadNow = {},
                onActiveSyncChanged = {},
              )
            }
          }
        }
      },
    ) {
      val containerBounds = composeRule.onNodeWithTag("compactContainer").getUnclippedBoundsInRoot()
      val clearButton = composeRule.onNodeWithContentDescription("Remove export folder")
      clearButton.assertIsDisplayed()
      clearButton.assertWidthIsAtLeast(48.dp)
      clearButton.assertHeightIsAtLeast(48.dp)
      val clearBounds = clearButton.getUnclippedBoundsInRoot()
      assertTrue(
        "Trailing clear button overflowed 320dp container: clear=$clearBounds container=$containerBounds",
        clearBounds.right <= containerBounds.right,
      )
      composeRule.captureUiAuditScreenshot("16_advanced_export_black_320dp_font130")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
      initialScheme = ColorScheme.BLACK,
      content = {
        Scaffold(
          topBar = { SettingsTopAppBar(title = "Advanced", onBack = {}) },
          modifier = Modifier.systemBarsPadding().fillMaxSize().testTag("landscapeContainer"),
        ) { innerPadding ->
          Column(
            modifier =
              Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
          ) {
            DiagnosticsExportSettingsSectionContent(
              exportFolderUri = SAMPLE_TREE_URI,
              exportFolderName = LONG_FOLDER_NAME,
              lastSuccessfulExportAt = SAMPLE_SYNCED_EPOCH_MS,
              activeSyncEnabled = true,
              isUploading = false,
              onPickFolder = {},
              onClearFolder = {},
              onUploadNow = {},
              onActiveSyncChanged = {},
            )
          }
        }
      },
    ) {
      val rootBounds = composeRule.onNodeWithTag("landscapeContainer").getUnclippedBoundsInRoot()
      val clearButton = composeRule.onNodeWithContentDescription("Remove export folder")
      clearButton.assertIsDisplayed()
      clearButton.assertWidthIsAtLeast(48.dp)
      clearButton.assertHeightIsAtLeast(48.dp)
      val clearBounds = clearButton.getUnclippedBoundsInRoot()
      assertTrue(
        "Trailing clear button overflowed landscape container: clear=$clearBounds root=$rootBounds",
        clearBounds.right <= rootBounds.right,
      )
      composeRule.onNodeWithText("Upload now").performScrollTo().assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("16_advanced_export_landscape_black_font130")
    }
  }

  @Test
  fun audit17_configBackup_darkFolderAndCompact320dpFont130() {
    composeRule.withThemedAuditActivity(
      fontScale = 1.0f,
      initialScheme = ColorScheme.DARK,
      content = {
        Scaffold(
          topBar = { SettingsTopAppBar(title = "Backup & Restore", onBack = {}) },
          modifier = Modifier.systemBarsPadding().fillMaxSize(),
        ) { innerPadding ->
          ConfigBackupContent(
            modifier = Modifier.padding(innerPadding),
            exportFolderUri = SAMPLE_TREE_URI,
            exportFolderName = SAMPLE_FOLDER_NAME,
            isUploading = false,
            importSucceeded = false,
            onImport = {},
            onExportToFolder = {},
            onShare = {},
            onRestart = {},
          )
        }
      },
    ) {
      composeRule.onNodeWithText("Restore from $SAMPLE_FOLDER_NAME or another file").assertIsDisplayed()
      composeRule.onNodeWithText("Save to $SAMPLE_FOLDER_NAME").assertIsDisplayed()
      composeRule.onNodeWithText("Share configuration").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("17_config_backup_dark_folder")
    }

    composeRule.withThemedAuditActivity(
      fontScale = 1.3f,
      initialScheme = ColorScheme.BLACK,
      content = {
        Box(
          modifier =
            Modifier
              .width(320.dp)
              .fillMaxHeight(),
        ) {
          Scaffold(
            topBar = { SettingsTopAppBar(title = "Backup & Restore", onBack = {}) },
            modifier = Modifier.systemBarsPadding().fillMaxSize(),
          ) { innerPadding ->
            ConfigBackupContent(
              modifier = Modifier.padding(innerPadding),
              exportFolderUri = SAMPLE_TREE_URI,
              exportFolderName = LONG_FOLDER_NAME,
              isUploading = false,
              importSucceeded = false,
              onImport = {},
              onExportToFolder = {},
              onShare = {},
              onRestart = {},
            )
          }
        }
      },
    ) {
      composeRule.onNodeWithText("Import configuration").assertIsDisplayed()
      composeRule.onNodeWithText("Export configuration").assertIsDisplayed()
      composeRule.onNodeWithText("Share configuration").assertIsDisplayed()
      composeRule.captureUiAuditScreenshot("17_config_backup_black_320dp_font130")
    }
  }

  private companion object {
    const val SAMPLE_TREE_URI = "content://com.android.externalstorage.documents/tree/primary%3ALissenBackups"
    const val SAMPLE_FOLDER_NAME = "Lissen Backups"
    const val LONG_FOLDER_NAME = "My Very Long Google Drive Audiobookshelf Sync Folder Name 2026"
    const val SAMPLE_SYNCED_EPOCH_MS = 1_765_584_000_000L
  }
}
