package com.wmods.wppenhacer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiSequenceExtractorTest {

    private class FakeCodePointSequence(
        @Suppress("unused") var cursor: Int = 0,
        @Suppress("unused") val codePoints: IntArray
    )

    private class FakeCharSequenceEmoji(
        @Suppress("unused") var offset: Int,
        @Suppress("unused") val limit: Int,
        @Suppress("unused") val text: CharSequence
    )

    private class FakeMethodBackedSequence(private val values: IntArray) {
        @Suppress("unused")
        fun toCodePoints(): IntArray = values
    }

    @Test
    fun extractsFromIntArrayBackedSequence() {
        val grinning = FakeCodePointSequence(codePoints = intArrayOf(0x1F60A))
        assertEquals("😊", EmojiSequenceExtractor.extractEmojiText(grinning, -1L))

        val prayerSkinTone = FakeCodePointSequence(codePoints = intArrayOf(0x1F64F, 0x1F3FD))
        assertEquals("🙏🏽", EmojiSequenceExtractor.extractEmojiText(prayerSkinTone, 0x12L))

        val indonesiaFlag = FakeCodePointSequence(codePoints = intArrayOf(0x1F1EE, 0x1F1E9))
        assertEquals("🇮🇩", EmojiSequenceExtractor.extractEmojiText(indonesiaFlag, -1L))
    }

    @Test
    fun extractsFromCharSequenceUsingEmojiIdLengthBits() {
        val message = "Halo 😊🙏 dunia"
        val firstEmoji = FakeCharSequenceEmoji(offset = 5, limit = message.length, text = message)
        assertEquals("😊", EmojiSequenceExtractor.extractEmojiText(firstEmoji, 1L))

        val heartMessage = "Hi ❤️ ok"
        val heartSeq = FakeCharSequenceEmoji(offset = 3, limit = heartMessage.length, text = heartMessage)
        // emojiId & 0xF == 1 counts U+2764 and includes trailing U+FE0F
        assertEquals("❤️", EmojiSequenceExtractor.extractEmojiText(heartSeq, 1L))

        val zwjMessage = "Look 👁️‍🗨️!"
        val zwjSeq = FakeCharSequenceEmoji(offset = 5, limit = zwjMessage.length, text = zwjMessage)
        // U+1F441 (1), U+FE0F (skip), U+200D (2), U+1F5E8 (3), trailing U+FE0F
        assertEquals("👁️‍🗨️", EmojiSequenceExtractor.extractEmojiText(zwjSeq, 3L))
    }

    @Test
    fun extractsSingleEmojiWithoutIdAndRejectsPlainSentenceWithoutId() {
        val singleHeart = FakeCharSequenceEmoji(offset = 0, limit = "❤️".length, text = "❤️")
        assertEquals("❤️", EmojiSequenceExtractor.extractEmojiText(singleHeart, -1L))

        val mixedSentence = FakeCharSequenceEmoji(offset = 0, limit = "😊 hello".length, text = "😊 hello")
        assertNull(EmojiSequenceExtractor.extractEmojiText(mixedSentence, -1L))
    }

    @Test
    fun rejectsNonEmojiCodePoints() {
        val plainAscii = FakeCodePointSequence(codePoints = intArrayOf('A'.code))
        assertNull(EmojiSequenceExtractor.extractEmojiText(plainAscii, -1L))
    }

    @Test
    fun fallsBackToZeroArgIntArrayMethod() {
        val wrapped = FakeMethodBackedSequence(intArrayOf(0x1F525))
        assertEquals("🔥", EmojiSequenceExtractor.extractEmojiText(wrapped, -1L))
    }

    @Test
    fun detectsEmojiAndReactionContextNames() {
        assertTrue(EmojiSequenceExtractor.isEmojiOrReactionContextName("com.whatsapp.emoji.EmojiContainerView"))
        assertTrue(EmojiSequenceExtractor.isEmojiOrReactionContextName("com.whatsapp.emoji.search.EmojiSearchKeyboardContainer"))
        assertTrue(EmojiSequenceExtractor.isEmojiOrReactionContextName("emoji_image"))
        assertTrue(EmojiSequenceExtractor.isEmojiOrReactionContextName("reaction_tray_item"))

        assertFalse(EmojiSequenceExtractor.isEmojiOrReactionContextName(null))
        assertFalse(EmojiSequenceExtractor.isEmojiOrReactionContextName("contact_photo"))
        assertFalse(EmojiSequenceExtractor.isEmojiOrReactionContextName("com.whatsapp.WaImageView"))
    }

    @Test
    fun validatesStockEmojiBitmapDimensions() {
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(64, 64))
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(72, 72))
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(128, 128))
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(64, 62))
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(256, 256, allowLargeEmoji = true))
        assertTrue(EmojiSequenceExtractor.isStockEmojiBitmapSize(512, 512, allowLargeEmoji = true))

        assertFalse(EmojiSequenceExtractor.isStockEmojiBitmapSize(8, 8))
        assertFalse(EmojiSequenceExtractor.isStockEmojiBitmapSize(512, 512))
        assertFalse(EmojiSequenceExtractor.isStockEmojiBitmapSize(160, 48))
        assertFalse(EmojiSequenceExtractor.isStockEmojiBitmapSize(600, 600, allowLargeEmoji = true))
    }

    @Test
    fun extractsEmojiFromLocalizedReactionLabels() {
        assertEquals("😂", EmojiSequenceExtractor.extractEmojiFromLabel("😂"))
        assertEquals("😍", EmojiSequenceExtractor.extractEmojiFromLabel("Balas dengan 😍"))
        assertEquals("🙏🏽", EmojiSequenceExtractor.extractEmojiFromLabel("React with 🙏🏽"))
        assertEquals("🇮🇩", EmojiSequenceExtractor.extractEmojiFromLabel("Bendera 🇮🇩"))
        assertEquals("👁️‍🗨️", EmojiSequenceExtractor.extractEmojiFromLabel("Icon 👁️‍🗨️ here"))
        assertEquals("1️⃣", EmojiSequenceExtractor.extractEmojiFromLabel("Number 1️⃣"))
        assertNull(EmojiSequenceExtractor.extractEmojiFromLabel("Budi Santoso"))
        assertNull(EmojiSequenceExtractor.extractEmojiFromLabel(""))
    }

    @Test
    fun extractsConsumedSingleEmojiCharSequenceAndDetectsLottieNames() {
        val consumedSingle = FakeCharSequenceEmoji(offset = 2, limit = 2, text = "🤔")
        assertEquals("🤔", EmojiSequenceExtractor.extractEmojiText(consumedSingle, 1L))

        val consumedSentence = FakeCharSequenceEmoji(offset = 10, limit = 10, text = "Halo 🤔 ok!")
        assertNull(EmojiSequenceExtractor.extractEmojiText(consumedSentence, 1L))

        assertTrue(EmojiSequenceExtractor.isLottieClassName("com.airbnb.lottie.LottieAnimationView"))
        assertTrue(EmojiSequenceExtractor.isLottieClassName("com.airbnb.lottie.LottieDrawable"))
        assertFalse(EmojiSequenceExtractor.isLottieClassName("com.whatsapp.WaImageView"))
        assertFalse(EmojiSequenceExtractor.isLottieClassName(null))
    }
}
