package com.wmods.wppenhacer.utils

import kotlin.math.max

object EmojiBitmapBounds {

    const val DEFAULT_ALPHA_THRESHOLD = 8
    const val DEFAULT_CONTENT_FILL_RATIO = 0.965f
    const val MIN_REFERENCE_BOX_RATIO = 0.72f
    const val DEFAULT_LOTTIE_INSET_FRACTION = 0.25f
    const val SINGLE_EMOJI_BUBBLE_INSET_FRACTION = 0.125f
    const val SINGLE_EMOJI_BUBBLE_GLYPH_RATIO = 0.75f

    fun computeInsetFillRatio(
        insetFraction: Float,
        baseFillRatio: Float = DEFAULT_CONTENT_FILL_RATIO
    ): Float {
        val clampedInset = insetFraction.coerceIn(0f, 0.45f)
        return baseFillRatio * (1f - 2f * clampedInset)
    }

    fun computeOversizedContainerInsetFraction(
        viewSizePx: Int,
        parentContentSizePx: Int,
        defaultInsetFraction: Float = DEFAULT_LOTTIE_INSET_FRACTION
    ): Float {
        if (viewSizePx <= 0 || parentContentSizePx <= 0 || viewSizePx <= parentContentSizePx) {
            return defaultInsetFraction
        }
        val expectedGlyphPx = parentContentSizePx.toFloat() * SINGLE_EMOJI_BUBBLE_GLYPH_RATIO
        val targetRatio = (expectedGlyphPx / viewSizePx.toFloat()).coerceIn(0.44f, 0.50f)
        return ((1f - targetRatio) / 2f).coerceIn(defaultInsetFraction, 0.28f)
    }

    data class PixelBounds(
        val left: Int,
        val top: Int,
        val rightExclusive: Int,
        val bottomExclusive: Int
    ) {
        val width: Int get() = rightExclusive - left
        val height: Int get() = bottomExclusive - top
    }

    data class TargetRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    fun findOpaqueBounds(
        pixels: IntArray,
        width: Int,
        height: Int,
        alphaThreshold: Int = DEFAULT_ALPHA_THRESHOLD
    ): PixelBounds? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null

        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1

        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha >= alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (maxX < minX || maxY < minY) return null
        return PixelBounds(
            left = minX,
            top = minY,
            rightExclusive = maxX + 1,
            bottomExclusive = maxY + 1
        )
    }

    fun computeCenteredTargetRect(
        source: PixelBounds,
        outputSize: Int,
        drawnTextSize: Float,
        fillRatio: Float = DEFAULT_CONTENT_FILL_RATIO
    ): TargetRect {
        val maxContentDim = max(source.width, source.height).toFloat()
        val referenceBox = drawnTextSize * MIN_REFERENCE_BOX_RATIO
        val effectiveExtent = max(maxContentDim, referenceBox).coerceAtLeast(1f)

        val targetExtent = outputSize * fillRatio
        val scale = targetExtent / effectiveExtent

        val dstWidth = source.width * scale
        val dstHeight = source.height * scale
        val left = (outputSize - dstWidth) / 2f
        val top = (outputSize - dstHeight) / 2f

        return TargetRect(
            left = left,
            top = top,
            right = left + dstWidth,
            bottom = top + dstHeight
        )
    }
}
