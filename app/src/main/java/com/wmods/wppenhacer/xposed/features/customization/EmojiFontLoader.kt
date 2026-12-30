package com.wmods.wppenhacer.xposed.features.customization

import android.content.Context
import android.graphics.Typeface
import com.wmods.wppenhacer.utils.EmojiFontConfig
import com.wmods.wppenhacer.utils.EmojiFontValidator
import com.wmods.wppenhacer.xposed.core.WppCore
import com.wmods.wppenhacer.xposed.utils.YukiLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object EmojiFontLoader {

    private const val CACHE_DIR_NAME = "wae_emoji_fonts"
    private const val ACTIVE_FONT_FILE = "active_emoji.ttf"
    private const val STAGING_FONT_FILE = "active_emoji.tmp"
    private const val PRIV_KEY_FINGERPRINT = "wae_emoji_font_fingerprint"
    private const val RETRY_COOLDOWN_MS = 3_000L
    private const val MAX_RETRY_ATTEMPTS = 5
    private const val COPY_BUFFER_SIZE = 16 * 1024

    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WAE-EmojiFontSync").apply { isDaemon = true }
    }

    @Volatile
    private var cachedTypeface: Typeface? = null

    @Volatile
    private var activeConfig: EmojiFontConfig.ResolvedConfig? = null

    @Volatile
    private var lastAttemptTimeMs: Long = 0L

    private val syncInProgress = AtomicBoolean(false)
    private val retryAttempts = AtomicInteger(0)

    fun loadInitial(context: Context, config: EmojiFontConfig.ResolvedConfig): Typeface? {
        activeConfig = config
        retryAttempts.set(0)
        lastAttemptTimeMs = 0L

        if (!config.usesCustomFont) {
            cachedTypeface = null
            return null
        }

        val loaded = syncAndLoad(context, config)
        cachedTypeface = loaded
        if (loaded == null) {
            lastAttemptTimeMs = System.currentTimeMillis()
        }
        return loaded
    }

    fun getTypeface(context: Context): Typeface? {
        val current = cachedTypeface
        if (current != null) return current

        val config = activeConfig ?: return null
        if (!config.usesCustomFont) return null
        if (retryAttempts.get() >= MAX_RETRY_ATTEMPTS) return null

        val now = System.currentTimeMillis()
        if (now - lastAttemptTimeMs < RETRY_COOLDOWN_MS) return null

        if (syncInProgress.compareAndSet(false, true)) {
            lastAttemptTimeMs = now
            retryAttempts.incrementAndGet()
            val appContext = context.applicationContext ?: context
            syncExecutor.execute {
                try {
                    val loaded = syncAndLoad(appContext, config)
                    if (loaded != null) {
                        cachedTypeface = loaded
                    }
                } catch (e: Throwable) {
                    YukiLog.log("EmojiFontLoader async sync failed: ${e.message}")
                } finally {
                    syncInProgress.set(false)
                }
            }
        }
        return cachedTypeface
    }

    private fun syncAndLoad(context: Context, config: EmojiFontConfig.ResolvedConfig): Typeface? {
        val sourcePath = config.activeFontPath ?: return null
        val cacheDir = File(context.filesDir, CACHE_DIR_NAME)
        val cacheFile = File(cacheDir, ACTIVE_FONT_FILE)
        val expectedFingerprint = config.cacheFingerprint

        val cachedFingerprint = runCatching {
            WppCore.getPrivString(PRIV_KEY_FINGERPRINT, "")
        }.getOrDefault("")

        if (cachedFingerprint == expectedFingerprint && cacheFile.isFile) {
            if (EmojiFontValidator.validate(cacheFile) is EmojiFontValidator.ValidationResult.Valid) {
                createTypefaceSafely(cacheFile)?.let { return it }
            }
        }

        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            YukiLog.log("EmojiFontLoader: unable to create cache directory ${cacheDir.absolutePath}")
            return null
        }

        val stagingFile = File(cacheDir, STAGING_FONT_FILE)
        val copied = copyFontToStaging(sourcePath, stagingFile)
        if (!copied) {
            stagingFile.delete()
            return null
        }

        val validation = EmojiFontValidator.validate(stagingFile)
        if (validation !is EmojiFontValidator.ValidationResult.Valid) {
            YukiLog.log("EmojiFontLoader: staged font failed validation: $validation")
            stagingFile.delete()
            return null
        }

        if (cacheFile.exists()) {
            cacheFile.delete()
        }
        if (!stagingFile.renameTo(cacheFile)) {
            val fallbackCopied = runCatching {
                stagingFile.copyTo(cacheFile, overwrite = true)
                true
            }.getOrDefault(false)
            stagingFile.delete()
            if (!fallbackCopied) {
                YukiLog.log("EmojiFontLoader: unable to move staged font to cache")
                return null
            }
        }

        val typeface = createTypefaceSafely(cacheFile)
        if (typeface != null) {
            runCatching {
                WppCore.setPrivString(PRIV_KEY_FINGERPRINT, expectedFingerprint)
            }
            YukiLog.log(
                "EmojiFontLoader: loaded ${config.mode.prefValue} emoji font " +
                    "(${validation.colorFormat}, ${EmojiFontConfig.formatFileSize(validation.fileSize)})"
            )
        }
        return typeface
    }

    private fun copyFontToStaging(sourcePath: String, stagingFile: File): Boolean {
        val directFile = File(sourcePath)
        if (directFile.isFile && directFile.canRead()) {
            return runCatching {
                FileInputStream(directFile).use { input ->
                    writeBoundedStream(input, stagingFile)
                }
                true
            }.onFailure {
                YukiLog.log("EmojiFontLoader: direct read failed for $sourcePath: ${it.message}")
            }.getOrDefault(false)
        }

        return runCatching {
            val bridge = WppCore.getClientBridge() ?: return false
            val pfd = bridge.openFile(sourcePath, false) ?: return false
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { input ->
                    writeBoundedStream(input, stagingFile)
                }
            }
            true
        }.onFailure {
            YukiLog.log("EmojiFontLoader: bridge openFile failed for $sourcePath: ${it.message}")
        }.getOrDefault(false)
    }

    @Throws(IOException::class)
    private fun writeBoundedStream(input: FileInputStream, destination: File) {
        FileOutputStream(destination).use { output ->
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > EmojiFontValidator.MAX_FONT_BYTES) {
                    throw IOException("Emoji font exceeds maximum allowed size")
                }
                output.write(buffer, 0, read)
            }
            output.flush()
        }
    }

    private fun createTypefaceSafely(file: File): Typeface? {
        return runCatching {
            val typeface = Typeface.createFromFile(file)
            if (typeface != null && typeface != Typeface.DEFAULT) typeface else null
        }.onFailure {
            YukiLog.log("EmojiFontLoader: Typeface.createFromFile failed: ${it.message}")
        }.getOrNull()
    }
}
