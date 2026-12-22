package org.grakovne.lissen.logging

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class SafExportFileSinkWriteTest {
  @TempDir
  lateinit var tempDir: File

  private val resolver = mockk<ContentResolver>(relaxed = true)
  private val context =
    mockk<Context> {
      every { contentResolver } returns resolver
    }
  private val folder = mockk<Uri>()
  private val tree = mockk<Uri>()
  private val children = mockk<Uri>()
  private val sink = SafExportFileSink(context)
  private lateinit var source: File

  @BeforeEach
  fun setUp() {
    source = File(tempDir, "bundle.zip").apply { writeText("zip-bytes") }
    mockkStatic(Uri::class, DocumentsContract::class)
    every { Uri.parse(any()) } returns folder
    every { DocumentsContract.getTreeDocumentId(folder) } returns "tree-id"
    every { DocumentsContract.buildDocumentUriUsingTree(folder, "tree-id") } returns tree
    every { DocumentsContract.getDocumentId(tree) } returns "tree-id"
    every { DocumentsContract.buildChildDocumentsUriUsingTree(tree, "tree-id") } returns children
    // pruning is best effort: a provider that cannot list children is a no-op
    every { resolver.query(children, any(), any(), any(), any()) } returns null
  }

  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  @Test
  fun `a provider without rename support probes part as octet-stream and writes under the final name and mimeType`() {
    val part = mockk<Uri>()
    val direct = mockk<Uri>()
    val written = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$NAME.part") } returns part
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, NAME) } returns direct
    stubRenameFlag(part, supported = false)
    every { resolver.openOutputStream(direct, "w") } returns written
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    assertTrue(sink.write(FOLDER, NAME, source))

    assertArrayEquals(source.readBytes(), written.toByteArray())
    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify { resolver.openOutputStream(direct, "w") }
    verify(exactly = 0) { DocumentsContract.renameDocument(any(), any(), any()) }
  }

  @Test
  fun `a provider with rename support writes the part document, renames it, and verifies display name`() {
    val part = mockk<Uri>()
    val renamed = mockk<Uri>()
    val written = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns written
    every { DocumentsContract.renameDocument(resolver, part, NAME) } returns renamed
    stubDisplayName(renamed, NAME)

    assertTrue(sink.write(FOLDER, NAME, source))

    assertArrayEquals(source.readBytes(), written.toByteArray())
    verify { DocumentsContract.renameDocument(resolver, part, NAME) }
    verify(exactly = 0) { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, NAME) }
  }

  @Test
  fun `a copy failure deletes the part document and rethrows`() {
    val part = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } throws IOException("disk full")
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    val failure = assertThrows(IOException::class.java) { sink.write(FOLDER, NAME, source) }

    assertEquals("disk full", failure.message)
    verify { DocumentsContract.deleteDocument(resolver, part) }
  }

  @Test
  fun `replaceExisting with rename support stages old doc to bak, renames part, and deletes bak and duplicate`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.25}""") }
    val oldPrimaryUri = docUri("old-1")
    val oldDuplicateUri = docUri("old-2")
    val bakUri = docUri("old-1-bak")
    val part = docUri("part-1")
    val renamed = docUri("new-1")
    val written = ByteArrayOutputStream()

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "keep-zip", name = NAME, mimeType = MIME_TYPE_ZIP),
    )
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns written
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.deleteDocument(resolver, oldDuplicateUri) } returns true
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, bakUri) } returns true

    assertTrue(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    assertArrayEquals(configSource.readBytes(), written.toByteArray())
    verifyOrder {
      resolver.openOutputStream(part, "w")
      DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak")
      DocumentsContract.deleteDocument(resolver, oldDuplicateUri)
      DocumentsContract.renameDocument(resolver, part, CONFIG_NAME)
      DocumentsContract.deleteDocument(resolver, bakUri)
    }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, docUri("keep-zip")) }
  }

  @Test
  fun `replaceExisting rolls back bak to original name when final rename returns null`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val oldPrimaryUri = docUri("old-1")
    val bakUri = docUri("old-1-bak")
    val restoredUri = docUri("old-1-restored")
    val part = docUri("part-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns null
    every { DocumentsContract.renameDocument(resolver, bakUri, CONFIG_NAME) } returns restoredUri
    stubDisplayName(restoredUri, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    assertFalse(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    verifyOrder {
      DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak")
      DocumentsContract.renameDocument(resolver, part, CONFIG_NAME)
      DocumentsContract.renameDocument(resolver, bakUri, CONFIG_NAME)
      DocumentsContract.deleteDocument(resolver, part)
    }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, bakUri) }
  }

  @Test
  fun `replaceExisting keeps part copy if both final rename and bak rollback fail`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val oldPrimaryUri = docUri("old-1")
    val bakUri = docUri("old-1-bak")
    val part = docUri("part-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns null
    every { DocumentsContract.renameDocument(resolver, bakUri, CONFIG_NAME) } returns null

    assertFalse(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, part) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, bakUri) }
  }

  @Test
  fun `replaceExisting detects wrong deduplicated display name, rolls back bak, and deletes mangled document`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val oldPrimaryUri = docUri("old-1")
    val bakUri = docUri("old-1-bak")
    val restoredUri = docUri("old-1-restored")
    val part = docUri("part-1")
    val mangled = docUri("mangled-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns mangled
    stubDisplayName(mangled, "lissen-settings (1).json")
    every { DocumentsContract.renameDocument(resolver, bakUri, CONFIG_NAME) } returns restoredUri
    stubDisplayName(restoredUri, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, mangled) } returns true

    assertFalse(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    verify { DocumentsContract.renameDocument(resolver, bakUri, CONFIG_NAME) }
    verify { DocumentsContract.deleteDocument(resolver, mangled) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, bakUri) }
  }

  @Test
  fun `replaceExisting leaves existing document untouched when writing part fails`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val oldPrimaryUri = docUri("old-1")
    val part = docUri("part-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } throws IOException("no space")
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    assertThrows(IOException::class.java) {
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }

    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify(exactly = 0) { DocumentsContract.renameDocument(resolver, oldPrimaryUri, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) }
  }

  @Test
  fun `replaceExisting without rename support writes new document completely before deleting old documents`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.75}""") }
    val oldPrimaryUri = docUri("old-1")
    val part = docUri("part-1")
    val direct = docUri("direct-2")
    val events = mutableListOf<String>()
    val recordingStream =
      object : ByteArrayOutputStream() {
        override fun close() {
          super.close()
          events += "closed:${toByteArray().decodeToString()}"
        }
      }

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns direct
    every { resolver.openOutputStream(direct, "w") } returns recordingStream
    every { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) } answers {
      events += "deleted:old-1"
      true
    }

    assertTrue(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    assertEquals(
      listOf("""closed:{"playbackSpeed":1.75}""", "deleted:old-1"),
      events,
    )
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, direct) }
  }

  @Test
  fun `replaceExisting without rename support leaves old document intact when direct write fails`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.75}""") }
    val oldPrimaryUri = docUri("old-1")
    val part = docUri("part-1")
    val direct = docUri("direct-2")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns direct
    every { resolver.openOutputStream(direct, "w") } throws IOException("write failed")
    every { DocumentsContract.deleteDocument(resolver, direct) } returns true

    assertThrows(IOException::class.java) {
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }

    verify { DocumentsContract.deleteDocument(resolver, direct) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) }
  }

  @Test
  fun `listChildDocuments skips directory rows and null cursor cells`() {
    val configSource = File(tempDir, "config.json").apply { writeText("{}") }
    val dirSameNameUri = docUri("dir-config")
    val nullIdUri = docUri("null-id")
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    stubChildren(
      ChildRow(id = null, name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "null-name", name = null, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "dir-config", name = CONFIG_NAME, mimeType = DocumentsContract.Document.MIME_TYPE_DIR),
    )
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)

    assertTrue(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      ),
    )

    verify(exactly = 0) { DocumentsContract.renameDocument(resolver, dirSameNameUri, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, dirSameNameUri) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, nullIdUri) }
  }

  @Test
  fun `SecurityException during bak cleanup propagates instead of being swallowed`() {
    val configSource = File(tempDir, "config.json").apply { writeText("{}") }
    val oldPrimaryUri = docUri("old-1")
    val bakUri = docUri("old-1-bak")
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, bakUri) } throws SecurityException("permission revoked")

    assertThrows(SecurityException::class.java) {
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }
  }

  @Test
  fun `pruneDiagnostics false skips pruning old diagnostics bundles`() {
    val configSource = File(tempDir, "config.json").apply { writeText("{}") }
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    every { DocumentsContract.createDocument(resolver, tree, OCTET_STREAM_MIME, "$CONFIG_NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)

    assertTrue(
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = false,
        pruneDiagnostics = false,
      ),
    )

    verify(exactly = 0) { resolver.query(children, any(), any(), any(), any()) }
  }

  private data class ChildRow(
    val id: String?,
    val name: String?,
    val mimeType: String?,
  )

  private val docUris = mutableMapOf<String, Uri>()

  private fun docUri(id: String): Uri =
    docUris.getOrPut(id) {
      mockk<Uri>().also { uri ->
        every { DocumentsContract.buildDocumentUriUsingTree(tree, id) } returns uri
        every { DocumentsContract.getDocumentId(uri) } returns id
      }
    }

  private fun stubChildren(vararg rows: ChildRow) {
    every { resolver.query(children, any(), null, null, null) } answers {
      val cursor = mockk<Cursor>()
      var index = -1
      every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
      every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
      every { cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
      every { cursor.moveToNext() } answers {
        index += 1
        index < rows.size
      }
      every { cursor.getString(0) } answers { rows[index].id }
      every { cursor.getString(1) } answers { rows[index].name }
      every { cursor.getString(2) } answers { rows[index].mimeType }
      every { cursor.close() } returns Unit
      cursor
    }
  }

  private fun stubRenameFlag(
    document: Uri,
    supported: Boolean,
  ) {
    val cursor = mockk<Cursor>()
    every {
      resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)
    } returns cursor
    every { cursor.moveToFirst() } returns true
    every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS) } returns 0
    every { cursor.getInt(0) } returns if (supported) DocumentsContract.Document.FLAG_SUPPORTS_RENAME else 0
    every { cursor.close() } returns Unit
  }

  private fun stubDisplayName(
    document: Uri,
    displayName: String?,
  ) {
    val cursor = mockk<Cursor>()
    every {
      resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
    } returns cursor
    every { cursor.moveToFirst() } returns (displayName != null)
    every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 0
    if (displayName != null) {
      every { cursor.getString(0) } returns displayName
    }
    every { cursor.close() } returns Unit
  }

  private companion object {
    const val FOLDER = "content://tree/x"
    const val NAME = "lissen_diagnostics_20261219_061500_000.zip"
    const val CONFIG_NAME = "lissen-settings.json"
    const val OCTET_STREAM_MIME = "application/octet-stream"
  }
}
