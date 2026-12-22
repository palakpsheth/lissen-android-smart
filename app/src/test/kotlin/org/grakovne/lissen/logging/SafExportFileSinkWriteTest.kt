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
  fun `a provider without rename support probes typed part and writes under the final name and mimeType`() {
    val part = mockk<Uri>()
    val direct = mockk<Uri>()
    val written = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, NAME) } returns direct
    stubRenameFlag(part, supported = false)
    stubDisplayName(direct, NAME)
    every { resolver.openOutputStream(direct, "wt") } returns written
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    assertTrue(sink.write(FOLDER, NAME, source))

    assertArrayEquals(source.readBytes(), written.toByteArray())
    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify { resolver.openOutputStream(direct, "wt") }
    verify(exactly = 0) { DocumentsContract.renameDocument(any(), any(), any()) }
  }

  @Test
  fun `a provider with rename support creates typed stem-part-ext, truncates with wt, renames, and verifies display name`() {
    val part = mockk<Uri>()
    val renamed = mockk<Uri>()
    val written = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns written
    every { DocumentsContract.renameDocument(resolver, part, NAME) } returns renamed
    stubDisplayName(renamed, NAME)

    assertTrue(sink.write(FOLDER, NAME, source))

    assertArrayEquals(source.readBytes(), written.toByteArray())
    verify { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) }
    verify { DocumentsContract.renameDocument(resolver, part, NAME) }
    verify(exactly = 0) { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, NAME) }
  }

  @Test
  fun `writeSourceBytes falls back to mode w when provider rejects wt with IllegalArgumentException or UnsupportedOperationException`() {
    val part1 = mockk<Uri>()
    val renamed1 = mockk<Uri>()
    val written1 = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part1
    stubRenameFlag(part1, supported = true)
    every { resolver.openOutputStream(part1, "wt") } throws IllegalArgumentException("wt unsupported")
    every { resolver.openOutputStream(part1, "w") } returns written1
    every { DocumentsContract.renameDocument(resolver, part1, NAME) } returns renamed1
    stubDisplayName(renamed1, NAME)

    assertTrue(sink.write(FOLDER, NAME, source))
    assertArrayEquals(source.readBytes(), written1.toByteArray())

    val part2 = mockk<Uri>()
    val renamed2 = mockk<Uri>()
    val written2 = ByteArrayOutputStream()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part2
    stubRenameFlag(part2, supported = true)
    every { resolver.openOutputStream(part2, "wt") } throws UnsupportedOperationException("wt unsupported")
    every { resolver.openOutputStream(part2, "w") } returns written2
    every { DocumentsContract.renameDocument(resolver, part2, NAME) } returns renamed2
    stubDisplayName(renamed2, NAME)

    assertTrue(sink.write(FOLDER, NAME, source))
    assertArrayEquals(source.readBytes(), written2.toByteArray())
  }

  @Test
  fun `a copy failure deletes the part document and rethrows`() {
    val part = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } throws IOException("disk full")
    every { DocumentsContract.deleteDocument(resolver, part) } returns true

    val failure = assertThrows(IOException::class.java) { sink.write(FOLDER, NAME, source) }

    assertEquals("disk full", failure.message)
    verify { DocumentsContract.deleteDocument(resolver, part) }
  }

  @Test
  fun `writeNewDocument deletes renamed document when queryDisplayName throws SecurityException after rename`() {
    val part = mockk<Uri>()
    val renamed = mockk<Uri>()
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, part, NAME) } returns renamed
    every {
      resolver.query(renamed, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
    } throws SecurityException("lost document access")

    assertThrows(ChildDocumentSecurityException::class.java) {
      sink.write(FOLDER, NAME, source)
    }

    verify { DocumentsContract.deleteDocument(resolver, renamed) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, part) }
  }

  @Test
  fun `replaceExisting sweeps stale part files, stages old doc to bak, promotes part before deleting duplicate, and cleans bak`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.25}""") }
    val staleTypedPartUri = docUri("stale-part-typed")
    val staleLegacyPartUri = docUri("stale-part-legacy")
    val staleBakUri = docUri("stale-bak")
    val oldPrimaryUri = docUri("old-1")
    val oldDuplicateUri = docUri("old-2")
    val bakUri = docUri("old-1-bak")
    val part = docUri("part-1")
    val renamed = docUri("new-1")
    val written = ByteArrayOutputStream()

    stubChildren(
      ChildRow(id = "stale-part-typed", name = CONFIG_PART_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "stale-part-legacy", name = "$CONFIG_NAME.part", mimeType = OCTET_STREAM_MIME),
      ChildRow(id = "stale-bak", name = "$CONFIG_NAME.bak", mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "keep-zip", name = NAME, mimeType = MIME_TYPE_ZIP),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns written
    every { DocumentsContract.deleteDocument(resolver, staleTypedPartUri) } returns true
    every { DocumentsContract.deleteDocument(resolver, staleLegacyPartUri) } returns true
    every { DocumentsContract.deleteDocument(resolver, staleBakUri) } returns true
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, bakUri) } returns true
    every { DocumentsContract.deleteDocument(resolver, oldDuplicateUri) } returns true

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
    verify { DocumentsContract.deleteDocument(resolver, staleTypedPartUri) }
    verify { DocumentsContract.deleteDocument(resolver, staleLegacyPartUri) }
    verifyOrder {
      resolver.openOutputStream(part, "wt")
      DocumentsContract.deleteDocument(resolver, staleBakUri)
      DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak")
      DocumentsContract.renameDocument(resolver, part, CONFIG_NAME)
      DocumentsContract.deleteDocument(resolver, bakUri)
      DocumentsContract.deleteDocument(resolver, oldDuplicateUri)
    }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, docUri("keep-zip")) }
  }

  @Test
  fun `replaceExisting fails safely keeping primaryOldUri intact and cleaning part when bak staging fails and direct rename collides`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.6}""") }
    val oldPrimaryUri = docUri("old-1")
    val oldDuplicateUri = docUri("old-2")
    val part = docUri("part-1")

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
    // Old document lacks rename support (e.g. externally synced file)
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } throws
      UnsupportedOperationException("old doc not renameable")
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } throws
      IllegalStateException("Target already exists")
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

    verify(exactly = 1) { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) }
    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldDuplicateUri) }
  }

  @Test
  fun `replaceExisting deletes primaryOldUri only after direct part rename succeeds when bak staging is unsupported`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.6}""") }
    val oldPrimaryUri = docUri("old-1")
    val oldDuplicateUri = docUri("old-2")
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } throws
      UnsupportedOperationException("old doc not renameable")
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) } returns true
    every { DocumentsContract.deleteDocument(resolver, oldDuplicateUri) } returns true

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

    verifyOrder {
      DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak")
      DocumentsContract.renameDocument(resolver, part, CONFIG_NAME)
      DocumentsContract.deleteDocument(resolver, oldPrimaryUri)
      DocumentsContract.deleteDocument(resolver, oldDuplicateUri)
    }
  }

  @Test
  fun `replaceExisting rolls back bak to original name when final rename returns null`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val oldPrimaryUri = docUri("old-1")
    val bakUri = docUri("old-1-bak")
    val restoredUri = docUri("old-1-restored")
    val part = docUri("part-1")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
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
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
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
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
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
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } throws IOException("no space")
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
  fun `replaceExisting without rename support verifies display name before deleting old and stale bak documents`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.75}""") }
    val oldPrimaryUri = docUri("old-1")
    val staleBakUri = docUri("stale-bak")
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

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "stale-bak", name = "$CONFIG_NAME.bak", mimeType = MIME_TYPE_JSON),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns direct
    stubDisplayName(direct, CONFIG_NAME)
    every { resolver.openOutputStream(direct, "wt") } returns recordingStream
    every { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) } answers {
      events += "deleted:old-1"
      true
    }
    every { DocumentsContract.deleteDocument(resolver, staleBakUri) } answers {
      events += "deleted:stale-bak"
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
      listOf("""closed:{"playbackSpeed":1.75}""", "deleted:old-1", "deleted:stale-bak"),
      events,
    )
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, direct) }
  }

  @Test
  fun `replaceExisting without rename support rejects deduplicated display name without deleting existing backup`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.75}""") }
    val oldPrimaryUri = docUri("old-1")
    val part = docUri("part-1")
    val directMangled = docUri("direct-mangled")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns directMangled
    every { resolver.openOutputStream(directMangled, "wt") } returns ByteArrayOutputStream()
    stubDisplayName(directMangled, "lissen-settings (1).json")
    every { DocumentsContract.deleteDocument(resolver, directMangled) } returns true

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

    verify { DocumentsContract.deleteDocument(resolver, directMangled) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldPrimaryUri) }
  }

  @Test
  fun `replaceExisting without rename support refuses in-place overwrite when provider reuses existing or unidentifiable document ID`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.5}""") }
    val existingInPlace = docUri("old-1")
    val oldDuplicate = docUri("old-2")
    val part = docUri("part-1")

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns existingInPlace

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

    verify { DocumentsContract.deleteDocument(resolver, part) }
    verify(exactly = 0) { resolver.openOutputStream(existingInPlace, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, existingInPlace) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, oldDuplicate) }

    val unidentifiableDirect = mockk<Uri>()
    every { DocumentsContract.getDocumentId(unidentifiableDirect) } throws IllegalArgumentException("not a doc uri")
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns unidentifiableDirect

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

    verify(exactly = 0) { resolver.openOutputStream(unidentifiableDirect, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, unidentifiableDirect) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, existingInPlace) }
  }

  @Test
  fun `replaceExisting without rename support leaves old document intact when direct write fails`() {
    val configSource = File(tempDir, "config.json").apply { writeText("""{"playbackSpeed":1.75}""") }
    val oldPrimaryUri = docUri("old-1")
    val part = docUri("part-1")
    val direct = docUri("direct-2")

    stubChildren(ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON))
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = false)
    every { DocumentsContract.deleteDocument(resolver, part) } returns true
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_NAME) } returns direct
    every { resolver.openOutputStream(direct, "wt") } throws IOException("write failed")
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
    val nullNameUri = docUri("null-name")
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    stubChildren(
      ChildRow(id = null, name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "null-name", name = null, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "dir-config", name = CONFIG_NAME, mimeType = DocumentsContract.Document.MIME_TYPE_DIR),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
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

    verify(exactly = 0) { DocumentsContract.buildDocumentUriUsingTree(tree, null) }
    verify(exactly = 0) { DocumentsContract.renameDocument(resolver, nullNameUri, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, nullNameUri) }
    verify(exactly = 0) { DocumentsContract.renameDocument(resolver, dirSameNameUri, any()) }
    verify(exactly = 0) { DocumentsContract.deleteDocument(resolver, dirSameNameUri) }
  }

  @Test
  fun `child cleanup SecurityException wraps as ChildDocumentSecurityException while tree failure stays raw`() {
    val configSource = File(tempDir, "config.json").apply { writeText("{}") }
    val oldPrimaryUri = docUri("old-1")
    val oldExtraUri = docUri("old-2")
    val bakUri = docUri("old-1-bak")
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    stubChildren(
      ChildRow(id = "old-1", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
      ChildRow(id = "old-2", name = CONFIG_NAME, mimeType = MIME_TYPE_JSON),
    )
    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
    every { DocumentsContract.renameDocument(resolver, oldPrimaryUri, "$CONFIG_NAME.bak") } returns bakUri
    every { DocumentsContract.renameDocument(resolver, part, CONFIG_NAME) } returns renamed
    stubDisplayName(renamed, CONFIG_NAME)
    every { DocumentsContract.deleteDocument(resolver, bakUri) } returns true
    every { DocumentsContract.deleteDocument(resolver, oldExtraUri) } throws SecurityException("foreign duplicate")

    assertThrows(ChildDocumentSecurityException::class.java) {
      sink.write(
        folderUri = FOLDER,
        name = CONFIG_NAME,
        source = configSource,
        mimeType = MIME_TYPE_JSON,
        replaceExisting = true,
        pruneDiagnostics = false,
      )
    }

    // Tree-level failure on listChildDocuments propagates raw SecurityException (not ChildDocumentSecurityException)
    every { resolver.query(children, any(), null, null, null) } throws SecurityException("tree grant revoked")
    val treeEx =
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
    assertFalse(treeEx is ChildDocumentSecurityException)
  }

  @Test
  fun `pruneDiagnostics false skips pruning old diagnostics bundles`() {
    val configSource = File(tempDir, "config.json").apply { writeText("{}") }
    val part = docUri("part-1")
    val renamed = docUri("new-1")

    every { DocumentsContract.createDocument(resolver, tree, MIME_TYPE_JSON, CONFIG_PART_NAME) } returns part
    stubRenameFlag(part, supported = true)
    every { resolver.openOutputStream(part, "wt") } returns ByteArrayOutputStream()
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
      every { cursor.getColumnIndex(any()) } returns -1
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
    const val PART_NAME = "lissen_diagnostics_20261219_061500_000.part.zip"
    const val CONFIG_NAME = "lissen-settings.json"
    const val CONFIG_PART_NAME = "lissen-settings.part.json"
    const val OCTET_STREAM_MIME = "application/octet-stream"
  }
}
