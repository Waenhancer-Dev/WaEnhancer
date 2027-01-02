package com.wmods.wppenhacer.utils

import java.util.Locale

object EmojiFontConfig {

    const val KEY_MODE = "emoji_font_mode"
    const val KEY_IOS_PATH = "emoji_font_ios_path"
    const val KEY_CUSTOM_PATH = "emoji_font_custom_path"
    const val KEY_CUSTOM_NAME = "emoji_font_custom_name"
    const val KEY_REVISION = "emoji_font_revision"

    const val IOS_FONT_VERSION = "iOS 26.4 (Unicode 17.0)"
    const val PREVIEW_SAMPLE_EMOJIS = "😀 😂 😍 🥰 🔥 👍 ❤️ 🥹 🫠 🫶 🇮🇩"

    val IOS_FONT_DOWNLOAD_URLS = listOf(
        "https://raw.githubusercontent.com/Keinta15/Magisk-iOS-Emoji/v26.4/system/fonts/NotoColorEmoji.ttf",
        "https://raw.githubusercontent.com/Keinta15/Magisk-iOS-Emoji/main/system/fonts/NotoColorEmoji.ttf"
    )

    enum class Mode(val prefValue: String) {
        DEFAULT("default"),
        IOS("ios"),
        CUSTOM("custom");

        companion object {
            fun fromPrefValue(value: String?): Mode {
                return entries.firstOrNull { it.prefValue.equals(value, ignoreCase = true) }
                    ?: DEFAULT
            }
        }
    }

    data class ResolvedConfig(
        val mode: Mode,
        val activeFontPath: String?,
        val revision: String,
        val fallbackToSystemEmoji: Boolean
    ) {
        val usesCustomFont: Boolean
            get() = mode != Mode.DEFAULT && !activeFontPath.isNullOrBlank()

        val shouldHookEmojiSpan: Boolean
            get() = usesCustomFont || fallbackToSystemEmoji

        val cacheFingerprint: String
            get() = if (usesCustomFont) {
                "${mode.prefValue}|${activeFontPath.orEmpty()}|$revision"
            } else {
                ""
            }
    }

    fun resolve(
        modeValue: String?,
        iosPath: String?,
        customPath: String?,
        revision: String?,
        disableDefaultEmojis: Boolean
    ): ResolvedConfig {
        val mode = Mode.fromPrefValue(modeValue)
        val path = when (mode) {
            Mode.DEFAULT -> null
            Mode.IOS -> iosPath?.trim()?.takeIf { it.isNotEmpty() }
            Mode.CUSTOM -> customPath?.trim()?.takeIf { it.isNotEmpty() }
        }
        return ResolvedConfig(
            mode = mode,
            activeFontPath = path,
            revision = revision.orEmpty(),
            fallbackToSystemEmoji = disableDefaultEmojis
        )
    }

    fun isEmojiText(text: String): Boolean {
        if (text.isEmpty()) return false
        val cp = text.codePointAt(0)
        if (cp >= 0x1F000) return true
        if (cp in 0x2190..0x2BFF ||
            cp == 0x00A9 || cp == 0x00AE ||
            cp == 0x203C || cp == 0x2049 ||
            cp == 0x2122 || cp == 0x2139
        ) return true
        if (cp in 0x3030..0x303D || cp == 0x3297 || cp == 0x3299) return true
        return (cp == '#'.code || cp == '*'.code || cp in '0'.code..'9'.code) &&
            text.length > 1 && (text.contains('\uFE0F') || text.contains('\u20E3'))
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
