package com.enzo.entregacont

import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

data class Box(
  val x0: Int,
  val y0: Int,
  val x1: Int,
  val y1: Int,
)

data class DetectionResult(
  val pill: Box?,
  val labels: List<Box>,
)

data class FrameObservation(
  val pillVisible: Boolean,
  val pillTexts: List<String>,
  val labelTexts: List<String>,
  val frameLines: List<String> = emptyList(),
)

object ColorDetector {
  fun detect(pixels: IntArray, width: Int, height: Int): DetectionResult {
    if (width <= 0 || height <= 0 || pixels.size < width * height) {
      return DetectionResult(null, emptyList())
    }

    val pill = detectTopRewardPill(pixels, width, height)
    val labels = detectActionLabels(pixels, width, height)
    return DetectionResult(pill, labels)
  }

  private fun detectTopRewardPill(pixels: IntArray, width: Int, height: Int): Box? {
    val maxY = (height * 0.25f).toInt().coerceAtMost(height - 1)
    val minX = (width * 0.15f).toInt()
    val maxX = (width * 0.85f).toInt()
    val hsv = FloatArray(3)

    var found = false
    var bx0 = width
    var by0 = height
    var bx1 = 0
    var by1 = 0
    var count = 0

    var y = 0
    while (y <= maxY) {
      var x = minX
      while (x <= maxX) {
        val c = pixels[y * width + x]
        Color.colorToHSV(c, hsv)
        val isGreen = hsv[0] in 75f..165f && hsv[1] >= 0.45f && hsv[2] >= 0.35f
        if (isGreen) {
          found = true
          if (x < bx0) bx0 = x
          if (y < by0) by0 = y
          if (x > bx1) bx1 = x
          if (y > by1) by1 = y
          count++
        }
        x += 3
      }
      y += 3
    }

    if (!found || count < 12) return null

    val padX = (width * 0.03f).toInt()
    val padY = (height * 0.015f).toInt()
    return Box(
      x0 = max(0, bx0 - padX),
      y0 = max(0, by0 - padY),
      x1 = min(width, bx1 + padX),
      y1 = min(height, by1 + padY),
    )
  }

  private fun detectActionLabels(pixels: IntArray, width: Int, height: Int): List<Box> {
    val startY = (height * 0.25f).toInt()
    val endY = (height * 0.85f).toInt()
    val startX = (width * 0.10f).toInt()
    val endX = (width * 0.90f).toInt()
    val hsv = FloatArray(3)

    var found = false
    var bx0 = width
    var by0 = height
    var bx1 = 0
    var by1 = 0
    var count = 0

    var y = startY
    while (y < endY) {
      var x = startX
      while (x < endX) {
        val c = pixels[y * width + x]
        Color.colorToHSV(c, hsv)
        val isMarker = (hsv[0] in 35f..165f && hsv[1] >= 0.45f && hsv[2] >= 0.40f)
        if (isMarker) {
          found = true
          if (x < bx0) bx0 = x
          if (y < by0) by0 = y
          if (x > bx1) bx1 = x
          if (y > by1) by1 = y
          count++
        }
        x += 4
      }
      y += 4
    }

    if (!found || count < 15) return emptyList()

    val padX = (width * 0.06f).toInt()
    val padY = (height * 0.03f).toInt()
    return listOf(
      Box(
        x0 = max(0, bx0 - padX),
        y0 = max(0, by0 - padY),
        x1 = min(width, bx1 + padX),
        y1 = min(height, by1 + padY),
      ),
    )
  }
}
