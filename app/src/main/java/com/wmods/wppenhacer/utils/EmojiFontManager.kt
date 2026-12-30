package com.wmods.wppenhacer.utils

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object EmojiFontManager {

    private const val EMOJI_FONTS_DIR = "emoji_fonts"
    private const val IOS_FONT_FILE = "ios_emoji.ttf"
    private const val CUSTOM_FONT_FILE = "custom_emoji.ttf"
    private const val IOS_STAGING_FILE = ".ios_emoji.tmp"
    private const val CUSTOM_STAGING_FILE = ".custom_emoji.tmp"
    private const val IO_BUFFER_SIZE = 16 * 1024
    private const val PROGRESS_NOTIFY_STEP_BYTES = 128L * 1024L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    enum class ErrorCode {
        CANCELLED,
        NETWORK_ERROR,
        INVALID_FONT_HEADER,
        NOT_COLOR_EMOJI_FONT,
        FILE_TOO_SMALL,
        FILE_TOO_LARGE,
        TYPEFACE_LOAD_FAILED,
        IO_ERROR
    }

    data class FontStatus(
        val exists: Boolean,
        val file: File,
        val fileSize: Long,
        val displayName: String?
    )

    sealed class OperationResult {
        data class Success(
            val file: File,
            val colorFormat: EmojiFontValidator.ColorFormat,
            val displayName: String
        ) : OperationResult()

        data class Failure(
            val errorCode: ErrorCode,
            val detail: String? = null
        ) : OperationResult()
    }

    class DownloadController {
        @Volatile
        internal var activeCall: Call? = null
        internal val cancelled = AtomicBoolean(false)

        fun isCancelled(): Boolean = cancelled.get()

        fun cancel() {
            cancelled.set(true)
            activeCall?.cancel()
        }
    }

    fun getFontsDirectory(context: Context): File {
        val dir = File(context.applicationContext.filesDir, EMOJI_FONTS_DIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getIosFontFile(context: Context): File = File(getFontsDirectory(context), IOS_FONT_FILE)

    fun getCustomFontFile(context: Context): File = File(getFontsDirectory(context), CUSTOM_FONT_FILE)

    fun getActiveMode(context: Context): EmojiFontConfig.Mode {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return EmojiFontConfig.Mode.fromPrefValue(
            prefs.getString(EmojiFontConfig.KEY_MODE, EmojiFontConfig.Mode.DEFAULT.prefValue)
        )
    }

    fun getIosFontStatus(context: Context): FontStatus {
        val file = getIosFontFile(context)
        val exists = file.isFile && file.length() >= EmojiFontValidator.MIN_FONT_BYTES
        return FontStatus(
            exists = exists,
            file = file,
            fileSize = if (exists) file.length() else 0L,
            displayName = if (exists) EmojiFontConfig.IOS_FONT_VERSION else null
        )
    }

    fun getCustomFontStatus(context: Context): FontStatus {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val storedPath = prefs.getString(EmojiFontConfig.KEY_CUSTOM_PATH, null)
        val file = storedPath?.takeIf { it.isNotBlank() }?.let(::File) ?: getCustomFontFile(context)
        val exists = file.isFile && file.length() >= EmojiFontValidator.MIN_FONT_BYTES
        val name = prefs.getString(EmojiFontConfig.KEY_CUSTOM_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: file.name
        return FontStatus(
            exists = exists,
            file = file,
            fileSize = if (exists) file.length() else 0L,
            displayName = if (exists) name else null
        )
    }

    fun getActiveFontFile(context: Context): File? {
        return when (getActiveMode(context)) {
            EmojiFontConfig.Mode.DEFAULT -> null
            EmojiFontConfig.Mode.IOS -> getIosFontStatus(context).takeIf { it.exists }?.file
            EmojiFontConfig.Mode.CUSTOM -> getCustomFontStatus(context).takeIf { it.exists }?.file
        }
    }

    fun setMode(context: Context, mode: EmojiFontConfig.Mode) {
        val appContext = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit(commit = true) {
            putString(EmojiFontConfig.KEY_MODE, mode.prefValue)
            when (mode) {
                EmojiFontConfig.Mode.IOS -> {
                    val iosFile = getIosFontFile(appContext)
                    if (iosFile.isFile) {
                        putString(EmojiFontConfig.KEY_IOS_PATH, iosFile.absolutePath)
                    }
                }

                EmojiFontConfig.Mode.CUSTOM -> {
                    val customFile = getCustomFontStatus(appContext).file
                    if (customFile.isFile) {
                        putString(EmojiFontConfig.KEY_CUSTOM_PATH, customFile.absolutePath)
                    }
                }

                EmojiFontConfig.Mode.DEFAULT -> Unit
            }
            putString(EmojiFontConfig.KEY_REVISION, System.currentTimeMillis().toString())
        }
    }

    fun deleteIosFont(context: Context) {
        val appContext = context.applicationContext
        val file = getIosFontFile(appContext)
        if (file.exists()) {
            file.delete()
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit(commit = true) {
            remove(EmojiFontConfig.KEY_IOS_PATH)
            if (getActiveMode(appContext) == EmojiFontConfig.Mode.IOS) {
                putString(EmojiFontConfig.KEY_MODE, EmojiFontConfig.Mode.DEFAULT.prefValue)
            }
            putString(EmojiFontConfig.KEY_REVISION, System.currentTimeMillis().toString())
        }
    }

    fun deleteCustomFont(context: Context) {
        val appContext = context.applicationContext
        val status = getCustomFontStatus(appContext)
        if (status.file.exists() && status.file.parentFile == getFontsDirectory(appContext)) {
            status.file.delete()
        }
        val defaultCustom = getCustomFontFile(appContext)
        if (defaultCustom.exists()) {
            defaultCustom.delete()
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit(commit = true) {
            remove(EmojiFontConfig.KEY_CUSTOM_PATH)
            remove(EmojiFontConfig.KEY_CUSTOM_NAME)
            if (getActiveMode(appContext) == EmojiFontConfig.Mode.CUSTOM) {
                putString(EmojiFontConfig.KEY_MODE, EmojiFontConfig.Mode.DEFAULT.prefValue)
            }
            putString(EmojiFontConfig.KEY_REVISION, System.currentTimeMillis().toString())
        }
    }

    fun downloadIosFont(
        context: Context,
        controller: DownloadController,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit
    ): OperationResult {
        val appContext = context.applicationContext
        val dir = getFontsDirectory(appContext)
        val targetFile = getIosFontFile(appContext)
        val stagingFile = File(dir, IOS_STAGING_FILE)

        var lastFailure: OperationResult.Failure? = null

        for (url in EmojiFontConfig.IOS_FONT_DOWNLOAD_URLS) {
            if (controller.isCancelled()) {
                stagingFile.delete()
                return OperationResult.Failure(ErrorCode.CANCELLED)
            }

            try {
                if (stagingFile.exists()) stagingFile.delete()

                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "WaEnhancer-Android")
                    .build()

                val call = httpClient.newCall(request)
                controller.activeCall = call

                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        lastFailure = OperationResult.Failure(
                            ErrorCode.NETWORK_ERROR,
                            "HTTP ${response.code}"
                        )
                        return@use
                    }

                    val body = response.body
                    val contentLength = body.contentLength()
                    if (contentLength > EmojiFontValidator.MAX_FONT_BYTES) {
                        lastFailure = OperationResult.Failure(ErrorCode.FILE_TOO_LARGE)
                        return@use
                    }

                    var downloaded = 0L
                    var lastReportedBytes = 0L
                    var lastReportedPercent = -1

                    body.byteStream().use { input ->
                        FileOutputStream(stagingFile).use { output ->
                            val buffer = ByteArray(IO_BUFFER_SIZE)
                            while (true) {
                                if (controller.isCancelled()) {
                                    return OperationResult.Failure(ErrorCode.CANCELLED)
                                }
                                val read = input.read(buffer)
                                if (read == -1) break
                                downloaded += read
                                if (downloaded > EmojiFontValidator.MAX_FONT_BYTES) {
                                    return OperationResult.Failure(ErrorCode.FILE_TOO_LARGE)
                                }
                                output.write(buffer, 0, read)

                                val percent = if (contentLength > 0L) {
                                    ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                                } else {
                                    -1
                                }
                                if (downloaded - lastReportedBytes >= PROGRESS_NOTIFY_STEP_BYTES ||
                                    (percent >= 0 && percent != lastReportedPercent)
                                ) {
                                    lastReportedBytes = downloaded
                                    lastReportedPercent = percent
                                    onProgress(downloaded, contentLength, percent)
                                }
                            }
                            output.flush()
                        }
                    }

                    onProgress(downloaded, if (contentLength > 0L) contentLength else downloaded, 100)

                    val validation = EmojiFontValidator.validate(stagingFile)
                    if (validation !is EmojiFontValidator.ValidationResult.Valid) {
                        val reason = (validation as EmojiFontValidator.ValidationResult.Invalid).reason
                        lastFailure = OperationResult.Failure(mapInvalidReason(reason))
                        return@use
                    }

                    if (loadPreviewTypeface(stagingFile) == null) {
                        lastFailure = OperationResult.Failure(ErrorCode.TYPEFACE_LOAD_FAILED)
                        return@use
                    }

                    moveIntoPlace(stagingFile, targetFile)

                    val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
                    prefs.edit(commit = true) {
                        putString(EmojiFontConfig.KEY_IOS_PATH, targetFile.absolutePath)
                        putString(EmojiFontConfig.KEY_MODE, EmojiFontConfig.Mode.IOS.prefValue)
                        putString(EmojiFontConfig.KEY_REVISION, System.currentTimeMillis().toString())
                    }

                    return OperationResult.Success(
                        file = targetFile,
                        colorFormat = validation.colorFormat,
                        displayName = EmojiFontConfig.IOS_FONT_VERSION
                    )
                }
            } catch (e: IOException) {
                if (controller.isCancelled()) {
                    return OperationResult.Failure(ErrorCode.CANCELLED)
                }
                lastFailure = OperationResult.Failure(ErrorCode.NETWORK_ERROR, e.message)
            } catch (e: Exception) {
                if (controller.isCancelled()) {
                    return OperationResult.Failure(ErrorCode.CANCELLED)
                }
                lastFailure = OperationResult.Failure(ErrorCode.IO_ERROR, e.message)
            } finally {
                controller.activeCall = null
                if (stagingFile.exists()) {
                    stagingFile.delete()
                }
            }
        }

        return lastFailure ?: OperationResult.Failure(ErrorCode.NETWORK_ERROR)
    }

    fun importCustomFont(context: Context, uri: Uri): OperationResult {
        val appContext = context.applicationContext
        val dir = getFontsDirectory(appContext)
        val targetFile = getCustomFontFile(appContext)
        val stagingFile = File(dir, CUSTOM_STAGING_FILE)

        return try {
            if (stagingFile.exists()) stagingFile.delete()
            val displayName = queryDisplayName(appContext, uri) ?: CUSTOM_FONT_FILE

            val inputStream = appContext.contentResolver.openInputStream(uri)
                ?: return OperationResult.Failure(ErrorCode.IO_ERROR, "Unable to open selected file")

            inputStream.use { input ->
                FileOutputStream(stagingFile).use { output ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > EmojiFontValidator.MAX_FONT_BYTES) {
                            return OperationResult.Failure(ErrorCode.FILE_TOO_LARGE)
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }

            val validation = EmojiFontValidator.validate(stagingFile)
            if (validation !is EmojiFontValidator.ValidationResult.Valid) {
                val reason = (validation as EmojiFontValidator.ValidationResult.Invalid).reason
                return OperationResult.Failure(mapInvalidReason(reason))
            }

            if (loadPreviewTypeface(stagingFile) == null) {
                return OperationResult.Failure(ErrorCode.TYPEFACE_LOAD_FAILED)
            }

            moveIntoPlace(stagingFile, targetFile)

            val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
            prefs.edit(commit = true) {
                putString(EmojiFontConfig.KEY_CUSTOM_PATH, targetFile.absolutePath)
                putString(EmojiFontConfig.KEY_CUSTOM_NAME, displayName)
                putString(EmojiFontConfig.KEY_MODE, EmojiFontConfig.Mode.CUSTOM.prefValue)
                putString(EmojiFontConfig.KEY_REVISION, System.currentTimeMillis().toString())
            }

            OperationResult.Success(
                file = targetFile,
                colorFormat = validation.colorFormat,
                displayName = displayName
            )
        } catch (e: Exception) {
            OperationResult.Failure(ErrorCode.IO_ERROR, e.message)
        } finally {
            if (stagingFile.exists()) {
                stagingFile.delete()
            }
        }
    }

    fun loadPreviewTypeface(file: File?): Typeface? {
        if (file == null || !file.isFile) return null
        return runCatching {
            val typeface = Typeface.createFromFile(file)
            if (typeface != null && typeface != Typeface.DEFAULT) typeface else null
        }.getOrNull()
    }

    private fun moveIntoPlace(source: File, destination: File) {
        if (destination.exists()) {
            destination.delete()
        }
        if (!source.renameTo(destination)) {
            source.copyTo(destination, overwrite = true)
            source.delete()
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun mapInvalidReason(reason: EmojiFontValidator.InvalidReason): ErrorCode {
        return when (reason) {
            EmojiFontValidator.InvalidReason.FILE_TOO_SMALL -> ErrorCode.FILE_TOO_SMALL
            EmojiFontValidator.InvalidReason.FILE_TOO_LARGE -> ErrorCode.FILE_TOO_LARGE
            EmojiFontValidator.InvalidReason.NO_COLOR_EMOJI_TABLE -> ErrorCode.NOT_COLOR_EMOJI_FONT
            EmojiFontValidator.InvalidReason.INVALID_HEADER,
            EmojiFontValidator.InvalidReason.TRUNCATED_TABLE,
            EmojiFontValidator.InvalidReason.MISSING_REQUIRED_TABLES -> ErrorCode.INVALID_FONT_HEADER

            EmojiFontValidator.InvalidReason.FILE_MISSING,
            EmojiFontValidator.InvalidReason.IO_ERROR -> ErrorCode.IO_ERROR
        }
    }
}
