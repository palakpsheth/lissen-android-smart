package org.grakovne.lissen.logging

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SafExportFileSinkAndroidTest {
  private lateinit var context: Context
  private lateinit var sink: SafExportFileSink
  private lateinit var stagingDir: File
  private lateinit var treeUri: String

  private val providerUri: Uri = Uri.parse("content://${TestExportDocumentsProvider.AUTHORITY}")

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    sink = SafExportFileSink(context)
    stagingDir =
      File(context.cacheDir, "saf_sink_test_sources").apply {
        deleteRecursively()
        mkdirs()
      }
    treeUri =
      DocumentsContract
        .buildTreeDocumentUri(
          TestExportDocumentsProvider.AUTHORITY,
          TestExportDocumentsProvider.ROOT_DOC_ID,
        ).toString()
    resetProvider()
  }

  @After
  fun tearDown() {
    stagingDir.deleteRecursively()
    resetProvider()
  }

  @Test
  fun replaceExisting_overwritesLongerJsonWithShorterJsonAndLeavesZeroArtifacts() {
    val initialJson = """{"schemaVersion":1,"userAgent":"${"LissenLongAgent".repeat(25)}","playbackSpeed":1.25}"""
    val shorterJson = """{"schemaVersion":1,"playbackSpeed":1.5}"""
    assertTrue(initialJson.length > shorterJson.length)

    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("v1.json", initialJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(initialJson, readProviderFileText(CONFIG_FILE_NAME))

    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("v2.json", shorterJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(shorterJson, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun diagnosticsPruning_keepsConfigJsonUntouchedAndConfigWriteDoesNotPruneBundles() {
    val configJson = """{"schemaVersion":1,"colorScheme":"BLACK"}"""
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("cfg.json", configJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    val bundles =
      listOf(
        "lissen_diagnostics_20261219_010000_000.zip",
        "lissen_diagnostics_20261219_020000_000.zip",
        "lissen_diagnostics_20261219_030000_000.zip",
      )
    bundles.forEachIndexed { index, bundleName ->
      assertTrue(
        sink.write(
          folderUri = treeUri,
          name = bundleName,
          source = writeStaging("b$index.zip", "zip-$index"),
          mimeType = MIME_TYPE_ZIP,
          replaceExisting = false,
          pruneDiagnostics = true,
        ),
      )
    }

    assertEquals(
      listOf(
        CONFIG_FILE_NAME,
        "lissen_diagnostics_20261219_020000_000.zip",
        "lissen_diagnostics_20261219_030000_000.zip",
      ),
      listProviderFiles(),
    )
    assertEquals(configJson, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun replaceExisting_rollsBackBakWhenFinalRenameFailsOrManglesDisplayName() {
    val originalJson = """{"schemaVersion":1,"colorScheme":"DARK","playbackSpeed":1.1}"""
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("orig.json", originalJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_FAIL_NEXT_FINAL_RENAME, true)
      },
    )
    assertFalse(
      runCatching {
        sink.write(
          folderUri = treeUri,
          name = CONFIG_FILE_NAME,
          source = writeStaging("failed.json", """{"schemaVersion":1,"colorScheme":"LIGHT"}"""),
          mimeType = MIME_TYPE_JSON,
          replaceExisting = true,
          pruneDiagnostics = false,
        )
      }.getOrDefault(false),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(originalJson, readProviderFileText(CONFIG_FILE_NAME))

    configureProvider(
      Bundle().apply {
        putString(TestExportDocumentsProvider.EXTRA_MANGLE_NEXT_FINAL_RENAME, "lissen-settings (1).json")
      },
    )
    assertFalse(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("mangled.json", """{"schemaVersion":1,"colorScheme":"LIGHT"}"""),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(originalJson, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun replaceExisting_skipsSubdirectorySharingTargetDisplayName() {
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_SEED_DIR, CONFIG_FILE_NAME, null)
    // A directory named lissen-settings.json already occupies the path on a filesystem provider, so
    // writing a distinct file while a directory with another name exists must never delete the directory.
    resetProvider()
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_SEED_DIR, "keep-subdir", null)

    val json = """{"schemaVersion":1}"""
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("cfg.json", json),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(json, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun replaceExisting_withoutRenameSupport_writesNewDocumentBeforeDeletingOld() {
    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_SUPPORTS_RENAME, false)
      },
    )

    val v1 = """{"schemaVersion":1,"playbackSpeed":1.0,"userAgent":"first-version-long-payload"}"""
    val v2 = """{"schemaVersion":1,"playbackSpeed":2.0}"""

    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("nr1.json", v1),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(v1, readProviderFileText(CONFIG_FILE_NAME))

    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("nr2.json", v2),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(v2, readProviderFileText(CONFIG_FILE_NAME))
  }

  private fun writeStaging(
    name: String,
    content: String,
  ): File = File(stagingDir, name).apply { writeText(content) }

  private fun resetProvider() {
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_RESET, null, null)
  }

  private fun configureProvider(extras: Bundle) {
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_CONFIGURE, null, extras)
  }

  private fun listProviderFiles(): List<String> =
    context.contentResolver
      .call(providerUri, TestExportDocumentsProvider.METHOD_LIST_FILES, null, null)
      ?.getStringArrayList(TestExportDocumentsProvider.EXTRA_NAMES)
      .orEmpty()

  private fun readProviderFileText(name: String): String =
    context.contentResolver
      .call(providerUri, TestExportDocumentsProvider.METHOD_READ_FILE, name, null)
      ?.getByteArray(TestExportDocumentsProvider.EXTRA_BYTES)!!
      .toString(Charsets.UTF_8)

  private companion object {
    const val CONFIG_FILE_NAME = "lissen-settings.json"
  }
}
