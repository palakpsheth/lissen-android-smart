package org.grakovne.lissen.playback

import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.playback.PlaybackFixtures.chapter
import org.grakovne.lissen.playback.PlaybackFixtures.podcast
import org.grakovne.lissen.playback.autoskip.AutoSkipConfiguration
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PlaybackGeometryTest {
  private val book = podcast()

  private fun mark(
    start: Double,
    end: Double,
  ) = PlayingChapter(
    available = true,
    podcastEpisodeState = null,
    duration = end - start,
    start = start,
    end = end,
    title = "Chapter $start",
    id = "chapter-$start",
  )

  private fun bookOf(vararg chapters: PlayingChapter) =
    DetailedItem(
      id = "book",
      title = "Book",
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = chapters.toList(),
      progress = null,
      libraryId = "lib",
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  /** Marks [0,30], [40,80], [90,130]: the chapters leave gaps between them. */
  private val gapBook = bookOf(mark(0.0, 30.0), mark(40.0, 80.0), mark(90.0, 130.0))

  /** The audio runs past the last mark, so the last chapter's end is extended over the tail. */
  private val trailingGapBook = bookOf(mark(0.0, 30.0), mark(30.0, 90.0))

  /** A corrupt mark list: the chapter ends before it starts, so its duration is negative. */
  private val brokenBook = bookOf(mark(20.0, 10.0))

  private fun withUnavailable(vararg ids: String) =
    podcast(
      chapters =
        listOf(
          chapter(id = "c0", index = 0, duration = 30.0, publishedAt = 1L, available = "c0" !in ids),
          chapter(id = "c1", index = 1, duration = 40.0, publishedAt = 2L, available = "c1" !in ids),
          chapter(id = "c2", index = 2, duration = 50.0, publishedAt = 3L, available = "c2" !in ids),
        ),
    )

  @Nested
  inner class ResolveSeek {
    @Test
    fun `a seek inside an available chapter lands where it was asked`() {
      val target = PlaybackGeometry.resolveSeek(book, from = 0.0, to = 35.0)

      assertEquals(SeekTarget(totalPosition = 35.0, chapterIndex = 1, chapterPositionMs = 5_000L), target)
    }

    @Test
    fun `a seek is clamped to the item`() {
      assertEquals(0.0, PlaybackGeometry.resolveSeek(book, from = 10.0, to = -5.0)?.totalPosition)
      assertEquals(120.0, PlaybackGeometry.resolveSeek(book, from = 10.0, to = 500.0)?.totalPosition)
    }

    @Test
    fun `a forward seek into a missing chapter moves on to the next one on the device`() {
      val target = PlaybackGeometry.resolveSeek(withUnavailable("c1"), from = 10.0, to = 35.0)

      assertEquals(70.0, target?.totalPosition)
      assertEquals(2, target?.chapterIndex)
      assertEquals(0L, target?.chapterPositionMs)
    }

    @Test
    fun `a backward seek into a missing chapter falls back to the one before it`() {
      val target = PlaybackGeometry.resolveSeek(withUnavailable("c1"), from = 80.0, to = 35.0)

      assertEquals(0.0, target?.totalPosition)
      assertEquals(0, target?.chapterIndex)
    }

    @Test
    fun `a backward seek into a missing chapter prefers the nearest chapter over the first one`() {
      val five =
        podcast(
          chapters =
            (0 until 5).map { i ->
              chapter(id = "c$i", index = i, duration = 10.0, publishedAt = i.toLong(), available = i == 0 || i == 4)
            },
        )

      // position 35 is inside c3 (unavailable): c4 is one away, c0 is three away
      val target = PlaybackGeometry.resolveSeek(five, from = 45.0, to = 35.0)

      assertEquals(4, target?.chapterIndex)
      assertEquals(3, target?.redirectedFrom)
    }

    @Test
    fun `a seek with nothing available anywhere is refused instead of jumping to the start`() {
      val none =
        podcast(
          chapters = (0 until 3).map { i -> chapter(id = "c$i", index = i, duration = 10.0, publishedAt = i.toLong(), available = false) },
        )

      assertNull(PlaybackGeometry.resolveSeek(none, from = 5.0, to = 5.0))
    }

    @Test
    fun `a bookmark target ignores chapter availability`() {
      val target = PlaybackGeometry.resolveSeek(withUnavailable("c1"), from = 10.0, to = 35.0, respectAvailability = false)

      assertEquals(35.0, target?.totalPosition)
      assertEquals(1, target?.chapterIndex)
    }

    @Test
    fun `a forward seek with nothing ahead turns back`() {
      val target = PlaybackGeometry.resolveSeek(withUnavailable("c2"), from = 10.0, to = 80.0)

      assertEquals(30.0, target?.totalPosition)
      assertEquals(1, target?.chapterIndex)
    }

    @Test
    fun `an item without chapters has nothing to seek in`() {
      assertNull(PlaybackGeometry.resolveSeek(podcast(chapters = emptyList()), from = 0.0, to = 10.0))
    }
  }

  @Nested
  inner class Positions {
    @Test
    fun `chapter progress names the chapter and the offset inside it`() {
      assertEquals(ChapterProgress(index = 1, position = 5.0, duration = 40.0), PlaybackGeometry.chapterProgress(book, 35.0))
    }

    @Test
    fun `the total position adds the files before the playing one`() {
      assertEquals(75.0, PlaybackGeometry.totalPosition(book, mediaItemIndex = 2, filePosition = 5.0))
      assertEquals(5.0, PlaybackGeometry.totalPosition(book, mediaItemIndex = -1, filePosition = 5.0))
      assertEquals(75.0, PlaybackGeometry.totalPosition(book, mediaItemIndex = 10, filePosition = 5.0))
    }

    @Test
    fun `the playing media item's chapter start wins over the book sum`() {
      // chapters[1] starts at 30, but the queue item was built from a chapter starting at 40:
      // the extra describes what is actually playing, so the drift cannot corrupt the position
      assertEquals(
        45.0,
        PlaybackGeometry.totalPosition(book, mediaItemIndex = 1, filePosition = 5.0, chapterStart = 40.0),
      )
    }

    @Test
    fun `an absolute position is the current chapter start plus the offset`() {
      assertEquals(40.0, PlaybackGeometry.absolutePosition(book, totalPosition = 35.0, chapterPosition = 10.0))
      assertNull(PlaybackGeometry.absolutePosition(podcast(chapters = emptyList()), totalPosition = 0.0, chapterPosition = 10.0))
    }
  }

  @Nested
  inner class ChapterTimeline {
    @Test
    fun `the total position is the chapter start plus the offset`() {
      assertEquals(45.0, PlaybackGeometry.totalPosition(gapBook, mediaItemIndex = 1, filePosition = 5.0))
    }

    @Test
    fun `a position past the last chapter clamps to the last chapter`() {
      assertEquals(95.0, PlaybackGeometry.totalPosition(gapBook, mediaItemIndex = 10, filePosition = 5.0))
    }

    @Test
    fun `chapter progress round-trips through the total position for every chapter`() {
      gapBook.chapters.forEachIndexed { index, chapter ->
        listOf(0.0, chapter.duration / 2, chapter.duration - 0.5).forEach { offset ->
          val progress = PlaybackGeometry.chapterProgress(gapBook, PlaybackGeometry.totalPosition(gapBook, index, offset))
          assertEquals(index, progress.index)
          assertEquals(offset, progress.position, 0.001)
        }
      }
    }

    @Test
    fun `a position in the gap after a chapter reports the next chapter at zero`() {
      assertEquals(ChapterProgress(index = 1, position = 0.0, duration = 40.0), PlaybackGeometry.chapterProgress(gapBook, 35.0))
    }

    @Test
    fun `total duration is the last chapter end`() {
      assertEquals(130.0, PlaybackGeometry.totalDuration(gapBook))
    }

    @Test
    fun `total duration ignores a zero-length mark past the playable audio`() {
      assertEquals(100.0, PlaybackGeometry.totalDuration(bookOf(mark(0.0, 100.0), mark(200.0, 200.0))))
      assertEquals(0.0, PlaybackGeometry.totalDuration(bookOf()))
    }

    @Test
    fun `chapter progress without chapters is empty instead of failing`() {
      assertEquals(ChapterProgress(index = -1, position = 0.0, duration = 0.0), PlaybackGeometry.chapterProgress(bookOf(), 5.0))
    }

    @Test
    fun `progress past the second-to-last mark stays in the last chapter`() {
      // trailingGapBook: marks [0,30], [30,90] - progress 75 is inside the last chapter.
      assertEquals(45.0, PlaybackGeometry.chapterProgress(trailingGapBook, 75.0).position)
    }

    @Test
    fun `a chapter with end before start does not crash`() {
      assertDoesNotThrow { PlaybackGeometry.chapterProgress(brokenBook, 5.0) }
    }

    @Test
    fun `a NaN position is ignored`() {
      // NaN becomes a zero offset, so the position is the chapter start.
      assertEquals(40.0, PlaybackGeometry.totalPosition(gapBook, mediaItemIndex = 1, filePosition = Double.NaN))
    }

    @Test
    fun `an empty chapter list returns the raw file position`() {
      assertEquals(12.5, PlaybackGeometry.totalPosition(bookOf(), mediaItemIndex = 0, filePosition = 12.5))
    }
  }

  @Nested
  inner class Resume {
    @Test
    fun `a progress value in a gap resumes at the next chapter start`() {
      assertEquals(
        ResumePosition(
          chapterIndex = 1,
          chapterOffset = 0.0,
        ),
        PlaybackGeometry.resumePosition(gapBook, progress = 35.0, restartWindow = {
          false
        }),
      )
    }

    @Test
    fun `a null progress resumes at the beginning`() {
      assertEquals(ResumePosition(0, 0.0), PlaybackGeometry.resumePosition(gapBook, progress = null, restartWindow = { false }))
    }

    @Test
    fun `a progress inside the restart window resumes at the beginning`() {
      assertEquals(ResumePosition(0, 0.0), PlaybackGeometry.resumePosition(gapBook, progress = 129.0, restartWindow = { it > 128.0 }))
    }

    @Test
    fun `a NaN progress resumes at the beginning`() {
      assertEquals(ResumePosition(0, 0.0), PlaybackGeometry.resumePosition(gapBook, progress = Double.NaN, restartWindow = { false }))
    }

    @Test
    fun `progress past the last mark stays in the extended last chapter`() {
      // trailingGapBook: marks [0,30], [30,90] - the last mark already covers the audio tail.
      assertEquals(
        ResumePosition(
          chapterIndex = 1,
          chapterOffset = 45.0,
        ),
        PlaybackGeometry.resumePosition(trailingGapBook, progress = 75.0, restartWindow = {
          false
        }),
      )
    }
  }

  @Nested
  inner class ChapterNavigation {
    @Test
    fun `next is the chapter after the current one`() {
      assertEquals(2, PlaybackGeometry.nextChapter(book, 35.0))
    }

    @Test
    fun `previous replays the current chapter when a few seconds into it`() {
      assertEquals(1, PlaybackGeometry.previousChapter(book, totalPosition = 40.0, rewindRequired = true))
    }

    @Test
    fun `previous goes back a chapter right after its start`() {
      assertEquals(0, PlaybackGeometry.previousChapter(book, totalPosition = 32.0, rewindRequired = true))
    }

    @Test
    fun `previous without a rewind never replays`() {
      assertEquals(0, PlaybackGeometry.previousChapter(book, totalPosition = 40.0, rewindRequired = false))
      assertNull(PlaybackGeometry.previousChapter(book, totalPosition = 10.0, rewindRequired = false))
    }

    @Test
    fun `previous replays the first chapter from anywhere inside it`() {
      assertEquals(0, PlaybackGeometry.previousChapter(book, totalPosition = 2.0, rewindRequired = true))
    }
  }

  @Nested
  inner class Timer {
    @Test
    fun `the rest of the chapter shrinks with the playback speed`() {
      assertEquals(35.0, PlaybackGeometry.remainingInChapter(book, totalPosition = 35.0, speed = 1f))
      assertEquals(17.5, PlaybackGeometry.remainingInChapter(book, totalPosition = 35.0, speed = 2f))
    }

    @Test
    fun `an auto-skipped outro ends the chapter early`() {
      // 5 s into c1 (40 s)
      assertEquals(
        25.0,
        PlaybackGeometry.remainingInChapter(
          book,
          totalPosition = 35.0,
          speed = 1f,
          autoSkip = AutoSkipConfiguration(introSeconds = 0, outroSeconds = 10),
        ),
      )
    }

    @Test
    fun `a position inside the intro counts from where it is`() {
      // the start of c1 and 3 s into it
      assertEquals(
        30.0,
        PlaybackGeometry.remainingInChapter(
          book,
          totalPosition = 30.0,
          speed = 1f,
          autoSkip = AutoSkipConfiguration(introSeconds = 8, outroSeconds = 10),
        ),
      )
      assertEquals(
        27.0,
        PlaybackGeometry.remainingInChapter(
          book,
          totalPosition = 33.0,
          speed = 1f,
          autoSkip = AutoSkipConfiguration(introSeconds = 8, outroSeconds = 10),
        ),
      )
    }

    @Test
    fun `inside the outro the chapter runs to its real end`() {
      // 35 s and 39 s into c1 (40 s)
      val skip = AutoSkipConfiguration(introSeconds = 0, outroSeconds = 10)
      assertEquals(5.0, PlaybackGeometry.remainingInChapter(book, totalPosition = 65.0, speed = 1f, autoSkip = skip))
      assertEquals(1.0, PlaybackGeometry.remainingInChapter(book, totalPosition = 69.0, speed = 1f, autoSkip = skip))
    }

    @Test
    fun `a configuration the chapter cannot hold is ignored`() {
      assertEquals(
        35.0,
        PlaybackGeometry.remainingInChapter(
          book,
          totalPosition = 35.0,
          speed = 1f,
          autoSkip = AutoSkipConfiguration(introSeconds = 30, outroSeconds = 10),
        ),
      )
    }

    @Test
    fun `no chapter means no timer`() {
      assertNull(PlaybackGeometry.remainingInChapter(podcast(chapters = emptyList()), totalPosition = 0.0, speed = 1f))
    }

    @Test
    fun `the playback speed is kept between half and triple`() {
      assertEquals(0.5f, PlaybackGeometry.clampPlaybackSpeed(0.1f))
      assertEquals(3f, PlaybackGeometry.clampPlaybackSpeed(9f))
      assertEquals(1.25f, PlaybackGeometry.clampPlaybackSpeed(1.25f))
    }
  }
}
