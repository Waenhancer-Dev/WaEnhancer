package com.wmods.wppenhacer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiFontConfigTest {

    @Test
    fun defaultModeRespectsDisableDefaultEmojisFlag() {
        val disabled = EmojiFontConfig.resolve(
            modeValue = "default",
            iosPath = "/data/ios_emoji.ttf",
            customPath = "/data/custom_emoji.ttf",
            revision = "1",
            disableDefaultEmojis = false
        )
        assertEquals(EmojiFontConfig.Mode.DEFAULT, disabled.mode)
        assertNull(disabled.activeFontPath)
        assertFalse(disabled.usesCustomFont)
        assertFalse(disabled.shouldHookEmojiSpan)
        assertEquals("", disabled.cacheFingerprint)

        val systemFallback = EmojiFontConfig.resolve(
            modeValue = null,
            iosPath = null,
            customPath = null,
            revision = null,
            disableDefaultEmojis = true
        )
        assertEquals(EmojiFontConfig.Mode.DEFAULT, systemFallback.mode)
        assertFalse(systemFallback.usesCustomFont)
        assertTrue(systemFallback.shouldHookEmojiSpan)
        assertTrue(systemFallback.fallbackToSystemEmoji)
    }

    @Test
    fun iosModeActivatesHookEvenWithoutDisableDefaultEmojis() {
        val config = EmojiFontConfig.resolve(
            modeValue = "ios",
            iosPath = "/data/user/0/com.wmods.wppenhacer/files/emoji_fonts/ios_emoji.ttf",
            customPath = "/data/other.ttf",
            revision = "12345",
            disableDefaultEmojis = false
        )
        assertEquals(EmojiFontConfig.Mode.IOS, config.mode)
        assertEquals(
            "/data/user/0/com.wmods.wppenhacer/files/emoji_fonts/ios_emoji.ttf",
            config.activeFontPath
        )
        assertTrue(config.usesCustomFont)
        assertTrue(config.shouldHookEmojiSpan)
        assertFalse(config.fallbackToSystemEmoji)
        assertEquals(
            "ios|/data/user/0/com.wmods.wppenhacer/files/emoji_fonts/ios_emoji.ttf|12345",
            config.cacheFingerprint
        )
    }

    @Test
    fun customModeRequiresNonBlankPathToUseCustomFont() {
        val missingPath = EmojiFontConfig.resolve(
            modeValue = "custom",
            iosPath = "/data/ios_emoji.ttf",
            customPath = "   ",
            revision = "1",
            disableDefaultEmojis = false
        )
        assertEquals(EmojiFontConfig.Mode.CUSTOM, missingPath.mode)
        assertNull(missingPath.activeFontPath)
        assertFalse(missingPath.usesCustomFont)
        assertFalse(missingPath.shouldHookEmojiSpan)

        val validCustom = EmojiFontConfig.resolve(
            modeValue = "custom",
            iosPath = "/data/ios_emoji.ttf",
            customPath = "/data/custom_emoji.ttf",
            revision = "99",
            disableDefaultEmojis = false
        )
        assertEquals("/data/custom_emoji.ttf", validCustom.activeFontPath)
        assertTrue(validCustom.usesCustomFont)
        assertTrue(validCustom.shouldHookEmojiSpan)
        assertEquals("custom|/data/custom_emoji.ttf|99", validCustom.cacheFingerprint)
    }

    @Test
    fun isEmojiTextMatchesModernAndSymbolEmojisAndRejectsPlainText() {
        assertTrue(EmojiFontConfig.isEmojiText("😀"))
        assertTrue(EmojiFontConfig.isEmojiText("🥹"))
        assertTrue(EmojiFontConfig.isEmojiText("🇮🇩"))
        assertTrue(EmojiFontConfig.isEmojiText("❤️"))
        assertTrue(EmojiFontConfig.isEmojiText("™️"))
        assertTrue(EmojiFontConfig.isEmojiText("ℹ️"))
        assertTrue(EmojiFontConfig.isEmojiText("1️⃣"))
        assertTrue(EmojiFontConfig.isEmojiText("#️⃣"))

        assertFalse(EmojiFontConfig.isEmojiText(""))
        assertFalse(EmojiFontConfig.isEmojiText(" "))
        assertFalse(EmojiFontConfig.isEmojiText("A"))
        assertFalse(EmojiFontConfig.isEmojiText("1"))
        assertFalse(EmojiFontConfig.isEmojiText("\uFFFC"))
    }

    @Test
    fun formatFileSizeFormatsBytesKilobytesAndMegabytes() {
        assertEquals("0 B", EmojiFontConfig.formatFileSize(0))
        assertEquals("512.0 KB", EmojiFontConfig.formatFileSize(512L * 1024L))
        assertEquals("33.7 MB", EmojiFontConfig.formatFileSize(35_321_980L))
    }
}
