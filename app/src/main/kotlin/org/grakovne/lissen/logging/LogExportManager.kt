package org.grakovne.lissen.logging

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
 * Signals a per-child document permission error that occurred *after* tree-level folder access
 * already succeeded (e.g. a pre-existing file owned by another account in a shared Drive folder).
 * Extends [SecurityException] for callers inspecting `SecurityException`, while allowing
 * [LogExportManager] to keep the valid folder tree grant intact.
 */
internal class ChildDocumentSecurityException(
  cause: SecurityException,
) : SecurityException(cause.message, cause)

private fun SecurityException.asChildSecurityException(): ChildDocumentSecurityException =
  this as? ChildDocumentSecurityException ?: ChildDocumentSecurityException(this)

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

    @Volatile
    private var documentPickerOpen = false

    @Volatile
    private var onDocumentPickerOpenedListener: (() -> Unit)? = null

    internal fun setOnDocumentPickerOpenedListener(listener: (() -> Unit)?) {
      onDocumentPickerOpenedListener = listener
    }

    fun setDocumentPickerOpen(open: Boolean) {
      documentPickerOpen = open
      if (open) {
        onDocumentPickerOpenedListener?.invoke()
      }
    }

    fun isDocumentPickerOpen(): Boolean = documentPickerOpen

    suspend fun export(validateBeforeSnapshot: (ExportFolder) -> Boolean = { true }): ExportResult =
      withExportLock { folder ->
        if (!validateBeforeSnapshot(folder)) {
          return@withExportLock ExportResult.NoDestination
        }
        uploadAll(folder, validateBeforeSnapshot)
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
          ensureActive()
          val folder = preferences.getExportFolder() ?: return@withContext ExportResult.NoDestination
          block(folder)
        } finally {
          _isExporting.value = false
          mutex.unlock()
        }
      }

    private fun uploadAll(
      folder: ExportFolder,
      validateBeforeSnapshot: (ExportFolder) -> Boolean,
    ): ExportResult {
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

        if (!validateBeforeSnapshot(folder)) {
          return ExportResult.NoDestination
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
        preferences.recordSuccessfulExportIfUriMatches(folder.uri, completedAt)
        ExportResult.Success(bundle?.file?.name ?: LissenConfigProvider.FILE_CONFIG_NAME)
      } catch (ex: ChildDocumentSecurityException) {
        Timber.w("Child document access denied while tree grant remains valid: ${ex.message}")
        ExportResult.Failure(ex.message ?: "Unable to replace existing file in the export folder")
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
      } catch (ex: ChildDocumentSecurityException) {
        Timber.w("Child configuration document access denied while tree grant remains valid: ${ex.message}")
        ExportResult.Failure(ex.message ?: "Unable to replace existing configuration in the export folder")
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
      preferences.clearExportFolderIfUriMatches(folder.uri)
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
      // a .part.<ext> name keeps a half-written upload invisible while preserving the real MIME
      // type on metadata-backed providers; providers that cannot rename get the final name up front
      val (document, canRename) = createExportDocument(resolver, tree, name, mimeType) ?: return false
      var candidateToClean = document
      try {
        writeSourceBytes(resolver, document, source)
        if (canRename) {
          val renamed = DocumentsContract.renameDocument(resolver, document, name)
          if (renamed != null) {
            candidateToClean = renamed
          }
          val finalName = if (renamed != null) queryDisplayName(resolver, renamed) else null
          if (renamed == null || finalName != name) {
            deleteQuietly(resolver, candidateToClean)
            return false
          }
        } else {
          val finalName = queryDisplayName(resolver, document)
          if (finalName != null && finalName != name) {
            deleteQuietly(resolver, document)
            return false
          }
        }
      } catch (ex: SecurityException) {
        deleteQuietly(resolver, candidateToClean)
        throw ex.asChildSecurityException()
      } catch (ex: Exception) {
        deleteQuietly(resolver, candidateToClean)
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
      val partName = partDisplayName(name)
      children
        .filter { isStalePartForTarget(it.displayName, name, partName) }
        .forEach { stalePart ->
          deleteQuietly(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, stalePart.id))
        }

      val existingIds = children.filter { it.displayName == name }.map { it.id }
      val staleBakIds = children.filter { it.displayName == "$name.bak" }.map { it.id }

      val part = DocumentsContract.createDocument(resolver, tree, mimeType, partName)
      val canRename = part != null && supportsRename(resolver, part)
      if (canRename && part != null) {
        return promoteRenameableReplacement(
          resolver = resolver,
          tree = tree,
          name = name,
          source = source,
          part = part,
          existingIds = existingIds,
          staleBakIds = staleBakIds,
        )
      }

      part?.let { partUri ->
        val partDocId = runCatching { DocumentsContract.getDocumentId(partUri) }.getOrNull()
        if (partDocId == null || (partDocId !in existingIds && partDocId !in staleBakIds)) {
          deleteQuietly(resolver, partUri)
        }
      }
      val direct = DocumentsContract.createDocument(resolver, tree, mimeType, name) ?: return false
      val directDocId = runCatching { DocumentsContract.getDocumentId(direct) }.getOrNull()
      if (
        (existingIds.isNotEmpty() && (directDocId == null || directDocId in existingIds)) ||
        (staleBakIds.isNotEmpty() && (directDocId == null || directDocId in staleBakIds))
      ) {
        return false
      }
      try {
        writeSourceBytes(resolver, direct, source)
        val directDisplayName = queryDisplayName(resolver, direct)
        if (directDisplayName != name) {
          deleteQuietly(resolver, direct)
          return false
        }
      } catch (ex: SecurityException) {
        deleteQuietly(resolver, direct)
        throw ex.asChildSecurityException()
      } catch (ex: Exception) {
        deleteQuietly(resolver, direct)
        throw ex
      }

      existingIds
        .filter { it != directDocId }
        .forEach { oldId ->
          deleteOrRethrowChildSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, oldId))
        }
      staleBakIds
        .filter { it != directDocId }
        .forEach { bakId ->
          deleteOrRethrowChildSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, bakId))
        }
      return true
    }

    private fun promoteRenameableReplacement(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
      source: File,
      part: Uri,
      existingIds: List<String>,
      staleBakIds: List<String>,
    ): Boolean {
      try {
        writeSourceBytes(resolver, part, source)
      } catch (ex: SecurityException) {
        deleteQuietly(resolver, part)
        throw ex.asChildSecurityException()
      } catch (ex: Exception) {
        deleteQuietly(resolver, part)
        throw ex
      }

      val primaryOldId = existingIds.firstOrNull()
      val extraOldIds = existingIds.drop(1)
      val primaryOldUri = primaryOldId?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) }
      var stagedBakUri: Uri? = null

      fun rollbackAndClean(candidate: Uri) {
        val intact = stagedBakUri?.let { rollbackBak(resolver, it, name) } ?: true
        if (intact) {
          deleteQuietly(resolver, candidate)
        }
      }

      if (primaryOldUri != null) {
        try {
          staleBakIds.forEach { bakId ->
            deleteOrRethrowChildSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, bakId))
          }
          stagedBakUri =
            try {
              DocumentsContract.renameDocument(resolver, primaryOldUri, "$name.bak")
            } catch (ex: SecurityException) {
              throw ex.asChildSecurityException()
            } catch (_: Exception) {
              null
            }
        } catch (ex: SecurityException) {
          rollbackAndClean(part)
          throw ex.asChildSecurityException()
        }
      }

      var candidateToClean = part
      val promoted =
        tryRenameAndVerify(
          resolver = resolver,
          sourceUri = candidateToClean,
          targetName = name,
          allowFailureCatch = primaryOldUri != null && stagedBakUri == null,
          onRollback = ::rollbackAndClean,
          onCandidateUpdated = { candidateToClean = it },
        )

      if (promoted == null) {
        rollbackAndClean(candidateToClean)
        return false
      }

      val promotedDocId = runCatching { DocumentsContract.getDocumentId(promoted) }.getOrNull()
      if (stagedBakUri != null) {
        deleteOrRethrowChildSecurity(resolver, stagedBakUri)
      } else if (primaryOldUri != null && promotedDocId != null && primaryOldId != promotedDocId) {
        deleteOrRethrowChildSecurity(resolver, primaryOldUri)
      } else if (primaryOldId == null) {
        staleBakIds
          .filter { it != promotedDocId }
          .forEach { bakId ->
            deleteOrRethrowChildSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, bakId))
          }
      }
      if (promotedDocId != null || extraOldIds.isEmpty()) {
        extraOldIds
          .filter { it != promotedDocId }
          .forEach { extraId ->
            deleteOrRethrowChildSecurity(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, extraId))
          }
      }
      return true
    }

    private fun tryRenameAndVerify(
      resolver: ContentResolver,
      sourceUri: Uri,
      targetName: String,
      allowFailureCatch: Boolean,
      onRollback: (Uri) -> Unit,
      onCandidateUpdated: (Uri) -> Unit,
    ): Uri? {
      var currentCandidate = sourceUri
      val renamed =
        try {
          DocumentsContract.renameDocument(resolver, sourceUri, targetName)
        } catch (ex: SecurityException) {
          onRollback(currentCandidate)
          throw ex.asChildSecurityException()
        } catch (ex: Exception) {
          if (allowFailureCatch) return null
          onRollback(currentCandidate)
          throw ex
        }
      if (renamed != null) {
        currentCandidate = renamed
        onCandidateUpdated(renamed)
      } else {
        return null
      }

      val finalDisplayName =
        try {
          queryDisplayName(resolver, renamed)
        } catch (ex: SecurityException) {
          onRollback(currentCandidate)
          throw ex.asChildSecurityException()
        } catch (ex: Exception) {
          if (allowFailureCatch) return null
          onRollback(currentCandidate)
          throw ex
        }

      return renamed.takeIf { finalDisplayName == targetName }
    }

    private fun writeSourceBytes(
      resolver: ContentResolver,
      document: Uri,
      source: File,
    ) {
      val output =
        openTruncatingOutputStream(resolver, document)
          ?: throw IOException("Unable to open $document")
      output.use { out ->
        source.inputStream().use { it.copyTo(out) }
        out.flush()
      }
    }

    private fun openTruncatingOutputStream(
      resolver: ContentResolver,
      document: Uri,
    ) = try {
      resolver.openOutputStream(document, "wt")
    } catch (_: IllegalArgumentException) {
      resolver.openOutputStream(document, "w")
    } catch (_: UnsupportedOperationException) {
      resolver.openOutputStream(document, "w")
    }

    /** Creates the upload document; the name is either a renameable `<stem>.part.<ext>` or the final name. */
    private fun createExportDocument(
      resolver: ContentResolver,
      tree: Uri,
      name: String,
      mimeType: String,
    ): Pair<Uri, Boolean>? {
      val part = DocumentsContract.createDocument(resolver, tree, mimeType, partDisplayName(name))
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

    private fun deleteOrRethrowChildSecurity(
      resolver: ContentResolver,
      document: Uri,
    ) {
      try {
        DocumentsContract.deleteDocument(resolver, document)
      } catch (ex: SecurityException) {
        throw ex.asChildSecurityException()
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

internal fun partDisplayName(name: String): String {
  val dot = name.lastIndexOf('.')
  return if (dot > 0 && dot < name.lastIndex) {
    "${name.substring(0, dot)}.part${name.substring(dot)}"
  } else {
    "$name.part"
  }
}

private fun isStalePartForTarget(
  displayName: String,
  targetName: String,
  typedPartName: String,
): Boolean {
  if (displayName == typedPartName || displayName == "$targetName.part") return true
  val dot = targetName.lastIndexOf('.')
  if (dot > 0 && dot < targetName.lastIndex) {
    val stem = Regex.escape(targetName.substring(0, dot))
    val ext = Regex.escape(targetName.substring(dot))
    if (Regex("^$stem\\.part \\(\\d+\\)$ext$").matches(displayName)) return true
  }
  return Regex("^${Regex.escape(targetName)}\\.part \\(\\d+\\)$").matches(displayName)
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
