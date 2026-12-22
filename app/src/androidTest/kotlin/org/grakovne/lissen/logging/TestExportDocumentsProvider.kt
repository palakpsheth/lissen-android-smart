package org.grakovne.lissen.logging

import android.Manifest
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Real [DocumentsProvider] used by [SafExportFileSinkAndroidTest] to verify SAF export semantics on
 * Android: AOSP [MimeTypeMap] extension appending, `createDocument` collision deduplication,
 * `renameDocument` collision failures, and real [ParcelFileDescriptor.parseMode] truncation.
 */
class TestExportDocumentsProvider : DocumentsProvider() {
  private val lock = Any()
  private lateinit var rootDir: File
  private lateinit var opaqueBlobsDir: File

  private var supportsRename: Boolean = true
  private var failNextFinalRename: Boolean = false
  private var mangleNextFinalRenameTo: String? = null
  private var nextOpaqueId: Int = 1

  private data class OpaqueDoc(
    val id: String,
    var displayName: String,
    val mimeType: String,
    val file: File,
  )

  private val opaqueDocs = LinkedHashMap<String, OpaqueDoc>()

  override fun attachInfo(
    context: Context,
    info: ProviderInfo,
  ) {
    val patched =
      ProviderInfo(info).apply {
        exported = true
        grantUriPermissions = true
        readPermission = Manifest.permission.MANAGE_DOCUMENTS
        writePermission = Manifest.permission.MANAGE_DOCUMENTS
      }
    super.attachInfo(context, patched)
    // Allow instrumented tests in the debug target UID to access this androidTest provider directly.
    setReadPermission(null)
    setWritePermission(null)
  }

  override fun onCreate(): Boolean {
    val base = File(requireContext().cacheDir, "test_export_saf")
    rootDir = File(base, "fs_root").apply { mkdirs() }
    opaqueBlobsDir = File(base, "opaque_blobs").apply { mkdirs() }
    return true
  }

  override fun call(
    method: String,
    arg: String?,
    extras: Bundle?,
  ): Bundle? {
    if (!method.startsWith("test:")) {
      return super.call(method, arg, extras)
    }
    return synchronized(lock) {
      when (method) {
        METHOD_RESET -> {
          rootDir.deleteRecursively()
          rootDir.mkdirs()
          opaqueBlobsDir.deleteRecursively()
          opaqueBlobsDir.mkdirs()
          opaqueDocs.clear()
          nextOpaqueId = 1
          supportsRename = true
          failNextFinalRename = false
          mangleNextFinalRenameTo = null
          Bundle()
        }

        METHOD_CONFIGURE -> {
          extras?.let { bundle ->
            if (bundle.containsKey(EXTRA_SUPPORTS_RENAME)) {
              supportsRename = bundle.getBoolean(EXTRA_SUPPORTS_RENAME)
            }
            if (bundle.containsKey(EXTRA_FAIL_NEXT_FINAL_RENAME)) {
              failNextFinalRename = bundle.getBoolean(EXTRA_FAIL_NEXT_FINAL_RENAME)
            }
            if (bundle.containsKey(EXTRA_MANGLE_NEXT_FINAL_RENAME)) {
              mangleNextFinalRenameTo = bundle.getString(EXTRA_MANGLE_NEXT_FINAL_RENAME)
            }
          }
          Bundle()
        }

        METHOD_SEED_DIR -> {
          val name = requireNotNull(arg) { "Missing directory name" }
          if (supportsRename) {
            File(rootDir, name).mkdirs()
          }
          Bundle()
        }

        METHOD_LIST_FILES -> {
          val names =
            if (supportsRename) {
              rootDir
                .listFiles()
                ?.filter { it.isFile }
                ?.map { it.name }
                ?.sorted()
                .orEmpty()
            } else {
              opaqueDocs.values.map { it.displayName }.sorted()
            }
          Bundle().apply {
            putStringArrayList(EXTRA_NAMES, ArrayList(names))
          }
        }

        METHOD_READ_FILE -> {
          val name = requireNotNull(arg) { "Missing file name" }
          val bytes =
            if (supportsRename) {
              val file = File(rootDir, name)
              if (!file.isFile) throw FileNotFoundException(name)
              file.readBytes()
            } else {
              val matches = opaqueDocs.values.filter { it.displayName == name }
              if (matches.size != 1) {
                throw FileNotFoundException("Expected 1 '$name', found ${matches.size}")
              }
              matches.single().file.readBytes()
            }
          Bundle().apply {
            putByteArray(EXTRA_BYTES, bytes)
          }
        }

        else -> {
          throw UnsupportedOperationException("Unknown test method: $method")
        }
      }
    }
  }

