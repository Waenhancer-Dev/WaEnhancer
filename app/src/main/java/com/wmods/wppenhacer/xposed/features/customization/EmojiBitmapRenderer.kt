package com.wmods.wppenhacer.xposed.features.customization

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.util.LruCache
import com.wmods.wppenhacer.utils.EmojiBitmapBounds
import kotlin.math.max
import kotlin.math.roundToInt

class IosEmojiBitmapDrawable(
    resources: Resources,
    bitmap: Bitmap
) : BitmapDrawable(resources, bitmap)

class IosEmojiInsetDrawable(
    drawable: Drawable,
    insetFraction: Float
) : InsetDrawable(drawable, insetFraction)

object EmojiBitmapRenderer {

    private const val CACHE_MAX_BYTES = 20 * 1024 * 1024
    private const val TARGET_INTRINSIC_DP = 32f
    private const val MIN_RENDER_PX = 160
    private const val MAX_RENDER_PX = 192
    private const val SCRATCH_PADDING_SCALE = 1.25f
    private const val SCRATCH_TEXT_SIZE_RATIO = 0.68f
    const val LOTTIE_EMOJI_INSET_FRACTION = EmojiBitmapBounds.DEFAULT_LOTTIE_INSET_FRACTION

    fun isIosEmojiDrawable(drawable: Drawable?): Boolean {
        return drawable is IosEmojiBitmapDrawable || drawable is IosEmojiInsetDrawable
    }

    fun wrapWithInset(
        drawable: Drawable,
        insetFraction: Float = LOTTIE_EMOJI_INSET_FRACTION
    ): Drawable {
        if (drawable is IosEmojiInsetDrawable) return drawable
        return IosEmojiInsetDrawable(drawable, insetFraction)
    }

    fun createInsetDrawable(
        resources: Resources,
        emojiText: String,
        typeface: Typeface?,
        insetFraction: Float = LOTTIE_EMOJI_INSET_FRACTION
    ): Drawable? {
        val base = createDrawable(resources, emojiText, typeface) ?: return null
        return IosEmojiInsetDrawable(base, insetFraction)
    }

    @Volatile
    private var activeTypefaceIdentity: Int = 0

    private val bitmapCache = object : LruCache<String, Bitmap>(CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    fun createDrawable(
        resources: Resources,
        emojiText: String,
        typeface: Typeface?
    ): IosEmojiBitmapDrawable? {
        if (emojiText.isEmpty()) return null
        val resolvedTypeface = typeface ?: Typeface.DEFAULT
        val identity = System.identityHashCode(resolvedTypeface)
        if (activeTypefaceIdentity != identity) {
            synchronized(this) {
                if (activeTypefaceIdentity != identity) {
                    bitmapCache.evictAll()
                    activeTypefaceIdentity = identity
                }
            }
        }

        val metrics = resources.displayMetrics
        val intrinsicPx = max(1, (TARGET_INTRINSIC_DP * metrics.density).roundToInt())
        val renderPx = intrinsicPx.coerceIn(MIN_RENDER_PX, MAX_RENDER_PX)
        val targetDensity = ((metrics.densityDpi.toLong() * renderPx) / intrinsicPx)
            .toInt()
            .coerceAtLeast(160)

        val cacheKey = "$renderPx|$targetDensity|$emojiText"
        val cached = bitmapCache.get(cacheKey)
        val bitmap = if (cached != null && !cached.isRecycled) {
            cached
        } else {
            val rendered = renderCroppedBitmap(
                emojiText = emojiText,
                outputSizePx = renderPx,
                targetDensity = targetDensity,
                typeface = resolvedTypeface
            ) ?: return null
            bitmapCache.put(cacheKey, rendered)
            rendered
        }

        return IosEmojiBitmapDrawable(resources, bitmap)
    }

    private fun renderCroppedBitmap(
        emojiText: String,
        outputSizePx: Int,
        targetDensity: Int,
        typeface: Typeface
    ): Bitmap? {
        val scratchSize = (outputSizePx * SCRATCH_PADDING_SCALE).roundToInt()
        val scratch = runCatching {
            Bitmap.createBitmap(scratchSize, scratchSize, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null

        try {
            val drawnTextSize = scratchSize * SCRATCH_TEXT_SIZE_RATIO
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.typeface = typeface
                textAlign = Paint.Align.CENTER
                textSize = drawnTextSize
                alpha = 255
            }

            val fm = textPaint.fontMetrics
            val centerX = scratchSize / 2f
            val baselineY = (scratchSize / 2f) - ((fm.ascent + fm.descent) / 2f)
            Canvas(scratch).drawText(emojiText, centerX, baselineY, textPaint)

            val pixels = IntArray(scratchSize * scratchSize)
            scratch.getPixels(pixels, 0, scratchSize, 0, 0, scratchSize, scratchSize)

            val contentBounds = EmojiBitmapBounds.findOpaqueBounds(pixels, scratchSize, scratchSize)
            val output = Bitmap.createBitmap(outputSizePx, outputSizePx, Bitmap.Config.ARGB_8888)
            output.density = targetDensity

            val blitPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (contentBounds != null) {
                val targetRect = EmojiBitmapBounds.computeCenteredTargetRect(
                    source = contentBounds,
                    outputSize = outputSizePx,
                    drawnTextSize = drawnTextSize
                )
                val src = Rect(
                    contentBounds.left,
                    contentBounds.top,
                    contentBounds.rightExclusive,
                    contentBounds.bottomExclusive
                )
                val dst = RectF(
                    targetRect.left,
                    targetRect.top,
                    targetRect.right,
                    targetRect.bottom
                )
                Canvas(output).drawBitmap(scratch, src, dst, blitPaint)
            } else {
                val src = Rect(0, 0, scratchSize, scratchSize)
                val dst = RectF(0f, 0f, outputSizePx.toFloat(), outputSizePx.toFloat())
                Canvas(output).drawBitmap(scratch, src, dst, blitPaint)
            }
            return output
        } catch (_: Throwable) {
            return null
        } finally {
            if (!scratch.isRecycled) {
                scratch.recycle()
            }
        }
    }
}
