package org.grakovne.lissen.ui.components

import android.content.Context
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BookCoverCarouselTest {
  @get:Rule
  val composeRule = createComposeRule()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()
  private val books =
    listOf(
      CarouselBook(id = "b1", coverModel = BookCoverKey("b1"), title = "One"),
      CarouselBook(id = "b2", coverModel = BookCoverKey("b2"), title = "Two"),
    )

  @Test
  fun longPressInvokesCallbackForThePressedItem() {
    var pressed: String? = null

    composeRule.setContent {
      BookCoverCarousel(
        books = books,
        imageLoader = imageLoader,
        onClick = {},
        onLongClick = { pressed = it.id },
        itemTestTagProvider = { "carousel_${it.id}" },
      )
    }

    composeRule.onNodeWithTag("carousel_b2").performTouchInput { longClick() }

    assertEquals("b2", pressed)
  }

  @Test
  fun clickStillInvokesOnClick() {
    var clicked: String? = null

    composeRule.setContent {
      BookCoverCarousel(
        books = books,
        imageLoader = imageLoader,
        onClick = { clicked = it.id },
        itemTestTagProvider = { "carousel_${it.id}" },
      )
    }

    composeRule.onNodeWithTag("carousel_b1").performClick()

    assertEquals("b1", clicked)
  }

  @Test
  fun reservesConsistentProgressRowHeightAcrossMixedCards() {
    val mixed =
      listOf(
        CarouselBook(id = "b1", coverModel = BookCoverKey("b1"), title = "In Progress", progress = 0.42f),
        CarouselBook(id = "b2", coverModel = BookCoverKey("b2"), title = "Next Up", progress = null),
      )

    composeRule.setContent {
      BookCoverCarousel(
        books = mixed,
        imageLoader = imageLoader,
        onClick = {},
        itemTestTagProvider = { "carousel_${it.id}" },
      )
    }

    val firstBounds = composeRule.onNodeWithText("In Progress", useUnmergedTree = true).getBoundsInRoot()
    val secondBounds = composeRule.onNodeWithText("Next Up", useUnmergedTree = true).getBoundsInRoot()

    assertEquals(firstBounds.top.value, secondBounds.top.value, 1.0f)
  }
}