  override fun isChildDocument(
    parentDocumentId: String,
    documentId: String,
  ): Boolean =
    synchronized(lock) {
      if (parentDocumentId == ROOT_DOC_ID) {
        if (documentId == ROOT_DOC_ID) return@synchronized true
        if (!supportsRename) return@synchronized opaqueDocs.containsKey(documentId)
      }
      if (!supportsRename) return@synchronized false
      val parent = resolveFsFile(parentDocumentId).canonicalPath
      val child = resolveFsFile(documentId).canonicalPath
      child == parent || child.startsWith("$parent/")
    }

  override fun queryRoots(projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
    cursor.newRow().apply {
      add(Root.COLUMN_ROOT_ID, "test-export-root")
      add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC_ID)
      add(Root.COLUMN_TITLE, "Test Export Folder")
      add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
    }
    return cursor
  }

  override fun queryDocument(
    documentId: String,
    projection: Array<out String>?,
  ): Cursor =
    synchronized(lock) {
      val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
      if (!supportsRename) {
        if (documentId == ROOT_DOC_ID) {
          includeRow(
            cursor = cursor,
            docId = ROOT_DOC_ID,
            displayName = "root",
            mimeType = Document.MIME_TYPE_DIR,
            flags = Document.FLAG_DIR_SUPPORTS_CREATE,
            size = 0L,
            lastModified = rootDir.lastModified(),
          )
        } else {
          val doc = opaqueDocs[documentId] ?: throw FileNotFoundException(documentId)
          includeRow(
            cursor = cursor,
            docId = doc.id,
            displayName = doc.displayName,
            mimeType = doc.mimeType,
            flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE,
            size = doc.file.length(),
            lastModified = doc.file.lastModified(),
          )
        }
      } else {
        val file = resolveFsFile(documentId)
        if (!file.exists()) throw FileNotFoundException(documentId)
        includeFsFile(cursor, documentId, file)
      }
      cursor
    }

  override fun queryChildDocuments(
    parentDocumentId: String,
    projection: Array<out String>?,
    sortOrder: String?,
  ): Cursor =
    synchronized(lock) {
      val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
      if (!supportsRename) {
        if (parentDocumentId != ROOT_DOC_ID) throw FileNotFoundException(parentDocumentId)
        opaqueDocs.values.forEach { doc ->
          includeRow(
            cursor = cursor,
            docId = doc.id,
            displayName = doc.displayName,
            mimeType = doc.mimeType,
            flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE,
            size = doc.file.length(),
            lastModified = doc.file.lastModified(),
          )
        }
      } else {
        val dir = resolveFsFile(parentDocumentId)
        if (!dir.isDirectory) throw FileNotFoundException(parentDocumentId)
        dir.listFiles()?.sortedBy { it.name }?.forEach { child ->
          val childId = toFsDocId(child)
          includeFsFile(cursor, childId, child)
        }
      }
      cursor
    }

  override fun createDocument(
    parentDocumentId: String,
    mimeType: String,
    displayName: String,
  ): String =
    synchronized(lock) {
      val normalizedName = applyAospMimeTypeExtensionRule(mimeType, displayName)
      if (!supportsRename) {
        if (parentDocumentId != ROOT_DOC_ID) throw FileNotFoundException(parentDocumentId)
        val id = "opaque-${nextOpaqueId++}"
        val blob = File(opaqueBlobsDir, id).apply { createNewFile() }
        opaqueDocs[id] =
          OpaqueDoc(
            id = id,
            displayName = normalizedName,
            mimeType = mimeType,
            file = blob,
          )
        return@synchronized id
      }

      val parent = resolveFsFile(parentDocumentId)
      if (!parent.isDirectory) throw FileNotFoundException(parentDocumentId)
      val target = buildUniqueFsFile(parent, normalizedName, isDirectory = mimeType == Document.MIME_TYPE_DIR)
      val created =
        if (mimeType == Document.MIME_TYPE_DIR) {
          target.mkdir()
        } else {
          target.createNewFile()
        }
      if (!created) throw IllegalStateException("Failed to create $target")
      toFsDocId(target)
    }

  override fun renameDocument(
    documentId: String,
    displayName: String,
  ): String =
    synchronized(lock) {
      if (!supportsRename) {
        throw UnsupportedOperationException("Rename is disabled")
      }
      val before = resolveFsFile(documentId)
      if (!before.exists()) throw FileNotFoundException(documentId)

      val isFinalTarget = !displayName.endsWith(".bak") && !displayName.endsWith(".part") && before.name.endsWith(".part")
      if (isFinalTarget && failNextFinalRename) {
        failNextFinalRename = false
        throw IllegalStateException("Injected rename failure for $displayName")
      }

      val effectiveName =
        if (isFinalTarget && mangleNextFinalRenameTo != null) {
          mangleNextFinalRenameTo!!.also { mangleNextFinalRenameTo = null }
        } else {
          displayName
        }

      val after = File(before.parentFile, effectiveName)
      if (after.exists()) {
        throw IllegalStateException("Target already exists: ${after.name}")
      }
      if (!before.renameTo(after)) {
        throw IllegalStateException("Failed to rename ${before.name} to ${after.name}")
      }
      toFsDocId(after)
    }

  override fun deleteDocument(documentId: String) =
    synchronized(lock) {
      if (!supportsRename) {
        val removed = opaqueDocs.remove(documentId) ?: throw FileNotFoundException(documentId)
        removed.file.delete()
        return@synchronized
      }
      val target = resolveFsFile(documentId)
      if (!target.exists()) throw FileNotFoundException(documentId)
      if (!target.deleteRecursively()) {
        throw IllegalStateException("Unable to delete $documentId")
      }
    }

  override fun openDocument(
    documentId: String,
    mode: String,
    signal: CancellationSignal?,
  ): ParcelFileDescriptor {
    val file =
      synchronized(lock) {
        if (!supportsRename) {
          opaqueDocs[documentId]?.file ?: throw FileNotFoundException(documentId)
        } else {
          val resolved = resolveFsFile(documentId)
          if (!resolved.isFile) throw FileNotFoundException(documentId)
          resolved
        }
      }
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
  }

  /**
   * Mirrors AOSP `FileSystemProvider` / `MimeTypeMap` extension enforcement: when [mimeType] is a
   * concrete type (not `application/octet-stream` or directory) and [displayName]'s current
   * extension does not resolve back to [mimeType], appends the canonical extension for [mimeType]
   * (e.g. `lissen-settings.json.part` with `application/json` -> `lissen-settings.json.part.json`).
   */
  private fun applyAospMimeTypeExtensionRule(
    mimeType: String,
    displayName: String,
  ): String {
    if (mimeType == Document.MIME_TYPE_DIR || mimeType == "application/octet-stream") {
      return displayName
    }
    val mimeMap = MimeTypeMap.getSingleton()
    val dotIndex = displayName.lastIndexOf('.')
    val currentExt = if (dotIndex >= 0) displayName.substring(dotIndex + 1).lowercase() else ""
    val currentMime = if (currentExt.isNotEmpty()) mimeMap.getMimeTypeFromExtension(currentExt) else null
    if (currentMime == mimeType) {
      return displayName
    }
    val canonicalExt =
      mimeMap.getExtensionFromMimeType(mimeType) ?: when (mimeType) {
        "application/json" -> "json"
        "application/zip" -> "zip"
        else -> null
      }
    return if (!canonicalExt.isNullOrEmpty()) "$displayName.$canonicalExt" else displayName
  }

  private fun buildUniqueFsFile(
    parent: File,
    name: String,
    isDirectory: Boolean,
  ): File {
    var candidate = File(parent, name)
    if (!candidate.exists()) return candidate

    val dotIndex = if (isDirectory) -1 else name.lastIndexOf('.')
    val baseName = if (dotIndex > 0) name.substring(0, dotIndex) else name
    val extSuffix = if (dotIndex > 0) name.substring(dotIndex) else ""
    var n = 1
    while (candidate.exists()) {
      candidate = File(parent, "$baseName ($n)$extSuffix")
      n += 1
    }
    return candidate
  }

  private fun resolveFsFile(documentId: String): File {
    if (documentId == ROOT_DOC_ID) return rootDir
    require(documentId.startsWith("$ROOT_DOC_ID/")) { "Invalid documentId: $documentId" }
    val relative = documentId.removePrefix("$ROOT_DOC_ID/")
    val resolved = File(rootDir, relative)
    val rootCanonical = rootDir.canonicalPath
    val targetCanonical = resolved.canonicalPath
    require(targetCanonical == rootCanonical || targetCanonical.startsWith("$rootCanonical/")) {
      "Path traversal outside root: $documentId"
    }
    return resolved
  }

  private fun toFsDocId(file: File): String {
    val rootCanonical = rootDir.canonicalPath
    val fileCanonical = file.canonicalPath
    if (fileCanonical == rootCanonical) return ROOT_DOC_ID
    return "$ROOT_DOC_ID/${fileCanonical.removePrefix("$rootCanonical/")}"
  }

  private fun includeFsFile(
    cursor: MatrixCursor,
    docId: String,
    file: File,
  ) {
    val isDir = file.isDirectory
    val mimeType =
      if (isDir) {
        Document.MIME_TYPE_DIR
      } else {
        val ext = file.extension.lowercase()
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
          ?: when (ext) {
            "json" -> "application/json"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
          }
      }
    val flags =
      if (isDir) {
        Document.FLAG_DIR_SUPPORTS_CREATE or
          Document.FLAG_SUPPORTS_DELETE or
          (if (supportsRename && docId != ROOT_DOC_ID) Document.FLAG_SUPPORTS_RENAME else 0)
      } else {
        Document.FLAG_SUPPORTS_WRITE or
          Document.FLAG_SUPPORTS_DELETE or
          (if (supportsRename) Document.FLAG_SUPPORTS_RENAME else 0)
      }
    includeRow(
      cursor = cursor,
      docId = docId,
      displayName = if (docId == ROOT_DOC_ID) "root" else file.name,
      mimeType = mimeType,
      flags = flags,
      size = if (isDir) 0L else file.length(),
      lastModified = file.lastModified(),
    )
  }

  private fun includeRow(
    cursor: MatrixCursor,
    docId: String,
    displayName: String,
    mimeType: String,
    flags: Int,
    size: Long,
    lastModified: Long,
  ) {
    val row = cursor.newRow()
    cursor.columnNames.forEach { column ->
      when (column) {
        Document.COLUMN_DOCUMENT_ID -> row.add(docId)
        Document.COLUMN_DISPLAY_NAME -> row.add(displayName)
        Document.COLUMN_MIME_TYPE -> row.add(mimeType)
        Document.COLUMN_FLAGS -> row.add(flags)
        Document.COLUMN_SIZE -> row.add(size)
        Document.COLUMN_LAST_MODIFIED -> row.add(lastModified)
        else -> row.add(null)
      }
    }
  }

  companion object {
    const val AUTHORITY = "com.triplicatebio.lissen.debug.test.exportdocuments"
    const val ROOT_DOC_ID = "root"

    const val METHOD_RESET = "test:reset"
    const val METHOD_CONFIGURE = "test:configure"
    const val METHOD_SEED_DIR = "test:seedDir"
    const val METHOD_LIST_FILES = "test:listFiles"
    const val METHOD_READ_FILE = "test:readFile"

    const val EXTRA_SUPPORTS_RENAME = "supportsRename"
    const val EXTRA_FAIL_NEXT_FINAL_RENAME = "failNextFinalRename"
    const val EXTRA_MANGLE_NEXT_FINAL_RENAME = "mangleNextFinalRename"
    const val EXTRA_NAMES = "names"
    const val EXTRA_BYTES = "bytes"

    private val DEFAULT_ROOT_PROJECTION =
      arrayOf(
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_TITLE,
        Root.COLUMN_FLAGS,
      )

    private val DEFAULT_DOCUMENT_PROJECTION =
      arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED,
      )
  }
}
