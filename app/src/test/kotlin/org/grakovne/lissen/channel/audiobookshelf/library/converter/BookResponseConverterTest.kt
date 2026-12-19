package org.grakovne.lissen.channel.audiobookshelf.library.converter

import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.AudioFileMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.AudioFileTag
import org.grakovne.lissen.channel.audiobookshelf.library.model.BookAudioFileResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.BookMedia
import org.grakovne.lissen.channel.audiobookshelf.library.model.BookResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryAuthorResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryChapterResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadataResponse
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySeriesResponse
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class BookResponseConverterTest {
  private val converter = BookResponseConverter()

  private fun bookResponse(
    id: String = "book-1",
    title: String = "My Book",
    authors: List<LibraryAuthorResponse>? = null,
    narrators: List<String>? = null,
    genres: List<String>? = null,
    series: List<LibrarySeriesResponse>? = null,
    chapters: List<LibraryChapterResponse>? = null,
    audioFiles: List<BookAudioFileResponse>? = null,
  ) = BookResponse(
    id = id,
    ino = "ino-1",
    libraryId = "lib-1",
    addedAt = 1000L,
    ctimeMs = 2000L,
    media =
      BookMedia(
        metadata =
          LibraryMetadataResponse(
            title = title,
            subtitle = null,
            authors = authors,
            narrators = narrators,
            genres = genres,
            series = series,
            description = null,
            publisher = null,
            publishedYear = null,
          ),
        audioFiles = audioFiles,
        chapters = chapters,
      ),
  )

  private fun chapter(
    id: String,
    start: Double,
    end: Double,
    title: String = id,
  ) = LibraryChapterResponse(start = start, end = end, title = title, id = id)

  private fun audioFile(
    index: Int,
    duration: Double,
    filename: String = "file-$index.mp3",
    tagTitle: String? = null,
  ) = BookAudioFileResponse(
    index = index,
    ino = "ino-$index",
    duration = duration,
    metadata = AudioFileMetadata(filename = filename, ext = ".mp3", size = 0L),
    metaTags = tagTitle?.let { AudioFileTag(tagTitle = it) },
    mimeType = "audio/mpeg",
  )

  @Test
  fun `basic fields are mapped`() {
    val item = converter.apply(bookResponse())
    assertEquals("book-1", item.id)
    assertEquals("My Book", item.title)
    assertEquals("lib-1", item.libraryId)
    assertEquals(LibraryType.LIBRARY, item.libraryType)
    assertEquals(1000L, item.createdAt)
    assertEquals(2000L, item.updatedAt)
  }

  @Nested
  inner class ChapterResolution {
    @Test
    fun `explicit chapters take priority over audio files`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 100.0, "Chapter 1")),
            audioFiles = listOf(audioFile(0, 50.0), audioFile(1, 50.0)),
          ),
        )
      assertEquals(1, item.chapters.size)
      assertEquals("c1", item.chapters[0].id)
    }

    @Test
    fun `null chapters falls back to audio files`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = null,
            audioFiles = listOf(audioFile(0, 30.0), audioFile(1, 40.0)),
          ),
        )
      assertEquals(2, item.chapters.size)
    }

    @Test
    fun `empty chapters list falls back to audio files`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = emptyList(),
            audioFiles = listOf(audioFile(0, 10.0)),
          ),
        )
      assertEquals(1, item.chapters.size)
    }

    @Test
    fun `audio files chapters have cumulative start and end`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = null,
            audioFiles = listOf(audioFile(0, 30.0), audioFile(1, 20.0)),
          ),
        )
      val chapters = item.chapters
      assertEquals(0.0, chapters[0].start, 0.001)
      assertEquals(30.0, chapters[0].end, 0.001)
      assertEquals(30.0, chapters[1].start, 0.001)
      assertEquals(50.0, chapters[1].end, 0.001)
    }

    @Test
    fun `audio files sorted by index`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = null,
            audioFiles = listOf(audioFile(2, 10.0, "c.mp3"), audioFile(0, 10.0, "a.mp3"), audioFile(1, 10.0, "b.mp3")),
          ),
        )
      assertEquals("a", item.chapters[0].title)
      assertEquals("b", item.chapters[1].title)
      assertEquals("c", item.chapters[2].title)
    }

    @Test
    fun `chapter title from metaTag when present`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = null,
            audioFiles = listOf(audioFile(0, 10.0, "file-0.mp3", tagTitle = "Intro")),
          ),
        )
      assertEquals("Intro", item.chapters[0].title)
    }

    @Test
    fun `chapter title falls back to filename without extension`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = null,
            audioFiles = listOf(audioFile(0, 10.0, "chapter-01.mp3", tagTitle = null)),
          ),
        )
      assertEquals("chapter-01", item.chapters[0].title)
    }

    @Test
    fun `unsorted server chapters are sorted by start`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c2", 100.0, 200.0, "Two"), chapter("c1", 0.0, 100.0, "One")),
            audioFiles = listOf(audioFile(0, 200.0)),
          ),
        )
      assertEquals(listOf("c1", "c2"), item.chapters.map { it.id })
    }

    @Test
    fun `overlapping server chapters are clamped and their duration recomputed`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 100.0, "One"), chapter("c2", 50.0, 150.0, "Two")),
            audioFiles = listOf(audioFile(0, 150.0)),
          ),
        )
      assertEquals(100.0, item.chapters[1].start, 0.001)
      assertEquals(50.0, item.chapters[1].duration, 0.001)
    }

    @Test
    fun `chapters survive a missing audio file list`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 100.0, "One")),
            audioFiles = null,
          ),
        )
      assertEquals(1, item.chapters.size)
    }

    @Test
    fun `duplicate chapter ids keep every chapter`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("dup", 0.0, 50.0, "One"), chapter("dup", 50.0, 100.0, "Two")),
            audioFiles = listOf(audioFile(0, 100.0)),
          ),
        )
      assertEquals(2, item.chapters.size)
    }

    @Test
    fun `last chapter extends to the audio end when the files outlast the chapters`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 40.0), chapter("c2", 40.0, 90.0)),
            audioFiles = listOf(audioFile(0, 100.0)),
          ),
        )
      assertEquals(2, item.chapters.size)
      assertEquals(40.0, item.chapters[0].end, 0.001)
      assertEquals(40.0, item.chapters[0].duration, 0.001)
      assertEquals(40.0, item.chapters[1].start, 0.001)
      assertEquals(100.0, item.chapters[1].end, 0.001)
      assertEquals(60.0, item.chapters[1].duration, 0.001)
    }

    @Test
    fun `extension covers the sum of multiple files`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 90.0)),
            audioFiles = listOf(audioFile(0, 50.0), audioFile(1, 50.0)),
          ),
        )
      assertEquals(100.0, item.chapters[0].end, 0.001)
      assertEquals(100.0, item.chapters[0].duration, 0.001)
    }

    @Test
    fun `chapters reaching the audio end are left alone`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 100.0)),
            audioFiles = listOf(audioFile(0, 100.0)),
          ),
        )
      assertEquals(100.0, item.chapters[0].end, 0.001)
      assertEquals(100.0, item.chapters[0].duration, 0.001)
    }

    @Test
    fun `chapters outlasting the audio are not shrunk`() {
      val item =
        converter.apply(
          bookResponse(
            chapters = listOf(chapter("c1", 0.0, 120.0)),
            audioFiles = listOf(audioFile(0, 100.0)),
          ),
        )
      assertEquals(120.0, item.chapters[0].end, 0.001)
      assertEquals(120.0, item.chapters[0].duration, 0.001)
    }

    /**
     * Real-data provenance: Audiobookshelf absdatabase.sqlite on 2026-12-17,
     * books.id=7a4b8c93-6631-405c-a6fc-e67bf4c04017 ("Dominion of Blades"), one 45204.37551s audio
     * file (a single m4b on the server; the fixture helper models a generic audio file) and 29
     * embedded chapter marks whose titles are numbered 1..45 with gaps. The marks cover
     * only the first 24822.289s, so the unmarked tail (20382.09s, 5h39m42s) belongs to the last
     * mark after extension - the 05:40:12 row and the 27-of-29 header in the bug report.
     */
    @Test
    fun `the reported Dominion of Blades book is extended to its real audio end`() {
      val item =
        converter.apply(
          bookResponse(
            chapters =
              listOf(
                chapter("0", 0.0, 14.583, "Chapter 1"),
                chapter("1", 14.583, 148.377, "Chapter 2"),
                chapter("2", 148.377, 1398.121, "Chapter 3"),
                chapter("3", 1398.121, 2027.197, "Chapter 4"),
                chapter("4", 2027.197, 3149.698, "Chapter 5"),
                chapter("5", 3149.698, 4853.625, "Chapter 6"),
                chapter("6", 4853.625, 5911.527, "Chapter 7"),
                chapter("7", 5911.527, 7326.366, "Chapter 10"),
                chapter("8", 7326.366, 8487.039, "Chapter 11"),
                chapter("9", 8487.039, 9958.117, "Chapter 15"),
                chapter("10", 9958.117, 10439.142, "Chapter 16"),
                chapter("11", 10439.142, 10927.412, "Chapter 17"),
                chapter("12", 10927.412, 11880.452, "Chapter 18"),
                chapter("13", 11880.452, 12416.323, "Chapter 19"),
                chapter("14", 12416.323, 12770.103, "Chapter 20"),
                chapter("15", 12770.103, 14396.476, "Chapter 25"),
                chapter("16", 14396.476, 15404.826, "Chapter 26"),
                chapter("17", 15404.826, 16192.262, "Chapter 28"),
                chapter("18", 16192.262, 16968.552, "Chapter 30"),
                chapter("19", 16968.552, 18162.43, "Chapter 32"),
                chapter("20", 18162.43, 19082.034, "Chapter 33"),
                chapter("21", 19082.034, 20750.76, "Chapter 34"),
                chapter("22", 20750.76, 21502.019, "Chapter 35"),
                chapter("23", 21502.019, 22391.901, "Chapter 36"),
                chapter("24", 22391.901, 23071.317, "Chapter 37"),
                chapter("25", 23071.317, 23952.561, "Chapter 40"),
                chapter("26", 23952.561, 24244.343, "Chapter 43"),
                chapter("27", 24244.343, 24791.545, "Chapter 44"),
                chapter("28", 24791.545, 24822.289, "Chapter 45"),
              ),
            audioFiles = listOf(audioFile(0, 45_204.37551)),
          ),
        )

      assertEquals(29, item.chapters.size)
      assertEquals(24_791.54, item.chapters.last().start, 0.01)
      assertEquals(45_204.37551, item.chapters.last().end, 0.01)
      assertEquals(item.chapters.last().end, item.chapters.sumOf { it.duration }, 0.01)
      assertEquals("Chapter 45", item.chapters.last().title)
      assertEquals(item.chapters.map { it.end - it.start }, item.chapters.map { it.duration })
    }
  }

  @Nested
  inner class AuthorAndNarrator {
    @Test
    fun `multiple authors joined with comma`() {
      val item =
        converter.apply(
          bookResponse(
            authors =
              listOf(
                LibraryAuthorResponse(id = "a1", name = "Author A"),
                LibraryAuthorResponse(id = "a2", name = "Author B"),
              ),
          ),
        )
      assertEquals("Author A, Author B", item.author)
    }

    @Test
    fun `null authors produces null author field`() {
      val item = converter.apply(bookResponse(authors = null))
      assertNull(item.author)
    }

    @Test
    fun `multiple narrators joined with comma`() {
      val item = converter.apply(bookResponse(narrators = listOf("Narrator 1", "Narrator 2")))
      assertEquals("Narrator 1, Narrator 2", item.narrator)
    }

    @Test
    fun `genres are kept as a list and default to empty`() {
      assertEquals(listOf("Fantasy", "History"), converter.apply(bookResponse(genres = listOf("Fantasy", "History"))).genres)
      assertEquals(emptyList<String>(), converter.apply(bookResponse(genres = null)).genres)
    }

    @Test
    fun `null narrators produces null narrator field`() {
      val item = converter.apply(bookResponse(narrators = null))
      assertNull(item.narrator)
    }
  }

  @Nested
  inner class Series {
    @Test
    fun `series are mapped with name and sequence`() {
      val item =
        converter.apply(
          bookResponse(
            series = listOf(LibrarySeriesResponse(id = "s1", name = "The Series", sequence = "1")),
          ),
        )
      assertEquals(1, item.series.size)
      assertEquals("The Series", item.series[0].name)
      assertEquals("1", item.series[0].serialNumber)
    }

    @Test
    fun `null series produces empty list`() {
      val item = converter.apply(bookResponse(series = null))
      assertTrue(item.series.isEmpty())
    }
  }

  @Nested
  inner class Progress {
    @Test
    fun `no progress response produces null progress`() {
      val item = converter.apply(bookResponse())
      assertNull(item.progress)
    }

    @Test
    fun `progress response is mapped correctly`() {
      val progressResponse =
        MediaProgressResponse(
          libraryItemId = "book-1",
          episodeId = null,
          currentTime = 123.0,
          isFinished = false,
          lastUpdate = 9999L,
          progress = 0.5,
        )
      val item = converter.apply(bookResponse(), progressResponse)
      assertNotNull(item.progress)
      assertEquals(123.0, item.progress!!.currentTime)
      assertEquals(false, item.progress.isFinished)
      assertEquals(9999L, item.progress.lastUpdate)
    }
  }
}
