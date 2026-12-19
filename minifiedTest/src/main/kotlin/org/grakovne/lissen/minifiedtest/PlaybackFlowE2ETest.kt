package org.grakovne.lissen.minifiedtest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiAutomatorTestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class PlaybackFlowE2ETest {
  @Test
  fun playback_playStartsAndPauseStops() = loggedInApp {
    openFirstBookAndReady()
    clickElement(By.desc("Play"))
    waitForElement(By.desc("Pause"))
    assertEquals("media session should report PLAYING", "PLAYING(3)", mediaSessionState())
    clickElement(By.desc("Pause"))
    waitForElement(By.desc("Play"))
  }

  @Test
  fun playback_seekFastForwardAndRewindMovePosition() = loggedInApp {
    openFirstBookAndReady()
    clickElement(By.desc("Play"))
    waitForElement(By.desc("Pause"))
    val before = mediaSessionPositionMs()
    clickElement(By.desc("Fast forward 30 seconds"))
    Thread.sleep(1_500)
    val afterForward = mediaSessionPositionMs()
    assertTrue(
      "fast forward should advance ~30s, got ${afterForward - before}ms",
      afterForward - before in 25_000..35_000,
    )
    clickElement(By.desc("Rewind 10 seconds"))
    Thread.sleep(1_500)
    val afterRewind = mediaSessionPositionMs()
    assertTrue(
      "rewind should go back ~10s, got ${afterForward - afterRewind}ms",
      afterForward - afterRewind in 5_000..15_000,
    )
  }

  @Test
  fun playback_nextAndPreviousTrackChangeChapter() = loggedInApp {
    openFirstBookAndReady()
    clickElement(By.desc("Play"))
    waitForElement(By.desc("Pause"))
    // Freeze the clock before stepping chapters. If playback kept running, the position
    // inside the chapter would cross the replay threshold again while we wait, and a
    // second "Previous track" press would restart the chapter once more instead of
    // stepping back. While paused the position stays exactly where the press left it.
    clickElement(By.desc("Pause"))
    waitForElement(By.desc("Play"))
    val current = currentChapter()
    if (current.number < current.total) {
      clickElement(By.desc("Next track"))
      assertEquals(current.number + 1, awaitChapterNumber(current.number + 1))
      assertEquals(current.number, gotoPreviousChapter(current.number + 1))
    } else {
      assertEquals(current.number - 1, gotoPreviousChapter(current.number))
      clickElement(By.desc("Next track"))
      assertEquals(current.number, awaitChapterNumber(current.number))
    }
  }

  @Test
  fun playback_gapBook_showsTheChapterThatIsPlayingWhenPaused() = loggedInApp {
    openBook(By.res("bookItem_book-4"))
    waitForElement(By.res("chapterList"), PLAYBACK_TIMEOUT_MS)
    // Pause first: the assertion then reads a frozen label instead of racing the progress poller.
    if (elementExists(By.desc("Pause"), SHORT_MS)) {
      clickElement(By.desc("Pause"))
      waitForElement(By.desc("Play"))
    }
    clickElement(By.text(CHAPTER_ROW_3))
    assertEquals("tapping the third chapter should make it current", 3, awaitChapterNumber(3))
    assertEquals("Chapter 3 of 3", textOf(By.res("playerChapterNumber"), 10_000))
    val title = awaitMediaTitlePrefix("3 - ")
    assertTrue("the player should name the chapter it is actually in, got '$title'", title.startsWith("3 - "))
  }

  /** The notification title follows a chapter change asynchronously; wait for it before asserting. */
  private fun UiAutomatorTestScope.awaitMediaTitlePrefix(prefix: String, timeoutMs: Long = 15_000): String {
    val deadline = System.currentTimeMillis() + timeoutMs
    var title = playingMediaTitle()
    while (System.currentTimeMillis() < deadline && !title.startsWith(prefix)) {
      Thread.sleep(300)
      title = playingMediaTitle()
    }
    return title
  }

  private fun UiAutomatorTestScope.openFirstBookAndReady() {
    openFirstBook()
    waitForElement(By.res("chapterList"), PLAYBACK_TIMEOUT_MS)
  }

  private fun UiAutomatorTestScope.currentChapter(): ChapterNumber {
    val text = textOf(By.res("playerChapterNumber"), 10_000)
    val match = Regex("Chapter (\\d+) of (\\d+)").find(text)
    return ChapterNumber(
      match?.groupValues?.get(1)?.toInt() ?: -1,
      match?.groupValues?.get(2)?.toInt() ?: -1,
    )
  }

  // Playback resumes wherever the server left the account. While the position inside the
  // chapter is past the replay threshold (MediaRepository.CURRENT_TRACK_REPLAY_THRESHOLD),
  // "Previous track" restarts the current chapter instead of stepping back, so the first
  // press may leave the chapter number untouched. Press again when that happens: the
  // restart left the position at the chapter start, so the second press steps back.
  private fun UiAutomatorTestScope.gotoPreviousChapter(from: Int): Int {
    clickElement(By.desc("Previous track"))
    val pressed = awaitChapterChange(from)
    if (pressed != from) return pressed
    clickElement(By.desc("Previous track"))
    return awaitChapterChange(from)
  }

  /** Waits until the header leaves [from] - the press either restarted the chapter or stepped back. */
  private fun UiAutomatorTestScope.awaitChapterChange(from: Int): Int {
    val deadline = System.currentTimeMillis() + 15_000
    var observed = currentChapter().number
    while (observed == from && System.currentTimeMillis() < deadline) {
      Thread.sleep(300)
      observed = currentChapter().number
    }
    return observed
  }

  private data class ChapterNumber(val number: Int, val total: Int)

  companion object {
    const val PLAYBACK_TIMEOUT_MS = 120_000L
    val CHAPTER_ROW_3: Pattern = Pattern.compile("^3\\s-\\s.*")
  }
}
