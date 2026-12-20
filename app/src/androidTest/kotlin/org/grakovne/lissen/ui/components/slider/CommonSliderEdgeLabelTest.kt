package org.grakovne.lissen.ui.components.slider

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

class CommonSliderEdgeLabelTest {
  @get:Rule
  val composeRule = createComposeRule()

  @Test
  fun edgeTickLabelsStayInsideTheSlider() {
    composeRule.setContent {
      MaterialTheme {
        Box(
          modifier =
            Modifier
              .width(360.dp)
              .testTag("sliderRoot"),
        ) {
          // With 12 visible segments the tick six steps left of the value sits exactly on the
          // slider's left edge; its centred label used to be half clipped by the screen.
          CommonSlider(
            internalValue = 7,
            range = 1..41,
            formatHeader = { "header" },
            formatIndex = { it.toString() },
            labeledIndexes = listOf(1),
            onUpdate = {},
          )
        }
      }
    }

    val root = composeRule.onNodeWithTag("sliderRoot").getUnclippedBoundsInRoot()
    val label = composeRule.onNodeWithText("1").getUnclippedBoundsInRoot()

    assertTrue(
      "leftmost label $label must stay inside the slider $root",
      label.left >= root.left,
    )
  }

  @Test
  fun storageSliderLabelsStayInsideAtFont130() {
    composeRule.setContent {
      MaterialTheme {
        Box(
          modifier =
            Modifier
              .width(360.dp)
              .testTag("sliderRoot"),
        ) {
          CompositionLocalProvider(
            LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f),
          ) {
            CommonSlider(
              internalValue = 10,
              range = 1..41,
              formatHeader = { "${it.roundToInt() * 25} MB" },
              formatIndex = { (it * 25).coerceAtLeast(100) },
              labeledIndexes = listOf(1, 4, 10, 20, 30, 41),
              onUpdate = {},
            )
          }
        }
      }
    }

    val root = composeRule.onNodeWithTag("sliderRoot").getUnclippedBoundsInRoot()
    // internalValue = 10 renders indexes 4..16 only: step 4 formats as 100 and step 10 as 250.
    listOf("100", "250").forEach { text ->
      val nodes = composeRule.onAllNodesWithText(text).fetchSemanticsNodes()
      assertTrue("label '$text' was not rendered", nodes.isNotEmpty())
      nodes.indices.forEach { i ->
        val bounds = composeRule.onAllNodesWithText(text)[i].getUnclippedBoundsInRoot()
        assertTrue(
          "label '$text' $bounds must stay inside the slider $root",
          bounds.left >= root.left && bounds.right <= root.right,
        )
      }
    }
  }
}
