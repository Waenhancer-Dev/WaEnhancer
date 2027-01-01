package com.wmods.wppenhacer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiBitmapBoundsTest {

    @Test
    fun findsTightOpaqueBoundsIgnoringTransparentMargin() {
        val size = 100
        val pixels = IntArray(size * size)
        // Fill a 60x50 opaque box at [20..80, 25..75)
        for (y in 25 until 75) {
            for (x in 20 until 80) {
                pixels[y * size + x] = 0xFFFFCC00.toInt()
            }
        }
        // Add faint noise below alpha threshold (alpha = 4) outside box
        pixels[2 * size + 2] = 0x04FFFFFF

        val bounds = EmojiBitmapBounds.findOpaqueBounds(pixels, size, size)
        assertEquals(EmojiBitmapBounds.PixelBounds(20, 25, 80, 75), bounds)
    }

    @Test
    fun returnsNullForFullyTransparentBitmap() {
        val pixels = IntArray(64 * 64)
        assertNull(EmojiBitmapBounds.findOpaqueBounds(pixels, 64, 64))
    }

    @Test
    fun scalesFullSizedSquareEmojiToFillTargetRatioCentered() {
        val source = EmojiBitmapBounds.PixelBounds(30, 30, 170, 170) // 140x140
        val target = EmojiBitmapBounds.computeCenteredTargetRect(
            source = source,
            outputSize = 160,
            drawnTextSize = 136f
        )
        assertEquals(160f * EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO, target.width, 0.01f)
        assertEquals(160f * EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO, target.height, 0.01f)
        assertEquals(target.left, 160f - target.right, 0.01f)
        assertEquals(target.top, 160f - target.bottom, 0.01f)
    }

    @Test
    fun preservesAspectRatioForTallEmojiLikeMoai() {
        val source = EmojiBitmapBounds.PixelBounds(60, 20, 140, 180) // 80x160 (1:2 ratio)
        val target = EmojiBitmapBounds.computeCenteredTargetRect(
            source = source,
            outputSize = 160,
            drawnTextSize = 136f
        )
        assertEquals(160f * EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO, target.height, 0.01f)
        assertEquals(target.height / 2f, target.width, 0.01f)
        assertEquals(target.left, 160f - target.right, 0.01f)
    }

    @Test
    fun preventsIntentionallySmallSymbolsFromOverUpscaling() {
        val tinySquare = EmojiBitmapBounds.PixelBounds(80, 80, 120, 120) // 40x40
        val target = EmojiBitmapBounds.computeCenteredTargetRect(
            source = tinySquare,
            outputSize = 160,
            drawnTextSize = 136f
        )
        // Must stay significantly smaller than a full-size square emoji
        assertTrue(target.width < 100f)
        assertEquals(target.width, target.height, 0.01f)
    }

    @Test
    fun computesDynamicAndFallbackOversizedContainerInsetFraction() {
        // 1.5x oversized Lottie view over a single-emoji bubble keeps at least 0.25 inset per side
        // so tightly cropped iOS glyphs match standard static single-emoji visual size.
        assertEquals(
            0.25f,
            EmojiBitmapBounds.computeOversizedContainerInsetFraction(
                viewSizePx = 152,
                parentContentSizePx = 102
            ),
            0.001f
        )

        // 2x oversized Lottie view over a single-emoji bubble clamps inset at 0.28 per side
        // so the rendered emoji stays around 44% of the oversized canvas (never too tiny).
        assertEquals(
            0.28f,
            EmojiBitmapBounds.computeOversizedContainerInsetFraction(
                viewSizePx = 240,
                parentContentSizePx = 120
            ),
            0.001f
        )

        // Unknown / non-oversized parent falls back to default 0.25f
        assertEquals(
            EmojiBitmapBounds.DEFAULT_LOTTIE_INSET_FRACTION,
            EmojiBitmapBounds.computeOversizedContainerInsetFraction(
                viewSizePx = 240,
                parentContentSizePx = 0
            ),
            0.001f
        )
        assertEquals(
            EmojiBitmapBounds.DEFAULT_LOTTIE_INSET_FRACTION,
            EmojiBitmapBounds.computeOversizedContainerInsetFraction(
                viewSizePx = 120,
                parentContentSizePx = 240
            ),
            0.001f
        )
    }

    @Test
    fun scalesFillRatioProportionallyWhenBakingInsetIntoBitmap() {
        assertEquals(
            EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO,
            EmojiBitmapBounds.computeInsetFillRatio(0f),
            0.0001f
        )
        assertEquals(
            EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO * 0.75f,
            EmojiBitmapBounds.computeInsetFillRatio(EmojiBitmapBounds.SINGLE_EMOJI_BUBBLE_INSET_FRACTION),
            0.0001f
        )
        assertEquals(
            EmojiBitmapBounds.DEFAULT_CONTENT_FILL_RATIO * 0.50f,
            EmojiBitmapBounds.computeInsetFillRatio(EmojiBitmapBounds.DEFAULT_LOTTIE_INSET_FRACTION),
            0.0001f
        )
    }
}
