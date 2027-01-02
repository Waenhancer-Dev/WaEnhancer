package com.wmods.wppenhacer.utils

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

object EmojiSequenceExtractor {

    private sealed class SequenceAccessor {
        data class IntArrayField(val field: Field) : SequenceAccessor()

        data class CharSequenceFields(
            val textField: Field,
            val offsetField: Field?,
            val limitField: Field?
        ) : SequenceAccessor()

        data class IntArrayMethod(val method: Method) : SequenceAccessor()

        data object Unsupported : SequenceAccessor()
    }

    private val accessorCache = WeakHashMap<Class<*>, SequenceAccessor>()

    fun extractEmojiText(sequence: Any?, emojiId: Long): String? {
        if (sequence == null) return null
        val accessor = resolveAccessor(sequence.javaClass)
        val raw = when (accessor) {
            is SequenceAccessor.IntArrayField -> {
                val codePoints = runCatching { accessor.field.get(sequence) as? IntArray }.getOrNull()
                codePoints?.let(::codePointsToString)
            }

            is SequenceAccessor.CharSequenceFields -> {
                val text = runCatching { accessor.textField.get(sequence) as? CharSequence }.getOrNull()
                    ?: return null
                val startOffset = accessor.offsetField?.let { field ->
                    runCatching { field.getInt(sequence) }.getOrDefault(0)
                } ?: 0
                val limit = accessor.limitField?.let { field ->
                    runCatching { field.getInt(sequence) }.getOrDefault(text.length)
                } ?: text.length
                extractFromCharSequence(text, startOffset, limit, emojiId)
            }

            is SequenceAccessor.IntArrayMethod -> {
                val codePoints = runCatching { accessor.method.invoke(sequence) as? IntArray }.getOrNull()
                codePoints?.let(::codePointsToString)
            }

            SequenceAccessor.Unsupported -> null
        } ?: return null

        return raw.takeIf { EmojiFontConfig.isEmojiText(it) }
    }

    fun codePointsToString(codePoints: IntArray): String? {
        if (codePoints.isEmpty()) return null
        val sb = StringBuilder(codePoints.size * 2)
        for (cp in codePoints) {
            if (cp <= 0 || !Character.isValidCodePoint(cp)) return null
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    internal fun extractFromCharSequence(
        text: CharSequence,
        startOffset: Int,
        rawLimit: Int,
        emojiId: Long
    ): String? {
        val limit = rawLimit.coerceIn(0, text.length)
        if (startOffset < 0 || limit <= 0) return null

        // Some callers (e.g., ConversationRowSingleEmoji) advance the sequence cursor to the
        // end while computing emojiId before calling EmojiLoader.A06/A07. If the whole text
        // is a single pure emoji, fall back to reading from index 0.
        val effectiveStart = if (startOffset >= limit) {
            if (limit <= 24 && isPureEmojiSequence(text.subSequence(0, limit).toString())) {
                0
            } else {
                return null
            }
        } else {
            startOffset
        }

        if (emojiId != -1L) {
            val expectedNonFe0fCount = (emojiId and 0xFL).toInt()
            if (expectedNonFe0fCount <= 0) return null

            var count = 0
            var offset = 0
            while (count < expectedNonFe0fCount && effectiveStart + offset < limit) {
                val cp = Character.codePointAt(text, effectiveStart + offset)
                offset += Character.charCount(cp)
                if (cp != 0xFE0F) {
                    count++
                }
            }
            if (count < expectedNonFe0fCount) return null

            if (effectiveStart + offset < limit &&
                Character.codePointAt(text, effectiveStart + offset) == 0xFE0F
            ) {
                offset += Character.charCount(0xFE0F)
            }
            return text.subSequence(effectiveStart, effectiveStart + offset).toString()
        }

        val remainingLength = limit - effectiveStart
        if (remainingLength > 24) return null
        val candidate = text.subSequence(effectiveStart, limit).toString()
        return candidate.takeIf(::isPureEmojiSequence)
    }

    internal fun isPureEmojiSequence(text: String): Boolean {
        if (text.isEmpty() || !EmojiFontConfig.isEmojiText(text)) return false
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            index += Character.charCount(cp)
            if (Character.isWhitespace(cp) || cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code) {
                return false
            }
        }
        return true
    }

    fun isEmojiOrReactionContextName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.contains("emoji", ignoreCase = true) ||
            name.contains("reaction", ignoreCase = true)
    }

