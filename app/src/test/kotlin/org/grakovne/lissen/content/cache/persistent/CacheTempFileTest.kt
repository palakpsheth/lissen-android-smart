package org.grakovne.lissen.content.cache.persistent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CacheTempFileTest {
  @TempDir
  lateinit var dir: File

  @Test
  fun `each download attempt gets its own temp file next to the destination`() {
    val dest = File(dir, "f0.mp3")

    val first = cacheTempFile(dest)
    val second = cacheTempFile(dest)

    assertNotEquals(first, second, "concurrent attempts must never share a temp path")
    assertEquals(dir, first.parentFile)
    assertTrue(first.name.endsWith(".tmp"))
  }
}
