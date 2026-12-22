package org.grakovne.lissen.logging

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.persistence.preferences.SettingsBackup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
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
  private val backupAdapter = moshi.adapter(SettingsBackup::class.java)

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
  fun replaceExisting_overwritesLongerJsonWithShorterJsonSweepsStaleArtifactsAndParsesViaMoshi() {
    val initialJson = """{"schemaVersion":1,"userAgent":"${"LissenLongAgent".repeat(25)}","playbackSpeed":1.25}"""
    val shorterJson = """{"schemaVersion":1,"playbackSpeed":1.5}"""
    assertTrue(initialJson.length > shorterJson.length)

    seedProviderFile("$CONFIG_FILE_NAME.bak", "stale-bak")
    seedProviderFile("lissen-settings.part.json", "stale-typed-part")
    seedProviderFile("$CONFIG_FILE_NAME.part", "stale-legacy-part")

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

    seedProviderFile("$CONFIG_FILE_NAME.bak", "stale-bak-before-overwrite")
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
    val storedText = readProviderFileText(CONFIG_FILE_NAME)
    assertEquals(shorterJson, storedText)
    val parsed = backupAdapter.fromJson(storedText)
    assertNotNull(parsed)
    assertEquals(1.5f, parsed!!.playbackSpeed)
  }

  @Test
  fun replaceExisting_reuseExistingOnCreateWithoutRename_refusesInPlaceOverwriteAndPreservesOriginalJson() {
    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_SUPPORTS_RENAME, false)
        putBoolean(TestExportDocumentsProvider.EXTRA_REUSE_EXISTING_ON_CREATE, true)
      },
    )

    val initialJson = """{"schemaVersion":1,"userAgent":"${"LongPayload".repeat(35)}","playbackSpeed":1.15}"""
    val shorterJson = """{"schemaVersion":1,"playbackSpeed":1.75}"""
    assertTrue(initialJson.length > shorterJson.length)

    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("inplace1.json", initialJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(initialJson, readProviderFileText(CONFIG_FILE_NAME))

    assertFalse(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("inplace2.json", shorterJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    val storedText = readProviderFileText(CONFIG_FILE_NAME)
    assertEquals(initialJson, storedText)
    val parsed = backupAdapter.fromJson(storedText)
    assertNotNull(parsed)
    assertEquals(1.15f, parsed!!.playbackSpeed)
  }

  @Test
  fun replaceExisting_failsSafelyKeepingOriginalJsonAndCleaningPartWhenBakStagingFailsAndDirectRenameCollides() {
    val originalJson = """{"schemaVersion":1,"colorScheme":"DARK","playbackSpeed":1.25}"""
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("bak_orig.json", originalJson),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_FAIL_NEXT_BAK_RENAME, true)
      },
    )
    assertFalse(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("bak_collision.json", """{"schemaVersion":1,"playbackSpeed":2.0}"""),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(originalJson, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun diagnosticsPruning_keepsConfigJsonUntouchedAndConfigWriteDoesNotPruneThreeExistingBundles() {
    val initialThreeBundles =
      listOf(
        "lissen_diagnostics_20261219_010000_000.zip",
        "lissen_diagnostics_20261219_020000_000.zip",
        "lissen_diagnostics_20261219_030000_000.zip",
      )
    initialThreeBundles.forEachIndexed { index, bundleName ->
      assertTrue(
        sink.write(
          folderUri = treeUri,
          name = bundleName,
          source = writeStaging("seed$index.zip", "zip-$index"),
          mimeType = MIME_TYPE_ZIP,
          replaceExisting = false,
          pruneDiagnostics = false,
        ),
      )
    }
    assertEquals(initialThreeBundles, listProviderFiles())

    // Writing config with pruneDiagnostics = false while 3 bundles exist must leave all 3 intact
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
    assertEquals(
      listOf(CONFIG_FILE_NAME) + initialThreeBundles,
      listProviderFiles(),
    )

    // Subsequent diagnostics upload with pruneDiagnostics = true trims bundles to newest 2 and keeps config
    val fourthBundle = "lissen_diagnostics_20261219_040000_000.zip"
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = fourthBundle,
        source = writeStaging("b4.zip", "zip-4"),
        mimeType = MIME_TYPE_ZIP,
        replaceExisting = false,
        pruneDiagnostics = true,
      ),
    )

    assertEquals(
      listOf(
        CONFIG_FILE_NAME,
        "lissen_diagnostics_20261219_030000_000.zip",
        fourthBundle,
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
    assertThrows(IllegalStateException::class.java) {
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("failed.json", """{"schemaVersion":1,"colorScheme":"LIGHT"}"""),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }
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
  fun replaceExisting_preservesDirectoriesAndHandlesSameNameDirectoryCollisionSafely() {
    // 1. Filesystem provider collision: a directory named lissen-settings.json occupies the path.
    // sink.write must fail safely without deleting the directory and must clean up its .part file.
    seedProviderDir(CONFIG_FILE_NAME)
    seedProviderDir("keep-subdir")
    assertThrows(IllegalStateException::class.java) {
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("collision.json", """{"schemaVersion":1}"""),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }
    assertEquals(emptyList<String>(), listProviderFiles())
    assertEquals(listOf("keep-subdir", CONFIG_FILE_NAME), listProviderDirs())

    // 2. Filesystem provider sibling directory preservation on normal write:
    resetProvider()
    seedProviderDir("keep-subdir")
    val json = """{"schemaVersion":1,"playbackSpeed":1.25}"""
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
    assertEquals(listOf("keep-subdir"), listProviderDirs())
    assertEquals(json, readProviderFileText(CONFIG_FILE_NAME))

    // 3. Opaque provider (e.g. Drive) where a folder and a file can share display name lissen-settings.json:
    resetProvider()
    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_SUPPORTS_RENAME, false)
      },
    )
    seedProviderDir(CONFIG_FILE_NAME)
    seedProviderDir("keep-subdir")
    assertTrue(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("opaque-cfg.json", json),
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )
    assertEquals(listOf(CONFIG_FILE_NAME), listProviderFiles())
    assertEquals(listOf("keep-subdir", CONFIG_FILE_NAME), listProviderDirs())
    assertEquals(json, readProviderFileText(CONFIG_FILE_NAME))
  }

  @Test
  fun replaceExisting_withoutRenameSupport_writesNewDocumentBeforeDeletingOldAndRejectsDeduplicatedMangle() {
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

    seedProviderFile("$CONFIG_FILE_NAME.bak", "stale-opaque-bak")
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

    // Non-renameable provider that deduplicates colliding names to "lissen-settings (1).json":
    // sink.write must clean the mangled doc, leave v2 intact, and return false.
    configureProvider(
      Bundle().apply {
        putBoolean(TestExportDocumentsProvider.EXTRA_DEDUPLICATE_OPAQUE_ON_CREATE, true)
      },
    )
    assertFalse(
      sink.write(
        folderUri = treeUri,
        name = CONFIG_FILE_NAME,
        source = writeStaging("nr3.json", """{"schemaVersion":1,"playbackSpeed":2.5}"""),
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

  private fun seedProviderDir(name: String) {
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_SEED_DIR, name, null)
  }

  private fun seedProviderFile(
    name: String,
    content: String,
  ) {
    val extras =
      Bundle().apply {
        putByteArray(TestExportDocumentsProvider.EXTRA_BYTES, content.toByteArray(Charsets.UTF_8))
      }
    context.contentResolver.call(providerUri, TestExportDocumentsProvider.METHOD_SEED_FILE, name, extras)
  }

  private fun listProviderFiles(): List<String> =
    context.contentResolver
      .call(providerUri, TestExportDocumentsProvider.METHOD_LIST_FILES, null, null)
      ?.getStringArrayList(TestExportDocumentsProvider.EXTRA_NAMES)
      .orEmpty()

  private fun listProviderDirs(): List<String> =
    context.contentResolver
      .call(providerUri, TestExportDocumentsProvider.METHOD_LIST_DIRS, null, null)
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
