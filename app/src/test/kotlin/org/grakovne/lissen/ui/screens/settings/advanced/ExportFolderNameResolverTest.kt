package org.grakovne.lissen.ui.screens.settings.advanced

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ExportFolderNameResolverTest {
  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  @Test
  fun `the display name is queried on the given dispatcher`() =
    runTest {
      mockkStatic(Uri::class, DocumentsContract::class)
      val tree = mockk<Uri>()
      every { DocumentsContract.getTreeDocumentId(tree) } returns "tree-id"
      every { DocumentsContract.buildDocumentUriUsingTree(tree, "tree-id") } returns tree
      val cursor = mockk<Cursor>()
      every { cursor.moveToFirst() } returns true
      every { cursor.getString(0) } returns "Drive logs"
      every { cursor.close() } returns Unit
      val resolver = mockk<ContentResolver>()
      every { resolver.query(tree, any(), null, null, null) } returns cursor

      var dispatched = false
      val recording =
        object : CoroutineDispatcher() {
          override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
          ) {
            dispatched = true
            block.run()
          }
        }

      assertEquals("Drive logs", resolveTreeDisplayName(resolver, tree, recording))
      assertTrue(dispatched, "the provider query must run on the injected dispatcher, not the caller's")
    }
}
