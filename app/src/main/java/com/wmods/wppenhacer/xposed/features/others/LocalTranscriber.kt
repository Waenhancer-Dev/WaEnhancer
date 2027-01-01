package com.wmods.wppenhacer.xposed.features.others

import android.content.res.Resources
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.wmods.wppenhacer.BuildConfig
import com.wmods.wppenhacer.xposed.utils.Utils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.zip.GZIPInputStream
import kotlin.math.min

/**
 * On-device voice-note transcription backed by TinyASR (Apache-2.0,
 * github.com/dkaraush/tinyasr). Runs fully offline once the model files have
 * been downloaded; no audio ever leaves the device.
 *
 * This is the local provider that sits alongside the cloud providers in
 * [AudioTranscript]. The JNI bridge lives in cpp/tinyasr_jni.cpp and is loaded
 * from libtinyasr_jni.so.
 */
object LocalTranscriber {

    private const val TAG = "LocalTranscriber"

    // TinyASR wants mono float32 PCM in [-1, 1] at 16 kHz.
    private const val TARGET_SAMPLE_RATE = 16_000
    private const val TIMEOUT_US = 10_000L

    // Minimum tinylid confidence (probability among catalog candidates) before we
    // auto-fetch a recognizer model for a detected language. Below this we leave the
    // currently loaded models to handle the note, so noise or an unsupported
    // language does not trigger a 30+ MB download.
    private const val DETECT_MIN_PROB = 0.45f

    private data class AsrModel(val file: String, val url: String, val required: Boolean)

    private const val VAD_FILE = "silero_vad.onnx"
    // tinylid spoken-language detector. TinyASR recognizes ONE language per call
    // and never guesses it, so we pick a language from the audio with tinylid
    // before recognizing. Best-effort: if absent, the native side falls back to the
    // first model's first language.
    private const val TINYLID_FILE = "tinylid.bin"
    private val VAD_URL = TinyAsrCatalog.url(VAD_FILE)
    private val TINYLID_URL = TinyAsrCatalog.url(TINYLID_FILE)

    // Recognizer models (INT4 .tzf), chosen from TinyAsrCatalog by the languages
    // the user enabled in settings (setSelectedLanguages). The native side holds
    // them all at once and routes each voice note to the model covering its spoken
    // language (via tinylid). The first entry is the primary: downloaded blocking
    // on first use; the rest are fetched in the background so they never block it.
    // Apache-2.0 (TinyASR) / MIT (Silero VAD).
    @Volatile
    private var selectedLanguages: Set<String> = emptySet()

    @Volatile
    private var models: List<AsrModel> = resolveModels(emptySet())

    /**
     * Sets the languages the user wants recognized offline (any codes, e.g.
     * {"es","ru"}; normalized to base codes). Maps them to the covering TinyASR
     * model files; when the set changes, drops the cached engine and re-arms the
     * background fetch so the new models download and load on the next
     * transcription. Empty set → fall back to the device's locales.
     */
    fun setSelectedLanguages(codes: Set<String>) {
        val norm = codes.map { TinyAsrCatalog.baseCode(it) }.filter { it.isNotEmpty() }.toSet()
        synchronized(lock) {
            val newModels = resolveModels(norm)
            selectedLanguages = norm
            if (newModels.map { it.file }.toSet() == models.map { it.file }.toSet()) return
            models = newModels
            backgroundFetchStarted = false
            release()
        }
    }

