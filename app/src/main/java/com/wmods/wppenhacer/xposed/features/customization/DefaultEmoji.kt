package com.wmods.wppenhacer.xposed.features.customization

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewStub
import android.widget.FrameLayout
import android.widget.ImageView
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.yukihookapi.extension.kavaref.hook
import com.highcapable.yukihookapi.extension.kavaref.hookAll
import com.highcapable.yukihookapi.hook.param.HookParam
import com.wmods.wppenhacer.utils.EmojiBitmapBounds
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
import kotlin.math.roundToInt

class DefaultEmoji(
    classLoader: ClassLoader,
    xprefs: SharedPreferences
) : Feature(classLoader, xprefs) {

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
        hookStatusQuickReactions()
        hookEmojiSearchAndReactionImageViews()
    }

    private fun hookEmojiLoaderDrawables() {
        val loaderMethods = runCatching {
            Unobfuscator.loadEmojiLoaderDrawableMethods(classLoader)
        }.onFailure {
            logDebug("loadEmojiLoaderDrawableMethods failed: ${it.message}")
        }.getOrDefault(emptyArray())

        logDebug("DefaultEmoji: hooking ${loaderMethods.size} EmojiLoader drawable methods")

        loaderMethods.forEach { method ->
            method.hook {
                before {
                    val customTypeface = resolveActiveTypeface()
                    if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@before

                    val resources = args.firstOrNull { it is Resources } as? Resources
                        ?: (args.firstOrNull { it is Context } as? Context)?.resources
                        ?: Utils.application.resources
                    val emojiId = args.lastOrNull { it is Long } as? Long ?: -1L
                    val receiver = instanceOrNull

                    val emojiText = extractEmojiFromArgs(args, receiver, emojiId)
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

    private fun extractEmojiFromArgs(
        args: Array<Any?>,
        receiver: Any?,
        emojiId: Long
    ): String? {
        for (arg in args) {
            if (arg == null || arg === receiver) continue
            when (arg) {
                is Resources, is Context, is Number, is Boolean, is Char -> continue
                is IntArray -> {
                    val text = EmojiSequenceExtractor.codePointsToString(arg)
                    if (text != null && EmojiFontConfig.isEmojiText(text)) return text
                }

                is CharSequence -> {
                    val trimmed = arg.toString().trim()
                    if (trimmed.length in 1..24 && EmojiSequenceExtractor.isPureEmojiSequence(trimmed)) {
                        return trimmed
                    }
                }

                else -> {
                    val extracted = EmojiSequenceExtractor.extractEmojiText(arg, emojiId)
                    if (extracted != null) return extracted
                }
            }
        }
        return null
    }

    private fun hookStatusQuickReactions() {
        val methods = runCatching {
            Unobfuscator.loadStatusQuickReactionMethods(classLoader)
        }.onFailure {
            logDebug("loadStatusQuickReactionMethods failed: ${it.message}")
        }.getOrDefault(emptyArray())

        logDebug("DefaultEmoji: hooking ${methods.size} status quick reaction methods")

        methods.forEach { method ->
            method.hook {
                after {
                    val customTypeface = resolveActiveTypeface()
                    if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@after

                    val imageView = args.firstOrNull { it is ImageView } as? ImageView
                        ?: return@after
                    val existingDrawable = imageView.drawable
                    if (existingDrawable is IosEmojiInsetDrawable) return@after
                    if (existingDrawable is IosEmojiBitmapDrawable) {
                        val insetFraction = resolveImageViewInsetFraction(imageView, null)
                        if (insetFraction > 0f) {
                            imageView.setImageDrawable(
                                EmojiBitmapRenderer.wrapWithInset(existingDrawable, insetFraction)
                            )
                        }
                        return@after
                    }

                    val emojiText = extractEmojiFromArgs(args, instanceOrNull, -1L)
                        ?: return@after

                    val replacement = createDrawableForImageView(
                        imageView = imageView,
                        originalDrawable = existingDrawable,
                        emojiText = emojiText,
                        customTypeface = customTypeface
                    ) ?: return@after
                    imageView.setImageDrawable(replacement)
                }
            }
        }
    }

    private fun hookEmojiSearchAndReactionImageViews() {
        runCatching {
            ImageView::class.java.resolve().firstMethod {
                name = "setImageDrawable"
                parameters(Drawable::class.java)
            }.hook {
                before {
                    val drawable = args.getOrNull(0) as? Drawable ?: return@before
                    if (drawable is IosEmojiInsetDrawable) return@before

                    val imageView = instanceOrNull as? ImageView ?: return@before
                    if (drawable is IosEmojiBitmapDrawable) {
                        val insetFraction = resolveImageViewInsetFraction(imageView, null)
                        if (insetFraction > 0f) {
                            args[0] = EmojiBitmapRenderer.wrapWithInset(drawable, insetFraction)
                        }
                        return@before
                    }

                    val customTypeface = resolveActiveTypeface()
                    if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@before

                    val inEmojiContext = isInsideEmojiOrReactionContext(imageView)
                    val emojiText = extractEmojiContentDescription(imageView, inEmojiContext)
                        ?: return@before
                    if (!isStockEmojiDrawableCandidate(drawable, inEmojiContext)) return@before

                    val replacement = createDrawableForImageView(
                        imageView = imageView,
                        originalDrawable = drawable,
                        emojiText = emojiText,
                        customTypeface = customTypeface
                    ) ?: return@before
                    args[0] = replacement
                }
            }
        }.onFailure {
            logDebug("hook ImageView.setImageDrawable failed: ${it.message}")
        }

        runCatching {
            View::class.java.resolve().firstMethod {
                name = "setContentDescription"
                parameters(CharSequence::class.java)
            }.hook {
                after {
                    val customTypeface = resolveActiveTypeface()
                    if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return@after

                    val view = instanceOrNull as? View ?: return@after
                    val imageView = resolveTargetEmojiImageView(view) ?: return@after
                    val currentDrawable = imageView.drawable ?: return@after
                    if (currentDrawable is IosEmojiInsetDrawable) return@after
                    if (currentDrawable is IosEmojiBitmapDrawable) {
                        val insetFraction = resolveImageViewInsetFraction(imageView, null)
                        if (insetFraction > 0f) {
                            imageView.setImageDrawable(
                                EmojiBitmapRenderer.wrapWithInset(currentDrawable, insetFraction)
                            )
                        }
                        return@after
                    }

                    val inEmojiContext = isInsideEmojiOrReactionContext(imageView)
                    val rawDesc = args.getOrNull(0)?.toString()
                    val emojiText = extractEmojiFromDescription(rawDesc, inEmojiContext)
                        ?: return@after
                    if (!isStockEmojiDrawableCandidate(currentDrawable, inEmojiContext)) return@after

                    val replacement = createDrawableForImageView(
                        imageView = imageView,
                        originalDrawable = currentDrawable,
                        emojiText = emojiText,
                        customTypeface = customTypeface
                    ) ?: return@after
                    imageView.setImageDrawable(replacement)
                }
            }
        }.onFailure {
            logDebug("hook View.setContentDescription failed: ${it.message}")
        }
    }

    private fun createDrawableForImageView(
        imageView: ImageView,
        originalDrawable: Drawable?,
        emojiText: String,
        customTypeface: Typeface?
    ): Drawable? {
        val insetFraction = resolveImageViewInsetFraction(imageView, originalDrawable)
        return if (insetFraction > 0f) {
            EmojiBitmapRenderer.createInsetDrawable(
                resources = imageView.resources,
                emojiText = emojiText,
                typeface = customTypeface,
                insetFraction = insetFraction
            )
        } else {
            EmojiBitmapRenderer.createDrawable(
                resources = imageView.resources,
                emojiText = emojiText,
                typeface = customTypeface
            )
        }
    }

    private fun resolveImageViewInsetFraction(
        imageView: ImageView,
        originalDrawable: Drawable?
    ): Float {
        if (isLottieEmojiTarget(imageView, originalDrawable)) {
            return resolveLottieInsetFraction(imageView)
        }
        if (isSingleEmojiBubbleImageView(imageView)) {
            return EmojiBitmapBounds.SINGLE_EMOJI_BUBBLE_INSET_FRACTION
        }
        return 0f
    }

    private fun isSingleEmojiBubbleImageView(imageView: ImageView): Boolean {
        val className = imageView.javaClass.name
        if (className.contains("EmojiImageView", ignoreCase = true)) return false

        val parentFrame = imageView.parent as? FrameLayout ?: return false
        if (parentFrame.clipChildren) return false

        for (i in 0 until parentFrame.childCount) {
            val sibling = parentFrame.getChildAt(i)
            if (sibling === imageView) continue
            if (sibling is ViewStub || hasLottieClassInHierarchy(sibling.javaClass)) {
                return true
            }
        }

        if (isInsideEmojiOrReactionContext(imageView)) return false
        val width = imageView.layoutParams?.width?.takeIf { it > 0 } ?: imageView.width
        val height = imageView.layoutParams?.height?.takeIf { it > 0 } ?: imageView.height
        val density = imageView.resources.displayMetrics.density
        val minBubblePx = (44f * density).roundToInt()
        return width >= minBubblePx && height >= minBubblePx && kotlin.math.abs(width - height) <= 4
    }

    private fun isLottieEmojiTarget(
        imageView: ImageView,
        originalDrawable: Drawable?
    ): Boolean {
        if (hasLottieClassInHierarchy(imageView.javaClass)) return true
        if (originalDrawable != null) {
            if (hasLottieClassInHierarchy(originalDrawable.javaClass)) return true
            if (originalDrawable is Animatable && !EmojiBitmapRenderer.isIosEmojiDrawable(originalDrawable)) {
                return true
            }
        }
        return false
    }

    private fun hasLottieClassInHierarchy(startClass: Class<*>?): Boolean {
        var current: Class<*>? = startClass
        while (current != null && current != Any::class.java) {
            if (EmojiSequenceExtractor.isLottieClassName(current.name)) return true
            current = current.superclass
        }
        return false
    }

    private fun resolveLottieInsetFraction(imageView: ImageView): Float {
        val viewWidth = imageView.layoutParams?.width?.takeIf { it > 0 } ?: imageView.width
        val viewHeight = imageView.layoutParams?.height?.takeIf { it > 0 } ?: imageView.height
        val viewSize = maxOf(viewWidth, viewHeight)

        val parentView = imageView.parent as? View
        val parentWidth = parentView?.layoutParams?.width?.takeIf { it > 0 } ?: parentView?.width ?: 0
        val parentHeight = parentView?.layoutParams?.height?.takeIf { it > 0 } ?: parentView?.height ?: 0
        val parentContentWidth = if (parentView != null && parentWidth > 0) {
            (parentWidth - parentView.paddingLeft - parentView.paddingRight).coerceAtLeast(0)
        } else {
            0
        }
        val parentContentHeight = if (parentView != null && parentHeight > 0) {
            (parentHeight - parentView.paddingTop - parentView.paddingBottom).coerceAtLeast(0)
        } else {
            0
        }
        val parentContentSize = when {
            parentContentWidth > 0 && parentContentHeight > 0 -> minOf(parentContentWidth, parentContentHeight)
            parentContentWidth > 0 -> parentContentWidth
            parentContentHeight > 0 -> parentContentHeight
            else -> 0
        }

        return EmojiBitmapBounds.computeOversizedContainerInsetFraction(
            viewSizePx = viewSize,
            parentContentSizePx = parentContentSize
        )
    }

    private fun resolveTargetEmojiImageView(view: View): ImageView? {
        if (view is ImageView) return view
        if (view is android.view.ViewGroup &&
            EmojiSequenceExtractor.isEmojiOrReactionContextName(view.javaClass.name) &&
            view.childCount == 1
        ) {
            return view.getChildAt(0) as? ImageView
        }
        return null
    }

    private fun extractEmojiContentDescription(
        imageView: ImageView,
        inEmojiContext: Boolean
    ): String? {
        extractEmojiFromDescription(imageView.contentDescription?.toString(), inEmojiContext)
            ?.let { return it }
        if (inEmojiContext) {
            val parentView = imageView.parent as? View
            extractEmojiFromDescription(parentView?.contentDescription?.toString(), true)
                ?.let { return it }
        }
        return null
    }

    private fun extractEmojiFromDescription(
        rawDesc: String?,
        inEmojiContext: Boolean
    ): String? {
        val desc = rawDesc?.trim() ?: return null
        if (desc.isEmpty()) return null
        if (desc.length <= 24 && EmojiSequenceExtractor.isPureEmojiSequence(desc)) {
            return desc
        }
        if (inEmojiContext) {
            return EmojiSequenceExtractor.extractEmojiFromLabel(desc)
        }
        return null
    }

    private fun isStockEmojiDrawableCandidate(
        drawable: Drawable,
        inEmojiContext: Boolean
    ): Boolean {
        if (drawable is BitmapDrawable) {
            val bitmap = drawable.bitmap ?: return false
            if (!EmojiSequenceExtractor.isStockEmojiBitmapSize(
                    width = bitmap.width,
                    height = bitmap.height,
                    allowLargeEmoji = inEmojiContext
                )
            ) {
                return false
            }
        } else if (!inEmojiContext) {
            return false
        }
        return inEmojiContext || drawable.javaClass == BitmapDrawable::class.java
    }

    private fun isInsideEmojiOrReactionContext(view: View): Boolean {
        if (EmojiSequenceExtractor.isEmojiOrReactionContextName(view.javaClass.name)) return true
        if (view.id != View.NO_ID) {
            val entryName = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            if (EmojiSequenceExtractor.isEmojiOrReactionContextName(entryName)) return true
        }

        var parent = view.parent
        var depth = 0
        while (parent != null && depth < 5) {
            if (EmojiSequenceExtractor.isEmojiOrReactionContextName(parent.javaClass.name)) {
                return true
            }
            if (parent is View && parent.id != View.NO_ID) {
                val parentIdName = runCatching {
                    parent.resources.getResourceEntryName(parent.id)
                }.getOrNull()
                if (EmojiSequenceExtractor.isEmojiOrReactionContextName(parentIdName)) {
                    return true
                }
            }
            parent = parent.parent
            depth++
        }
        return false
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

        if (!isValidRange(text, start, end)) return

        val emojiText = text.subSequence(start, end).toString()
        if (!EmojiFontConfig.isEmojiText(emojiText)) return

        val drawable = getEmojiDrawable(span)
        if (EmojiBitmapRenderer.isIosEmojiDrawable(drawable)) {
            // EmojiLoader already supplied our tightly-cropped bitmap drawable; keep
            // WhatsApp's native span width and metrics so adjacent emoji gaps match stock.
            return
        }

        val drawableBounds = drawable?.bounds ?: Rect()
        if (drawableBounds.width() > 0) {
            return
        }

        param.result = ceil(paint.textSize * 1.15f).toInt()
    }

    private fun drawEmoji(param: HookParam) {
        val customTypeface = resolveActiveTypeface()
        if (customTypeface == null && !emojiConfig.fallbackToSystemEmoji) return

        val span = param.instanceOrNull ?: return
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

        val drawable = getEmojiDrawable(span)
        if (EmojiBitmapRenderer.isIosEmojiDrawable(drawable)) {
            // Let WhatsApp's native EmojiSpan.draw render our IosEmojiBitmapDrawable
            // using stock bounds, baseline, and spacing.
            return
        }

        val replacement = EmojiBitmapRenderer.createDrawable(
            resources = Utils.application.resources,
            emojiText = emojiText,
            typeface = customTypeface
        ) ?: return

        val drawableBounds = drawable?.bounds ?: Rect()
        val width = drawableBounds.width().takeIf { it > 0 }
            ?: ceil(paint.textSize * 1.15f).toInt()
        val height = drawableBounds.height().takeIf { it > 0 } ?: width

        val metrics = paint.fontMetrics
        val centerY = y + (metrics.ascent + metrics.descent) / 2f
        val left = x.roundToInt()
        val top = (centerY - height / 2f).roundToInt()

        replacement.setBounds(left, top, left + width, top + height)
        replacement.draw(canvas)

        param.result = null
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
