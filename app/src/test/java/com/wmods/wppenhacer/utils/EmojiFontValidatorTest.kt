package com.wmods.wppenhacer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

class EmojiFontValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun acceptsValidCbdtColorEmojiFont() {
        val file = createSyntheticFont(
            sfntVersion = 0x00010000,
            tables = listOf("CBDT", "CBLC", "GSUB", "cmap", "head"),
            totalSize = 128 * 1024
        )
        val result = EmojiFontValidator.validate(file)
        assertTrue(result is EmojiFontValidator.ValidationResult.Valid)
        val valid = result as EmojiFontValidator.ValidationResult.Valid
        assertEquals(EmojiFontValidator.ColorFormat.CBDT, valid.colorFormat)
        assertEquals(128L * 1024L, valid.fileSize)
        assertTrue("CBDT" in valid.tables && "CBLC" in valid.tables)
    }

    @Test
    fun acceptsValidColrAndSbixColorEmojiFonts() {
        val colrFile = createSyntheticFont(
            sfntVersion = 0x00010000,
            tables = listOf("COLR", "CPAL", "cmap", "head"),
            totalSize = 80 * 1024
        )
        val colrResult = EmojiFontValidator.validate(colrFile) as EmojiFontValidator.ValidationResult.Valid
        assertEquals(EmojiFontValidator.ColorFormat.COLR, colrResult.colorFormat)

        val sbixFile = createSyntheticFont(
            sfntVersion = 0x00010000,
            tables = listOf("sbix", "cmap", "head"),
            totalSize = 80 * 1024
        )
        val sbixResult = EmojiFontValidator.validate(sbixFile) as EmojiFontValidator.ValidationResult.Valid
        assertEquals(EmojiFontValidator.ColorFormat.SBIX, sbixResult.colorFormat)
    }

    @Test
    fun rejectsRegularNonColorFont() {
        val file = createSyntheticFont(
            sfntVersion = 0x00010000,
            tables = listOf("cmap", "glyf", "head", "loca"),
            totalSize = 80 * 1024
        )
        val result = EmojiFontValidator.validate(file)
        assertEquals(
            EmojiFontValidator.ValidationResult.Invalid(EmojiFontValidator.InvalidReason.NO_COLOR_EMOJI_TABLE),
            result
        )
    }

    @Test
    fun rejectsNonFontHtmlOrZipPayload() {
        val htmlFile = tempFolder.newFile("not_a_font.ttf")
        htmlFile.writeBytes("<html>404 Not Found</html>".repeat(4000).toByteArray())
        val result = EmojiFontValidator.validate(htmlFile)
        assertEquals(
            EmojiFontValidator.ValidationResult.Invalid(EmojiFontValidator.InvalidReason.INVALID_HEADER),
            result
        )
    }

    @Test
    fun rejectsTruncatedTableOutsideFileBounds() {
        val file = createSyntheticFont(
            sfntVersion = 0x00010000,
            tables = listOf("CBDT", "CBLC", "cmap", "head"),
            totalSize = 80 * 1024,
            overrideTableLength = 999_999
        )
        val result = EmojiFontValidator.validate(file)
        assertEquals(
            EmojiFontValidator.ValidationResult.Invalid(EmojiFontValidator.InvalidReason.TRUNCATED_TABLE),
            result
        )
    }

    @Test
    fun rejectsMissingOrTooSmallFiles() {
        val missing = File(tempFolder.root, "missing.ttf")
        assertEquals(
            EmojiFontValidator.ValidationResult.Invalid(EmojiFontValidator.InvalidReason.FILE_MISSING),
            EmojiFontValidator.validate(missing)
        )

        val tiny = tempFolder.newFile("tiny.ttf")
        tiny.writeBytes(ByteArray(1024))
        assertEquals(
            EmojiFontValidator.ValidationResult.Invalid(EmojiFontValidator.InvalidReason.FILE_TOO_SMALL),
            EmojiFontValidator.validate(tiny)
        )
    }

    private fun createSyntheticFont(
        sfntVersion: Int,
        tables: List<String>,
        totalSize: Int,
        overrideTableLength: Int? = null
    ): File {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            dos.writeInt(sfntVersion)
            dos.writeShort(tables.size)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)

            var currentOffset = 12 + tables.size * 16
            for (tag in tables) {
                dos.writeBytes(tag.padEnd(4, ' ').substring(0, 4))
                dos.writeInt(0)
                dos.writeInt(currentOffset)
                val length = overrideTableLength ?: 64
                dos.writeInt(length)
                currentOffset += 64
            }
        }
        val headerBytes = out.toByteArray()
        val fullBytes = ByteArray(totalSize)
        System.arraycopy(headerBytes, 0, fullBytes, 0, headerBytes.size)

        val file = tempFolder.newFile("font_${System.nanoTime()}.ttf")
        file.writeBytes(fullBytes)
        return file
    }
}
