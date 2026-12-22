package org.grakovne.lissen.logging

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ExportResult {
  data class Success(
    val name: String,
  ) : ExportResult

  data object NoDestination : ExportResult

  data object Empty : ExportResult

  data object Busy : ExportResult

  data class Failure(
    val message: String,
  ) : ExportResult
}

interface ExportFileSink {
  fun write(
    folderUri: String,
    name: String,
    source: File,
    mimeType: String = MIME_TYPE_ZIP,
    replaceExisting: Boolean = false,
    pruneDiagnostics: Boolean = true,
  ): Boolean
}

/**
 * Uploads the diagnostics bundle and standalone settings backup to the folder the user picked.
 * Single-flight across the app: manual uploads, standalone config exports, and the active-sync
 * scheduler share one instance.
 */
@Singleton
class LogExportManager
  @Inject
  constructor(
    private val bundleBuilder: DiagnosticsBundleBuilder,
    private val configProvider: LissenConfigProvider,
    private val preferences: DiagnosticsPreferences,
    private val sink: ExportFileSink,
    private val nowMsProvider: () -> Long,
  ) {
    private val mutex = Mutex()
    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()

    suspend fun export(): ExportResult =
      withExportLock { folder ->
        uploadAll(folder)
      }

    suspend fun exportConfig(): ExportResult =
      withExportLock { folder ->
        uploadConfigOnly(folder)
      }

    private suspend inline fun withExportLock(crossinline block: (ExportFolder) -> ExportResult): ExportResult =
      withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) return@withContext ExportResult.Busy
        _isExporting.value = true
        try {
          val folder = preferences.getExportFolder() ?: return@withContext ExportResult.NoDestination
          block(folder)
        } finally {
          _isExporting.value = false
          mutex.unlock()
        }
      }

    private fun uploadAll(folder: ExportFolder): ExportResult {
      var configFile: File? = null
      var bundle: DiagnosticsBundle? = null
      return try {
        configFile = configProvider.exportConfigToTempFile()
        bundle = bundleBuilder.build()

        if (bundle != null) {
          val bundleWritten =
            sink.write(
              folderUri = folder.uri,
              name = bundle.file.name,
              source = bundle.file,
              mimeType = MIME_TYPE_ZIP,
              replaceExisting = false,
              pruneDiagnostics = true,
            )
          if (!bundleWritten) {
            return ExportResult.Failure("The export folder refused ${bundle.file.name}")
          }
        }

        val configWritten =
          sink.write(
            folderUri = folder.uri,
            name = LissenConfigProvider.FILE_CONFIG_NAME,
            source = configFile,
            mimeType = MIME_TYPE_JSON,
            replaceExisting = true,
            pruneDiagnostics = false,
          )
        if (!configWritten) {
          return ExportResult.Failure("The export folder refused ${LissenConfigProvider.FILE_CONFIG_NAME}")
        }

        val completedAt = nowMsProvider()
        if (preferences.getExportFolder()?.uri == folder.uri) {
          preferences.saveLastExportAt(completedAt)
          preferences.saveLastSuccessfulExportAt(completedAt)
        }
        ExportResult.Success(bundle?.file?.name ?: LissenConfigProvider.FILE_CONFIG_NAME)
      } catch (ex: SecurityException) {
        handleRevokedPermission(folder, ex)
      } catch (ex: Exception) {
        ex.toExportFailure(isConfigOnly = false)
      } finally {
        configFile?.delete()
        bundle?.file?.delete()
      }
    }

    private fun uploadConfigOnly(folder: ExportFolder): ExportResult {
      var configFile: File? = null
      return try {
        configFile = configProvider.exportConfigToTempFile()
        val written =
          sink.write(
            folderUri = folder.uri,
            name = LissenConfigProvider.FILE_CONFIG_NAME,
            source = configFile,
            mimeType = MIME_TYPE_JSON,
            replaceExisting = true,
            pruneDiagnostics = false,
          )
        if (written) {
          ExportResult.Success(LissenConfigProvider.FILE_CONFIG_NAME)
        } else {
          ExportResult.Failure("The export folder refused ${LissenConfigProvider.FILE_CONFIG_NAME}")
        }
      } catch (ex: SecurityException) {
        handleRevokedPermission(folder, ex)
      } catch (ex: Exception) {
        ex.toExportFailure(isConfigOnly = true)
      } finally {
        configFile?.delete()
      }
    }

    private fun handleRevokedPermission(
      folder: ExportFolder,
      ex: SecurityException,
    ): ExportResult {
      Timber.w("Export folder permission revoked: ${ex.message}")
      // the user may already have picked another folder while this upload was running
      if (preferences.getExportFolder()?.uri == folder.uri) {
        preferences.saveExportFolder(null)
      }
      return ExportResult.Failure(ex.message ?: "Access to the export folder was revoked")
    }

    private fun Exception.toExportFailure(isConfigOnly: Boolean): ExportResult {
      if (this is CancellationException) throw this
      val detail = message
      return when (this) {
        is FileNotFoundException -> {
          ExportResult.Failure(detail ?: "The export folder no longer exists")
        }

        is IllegalArgumentException -> {
          ExportResult.Failure(detail ?: "The export folder is invalid")
        }

        is IOException -> {
          ExportResult.Failure(
            detail ?: if (isConfigOnly) {
              "Unable to write the configuration backup"
            } else {
              "Unable to write the diagnostics bundle"
            },
          )
        }

        else -> {
          ExportResult.Failure(
            detail ?: if (isConfigOnly) {
              "Unable to export the configuration"
            } else {
              "Unable to export the diagnostics"
            },
          )
        }
      }
    }
  }