    /** Languages to use when the user has not chosen any: the device's locales. */
    private fun defaultLanguages(): Set<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            val locales = Resources.getSystem().configuration.locales
            for (i in 0 until locales.size()) {
                val base = TinyAsrCatalog.baseCode(locales[i].language)
                if (TinyAsrCatalog.CODE_TO_FILE.containsKey(base)) out.add(base)
            }
        }
        if (out.isEmpty()) { out.add("en"); out.add("ru") }
        return out
    }

    /** Map the chosen (or default) languages to the distinct model files to use. */
    private fun resolveModels(codes: Set<String>): List<AsrModel> {
        val effective = codes.ifEmpty { defaultLanguages() }
        val files = LinkedHashSet<String>()
        for (c in effective) TinyAsrCatalog.fileFor(c)?.let { files.add(it) }
        if (files.isEmpty()) files.add("en-ru-uk.tzf")
        return files.mapIndexed { i, f -> AsrModel(f, TinyAsrCatalog.url(f), required = i == 0) }
    }

    @Volatile
    private var available = false

    init {
        try {
            System.loadLibrary("tinyasr_jni")
            available = true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to load tinyasr_jni", e)
        }
    }

    // --- Native bridge (see cpp/tinyasr_jni.cpp) ---------------------------

    private external fun nativeLoad(asrPaths: Array<String>, vadPath: String, lidPath: String): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeTranscribe(
        handle: Long,
        pcm: FloatArray,
        lang: String,
        beam: Int
    ): String?

    /**
     * Runs tinylid over [candidates] and returns the detected base language code
     * only when its probability is at least [minProb]; null otherwise. Needs only
     * tinylid + VAD in the handle, not a recognizer model for that language.
     */
    private external fun nativeDetect(
        handle: Long,
        pcm: FloatArray,
        candidates: String,
        minProb: Float
    ): String?

    // Cached engine handle; loading the INT4 model is expensive so we keep it.
    @Volatile
    private var handle: Long = 0L
    private val lock = Any()

    /** True once the native library loaded; does not imply models are present. */
    val isAvailable: Boolean get() = available

    private fun modelDir(): File {
        val dir = File(Utils.application.filesDir, "tinyasr")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun File.isPresent(): Boolean = exists() && length() > 0

    /** The VAD and every required recognizer model are downloaded and non-empty. */
    fun modelsReady(): Boolean {
        val dir = modelDir()
        if (!File(dir, VAD_FILE).isPresent()) return false
        return models.filter { it.required }.all { File(dir, it.file).isPresent() }
    }

    @Volatile
    private var backgroundFetchStarted = false

    /**
     * Downloads and gunzips the VAD + required models into filesDir if not already
     * present. Blocking; call off the main thread. Returns true when they are ready.
     * Best-effort assets (tinylid, optional models like Serbian) are fetched in the
     * background and never gate the result or block the transcription path.
     */
    @Synchronized
    fun ensureModels(): Boolean {
        val dir = modelDir()
        try {
            val vad = File(dir, VAD_FILE)
            if (!vad.isPresent()) downloadGz(VAD_URL, vad)
            for (m in models.filter { it.required }) {
                val f = File(dir, m.file)
                if (!f.isPresent()) downloadGz(m.url, f)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Required model download failed", e)
            return false
        }
        ensureBackgroundAssetsAsync()
        return modelsReady()
    }

    /**
     * Fetch best-effort assets in the background so they never block transcription:
     * tinylid (enables language auto-detect; absent → native falls back to the first
     * model's first language) and optional recognizer models (e.g. Serbian). When
     * anything lands, drop the cached handle so the next transcription reloads the
     * engine with it. Runs once per process; retries on the next app start if a
     * download failed. Must not be called while holding [lock] (it may call
     * [release], which takes [lock] from the executor thread).
     */
    private fun ensureBackgroundAssetsAsync() {
        if (backgroundFetchStarted) return
        val dir = modelDir()
        val jobs = buildList {
            val lid = File(dir, TINYLID_FILE)
            if (!lid.isPresent()) add(TINYLID_URL to lid)
            for (m in models.filter { !it.required }) {
                val f = File(dir, m.file)
                if (!f.isPresent()) add(m.url to f)
            }
        }
        if (jobs.isEmpty()) return
        backgroundFetchStarted = true
        Utils.executor.execute {
            var changed = false
            for ((url, dest) in jobs) {
                try {
                    downloadGz(url, dest)
                    changed = true
                } catch (e: Throwable) {
                    Log.e(TAG, "background fetch of ${dest.name} failed", e)
                }
            }
            if (changed) release() // reload with the new asset(s) next time
        }
    }

    private fun downloadGz(url: String, dest: File) {
        if (dest.exists() && dest.length() > 0) return
        val tmp = File(dest.parentFile, dest.name + ".part")
        if (tmp.exists()) tmp.delete()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code for $url")
            }
            conn.inputStream.use { raw ->
                decompressTo(raw, tmp)
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun decompressTo(raw: InputStream, dest: File) {
        GZIPInputStream(raw).use { gz ->
            dest.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = gz.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private fun loadedHandle(): Long {
        synchronized(lock) {
            if (handle != 0L) return handle
            val dir = modelDir()
            val vad = File(dir, VAD_FILE)
            if (!vad.isPresent()) return 0L
            // Load EVERY recognizer model present on disk, not just the currently
            // selected ones: this picks up languages auto-fetched on demand (and any
            // kept from earlier sessions) so tinylid can route to them. Sorted for a
            // stable load order (the order only affects the last-resort fallback).
            val asrPaths = (dir.listFiles { f -> f.name.endsWith(".tzf") && f.isPresent() }
                ?: emptyArray())
                .map { it.absolutePath }
                .sorted()
            if (asrPaths.isEmpty()) return 0L
            val lid = File(dir, TINYLID_FILE)
            val lidPath = if (lid.isPresent()) lid.absolutePath else ""
            handle = nativeLoad(asrPaths.toTypedArray(), vad.absolutePath, lidPath)
            return handle
        }
    }

    /**
     * Phase 2: detect the spoken language across the whole catalog and, if we have
     * no model for it yet, download that model and drop the handle so the next load
     * includes it. Needs tinylid present (background-fetched). Blocking (it may
     * download ~30 MB); call off the main thread. Best-effort: any failure leaves the
     * currently loaded models to handle the note.
     */
    private fun maybeFetchDetectedLanguage(pcm: FloatArray) {
        val dir = modelDir()
        if (!File(dir, TINYLID_FILE).isPresent()) return // no detector yet
        val detected = synchronized(lock) {
            val h = loadedHandle()
            if (h == 0L) null
            else nativeDetect(h, pcm, TinyAsrCatalog.detectCandidates(), DETECT_MIN_PROB)
        } ?: return
        val file = TinyAsrCatalog.fileFor(detected) ?: return
        val dest = File(dir, file)
        if (dest.isPresent()) return // already have the covering model
        if (BuildConfig.DEBUG) Log.i(TAG, "auto-detected '$detected'; fetching model $file")
        downloadGz(TinyAsrCatalog.url(file), dest) // blocking
        if (dest.isPresent()) release() // reload including the new model next time
    }

    /**
     * Transcribes a WhatsApp voice note.
     *
     * @param file the voice-note media file (opus/ogg or whatever WA stored).
     * @param lang one of the model's language codes (e.g. "ru"); "" runs tinylid
     *        on the audio to pick one of them (TinyASR itself never guesses).
     * @return a JSONObject shaped like the cloud providers' response:
     *         { "text": "...", "words": [ {"text","start","end"}, ... ] } with
     *         start/end in seconds. null on failure.
     */
    fun transcribe(file: File, lang: String = ""): JSONObject? {
        if (!available) {
            Log.e(TAG, "native library not available")
            return null
        }
        if (!ensureModels()) {
            Log.e(TAG, "models not ready")
            return null
        }
        if (loadedHandle() == 0L) {
            Log.e(TAG, "failed to load model")
            return null
        }
        if (BuildConfig.DEBUG) Log.i(TAG, "decoding voice note (${file.length()} bytes)")
        val pcm = decodeToMono16kFloat(file.absolutePath) ?: run {
            Log.e(TAG, "failed to decode voice note")
            return null
        }
        if (pcm.isEmpty()) {
            Log.e(TAG, "decoded PCM is empty")
            return null
        }
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "decoded ${pcm.size} samples (${pcm.size / TARGET_SAMPLE_RATE}s); calling nativeTranscribe")
        }

        // Phase 2: when the language is not pinned, detect it across the whole
        // catalog and fetch a model for it if we have none, so any language works
        // without pre-selecting it. Best-effort; never blocks the result on failure.
        if (lang.isEmpty()) {
            runCatching { maybeFetchDetectedLanguage(pcm) }
                .onFailure { Log.e(TAG, "auto-detect/fetch failed", it) }
        }

        // Read the handle INSIDE the lock: the background asset fetch can call
        // release() (freeing the native handle) concurrently, so a value captured
        // before the lock could be freed before we dereference it natively.
        val raw = try {
            synchronized(lock) {
                val h = loadedHandle()
                if (h == 0L) null else nativeTranscribe(h, pcm, lang, 0)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "nativeTranscribe threw", t)
            return null
        }
        if (raw == null) {
            Log.e(TAG, "nativeTranscribe returned null")
            return null
        }
        val result = parseResult(raw)
        if (BuildConfig.DEBUG) {
            // Never log the recognized text itself (private); only its shape.
            Log.i(TAG, "transcribed ${result.optString("text").length} chars, ${result.optJSONArray("words")?.length() ?: 0} words")
        }
        return result
    }

    /**
     * nativeTranscribe returns newline-joined JSON fragments, one per finished
     * TinyASR piece. Each fragment is either a JSON object {"text","start","end"}
     * or a JSON array of such objects. Flatten them into a single provider-style
     * response { "text", "words":[...] }.
     */
    private fun parseResult(raw: String): JSONObject {
        val words = JSONArray()
        val sb = StringBuilder()

        fun addPiece(obj: JSONObject) {
            val text = obj.optString("text").trim()
            if (text.isEmpty()) return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(text)
            val w = JSONObject()
            w.put("text", text)
            w.put("start", obj.optDouble("start", 0.0))
            w.put("end", obj.optDouble("end", obj.optDouble("start", 0.0)))
            words.put(w)
        }

        for (lineRaw in raw.split('\n')) {
            val line = lineRaw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("[") -> runCatching {
                    val arr = JSONArray(line)
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { addPiece(it) }
                    }
                }.onFailure {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(line)
                }
                line.startsWith("{") -> runCatching {
                    addPiece(JSONObject(line))
                }.onFailure {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(line)
                }
                else -> {
                    // Plain text fragment.
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(line)
                }
            }
        }
        val result = JSONObject()
        result.put("text", sb.toString().trim())
        result.put("words", words)
        return result
    }

    // --- Audio decode (opus/ogg -> mono float32 @ 16 kHz) ------------------
    // Mirrors AudioOpusConverter's MediaExtractor + MediaCodec pipeline, but
    // downmixes to mono and resamples to 16 kHz float instead of 48 kHz PCM16.

    /**
     * Growable primitive-float buffer. A multi-minute voice note decodes to
     * millions of samples at the codec's native rate (usually 48 kHz); holding
     * them in an ArrayList<Float> boxes each one (~20 bytes + a reference) and
     * OOMs the process. This stores them unboxed in a FloatArray that doubles.
     */
    private class FloatBuf(initialCapacity: Int = 1 shl 16) {
        var data = FloatArray(initialCapacity.coerceAtLeast(16))
            private set
        var size = 0
            private set

        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = v
        }

        operator fun get(i: Int): Float = data[i]
    }

    private fun decodeToMono16kFloat(filePath: String): FloatArray? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        return try {
            extractor.setDataSource(filePath)
            val trackIndex = selectAudioTrack(extractor)
            if (trackIndex < 0) throw IOException("no audio track")
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("no mime")
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()
            decode(extractor, decoder, inputFormat)
        } catch (e: Throwable) {
            Log.e(TAG, "decode failed", e)
            null
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        inputFormat: MediaFormat
    ): FloatArray {
        val info = MediaCodec.BufferInfo()
        var extractorDone = false
        var decoderDone = false
        // Seed from the input track format (opus is typically 48 kHz) so audio
        // is still resampled correctly if the decoder never emits an
        // INFO_OUTPUT_FORMAT_CHANGED callback before delivering buffers.
        var sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE))
            inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else TARGET_SAMPLE_RATE
        var channels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
        var pcmFloat = false
        // Accumulate mono float samples at the decoder's native rate, resample at end.
        val acc = FloatBuf(TARGET_SAMPLE_RATE * 8)

        while (!decoderDone) {
            if (!extractorDone) {
                val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = decoder.getInputBuffer(inIdx)
                    val size = inBuf?.let { extractor.readSampleData(it, 0) } ?: -1
                    if (size < 0) {
                        decoder.queueInputBuffer(
                            inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        extractorDone = true
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = decoder.outputFormat
                if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING))
                    pcmFloat = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                            AudioFormat.ENCODING_PCM_FLOAT
            } else if (outIdx >= 0) {
                val buf = decoder.getOutputBuffer(outIdx)
                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                if (info.size > 0 && buf != null) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    appendMono(buf, channels, pcmFloat, acc)
                }
                decoder.releaseOutputBuffer(outIdx, false)
                if (eos) decoderDone = true
            }
        }

        return resampleToTarget(acc, sampleRate)
    }

    /** Downmix interleaved PCM (16-bit or float) to mono float in [-1,1]. */
    private fun appendMono(buf: ByteBuffer, channels: Int, pcmFloat: Boolean, out: FloatBuf) {
        if (channels < 1) return
        buf.order(ByteOrder.LITTLE_ENDIAN)
        if (pcmFloat) {
            val fb = buf.asFloatBuffer()
            val frames = fb.remaining() / channels
            for (i in 0 until frames) {
                var acc = 0f
                for (c in 0 until channels) acc += fb.get(i * channels + c)
                out.add(acc / channels)
            }
        } else {
            val sb: ShortBuffer = buf.asShortBuffer()
            val frames = sb.remaining() / channels
            for (i in 0 until frames) {
                var acc = 0f
                for (c in 0 until channels) acc += sb.get(i * channels + c).toFloat()
                out.add((acc / channels) / 32768f)
            }
        }
    }

    /** Linear-interpolation resample from [inRate] to 16 kHz. */
    private fun resampleToTarget(input: FloatBuf, inRate: Int): FloatArray {
        val n = input.size
        if (n == 0) return FloatArray(0)
        if (inRate == TARGET_SAMPLE_RATE) return FloatArray(n) { input[it] }
        val outLen = (n.toLong() * TARGET_SAMPLE_RATE / inRate).toInt()
        if (outLen <= 0) return FloatArray(0)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val pos = i.toDouble() * inRate / TARGET_SAMPLE_RATE
            val i1 = pos.toInt()
            val i2 = min(i1 + 1, n - 1)
            val frac = (pos - i1).toFloat()
            out[i] = input[i1] + frac * (input[i2] - input[i1])
        }
        return out
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith("audio/")) return i
        }
        return -1
    }

    /** Release the native engine; call if the model changes or on teardown. */
    fun release() {
        synchronized(lock) {
            if (handle != 0L) {
                try { nativeFree(handle) } catch (_: Throwable) {}
                handle = 0L
            }
        }
    }
}