    fun isLottieClassName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return name.contains("lottie", ignoreCase = true)
    }

    fun isStockEmojiBitmapSize(
        width: Int,
        height: Int,
        allowLargeEmoji: Boolean = false
    ): Boolean {
        val maxDim = if (allowLargeEmoji) 512 else 192
        if (width !in 16..maxDim || height !in 16..maxDim) return false
        val diff = kotlin.math.abs(width - height)
        return diff <= maxOf(4, maxOf(width, height) / 8)
    }

    fun extractEmojiFromLabel(label: String?): String? {
        val trimmed = label?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        if (trimmed.length <= 24 && isPureEmojiSequence(trimmed)) return trimmed

        var index = 0
        while (index < trimmed.length) {
            val cp = trimmed.codePointAt(index)
            val charLen = Character.charCount(cp)
            val single = trimmed.substring(index, index + charLen)
            val isKeycapStart = (cp == '#'.code || cp == '*'.code || cp in '0'.code..'9'.code) &&
                index + charLen < trimmed.length &&
                (trimmed[index + charLen] == '\uFE0F' || trimmed[index + charLen] == '\u20E3')

            if (EmojiFontConfig.isEmojiText(single) || isKeycapStart) {
                var end = index + charLen
                while (end < trimmed.length) {
                    val nextCp = trimmed.codePointAt(end)
                    val nextLen = Character.charCount(nextCp)
                    when {
                        nextCp == 0xFE0F || nextCp == 0x20E3 ||
                            nextCp in 0x1F3FB..0x1F3FF ||
                            nextCp in 0xE0020..0xE007F -> {
                            end += nextLen
                        }

                        nextCp == 0x200D -> {
                            end += nextLen
                            if (end < trimmed.length) {
                                val joinedCp = trimmed.codePointAt(end)
                                end += Character.charCount(joinedCp)
                            }
                        }

                        cp in 0x1F1E6..0x1F1FF && nextCp in 0x1F1E6..0x1F1FF &&
                            end == index + charLen -> {
                            end += nextLen
                        }

                        else -> break
                    }
                }
                val cluster = trimmed.substring(index, end)
                if (EmojiFontConfig.isEmojiText(cluster)) return cluster
            }
            index += charLen
        }
        return null
    }

    private fun resolveAccessor(clazz: Class<*>): SequenceAccessor {
        synchronized(accessorCache) {
            accessorCache[clazz]?.let { return it }
        }

        val discovered = discoverAccessor(clazz)
        synchronized(accessorCache) {
            accessorCache[clazz] = discovered
        }
        return discovered
    }

    private fun discoverAccessor(clazz: Class<*>): SequenceAccessor {
        val fields = collectInstanceFields(clazz)

        val intArrayField = fields.firstOrNull { it.type == IntArray::class.java }
        if (intArrayField != null) {
            intArrayField.isAccessible = true
            return SequenceAccessor.IntArrayField(intArrayField)
        }

        val charSeqField = fields.firstOrNull { CharSequence::class.java.isAssignableFrom(it.type) }
        if (charSeqField != null) {
            charSeqField.isAccessible = true
            val intFields = fields.filter { it.type == Int::class.javaPrimitiveType }
            val offsetField = intFields.firstOrNull { !Modifier.isFinal(it.modifiers) }
            val limitField = intFields.firstOrNull { Modifier.isFinal(it.modifiers) }
            offsetField?.isAccessible = true
            limitField?.isAccessible = true
            return SequenceAccessor.CharSequenceFields(
                textField = charSeqField,
                offsetField = offsetField,
                limitField = limitField
            )
        }

        var cursor: Class<*>? = clazz
        while (cursor != null && cursor != Any::class.java) {
            val intArrayMethod = cursor.declaredMethods.firstOrNull {
                !Modifier.isStatic(it.modifiers) &&
                    it.parameterCount == 0 &&
                    it.returnType == IntArray::class.java
            }
            if (intArrayMethod != null) {
                intArrayMethod.isAccessible = true
                return SequenceAccessor.IntArrayMethod(intArrayMethod)
            }
            cursor = cursor.superclass
        }

        return SequenceAccessor.Unsupported
    }

    private fun collectInstanceFields(clazz: Class<*>): List<Field> {
        val fields = mutableListOf<Field>()
        var cursor: Class<*>? = clazz
        while (cursor != null && cursor != Any::class.java) {
            cursor.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .forEach(fields::add)
            cursor = cursor.superclass
        }
        return fields
    }
}
