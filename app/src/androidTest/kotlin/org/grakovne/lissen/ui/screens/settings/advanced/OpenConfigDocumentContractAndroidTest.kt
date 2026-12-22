package org.grakovne.lissen.ui.screens.settings.advanced

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.grakovne.lissen.logging.MIME_TYPE_JSON
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenConfigDocumentContractAndroidTest {
  private val context: Context = ApplicationProvider.getApplicationContext()
  private val contract = OpenConfigDocumentContract()

  @Test
  fun createIntent_withTreeUri_setsOpenDocumentActionMimeTypesAndInitialUri() {
    val authority = "com.android.externalstorage.documents"
    val treeDocId = "primary:LissenBackups"
    val treeUri = DocumentsContract.buildTreeDocumentUri(authority, treeDocId)

    val intent = contract.createIntent(context, treeUri)

    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
    assertTrue(intent.categories.orEmpty().contains(Intent.CATEGORY_OPENABLE))
    assertEquals("*/*", intent.type)
    assertArrayEquals(
      arrayOf(MIME_TYPE_JSON, "text/plain", "application/octet-stream"),
      intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
    )
    val expectedInitial = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
    val actualInitial =
      IntentCompat.getParcelableExtra(intent, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)
    assertEquals(expectedInitial, actualInitial)
    assertNotNull(context.packageManager.resolveActivity(intent, 0))
  }

  @Test
  fun createIntent_withNullInput_omitsInitialUriExtra() {
    val intent = contract.createIntent(context, null)

    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
    assertTrue(intent.categories.orEmpty().contains(Intent.CATEGORY_OPENABLE))
    assertEquals("*/*", intent.type)
    assertArrayEquals(
      arrayOf(MIME_TYPE_JSON, "text/plain", "application/octet-stream"),
      intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
    )
    assertFalse(intent.hasExtra(DocumentsContract.EXTRA_INITIAL_URI))
    assertNull(
      IntentCompat.getParcelableExtra(intent, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java),
    )
    assertNotNull(context.packageManager.resolveActivity(intent, 0))
  }

  @Test
  fun createIntent_withMalformedOrNonTreeUri_omitsInitialUriWithoutCrashing() {
    val invalidInputs =
      listOf(
        Uri.parse("not-a-valid-tree-uri"),
        Uri.parse("content://com.example.documents/document/42"),
        Uri.parse("content://com.android.externalstorage.documents/tree/%20"),
        DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "   "),
        Uri.parse("file:///tmp/lissen-settings.json"),
      )

    invalidInputs.forEach { badUri ->
      val intent = contract.createIntent(context, badUri)
      assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
      assertFalse(
        "Unexpected EXTRA_INITIAL_URI for $badUri",
        intent.hasExtra(DocumentsContract.EXTRA_INITIAL_URI),
      )
      assertNull(
        IntentCompat.getParcelableExtra(intent, DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java),
      )
    }
  }

  @Test
  fun parseResult_returnsUriOnlyWhenResultOk() {
    val selected = Uri.parse("content://com.example.documents/document/lissen-settings.json")
    val okIntent = Intent().setData(selected)

    assertEquals(selected, contract.parseResult(Activity.RESULT_OK, okIntent))
    assertNull(contract.parseResult(Activity.RESULT_OK, null))
    assertNull(contract.parseResult(Activity.RESULT_CANCELED, okIntent))
  }
}
