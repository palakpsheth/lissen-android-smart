package org.grakovne.lissen.ui.screens.settings.advanced

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class BoundedConfigReaderTest {
  @Test
  fun `reads valid UTF-8 JSON within the limit and strips optional UTF-8 BOM`() {
    val json = """{"schemaVersion":1,"colorScheme":"BLACK"}"""

    assertEquals(json, readBoundedUtf8Text(ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))))
    assertEquals(json, readBoundedUtf8Text(ByteArrayInputStream(("\uFEFF" + json).toByteArray(Charsets.UTF_8))))
  }

  @Test
  fun `reads empty stream as empty string`() {
    assertEquals("", readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0))))
    assertEquals("", readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0)), maxBytes = 0))
  }

  @Test
  fun `reads payload whose byte length equals maxBytes exactly`() {
    val payload = "a".repeat(64)

    val result =
      readBoundedUtf8Text(
        stream = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8)),
        maxBytes = 64,
      )

    assertEquals(payload, result)
  }

  @Test
  fun `returns null when payload exceeds maxBytes by one byte`() {
    val payload = "a".repeat(65)

    val result =
      readBoundedUtf8Text(
        stream = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8)),
        maxBytes = 64,
      )

    assertNull(result)
  }

  @Test
  fun `aborts early on oversized streams instead of reading unbounded input`() {
    var totalReadCalls = 0
    val endless =
      object : InputStream() {
        override fun read(): Int = 'x'.code

        override fun read(
          b: ByteArray,
          off: Int,
          len: Int,
        ): Int {
          totalReadCalls++
          val count = minOf(len, 1024)
          b.fill('x'.code.toByte(), off, off + count)
          return count
        }
      }

    val result = readBoundedUtf8Text(endless, maxBytes = 2048)

    assertNull(result)
    assertTrue(totalReadCalls <= 4, "Expected bounded early abort, got $totalReadCalls reads")
  }

  @Test
  fun `preserves multi-byte UTF-8 characters spanning buffer boundaries`() {
    val prefix = "a".repeat(DEFAULT_BUFFER_SIZE - 1)
    val multiByte = "日本語🎧é"
    val expected = prefix + multiByte
    val bytes = expected.toByteArray(Charsets.UTF_8)

    val result = readBoundedUtf8Text(ByteArrayInputStream(bytes), maxBytes = bytes.size)

    assertEquals(expected, result)
  }

  @Test
  fun `enforces default 1 MiB MAX_CONFIG_IMPORT_BYTES boundary and byte length over char length`() {
    val exact1MiB = "a".repeat(MAX_CONFIG_IMPORT_BYTES)
    assertEquals(
      exact1MiB,
      readBoundedUtf8Text(ByteArrayInputStream(exact1MiB.toByteArray(Charsets.UTF_8))),
    )

    val over1MiB = ByteArray(MAX_CONFIG_IMPORT_BYTES + 1) { 'a'.code.toByte() }
    assertNull(readBoundedUtf8Text(ByteArrayInputStream(over1MiB)))

    val multiByte = "日本語🎧é"
    val multiByteUtf8 = multiByte.toByteArray(Charsets.UTF_8)
    assertTrue(multiByte.length < multiByteUtf8.size)
    assertNull(
      readBoundedUtf8Text(
        stream = ByteArrayInputStream(multiByteUtf8),
        maxBytes = multiByteUtf8.size - 1,
      ),
    )
  }

  @Test
  fun `rejects negative maxBytes`() {
    assertThrows(IllegalArgumentException::class.java) {
      readBoundedUtf8Text(ByteArrayInputStream(ByteArray(0)), maxBytes = -1)
    }
  }
}
