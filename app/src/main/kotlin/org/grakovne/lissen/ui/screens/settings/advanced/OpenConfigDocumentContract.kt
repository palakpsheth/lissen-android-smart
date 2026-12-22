package org.grakovne.lissen.ui.screens.settings.advanced

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract
import org.grakovne.lissen.logging.MIME_TYPE_JSON
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal class OpenConfigDocumentContract : ActivityResultContract<Uri?, Uri?>() {
  override fun createIntent(
    context: Context,
    input: Uri?,
  ): Intent {
    val intent =
      Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(
          Intent.EXTRA_MIME_TYPES,
          arrayOf(MIME_TYPE_JSON, "text/plain", "application/octet-stream"),
        )
    buildInitialDocumentUri(input)?.let { initialUri ->
      intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
    }
    return intent
  }

  override fun parseResult(
    resultCode: Int,
    intent: Intent?,
  ): Uri? = intent.takeIf { resultCode == Activity.RESULT_OK }?.data

  private fun buildInitialDocumentUri(treeUri: Uri?): Uri? {
    val uri = treeUri ?: return null
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
    return runCatching {
      val treeId = DocumentsContract.getTreeDocumentId(uri).takeIf { it.isNotBlank() } ?: return null
      DocumentsContract.buildDocumentUriUsingTree(uri, treeId)
    }.getOrNull()
  }
}

internal fun readBoundedUtf8Text(
  stream: InputStream,
  maxBytes: Int = MAX_CONFIG_IMPORT_BYTES,
): String? {
  require(maxBytes >= 0) { "maxBytes must be non-negative" }
  val output = ByteArrayOutputStream()
  val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
  var totalRead = 0
  while (true) {
    val read = stream.read(chunk)
    if (read == -1) break
    if (read > maxBytes - totalRead) return null
    output.write(chunk, 0, read)
    totalRead += read
  }
  return output.toByteArray().toString(Charsets.UTF_8).removePrefix(UTF8_BOM)
}

internal const val MAX_CONFIG_IMPORT_BYTES = 1_048_576
private const val UTF8_BOM = "\uFEFF"
