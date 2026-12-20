package org.grakovne.lissen.ui.components.slider

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

@Composable
fun SpeedSliderSegment(
  index: Int,
  currentValue: Float,
  segmentWidth: Dp,
  segmentPixelWidth: Float,
  centerPixel: Float,
  barColor: Color,
  labeledIndexes: List<Int> = emptyList(),
) {
  val offset = (index - currentValue) * segmentPixelWidth
  val alphaValue = calculateAlpha(offset, centerPixel)

  Column(
    modifier =
      Modifier
        .width(segmentWidth)
        .graphicsLayer(alpha = alphaValue, translationX = offset),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Box(
      modifier =
        Modifier
          .width(barThickness)
          .height(barLength)
          .padding(bottom = 2.dp)
          .background(barColor),
    )

    if (labelRequired(index, labeledIndexes)) {
      // Reserve the label row so the ruler keeps its height; the label itself is drawn by
      // SpeedSliderLabels in an overlay, outside this translated and clipped column.
      Spacer(Modifier.height(with(LocalDensity.current) { typography.bodyMedium.fontSize.toDp() }))
    }
  }
}

/**
 * Draws the tick labels across the whole slider instead of inside the per-tick columns, so a
 * label near the edge can be clamped inside the slider instead of being clipped by its column.
 */
@Composable
fun SpeedSliderLabels(
  indexes: IntRange,
  currentValue: Float,
  segmentPixelWidth: Float,
  centerPixel: Float,
  formatIndex: (Int) -> Any,
  labeledIndexes: List<Int> = emptyList(),
) {
  val fontSize = typography.bodyMedium.fontSize
  val density = LocalDensity.current
  val labelHeightPx = with(density) { fontSize.toDp().roundToPx() }
  val topPadding = with(density) { (barLength + 2.dp).toPx() }

  indexes.forEach { index ->
    if (!labelRequired(index, labeledIndexes)) return@forEach

    val offset = (index - currentValue) * segmentPixelWidth
    val label = formatIndex(index)

    Box(
      modifier =
        Modifier
          .layout { measurable, constraints ->
            val placeable =
              measurable.measure(
                Constraints(
                  maxWidth = Constraints.Infinity,
                  minHeight = labelHeightPx,
                  maxHeight = labelHeightPx,
                ),
              )
            val center = centerPixel + offset
            val half = placeable.width / 2f
            val x =
              if (placeable.width >= constraints.maxWidth) {
                0f
              } else {
                (center.coerceIn(half, constraints.maxWidth - half) - half)
              }
            layout(placeable.width, placeable.height) {
              placeable.place(x.roundToInt(), topPadding.roundToInt())
            }
          }.graphicsLayer(alpha = calculateAlpha(offset, centerPixel)),
    ) {
      when (label) {
        is String, is Int -> {
          Text(
            text = label.toString(),
            fontSize = fontSize,
            lineHeight = fontSize,
            maxLines = 1,
            softWrap = false,
          )
        }

        is ImageVector -> {
          Icon(
            imageVector = label,
            contentDescription = null,
            modifier = Modifier.fillMaxHeight(),
          )
        }
      }
    }
  }
}

private fun labelRequired(
  index: Int,
  labeledIndexes: List<Int>,
): Boolean =
  when (labeledIndexes.isNotEmpty()) {
    true -> labeledIndexes.contains(index)
    false -> index == 0 || index % 5 == 0
  }

private fun calculateAlpha(
  offset: Float,
  centerPixel: Float,
): Float {
  val factor = (offset / centerPixel).absoluteValue
  return 1f - (1f - minAlpha) * factor
}

private val barThickness = 2.dp
private val barLength = 28.dp
private const val minAlpha = 0.25f