class SafExportFileSink
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
  ) : ExportFileSink {
    override fun write(
      folderUri: String,
      name: String,
      source: File,
      mimeType: String,
      replaceExisting: Boolean,
      pruneDiagnostics: Boolean,
    ): Boolean {
      val folder = Uri.parse(folderUri)
      val resolver = context.contentResolver
      val tree =
        DocumentsContract.buildDocumentUriUsingTree(
          folder,
          DocumentsContract.getTreeDocumentId(folder),
        )

      val written =
        if (replaceExisting) {
          writeReplacingExisting(resolver, tree, name, source, mimeType)
        } else {
          writeNewDocument(resolver, tree, name, source, mimeType)
        }
      if (!written) return false

      // active sync runs forever, so the destination must not grow without bound
      if (pruneDiagnostics) {
        pruneOldExports(resolver, tree, keepName = name)
      }
      return true
    }

    private fun writeNewDocument(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
      source: File,
      mimeType: String,
    ): Boolean {
      // a .part name keeps a half-written upload invisible; providers that cannot rename get the
      // final name up front and rely on the failure cleanup instead
      val (document, canRename) = createExportDocument(resolver, tree, name, mimeType) ?: return false
      try {
        writeSourceBytes(resolver, document, source)
        if (canRename) {
          val renamed = DocumentsContract.renameDocument(resolver, document, name)
          val finalName = if (renamed != null) queryDisplayName(resolver, renamed) else null
          if (renamed == null || finalName != name) {
            deleteQuietly(resolver, renamed ?: document)
            return false
          }
        }
      } catch (ex: Exception) {
        deleteQuietly(resolver, document)
        throw ex
      }
      return true
    }

    private fun writeReplacingExisting(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
      source: File,
      mimeType: String,
    ): Boolean {
      val children = listChildDocuments(resolver, tree)
      val existingIds = children.filter { it.displayName == name }.map { it.id }
      val staleBakIds = children.filter { it.displayName == "$name.bak" }.map { it.id }

      val part = DocumentsContract.createDocument(resolver, tree, MIME_TYPE_OCTET_STREAM, "$name.part")
      val canRename = part != null && supportsRename(resolver, part)
      if (canRename && part != null) {
        try {
          writeSourceBytes(resolver, part, source)
        } catch (ex: Exception) {
          deleteQuietly(resolver, part)
          throw ex
        }

        val primaryOldId = existingIds.firstOrNull()
        val extraOldIds = existingIds.drop(1)
        var stagedBakUri: Uri? = null
        if (primaryOldId != null) {
          try {
            staleBakIds.forEach { bakId ->
              deleteOrRethrowSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, bakId))
            }
            val primaryOldUri = DocumentsContract.buildDocumentUriUsingTree(tree, primaryOldId)
            stagedBakUri =
              try {
                DocumentsContract.renameDocument(resolver, primaryOldUri, "$name.bak")
              } catch (ex: SecurityException) {
                throw ex
              } catch (_: Exception) {
                null
              }
            extraOldIds.forEach { extraId ->
              deleteOrRethrowSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, extraId))
            }
          } catch (ex: SecurityException) {
            if (stagedBakUri != null) {
              rollbackBak(resolver, stagedBakUri, name)
            }
            deleteQuietly(resolver, part)
            throw ex
          }
        }

        var candidateToCleanOnFailure: Uri = part
        val renamed =
          try {
            DocumentsContract.renameDocument(resolver, part, name)
          } catch (ex: Exception) {
            val intact = stagedBakUri?.let { rollbackBak(resolver, it, name) } ?: true
            if (intact) {
              deleteQuietly(resolver, candidateToCleanOnFailure)
            }
            throw ex
          }
        if (renamed != null) {
          candidateToCleanOnFailure = renamed
        }

        val finalDisplayName =
          if (renamed != null) {
            try {
              queryDisplayName(resolver, renamed)
            } catch (ex: Exception) {
              val intact = stagedBakUri?.let { rollbackBak(resolver, it, name) } ?: true
              if (intact) {
                deleteQuietly(resolver, candidateToCleanOnFailure)
              }
              throw ex
            }
          } else {
            null
          }

        if (renamed == null || finalDisplayName != name) {
          val intact = stagedBakUri?.let { rollbackBak(resolver, it, name) } ?: true
          if (intact) {
            deleteQuietly(resolver, candidateToCleanOnFailure)
          }
          return false
        }

        val renamedDocId = runCatching { DocumentsContract.getDocumentId(renamed) }.getOrNull()
        if (stagedBakUri != null) {
          deleteOrRethrowSecurity(resolver, stagedBakUri)
        } else if (primaryOldId != null && primaryOldId != renamedDocId) {
          deleteOrRethrowSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, primaryOldId))
        } else if (primaryOldId == null) {
          staleBakIds
            .filter { it != renamedDocId }
            .forEach { bakId ->
              deleteOrRethrowSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, bakId))
            }
        }
        return true
      }

      part?.let { deleteQuietly(resolver, it) }
      val direct = DocumentsContract.createDocument(resolver, tree, mimeType, name) ?: return false
      try {
        writeSourceBytes(resolver, direct, source)
      } catch (ex: Exception) {
        val directDocId = runCatching { DocumentsContract.getDocumentId(direct) }.getOrNull()
        if (directDocId == null || directDocId !in existingIds) {
          deleteQuietly(resolver, direct)
        }
        throw ex
      }
      val directDocId = runCatching { DocumentsContract.getDocumentId(direct) }.getOrNull()
      existingIds
        .filter { it != directDocId }
        .forEach { oldId ->
          deleteOrRethrowSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, oldId))
        }
      return true
    }

    private fun writeSourceBytes(
      resolver: ContentResolver,
      document: Uri,
      source: File,
    ) {
      val output =
        resolver.openOutputStream(document, "w")
          ?: throw IOException("Unable to open $document")
      output.use { out ->
        source.inputStream().use { it.copyTo(out) }
        out.flush()
      }
    }

    /** Creates the upload document; the name is either a renameable .part or the final name. */
    private fun createExportDocument(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
      mimeType: String,
    ): Pair<Uri, Boolean>? {
      val part = DocumentsContract.createDocument(resolver, tree, MIME_TYPE_OCTET_STREAM, "$name.part")
      if (part != null && supportsRename(resolver, part)) return part to true
      part?.let { deleteQuietly(resolver, it) }
      val direct = DocumentsContract.createDocument(resolver, tree, mimeType, name) ?: return null
      return direct to false
    }

    private fun supportsRename(
      resolver: ContentResolver,
      document: Uri,
    ): Boolean =
      runCatching {
        resolver
          .query(document, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)
          ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use false
            val flags = cursor.getInt(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS))
            (flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
          } ?: false
      }.getOrDefault(false)

    private fun queryDisplayName(
      resolver: ContentResolver,
      document: Uri,
    ): String? =
      try {
        resolver
          .query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
          ?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME))
          }
      } catch (ex: SecurityException) {
        throw ex
      } catch (_: Exception) {
        null
      }

    private fun rollbackBak(
      resolver: ContentResolver,
      bakUri: Uri,
      targetName: String,
    ): Boolean =
      try {
        val restored = DocumentsContract.renameDocument(resolver, bakUri, targetName)
        restored != null && queryDisplayName(resolver, restored) == targetName
      } catch (_: Exception) {
        false
      }

    private data class ChildDocument(
      val id: String,
      val displayName: String,
    )

    private fun listChildDocuments(
      resolver: ContentResolver,
      tree: Uri,
    ): List<ChildDocument> {
      val children =
        DocumentsContract.buildChildDocumentsUriUsingTree(
          tree,
          DocumentsContract.getDocumentId(tree),
        )
      return resolver
        .query(
          children,
          arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
          ),
          null,
          null,
          null,
        )?.use { cursor ->
          val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
          val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
          val mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
          buildList {
            while (cursor.moveToNext()) {
              val id = cursor.getString(idColumn) ?: continue
              val displayName = cursor.getString(nameColumn) ?: continue
              val docMime = if (mimeColumn >= 0) cursor.getString(mimeColumn) else null
              if (docMime == DocumentsContract.Document.MIME_TYPE_DIR) continue
              add(ChildDocument(id = id, displayName = displayName))
            }
          }
        }.orEmpty()
    }

    private fun pruneOldExports(
      resolver: ContentResolver,
      tree: Uri,
      keepName: String,
    ) {
      val documents =
        try {
          listChildDocuments(resolver, tree)
        } catch (_: Exception) {
          // pruning is best effort: a provider that cannot list children must not fail the export
          return
        }
      if (documents.isEmpty()) return
      val idsByName =
        documents
          .groupBy({ it.displayName }, { it.id })
          .mapValues { it.value.toMutableList() }
      documentsToPrune(documents.map { it.displayName }, keepName = keepName).forEach { name ->
        val id = idsByName[name]?.removeFirstOrNull() ?: return@forEach
        deleteQuietly(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id))
      }
    }

    private fun deleteOrRethrowSecurity(
      resolver: ContentResolver,
      document: Uri,
    ) {
      try {
        DocumentsContract.deleteDocument(resolver, document)
      } catch (ex: SecurityException) {
        throw ex
      } catch (_: Exception) {
      }
    }

    private fun deleteQuietly(
      resolver: ContentResolver,
      document: Uri,
    ) {
      try {
        DocumentsContract.deleteDocument(resolver, document)
      } catch (_: Exception) {
      }
    }
  }

/**
 * Picks the bundle documents to delete, keeping the newest [keepNewest]. Names sort newest first
 * because the timestamp in [DIAGNOSTICS_BUNDLE_NAME] is fixed width; anything that is not a
 * finished diagnostics bundle is never selected. [keepName] is never selected: a clock change can
 * make the just-uploaded bundle sort older than existing ones.
 */
fun documentsToPrune(
  names: List<String>,
  keepNewest: Int = 2,
  keepName: String? = null,
): List<String> =
  names
    .filter { DIAGNOSTICS_BUNDLE_NAME.matches(it) }
    .sortedDescending()
    .drop(keepNewest)
    .filter { it != keepName }

// mirrors diagnosticsBundleFileName() in DiagnosticsBundleBuilder without coupling the sink to it
private val DIAGNOSTICS_BUNDLE_NAME = Regex("^lissen_diagnostics_\\d{8}_\\d{6}_\\d{3}\\.zip$")

internal const val MIME_TYPE_ZIP = "application/zip"
internal const val MIME_TYPE_JSON = "application/json"
private const val MIME_TYPE_OCTET_STREAM = "application/octet-stream"
