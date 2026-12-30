package com.wmods.wppenhacer.xposed.features.customization

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import kotlin.math.max
import kotlin.math.roundToInt

class IosEmojiBitmapDrawable(
    resources: Resources,
    bitmap: Bitmap
) : BitmapDrawable(resources, bitmap)

object EmojiBitmapRenderer {

    private const val CACHE_MAX_BYTES = 16 * 1024 * 1024
    private const val TARGET_INTRINSIC_DP = 32f
    private const val MIN_RENDER_PX = 128
    private const val MAX_RENDER_PX = 192
    private const val GLYPH_FILL_RATIO = 0.88f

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
            val rendered = renderBitmap(
                emojiText = emojiText,
                sizePx = renderPx,
                targetDensity = targetDensity,
                typeface = resolvedTypeface
            ) ?: return null
            bitmapCache.put(cacheKey, rendered)
            rendered
        }

        return IosEmojiBitmapDrawable(resources, bitmap)
    }

    private fun renderBitmap(
        emojiText: String,
        sizePx: Int,
        targetDensity: Int,
        typeface: Typeface
    ): Bitmap? {
        return runCatching {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            bitmap.density = targetDensity

            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.typeface = typeface
                textAlign = Paint.Align.CENTER
                textSize = sizePx * 0.80f
                alpha = 255
            }

            val initialMetrics = paint.fontMetrics
            val lineHeight = initialMetrics.descent - initialMetrics.ascent
            val measuredWidth = paint.measureText(emojiText)
            val maxExtent = max(lineHeight, measuredWidth)
            val targetExtent = sizePx * GLYPH_FILL_RATIO
            if (maxExtent > 0f) {
                paint.textSize = (paint.textSize * (targetExtent / maxExtent))
                    .coerceIn(sizePx * 0.35f, sizePx * 1.15f)
            }

            val finalMetrics = paint.fontMetrics
            val centerX = sizePx / 2f
            val baselineY = (sizePx / 2f) - ((finalMetrics.ascent + finalMetrics.descent) / 2f)

            Canvas(bitmap).drawText(emojiText, centerX, baselineY, paint)
            bitmap
        }.getOrNull()
    }
}
