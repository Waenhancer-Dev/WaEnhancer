package com.wmods.wppenhacer.utils

import java.io.File
import java.io.FileInputStream

object EmojiFontValidator {

    const val MIN_FONT_BYTES = 64L * 1024L
    const val MAX_FONT_BYTES = 200L * 1024L * 1024L

    private const val SFNT_TRUETYPE = 0x00010000
    private const val SFNT_OTTO = 0x4F54544F
    private const val SFNT_TRUE = 0x74727565
    private const val HEADER_BYTES = 12
    private const val RECORD_BYTES = 16
    private const val MAX_TABLES = 256

    enum class ColorFormat {
        CBDT,
        COLR,
        SBIX,
        NONE
    }

    enum class InvalidReason {
        FILE_MISSING,
        FILE_TOO_SMALL,
        FILE_TOO_LARGE,
        INVALID_HEADER,
        TRUNCATED_TABLE,
        MISSING_REQUIRED_TABLES,
        NO_COLOR_EMOJI_TABLE,
        IO_ERROR
    }

    sealed class ValidationResult {
        data class Valid(
            val colorFormat: ColorFormat,
            val fileSize: Long,
            val tables: Set<String>
        ) : ValidationResult()

        data class Invalid(val reason: InvalidReason) : ValidationResult()
    }

    fun validate(
        file: File,
        minBytes: Long = MIN_FONT_BYTES,
        maxBytes: Long = MAX_FONT_BYTES
    ): ValidationResult {
        if (!file.exists() || !file.isFile) {
            return ValidationResult.Invalid(InvalidReason.FILE_MISSING)
        }
        val fileSize = file.length()
        if (fileSize < minBytes) {
            return ValidationResult.Invalid(InvalidReason.FILE_TOO_SMALL)
        }
        if (fileSize > maxBytes) {
            return ValidationResult.Invalid(InvalidReason.FILE_TOO_LARGE)
        }

        val maxHeaderSize = minOf(fileSize, (HEADER_BYTES + MAX_TABLES * RECORD_BYTES).toLong()).toInt()
        val header = ByteArray(maxHeaderSize)
        val bytesRead = try {
            FileInputStream(file).use { input ->
                var offset = 0
                while (offset < header.size) {
                    val read = input.read(header, offset, header.size - offset)
                    if (read <= 0) break
                    offset += read
                }
                offset
            }
        } catch (_: Exception) {
            return ValidationResult.Invalid(InvalidReason.IO_ERROR)
        }

        return validateHeaderBytes(header, bytesRead, fileSize)
    }

    internal fun validateHeaderBytes(
        header: ByteArray,
        bytesRead: Int,
        fileSize: Long
    ): ValidationResult {
        if (bytesRead < HEADER_BYTES) {
            return ValidationResult.Invalid(InvalidReason.INVALID_HEADER)
        }

        val sfntVersion = readInt32BE(header, 0)
        if (sfntVersion != SFNT_TRUETYPE && sfntVersion != SFNT_OTTO && sfntVersion != SFNT_TRUE) {
            return ValidationResult.Invalid(InvalidReason.INVALID_HEADER)
        }

        val numTables = readUInt16BE(header, 4)
        if (numTables !in 1..MAX_TABLES) {
            return ValidationResult.Invalid(InvalidReason.INVALID_HEADER)
        }

        val requiredDirectoryBytes = HEADER_BYTES + numTables * RECORD_BYTES
        if (bytesRead < requiredDirectoryBytes || fileSize < requiredDirectoryBytes.toLong()) {
            return ValidationResult.Invalid(InvalidReason.INVALID_HEADER)
        }

        val tables = LinkedHashSet<String>(numTables)
        for (index in 0 until numTables) {
            val offset = HEADER_BYTES + index * RECORD_BYTES
            val tag = String(header, offset, 4, Charsets.US_ASCII)
            val tableOffset = readUInt32BE(header, offset + 8)
            val tableLength = readUInt32BE(header, offset + 12)
            if (tableOffset > fileSize || tableLength > fileSize - tableOffset) {
                return ValidationResult.Invalid(InvalidReason.TRUNCATED_TABLE)
            }
            tables.add(tag)
        }

        if ("head" !in tables || "cmap" !in tables) {
            return ValidationResult.Invalid(InvalidReason.MISSING_REQUIRED_TABLES)
        }

        val colorFormat = when {
            "CBDT" in tables && "CBLC" in tables -> ColorFormat.CBDT
            "COLR" in tables && "CPAL" in tables -> ColorFormat.COLR
            "sbix" in tables -> ColorFormat.SBIX
            else -> ColorFormat.NONE
        }

        if (colorFormat == ColorFormat.NONE) {
            return ValidationResult.Invalid(InvalidReason.NO_COLOR_EMOJI_TABLE)
        }

        return ValidationResult.Valid(
            colorFormat = colorFormat,
            fileSize = fileSize,
            tables = tables
        )
    }

    private fun readUInt16BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or
            (data[offset + 1].toInt() and 0xFF)
    }

    private fun readInt32BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt32BE(data: ByteArray, offset: Int): Long {
        return readInt32BE(data, offset).toLong() and 0xFFFFFFFFL
    }
}
