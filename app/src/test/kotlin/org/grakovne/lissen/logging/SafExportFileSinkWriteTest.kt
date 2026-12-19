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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
  fun `a provider without rename support writes under the final name`() {
    val part = mockk<Uri>()
    val direct = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, MIME, "$NAME.part") } returns part
    every { DocumentsContract.createDocument(resolver, tree, MIME, NAME) } returns direct
    stubRenameFlag(part, supported = false)
    every { resolver.openOutputStream(direct, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    assertTrue(sink.write(FOLDER, NAME, source))

    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify { resolver.openOutputStream(direct, "w") }
    verify(exactly = 0) { DocumentsContract.renameDocument(any(), any(), any()) }
  }

  @Test
  fun `a provider with rename support writes the part document and renames it`() {
    val part = mockk<Uri>()
    val renamed = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, MIME, "$NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, part, NAME) } returns renamed

    assertTrue(sink.write(FOLDER, NAME, source))

    verify { DocumentsContract.renameDocument(resolver, part, NAME) }
    verify(exactly = 0) { DocumentsContract.createDocument(resolver, tree, MIME, NAME) }
  }

  @Test
  fun `a copy failure deletes the document and rethrows`() {
    val part = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, MIME, "$NAME.part") } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "w") } throws IOException("disk full")
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    val failure = assertThrows(IOException::class.java) { sink.write(FOLDER, NAME, source) }

    assertEquals("disk full", failure.message)
    verify { DocumentsContract.deleteDocument(resolver, part) }
  }

  private fun stubRenameFlag(
    document: Uri,
    supported: Boolean,
  ) {
    val cursor = mockk<Cursor>()
    every { resolver.query(document, any(), null, null, null) } returns cursor
    every { cursor.moveToFirst() } returns true
    every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS) } returns 0
    every { cursor.getInt(0) } returns if (supported) DocumentsContract.Document.FLAG_SUPPORTS_RENAME else 0
    every { cursor.close() } returns Unit
  }

  private companion object {
    const val FOLDER = "content://tree/x"
    const val NAME = "lissen_diagnostics_20261219_061500_000.zip"
    const val MIME = "application/zip"
  }
}
