package com.wmods.wppenhacer.xposed.features.customization

import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.View
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.highcapable.yukihookapi.hook.param.HookParam
import com.wmods.wppenhacer.utils.EmojiFontConfig
import com.wmods.wppenhacer.utils.EmojiSequenceExtractor
import com.wmods.wppenhacer.xposed.core.Feature
import com.wmods.wppenhacer.xposed.core.devkit.Unobfuscator
import com.wmods.wppenhacer.xposed.utils.ReflectionUtils
import com.wmods.wppenhacer.xposed.utils.Utils
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max

class DefaultEmoji(
    classLoader: ClassLoader,
    xprefs: SharedPreferences
) : Feature(classLoader, xprefs) {

    private val minScale = 1.00f
    private val maxScale = 3.50f
    private val widthPaddingRatio = 0.08f
    private val heightPaddingRatio = 0.10f

    private val spanWidths = WeakHashMap<Any, Int>()
    private val drawableMethodCache = WeakHashMap<Class<*>, Method?>()
    private var emojiConfig: EmojiFontConfig.ResolvedConfig =
        EmojiFontConfig.resolve(null, null, null, null, false)

    override fun doHook() {
        if (xprefs.getBoolean("force_disable_emojis", false)) {
            val assetsClass = Utils.application.resources.assets.javaClass
            assetsClass.resolve().method {
                name = "openFd"
            }.hookAll {
                before {
                    val name = args[0] as String
                    if (name.contains("emojis.oba"))
                        result = null
                }
            }
            return
        }

        emojiConfig = EmojiFontConfig.resolve(
            modeValue = xprefs.getString(
                EmojiFontConfig.KEY_MODE,
                EmojiFontConfig.Mode.DEFAULT.prefValue
            ),
            iosPath = xprefs.getString(EmojiFontConfig.KEY_IOS_PATH, null),
            customPath = xprefs.getString(EmojiFontConfig.KEY_CUSTOM_PATH, null),
            revision = xprefs.getString(EmojiFontConfig.KEY_REVISION, null),
            disableDefaultEmojis = xprefs.getBoolean("disable_defemojis", false)
        )
        if (!emojiConfig.shouldHookEmojiSpan) return

        if (emojiConfig.usesCustomFont) {
            EmojiFontLoader.loadInitial(Utils.application, emojiConfig)
        }

        val sizeMethods = Unobfuscator.loadEmojiSpanGetSizeMethods(classLoader)
        val drawMethods = Unobfuscator.loadEmojiSpanDrawMethods(classLoader)
        sizeMethods.forEach { method ->
            method.hook {
                after {
                    overrideGetSize(this)
                }
            }
        }

        drawMethods.forEach { method ->
            method.hook {
                before {
                    drawEmoji(this)
                }
            }
        }

        hookEmojiLoaderDrawables()
        hookEmojiImageViews()
    }

    private fun hookEmojiLoaderDrawables() {
        val loaderMethods = runCatching {
            Unobfuscator.loadEmojiLoaderDrawableMethods(classLoader)
        }.onFailure {
            logDebug("loadEmojiLoaderDrawableMethods failed: ${it.message}")
        }.getOrDefault(emptyArray())

        loaderMethods.forEach { method ->
            val sequenceParamIndex = findEmojiSequenceParamIndex(method) ?: return@forEach
            method.hook {
                before {
                    val customTypeface = resolveActiveTypeface()
                    if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@before

                    val resources = args.getOrNull(0) as? Resources ?: return@before
                    val sequence = args.getOrNull(sequenceParamIndex) ?: return@before
                    val emojiId = args.lastOrNull() as? Long ?: -1L

                    val emojiText = EmojiSequenceExtractor.extractEmojiText(sequence, emojiId)
                        ?: return@before
                    val drawable = EmojiBitmapRenderer.createDrawable(
                        resources = resources,
                        emojiText = emojiText,
                        typeface = customTypeface
                    ) ?: return@before
                    result = drawable
                }
            }
        }
    }

    private fun hookEmojiImageViews() {
        val viewClasses = runCatching {
            Unobfuscator.loadEmojiImageViewClasses(classLoader)
        }.onFailure {
            logDebug("loadEmojiImageViewClasses failed: ${it.message}")
        }.getOrDefault(emptyArray())

        viewClasses.forEach { viewClass ->
            val fields = collectInstanceFields(viewClass)
            val emojiArrayField = fields.firstOrNull { it.type == IntArray::class.java }?.apply {
                isAccessible = true
            }
            val drawableField = fields.firstOrNull {
                Drawable::class.java.isAssignableFrom(it.type)
            }?.apply {
                isAccessible = true
            }

            viewClass.declaredMethods.filter { method ->
                !Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 2 &&
                    method.parameterTypes[0] == IntArray::class.java &&
                    Drawable::class.java.isAssignableFrom(method.parameterTypes[1])
            }.forEach { setterMethod ->
                setterMethod.hook {
                    before {
                        val customTypeface = resolveActiveTypeface()
                        if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@before

                        val view = instanceOrNull as? View ?: return@before
                        val codePoints = args.getOrNull(0) as? IntArray ?: return@before
                        if (args.getOrNull(1) is IosEmojiBitmapDrawable) return@before

                        val emojiText = EmojiSequenceExtractor.codePointsToString(codePoints)
                            ?: return@before
                        if (!EmojiFontConfig.isEmojiText(emojiText)) return@before

                        val replacement = EmojiBitmapRenderer.createDrawable(
                            resources = view.resources,
                            emojiText = emojiText,
                            typeface = customTypeface
                        ) ?: return@before
                        args[1] = replacement
                    }
                }
            }

            if (emojiArrayField != null && drawableField != null) {
                runCatching {
                    viewClass.getDeclaredMethod("onDraw", Canvas::class.java)
                }.getOrNull()?.hook {
                    before {
                        val customTypeface = resolveActiveTypeface()
                        if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@before

                        val view = instanceOrNull as? View ?: return@before
                        val currentDrawable = runCatching {
                            drawableField.get(view) as? Drawable
                        }.getOrNull()
                        if (currentDrawable is IosEmojiBitmapDrawable) return@before

                        val codePoints = runCatching {
                            emojiArrayField.get(view) as? IntArray
                        }.getOrNull() ?: return@before
                        val emojiText = EmojiSequenceExtractor.codePointsToString(codePoints)
                            ?: return@before
                        if (!EmojiFontConfig.isEmojiText(emojiText)) return@before

                        val replacement = EmojiBitmapRenderer.createDrawable(
                            resources = view.resources,
                            emojiText = emojiText,
                            typeface = customTypeface
                        ) ?: return@before
                        runCatching { drawableField.set(view, replacement) }
                    }
                }
            }
        }
    }

    private fun findEmojiSequenceParamIndex(method: Method): Int? {
        val types = method.parameterTypes
        for (index in 1 until types.size - 1) {
            val type = types[index]
            if (!type.isPrimitive && !type.isInterface && type != Resources::class.java) {
                return index
            }
        }
        return null
    }

    private fun collectInstanceFields(clazz: Class<*>): List<Field> {
        val fields = mutableListOf<Field>()
        var cursor: Class<*>? = clazz
        while (cursor != null && cursor != View::class.java && cursor != Any::class.java) {
            cursor.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .forEach(fields::add)
            cursor = cursor.superclass
        }
        return fields
    }

    private fun resolveActiveTypeface(): Typeface? {
        return if (emojiConfig.usesCustomFont) {
            EmojiFontLoader.getTypeface(Utils.application)
        } else {
            null
        }
    }

    private fun overrideGetSize(param: HookParam) {
        val customTypeface = resolveActiveTypeface()
        if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return

        val span = param.instanceOrNull ?: return
        val paint = param.args.getOrNull(0) as? Paint ?: return
        val text = param.args.getOrNull(1) as? CharSequence ?: return
        val start = param.args.getOrNull(2) as? Int ?: return
        val end = param.args.getOrNull(3) as? Int ?: return
        val fontMetrics = param.args.getOrNull(4) as? Paint.FontMetricsInt

        if (!isValidRange(text, start, end)) return

        val emojiText = text.subSequence(start, end).toString()
        if (!EmojiFontConfig.isEmojiText(emojiText)) return
        val drawable = getEmojiDrawable(span)
        val drawableBounds = drawable?.bounds ?: Rect()

        val emojiPaint = createEmojiPaint(
            paint = paint,
            emojiText = emojiText,
            drawableBounds = drawableBounds,
            customTypeface = customTypeface
        )

        val baseWidth = max(
            drawableBounds.width().toFloat(),
            emojiPaint.measureText(emojiText)
        )

        val paddingSource = max(drawableBounds.width(), paint.textSize.toInt())
        val widthPadding = ceil(paddingSource * widthPaddingRatio).toInt()
        val finalWidth = ceil(baseWidth).toInt() + widthPadding

        updateExpandedFontMetrics(
            paint = emojiPaint,
            drawableBounds = drawableBounds,
            target = fontMetrics
        )

        synchronized(spanWidths) {
            spanWidths[span] = finalWidth
        }

        param.result = finalWidth
    }

    private fun drawEmoji(param: HookParam) {
        val customTypeface = resolveActiveTypeface()
        if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return

        val canvas = param.args.getOrNull(0) as? Canvas ?: return
        val text = param.args.getOrNull(1) as? CharSequence ?: return
        val start = param.args.getOrNull(2) as? Int ?: return
        val end = param.args.getOrNull(3) as? Int ?: return
        val x = param.args.getOrNull(4) as? Float ?: return
        val y = param.args.getOrNull(6) as? Int ?: return
        val paint = param.args.getOrNull(8) as? Paint ?: return

        if (!isValidRange(text, start, end)) return

        val emojiText = text.subSequence(start, end).toString()
        if (!EmojiFontConfig.isEmojiText(emojiText)) return
        val drawable = getEmojiDrawable(param.instanceOrNull)
        val drawableBounds = drawable?.bounds ?: Rect()

        val emojiPaint = createEmojiPaint(
            paint = paint,
            emojiText = emojiText,
            drawableBounds = drawableBounds,
            customTypeface = customTypeface
        )

        val drawY = calculateCenteredBaseline(
            originalPaint = paint,
            emojiPaint = emojiPaint,
            baselineY = y
        )

        val spanWidth = synchronized(spanWidths) { spanWidths[param.instanceOrNull] }
        val drawX = if (spanWidth != null) {
            x + (spanWidth - emojiPaint.measureText(emojiText)) / 2f
        } else x

        canvas.drawText(
            emojiText,
            drawX,
            drawY,
            emojiPaint
        )

        param.result = null
    }

    private fun createEmojiPaint(
        paint: Paint,
        emojiText: String,
        drawableBounds: Rect,
        customTypeface: Typeface?
    ): Paint {
        val basePaint = Paint(paint).apply {
            if (customTypeface != null) {
                typeface = customTypeface
            }
        }

        val heightScale = calculateHeightScale(
            paint = basePaint,
            drawableBounds = drawableBounds
        )

        val widthScale = calculateWidthScale(
            paint = basePaint,
            emojiText = emojiText,
            drawableBounds = drawableBounds
        )

        val scale = max(heightScale, widthScale)
            .coerceIn(minScale, maxScale)

        return basePaint.apply {
            textSize = paint.textSize * scale
        }
    }

    private fun calculateHeightScale(
        paint: Paint,
        drawableBounds: Rect
    ): Float {
        val targetHeight = drawableBounds.height().toFloat()
        if (targetHeight <= 0f) return minScale

        val currentHeight = paint.fontMetrics.descent - paint.fontMetrics.ascent
        if (currentHeight <= 0f) return minScale

        return targetHeight / currentHeight
    }

    private fun calculateWidthScale(
        paint: Paint,
        emojiText: String,
        drawableBounds: Rect
    ): Float {
        val targetWidth = drawableBounds.width().toFloat()
        if (targetWidth <= 0f) return minScale

        val currentWidth = paint.measureText(emojiText)
        if (currentWidth <= 0f) return minScale

        return targetWidth / currentWidth
    }

    private fun calculateCenteredBaseline(
        originalPaint: Paint,
        emojiPaint: Paint,
        baselineY: Int
    ): Float {
        val originalMetrics = originalPaint.fontMetrics
        val emojiMetrics = emojiPaint.fontMetrics

        val originalCenter = baselineY + (originalMetrics.ascent + originalMetrics.descent) / 2f
        return originalCenter - (emojiMetrics.ascent + emojiMetrics.descent) / 2f
    }

    private fun updateExpandedFontMetrics(
        paint: Paint,
        drawableBounds: Rect,
        target: Paint.FontMetricsInt?
    ) {
        if (target == null) return

        val metrics = paint.fontMetricsInt
        val paddingSource = max(drawableBounds.height(), paint.textSize.toInt())
        val padding = ceil(paddingSource * heightPaddingRatio).toInt()

        target.ascent = metrics.ascent - padding
        target.descent = metrics.descent + padding
        target.top = metrics.top - padding
        target.bottom = metrics.bottom + padding
    }

    private fun getEmojiDrawable(span: Any?): Drawable? {
        if (span == null) return null

        return runCatching {
            val method = synchronized(drawableMethodCache) {
                if (drawableMethodCache.containsKey(span.javaClass)) {
                    drawableMethodCache[span.javaClass]
                } else {
                    val found = span.javaClass.declaredMethods.firstOrNull {
                        it.name.length == 3 && it.returnType == Drawable::class.java
                    }
                    found?.isAccessible = true
                    drawableMethodCache[span.javaClass] = found
                    found
                }
            }
            method?.invoke(span) as? Drawable
        }.getOrNull() ?: runCatching {
            ReflectionUtils.callMethod(span, "getDrawable") as? Drawable
        }.getOrNull()
    }

    private fun isValidRange(
        text: CharSequence,
        start: Int,
        end: Int
    ): Boolean {
        return start >= 0 && end <= text.length && start < end
    }

    override fun getPluginName(): String = "Default Emoji"
}
