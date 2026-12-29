package org.grakovne.lissen.minifiedtest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiAutomatorTestScope
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class LibraryFlowE2ETest {
  @Test
  fun library_showsBookGridAfterLogin() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    // the grid container renders before the first page of books arrives from the server
    waitForElement(anyBook, 60_000)
  }

  @Test
  fun library_searchFiltersBooksAndBackRestores() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    val query = firstBookTitle().take(6)
    clickElement(By.desc("Search"))
    setTextOf(By.res("librarySearchField"), query)
    waitForElement(anyBook)
    val results = device.findObjects(anyBook)
    assertTrue("search for '$query' should return results", results.isNotEmpty())
    clickElement(By.desc("Clear"))
    // the clear button empties the field but keeps the user in search mode, and a blank
    // query deliberately has no results, so the grid goes empty rather than showing everything
    waitUntilAbsent(anyBook, 15_000)
    clickElement(By.desc("Back"))
    // leaving search re-fetches the whole library; on a slow link this can exceed the
    // default timeout, so give the restore a wider budget
    waitForElement(anyBook, 90_000)
  }

  @Test
  fun library_groupingBySeries_appliedAndReverted() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    openQuickSettings(By.text("Grouping"))
    clickElement(By.text("Grouping"))
    clickElement(By.text("By Series"))
    pressBack()
    openQuickSettings(By.text("Grouping"))
    waitForElement(By.text("By Series"))
    pressBack()
    openQuickSettings(By.text("Grouping"))
    clickElement(By.text("Grouping"))
    clickElement(By.text("Disabled"))
    pressBack()
    waitForElement(By.res("libraryGrid"))
  }

  @Test
  fun library_quickSettingsToggles_downloadedOnlyFiltersAndRestores() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    openQuickSettings(By.text("Downloaded only"))
    waitForElement(By.text("Hide finished"))
    clickElement(By.text("Downloaded only"))
    pressBack()
    waitForElement(By.text("No saved books yet"))
    openQuickSettings(By.text("Downloaded only"))
    clickElement(By.text("Downloaded only"))
    pressBack()
    waitForElement(By.res("libraryGrid"))
    waitForElement(anyBook, 90_000)
  }

  @Test
  fun library_groupingByAuthor_sortsByPublishedYearAndFlipsDirectionLive() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    waitForElement(anyBook, 60_000)

    openQuickSettings(By.text("Grouping"))
    clickElement(By.text("Grouping"))
    clickElement(By.text("By Author"))
    waitForElement(By.text("Published year"))
    pressBack()
    waitUntilAbsent(By.text("Sort by"))

    scrollUntilVisible(By.res("authorItem_author-9"))
    clickUntil(By.res("authorItem_author-9"), By.res("bookItem_book-10"))
    scrollUntilVisible(By.res("bookItem_book-11"), maxScrolls = 3)
    waitForElement(By.text("1999 · Star Wars: The New Jedi Order #01"))
    waitForElement(By.text("2003 · Star Wars: The New Jedi Order #1-19"))

    val top1999Asc = onFreshElement(By.res("bookItem_book-10")) { it.visibleBounds.top }
    val top2003Asc = onFreshElement(By.res("bookItem_book-11")) { it.visibleBounds.top }
    assertTrue(
      "Expected Vector Prime (1999) above New Jedi Order Omnibus (2003) in Published year ASC ($top1999Asc vs $top2003Asc)",
      top1999Asc < top2003Asc,
    )

    openQuickSettings(By.text("Sort by"))
    clickUntil(By.text("Sort by"), By.desc("Ascending"))
    clickUntil(By.desc("Ascending"), By.desc("Descending"))
    pressBack()
    waitUntilAbsent(By.text("Sort by"))

    val top2003Desc = onFreshElement(By.res("bookItem_book-11")) { it.visibleBounds.top }
    val top1999Desc = onFreshElement(By.res("bookItem_book-10")) { it.visibleBounds.top }
    assertTrue(
      "Expected New Jedi Order Omnibus (2003) above Vector Prime (1999) in Published year DESC ($top2003Desc vs $top1999Desc)",
      top2003Desc < top1999Desc,
    )

    openQuickSettings(By.text("Grouping"))
    clickElement(By.text("Grouping"))
    clickElement(By.text("Disabled"))
    pressBack()
    waitForElement(anyBook, 90_000)
  }

  @Test
  fun library_openingBook_showsPlayer() = loggedInApp {
    waitForElement(By.res("libraryGrid"))
    clickUntil(anyBook, By.res("playerScreen"), 60_000)
  }

  // the quick settings sheet; [expected] is a row of it that proves the sheet is up
  private fun UiAutomatorTestScope.openQuickSettings(expected: BySelector) = clickUntil(By.desc("Menu"), expected)

  private fun UiAutomatorTestScope.firstBookTitle(): String {
    val item = waitForElement(anyBook, 60_000)
    val deadline = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < deadline) {
      val title = item.findObjects(By.text(Pattern.compile(".+"))).firstOrNull()?.text
      if (!title.isNullOrEmpty()) return title
      Thread.sleep(300)
    }
    throw AssertionError("the first book item has no title text")
  }
}
