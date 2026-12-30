package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlayingChapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ReconcileLocalFilesTest {
  @Test
  fun `pass 1 keeps exact remote file id when present on disk and prevents pass 2 or 3 from reusing it`() {
    val cached =
      detailedItem(
        files =
          listOf(
            BookFile(id = "local-exact", name = "Track 1", duration = 120.0, size = 1000L, mimeType = "audio/mpeg"),
            BookFile(id = "local-other", name = "Track 1", duration = 120.0, size = 1000L, mimeType = "audio/mpeg"),
          ),
      )
    val remote =
      detailedItem(
        files =
          listOf(
            BookFile(id = "new-ino-0", name = "Track 1", duration = 120.0, size = 1000L, mimeType = "audio/mpeg"),
            BookFile(id = "local-exact", name = "Track 1", duration = 120.0, size = 1000L, mimeType = "audio/mpeg"),
          ),
      )

    val reconciled =
      remote.reconcilingLocalFiles(
        cached = cached,
        isFileOnDisk = { it == "local-exact" || it == "local-other" },
      )

    assertEquals(listOf("local-other", "local-exact"), reconciled.files.map { it.id })
  }

  @Test
  fun `pass 2 matches positional file when count mimeType duration tolerance and positive size match`() {
    val cached =
      detailedItem(
        files =
          listOf(
            BookFile(id = "old-ino-1", name = "Old Title 1", duration = 300.0, size = 50_000L, mimeType = "audio/mp4"),
            BookFile(id = "old-ino-2", name = "Old Title 2", duration = 450.0, size = null, mimeType = "audio/mp4"),
          ),
      )
    val remote =
      detailedItem(
        files =
          listOf(
            BookFile(id = "new-ino-1", name = "Retagged Title 1", duration = 300.8, size = 50_000L, mimeType = "audio/mp4"),
            BookFile(id = "new-ino-2", name = "Retagged Title 2", duration = 449.2, size = 75_000L, mimeType = "audio/mp4"),
          ),
      )

    val reconciled =
      remote.reconcilingLocalFiles(
        cached = cached,
        isFileOnDisk = { it == "old-ino-1" || it == "old-ino-2" },
      )

    assertEquals(listOf("old-ino-1", "old-ino-2"), reconciled.files.map { it.id })
    assertEquals(listOf("Retagged Title 1", "Retagged Title 2"), reconciled.files.map { it.name })
  }

  @Test
  fun `pass 2 rejects positional mismatch when duration exceeds 1s tolerance or positive sizes differ`() {
    val cached =
      detailedItem(
        files =
          listOf(
            BookFile(id = "old-1", name = "Ch 1", duration = 100.0, size = 10_000L, mimeType = "audio/mpeg"),
            BookFile(id = "old-2", name = "Ch 2", duration = 200.0, size = 20_000L, mimeType = "audio/mpeg"),
          ),
      )
    val remote =
      detailedItem(
        files =
          listOf(
            BookFile(id = "new-1", name = "Ch 1", duration = 101.5, size = 10_000L, mimeType = "audio/mpeg"),
            BookFile(id = "new-2", name = "Ch 2", duration = 200.0, size = 20_001L, mimeType = "audio/mpeg"),
          ),
      )

    val reconciled =
      remote.reconcilingLocalFiles(
        cached = cached,
        isFileOnDisk = { it.startsWith("old-") },
      )

    assertEquals(listOf("new-1", "new-2"), reconciled.files.map { it.id })
  }

  @Test
  fun `pass 3 matches unique unused on-disk candidate by name mimeType duration and size when counts differ`() {
    val cached =
      detailedItem(
        files =
          listOf(
            BookFile(id = "local-ch1", name = "Chapter 1", duration = 600.0, size = 90_000L, mimeType = "audio/mpeg"),
            BookFile(id = "local-missing", name = "Chapter 2", duration = 500.0, size = 80_000L, mimeType = "audio/mpeg"),
          ),
      )
    val remote =
      detailedItem(
        files =
          listOf(
            BookFile(id = "remote-intro", name = "Intro", duration = 30.0, size = 5_000L, mimeType = "audio/mpeg"),
            BookFile(id = "remote-ch1", name = "Chapter 1", duration = 600.4, size = 90_000L, mimeType = "audio/mpeg"),
            BookFile(id = "remote-ch2", name = "Chapter 2", duration = 500.0, size = 80_000L, mimeType = "audio/mpeg"),
          ),
      )

    val reconciled =
      remote.reconcilingLocalFiles(
        cached = cached,
        isFileOnDisk = { it == "local-ch1" },
      )

    assertEquals(listOf("remote-intro", "local-ch1", "remote-ch2"), reconciled.files.map { it.id })
  }

  @Test
  fun `pass 3 rejects ambiguous multi-file collisions in both directions`() {
    val cachedTwoIdentical =
      detailedItem(
        files =
          listOf(
            BookFile(id = "local-dup-1", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
            BookFile(id = "local-dup-2", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
          ),
      )
    val remoteSingle =
      detailedItem(
        files =
          listOf(
            BookFile(id = "remote-1", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
          ),
      )

    val manyLocalResult =
      remoteSingle.reconcilingLocalFiles(
        cached = cachedTwoIdentical,
        isFileOnDisk = { true },
      )
    assertEquals(listOf("remote-1"), manyLocalResult.files.map { it.id })

    val cachedSingle =
      detailedItem(
        files =
          listOf(
            BookFile(id = "local-only-1", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
          ),
      )
    val remoteTwoIdentical =
      detailedItem(
        files =
          listOf(
            BookFile(id = "remote-a", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
            BookFile(id = "remote-b", name = "Interlude", duration = 15.0, size = 2_000L, mimeType = "audio/mpeg"),
          ),
      )

    val manyRemoteResult =
      remoteTwoIdentical.reconcilingLocalFiles(
        cached = cachedSingle,
        isFileOnDisk = { true },
      )
    assertEquals(listOf("remote-a", "remote-b"), manyRemoteResult.files.map { it.id })
  }

  @Test
  fun `remaps chapter-less PlayingChapter ids only when cached chapters used the local file id`() {
    val cachedChapterless =
      detailedItem(
        files =
          listOf(
            BookFile(id = "old-ino-1", name = "Part 1", duration = 100.0, size = 1000L, mimeType = "audio/mpeg"),
          ),
        chapters =
          listOf(
            PlayingChapter(
              available = true,
              podcastEpisodeState = null,
              duration = 100.0,
              start = 0.0,
              end = 100.0,
              title = "Part 1",
              id = "old-ino-1",
              index = 0,
            ),
          ),
      )
    val remoteChapterless =
      detailedItem(
        files =
          listOf(
            BookFile(id = "new-ino-1", name = "Part 1", duration = 100.0, size = 1000L, mimeType = "audio/mpeg"),
          ),
        chapters =
          listOf(
            PlayingChapter(
              available = true,
              podcastEpisodeState = null,
              duration = 100.0,
              start = 0.0,
              end = 100.0,
              title = "Part 1",
              id = "new-ino-1",
              index = 0,
            ),
          ),
      )

    val reconciledChapterless =
      remoteChapterless.reconcilingLocalFiles(
        cached = cachedChapterless,
        isFileOnDisk = { it == "old-ino-1" },
      )
    assertEquals(listOf("old-ino-1"), reconciledChapterless.files.map { it.id })
    assertEquals(listOf("old-ino-1"), reconciledChapterless.chapters.map { it.id })

    val cachedWithRealChapters =
      cachedChapterless.copy(
        chapters = listOf(cachedChapterless.chapters.single().copy(id = "ch-0")),
      )
    val remoteWithRealChapters =
      remoteChapterless.copy(
        chapters = listOf(remoteChapterless.chapters.single().copy(id = "new-ino-1")),
      )

    val reconciledRealChapters =
      remoteWithRealChapters.reconcilingLocalFiles(
        cached = cachedWithRealChapters,
        isFileOnDisk = { it == "old-ino-1" },
      )
    assertEquals(listOf("old-ino-1"), reconciledRealChapters.files.map { it.id })
    assertEquals(listOf("new-ino-1"), reconciledRealChapters.chapters.map { it.id })
  }

  private fun detailedItem(
    files: List<BookFile>,
    chapters: List<PlayingChapter> = emptyList(),
  ) = DetailedItem(
    id = "book-1",
    title = "Book",
    subtitle = null,
    author = "Author",
    narrator = null,
    publisher = null,
    series = emptyList(),
    year = null,
    abstract = null,
    files = files,
    chapters = chapters,
    progress = null,
    libraryId = "lib-1",
    libraryType = LibraryType.LIBRARY,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )
}
