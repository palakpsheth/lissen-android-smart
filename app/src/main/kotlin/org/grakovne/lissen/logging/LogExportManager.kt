package org.grakovne.lissen.logging

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.ExportFolder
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
  ): Boolean
}

/**
 * Uploads the diagnostics bundle to the folder the user picked. Single-flight across the app: the
 * manual "upload now" and the active-sync scheduler share one instance.
 */
@Singleton
class LogExportManager
  @Inject
  constructor(
    private val bundleBuilder: DiagnosticsBundleBuilder,
    private val preferences: DiagnosticsPreferences,
    private val sink: ExportFileSink,
  ) {
    private val mutex = Mutex()

    suspend fun export(): ExportResult =
      withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) return@withContext ExportResult.Busy
        try {
          val folder = preferences.getExportFolder() ?: return@withContext ExportResult.NoDestination
          upload(folder)
        } finally {
          mutex.unlock()
        }
      }

    private fun upload(folder: ExportFolder): ExportResult {
      val bundle =
        try {
          bundleBuilder.build() ?: return ExportResult.Empty
        } catch (ex: Exception) {
          return ex.toExportFailure()
        }

      return try {
        if (sink.write(folder.uri, bundle.file.name, bundle.file)) {
          preferences.saveLastExportAt(System.currentTimeMillis())
          ExportResult.Success(bundle.file.name)
        } else {
          ExportResult.Failure("The export folder refused ${bundle.file.name}")
        }
      } catch (ex: SecurityException) {
        Timber.w("Export folder permission revoked: ${ex.message}")
        // the user may already have picked another folder while this upload was running
        if (preferences.getExportFolder()?.uri == folder.uri) preferences.saveExportFolder(null)
        ExportResult.Failure(ex.message ?: "Access to the export folder was revoked")
      } catch (ex: Exception) {
        ex.toExportFailure()
      } finally {
        bundle.file.delete()
      }
    }

    private fun Exception.toExportFailure(): ExportResult {
      if (this is CancellationException) throw this
      val detail = message
      return when (this) {
        is FileNotFoundException -> ExportResult.Failure(detail ?: "The export folder no longer exists")
        is IllegalArgumentException -> ExportResult.Failure(detail ?: "The export folder is invalid")
        is IOException -> ExportResult.Failure(detail ?: "Unable to write the diagnostics bundle")
        else -> ExportResult.Failure(detail ?: "Unable to export the diagnostics")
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
    ): Boolean {
      val folder = Uri.parse(folderUri)
      val resolver = context.contentResolver
      val tree =
        DocumentsContract.buildDocumentUriUsingTree(
          folder,
          DocumentsContract.getTreeDocumentId(folder),
        )
      // a .part name keeps a half-written upload invisible; providers that cannot rename get the
      // final name up front and rely on the failure cleanup instead
      val (document, canRename) = createExportDocument(resolver, tree, name) ?: return false
      try {
        val output =
          resolver.openOutputStream(document, "w")
            ?: throw IOException("Unable to open $document")
        output.use { out -> source.inputStream().use { it.copyTo(out) } }
        if (canRename && DocumentsContract.renameDocument(resolver, document, name) == null) {
          deleteQuietly(resolver, document)
          return false
        }
      } catch (ex: Exception) {
        deleteQuietly(resolver, document)
        throw ex
      }
      // active sync runs forever, so the destination must not grow without bound
      pruneOldExports(resolver, tree, keepName = name)
      return true
    }

    /** Creates the upload document; the name is either a renameable .part or the final name. */
    private fun createExportDocument(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
    ): Pair<Uri, Boolean>? {
      val part = DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, "$name.part")
      if (part != null && supportsRename(resolver, part)) return part to true
      part?.let { deleteQuietly(resolver, it) }
      val direct = DocumentsContract.createDocument(resolver, tree, MIME_TYPE_ZIP, name) ?: return null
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

    private fun pruneOldExports(
      resolver: ContentResolver,
      tree: Uri,
      keepName: String,
    ) {
      val children =
        DocumentsContract.buildChildDocumentsUriUsingTree(
          tree,
          DocumentsContract.getDocumentId(tree),
        )
      val documents =
        try {
          resolver
            .query(
              children,
              arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
              ),
              null,
              null,
              null,
            )?.use { cursor ->
              val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
              val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
              buildList<Pair<String, String>> {
                while (cursor.moveToNext()) {
                  // display name first so the pure selection below stays name-based
                  add(cursor.getString(nameColumn) to cursor.getString(idColumn))
                }
              }
            }
        } catch (_: Exception) {
          // pruning is best effort: a provider that cannot list children must not fail the export
          null
        } ?: return
      val idsByName = documents.groupBy({ it.first }, { it.second }).mapValues { it.value.toMutableList() }
      documentsToPrune(documents.map { it.first }, keepName = keepName).forEach { name ->
        val id = idsByName[name]?.removeFirstOrNull() ?: return@forEach
        deleteQuietly(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, id))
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

private const val MIME_TYPE_ZIP = "application/zip"
