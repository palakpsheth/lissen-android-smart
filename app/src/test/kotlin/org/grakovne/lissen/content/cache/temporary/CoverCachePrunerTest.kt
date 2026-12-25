package org.grakovne.lissen.content.cache.temporary

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CoverCachePrunerTest {
  @Test
  fun `prunes oldest files until under the cap`(
    @TempDir dir: File,
  ) {
    val pruner = CoverCachePruner(maxBytes = 100, pruneToRatio = 0.5)
    val old =
      File(dir, "old").apply {
        writeBytes(ByteArray(40))
        setLastModified(1_000L)
      }
    val middle =
      File(dir, "middle").apply {
        writeBytes(ByteArray(40))
        setLastModified(2_000L)
      }
    val newest =
      File(dir, "newest").apply {
        writeBytes(ByteArray(40))
        setLastModified(3_000L)
      }

    val deleted = pruner.prune(dir)

    assertEquals(2, deleted)
    assertFalse(old.exists())
    assertFalse(middle.exists())
    assertTrue(newest.exists())
  }

  @Test
  fun `breaks timestamp ties deterministically by file name`(
    @TempDir dir: File,
  ) {
    val pruner = CoverCachePruner(maxBytes = 70, pruneToRatio = 0.6)
    val a =
      File(dir, "a_cover").apply {
        writeBytes(ByteArray(40))
        setLastModified(5_000L)
      }
    val b =
      File(dir, "b_cover").apply {
        writeBytes(ByteArray(40))
        setLastModified(5_000L)
      }

    val deleted = pruner.prune(dir)

    assertEquals(1, deleted)
    assertFalse(a.exists())
    assertTrue(b.exists())
  }

  @Test
  fun `does not prune under the cap`(
    @TempDir dir: File,
  ) {
    File(dir, "small").writeBytes(ByteArray(40))
    CoverCachePruner(maxBytes = 100).prune(dir).let { assertEquals(0, it) }
  }

  @Test
  fun `returns zero for missing folder`(
    @TempDir dir: File,
  ) {
    val missing = File(dir, "does_not_exist")
    assertEquals(0, CoverCachePruner(maxBytes = 100).prune(missing))
  }

  @Test
  fun `waits for the debounce bytes or time`(
    @TempDir folder: File,
  ) {
    val pruner = CoverCachePruner(debounceBytes = 4 * 1024 * 1024, debounceMillis = 60_000L)
    assertFalse(pruner.shouldPrune(folder, bytesWrittenSincePrune = 1_000L, lastPruneAt = 0L, now = 1_000L))
    assertTrue(pruner.shouldPrune(folder, bytesWrittenSincePrune = 4 * 1024 * 1024, lastPruneAt = 0L, now = 1_000L))
    assertTrue(pruner.shouldPrune(folder, bytesWrittenSincePrune = 1_000L, lastPruneAt = 0L, now = 60_001L))
  }

  @Test
  fun `maybePrune prunes after threshold and debounces subsequent small writes`(
    @TempDir dir: File,
  ) = runBlocking {
    val pruner =
      CoverCachePruner(
        maxBytes = 100,
        pruneToRatio = 0.5,
        debounceBytes = 80,
        debounceMillis = 60_000L,
      )
    val old =
      File(dir, "old").apply {
        writeBytes(ByteArray(60))
        setLastModified(1_000L)
      }
    val fresh =
      File(dir, "fresh").apply {
        writeBytes(ByteArray(60))
        setLastModified(2_000L)
      }

    // First write on cold folder triggers prune (lastPruneAt = 0, now = 100_000 >= debounceMillis)
    val firstDeleted = pruner.maybePrune(dir, bytesWritten = 60L, now = 100_000L)
    assertEquals(2, firstDeleted)
    assertFalse(old.exists())
    assertFalse(fresh.exists())

    // Subsequent write below byte & time debounce does not prune even if over cap
    File(dir, "a").apply {
      writeBytes(ByteArray(60))
      setLastModified(3_000L)
    }
    File(dir, "b").apply {
      writeBytes(ByteArray(60))
      setLastModified(4_000L)
    }
    assertEquals(0, pruner.maybePrune(dir, bytesWritten = 20L, now = 101_000L))

    // Crossing byte threshold triggers prune
    val secondDeleted = pruner.maybePrune(dir, bytesWritten = 60L, now = 102_000L)
    assertEquals(2, secondDeleted)
  }
}
