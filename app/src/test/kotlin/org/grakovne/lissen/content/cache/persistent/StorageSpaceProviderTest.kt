package org.grakovne.lissen.content.cache.persistent

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class StorageSpaceProviderTest {
  @Test
  fun `creates missing active storage directory before reading available bytes`(
    @TempDir tempDir: File,
  ) {
    val uncreatedRoot = File(tempDir, "nested/media_cache")
    assertFalse(uncreatedRoot.exists())

    val properties =
      mockk<OfflineBookStorageProperties> {
        every { provideActiveStorage() } returns uncreatedRoot
      }

    var existedAtReadTime = false
    val provider =
      StatFsStorageSpaceProvider(properties) { dir ->
        existedAtReadTime = dir.exists() && dir.isDirectory
        512L * 1024L * 1024L
      }

    val available = provider.availableBytes()

    assertTrue(existedAtReadTime)
    assertTrue(uncreatedRoot.isDirectory)
    assertEquals(512L * 1024L * 1024L, available)
  }
}
