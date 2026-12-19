package org.grakovne.lissen.logging

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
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
          val bundle = bundleBuilder.build() ?: return@withContext ExportResult.Empty
          try {
            if (sink.write(folder.uri, bundle.file.name, bundle.file)) {
              preferences.saveLastExportAt(System.currentTimeMillis())
              ExportResult.Success(bundle.file.name)
            } else {
              ExportResult.Failure("The export folder refused ${bundle.file.name}")
            }
          } finally {
            bundle.file.delete()
          }
        } catch (ex: SecurityException) {
          Timber.w("Export folder permission revoked: ${ex.message}")
          preferences.saveExportFolder(null)
          ExportResult.Failure(ex.message ?: "Access to the export folder was revoked")
        } catch (ex: FileNotFoundException) {
          ExportResult.Failure(ex.message ?: "The export folder no longer exists")
        } catch (ex: IllegalArgumentException) {
          ExportResult.Failure(ex.message ?: "The export folder is invalid")
        } catch (ex: IOException) {
          ExportResult.Failure(ex.message ?: "Unable to write the diagnostics bundle")
        } finally {
          mutex.unlock()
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
      val document =
        DocumentsContract.createDocument(resolver, tree, "application/zip", "$name.part")
          ?: return false
      try {
        val output =
          resolver.openOutputStream(document, "w")
            ?: throw IOException("Unable to open $document")
        output.use { out -> source.inputStream().use { it.copyTo(out) } }
      } catch (ex: Exception) {
        deleteQuietly(resolver, document)
        throw ex
      }
      if (DocumentsContract.renameDocument(resolver, document, name) == null) {
        deleteQuietly(resolver, document)
        return false
      }
      return true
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
