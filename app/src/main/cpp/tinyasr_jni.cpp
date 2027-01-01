// JNI glue for TinyASR (github.com/dkaraush/tinyasr, Apache-2.0) on-device speech
// recognition. Only TinyASR's file API is used here: audio is decoded to 16 kHz
// mono float PCM on the Java side (MediaCodec) and handed in as a float[].
//
// TinyASR recognizes EXACTLY ONE language per call and never guesses it: passing
// NULL/"" or a list to tinyasr_file_new is an error (it returns NULL). So when the
// caller does not pin a language we first run tinylid (bundled in the same static
// library) to pick a language from the audio, then recognize.
//
// One handle can hold SEVERAL recognizer models (e.g. en-ru-uk plus
// bg-sr-hr-bs-sl-mk): tinylid picks a language across the union of all the models'
// languages, then we recognize with whichever model actually covers that language.
// A pinned language likewise routes to the model that covers it.
//
// Built for arm64-v8a and x86_64 only. On armeabi-v7a the HAVE_TINYASR macro is
// undefined and every native method is a safe no-op returning null, so the feature
// is simply unavailable on 32-bit-only devices (all current phones are arm64).

#include <jni.h>
#include <string>
#include <vector>

#ifdef HAVE_TINYASR
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <sched.h>
#include <cstdio>
#include <cstdlib>
#include <android/log.h>
#include "tinyasr/include/tinyasr.h"
#include "tinyasr/include/tinylid.h"

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "LocalTranscriber", __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "LocalTranscriber", __VA_ARGS__)

// A loaded engine: one or more TinyASR recognizer models plus, when available,
// the tinylid spoken-language detector that chooses which language to recognize in.
struct LocalAsr {
    std::vector<tinyasr_models *> asr;
    TinylidModel                *lid = nullptr;
};

// Pin the calling thread to the device's big cores and return how many there are,
// so TinyASR's worker threads inherit that affinity (recommended in tinyasr.h).
static int pin_to_big_cores() {
    int cap[CPU_SETSIZE];
    int n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == nullptr) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) { CPU_SET(i, &set); big++; }
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
}

// Read a whole file into memory. Returns an empty vector on any error.
static std::vector<uint8_t> read_file(const char *path) {
    std::vector<uint8_t> bytes;
    if (path == nullptr || path[0] == '\0') return bytes;
    FILE *f = fopen(path, "rb");
    if (f == nullptr) return bytes;
    if (fseek(f, 0, SEEK_END) == 0) {
        long sz = ftell(f);
        if (sz > 0 && fseek(f, 0, SEEK_SET) == 0) {
            bytes.resize((size_t) sz);
            if (fread(bytes.data(), 1, (size_t) sz, f) != (size_t) sz) bytes.clear();
        }
    }
    fclose(f);
    return bytes;
}

// True if model m lists language `lang` (exact, case-sensitive code like "ru").
static bool model_has_lang(const tinyasr_models *m, const std::string &lang) {
    if (lang.empty()) return false;
    uint32_t count = tinyasr_lang_count(m);
    for (uint32_t i = 0; i < count; i++) {
        const char *l = tinyasr_lang(m, i);
        if (l != nullptr && lang == l) return true;
    }
    return false;
}

// The union of all models' languages joined as tinylid candidates, deduped and in
// model order, e.g. "en,ru,uk,bg,sr,hr,bs,sl,mk".
static std::string union_languages(const std::vector<tinyasr_models *> &models) {
    std::string cands;
    std::vector<std::string> seen;
    for (const auto *m : models) {
        uint32_t count = tinyasr_lang_count(m);
        for (uint32_t i = 0; i < count; i++) {
            const char *l = tinyasr_lang(m, i);
            if (l == nullptr || l[0] == '\0') continue;
            std::string s(l);
            bool dup = false;
            for (const auto &p : seen) if (p == s) { dup = true; break; }
            if (dup) continue;
            seen.push_back(s);
            if (!cands.empty()) cands.push_back(',');
            cands += s;
        }
    }
    return cands;
}

// First model (in load order) that covers `lang`, or nullptr if none do.
static tinyasr_models *pick_model(const std::vector<tinyasr_models *> &models,
                                  const std::string &lang) {
    for (auto *m : models) if (model_has_lang(m, lang)) return m;
    return nullptr;
}
#endif

extern "C" {

// Loads one or more recognizer models (.tzf) sharing the same Silero VAD (.onnx)
// and, when lidPath is given, the tinylid language detector (tinylid.bin, which
// also uses the same Silero VAD). asrPaths is a String[]; each path that loads is
// kept, paths that fail are skipped. Returns an opaque handle (LocalAsr*) as a
// jlong, or 0 if no model loaded.
JNIEXPORT jlong JNICALL
Java_com_wmods_wppenhacer_xposed_features_others_LocalTranscriber_nativeLoad(
        JNIEnv *env, jclass, jobjectArray asrPaths, jstring vadPath, jstring lidPath) {
#ifdef HAVE_TINYASR
    const char *vad = env->GetStringUTFChars(vadPath, nullptr);
    int big = pin_to_big_cores();

    std::vector<tinyasr_models *> loaded;
    jsize nPaths = (asrPaths != nullptr) ? env->GetArrayLength(asrPaths) : 0;
    for (jsize i = 0; i < nPaths; i++) {
        auto path = (jstring) env->GetObjectArrayElement(asrPaths, i);
        if (path == nullptr) continue;
        const char *asr = env->GetStringUTFChars(path, nullptr);
        char err[512] = {0};
        tinyasr_models *m = tinyasr_load_file(asr, vad, err, sizeof err);
        if (m != nullptr) {
            tinyasr_set_threads(m, big > 0 ? (uint32_t) big : 1);
            loaded.push_back(m);
            LOGI("loaded model #%d (langs: %s)", (int) loaded.size(),
                 union_languages({m}).c_str());
        } else {
            LOGE("tinyasr_load_file failed for model %d: %s", (int) i, err);
        }
        env->ReleaseStringUTFChars(path, asr);
        env->DeleteLocalRef(path);
    }

    if (loaded.empty()) {
        LOGE("no recognizer model loaded");
        env->ReleaseStringUTFChars(vadPath, vad);
        return 0;
    }

    // Language detector: tinylid reads its own model bytes plus the Silero VAD
    // bytes (the same file we just handed TinyASR). Optional; on any failure we
    // fall back to the first model's first language at recognition time.
    TinylidModel *lid = nullptr;
    const char *lidp = (lidPath != nullptr) ? env->GetStringUTFChars(lidPath, nullptr) : nullptr;
    if (lidp != nullptr && lidp[0] != '\0') {
        std::vector<uint8_t> lidBytes = read_file(lidp);
        if (!lidBytes.empty()) {
            lid = tinylid_load(lidBytes.data(), lidBytes.size());
            if (lid != nullptr) {
                std::vector<uint8_t> vadBytes = read_file(vad);
                if (!vadBytes.empty()) tinylid_set_vad(lid, vadBytes.data(), vadBytes.size());
                tinylid_set_threads(lid, big > 0 ? (uint32_t) big : 1);
            } else {
                LOGE("tinylid_load failed (language auto-detect disabled)");
            }
        }
    }
    if (lidp != nullptr) env->ReleaseStringUTFChars(lidPath, lidp);

    env->ReleaseStringUTFChars(vadPath, vad);

    auto *h = new LocalAsr();
    h->asr = std::move(loaded);
    h->lid = lid;
    return reinterpret_cast<jlong>(h);
#else
    (void) env; (void) asrPaths; (void) vadPath; (void) lidPath;
    return 0;
#endif
}

JNIEXPORT void JNICALL
Java_com_wmods_wppenhacer_xposed_features_others_LocalTranscriber_nativeFree(
        JNIEnv *, jclass, jlong handle) {
#ifdef HAVE_TINYASR
    auto *h = reinterpret_cast<LocalAsr *>(handle);
    if (h == nullptr) return;
    if (h->lid != nullptr) tinylid_free(h->lid);
    for (auto *m : h->asr) if (m != nullptr) tinyasr_free(m);
    delete h;
#else
    (void) handle;
#endif
}

// Detects the spoken language of 16 kHz mono float PCM across a caller-supplied
// candidate set (comma-separated codes, e.g. the whole model catalog), using the
// handle's tinylid. Returns the detected code only when tinylid reports speech AND
// its probability among the candidates is at least minProb; otherwise null. This is
// used to fetch a missing recognizer model on demand: it needs only tinylid + VAD,
// not a recognizer model for the detected language.
JNIEXPORT jstring JNICALL
Java_com_wmods_wppenhacer_xposed_features_others_LocalTranscriber_nativeDetect(
        JNIEnv *env, jclass, jlong handle, jfloatArray pcm, jstring candidates, jfloat minProb) {
#ifdef HAVE_TINYASR
    auto *h = reinterpret_cast<LocalAsr *>(handle);
    if (h == nullptr || h->lid == nullptr || pcm == nullptr) return nullptr;

    jsize total = env->GetArrayLength(pcm);
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) return nullptr;

    const char *cands = (candidates != nullptr) ? env->GetStringUTFChars(candidates, nullptr) : nullptr;
    char detected[32] = {0};
    float p = 0.f;
    int r = tinylid_detect(h->lid, samples, (size_t) total,
                           (cands != nullptr && cands[0] != '\0') ? cands : nullptr,
                           detected, sizeof detected, &p);
    if (cands != nullptr) env->ReleaseStringUTFChars(candidates, cands);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);

    if (r == 1 && detected[0] != '\0' && p >= minProb) {
        LOGI("nativeDetect picked '%s' (p=%.2f)", detected, p);
        return env->NewStringUTF(detected);
    }
    LOGI("nativeDetect: r=%d p=%.2f below min %.2f (no fetch)", r, p, minProb);
    return nullptr;
#else
    (void) env; (void) handle; (void) pcm; (void) candidates; (void) minProb;
    return nullptr;
#endif
}

// Transcribes a whole recording given as 16 kHz mono float PCM in [-1, 1].
// Returns the newline-separated JSON pieces produced by tinyasr_file_next
// (each a JSON array of {"text","start","end"}); the Java side parses and joins
// the "text" fields. Returns null on failure.
JNIEXPORT jstring JNICALL
Java_com_wmods_wppenhacer_xposed_features_others_LocalTranscriber_nativeTranscribe(
        JNIEnv *env, jclass, jlong handle, jfloatArray pcm, jstring lang, jint beam) {
#ifdef HAVE_TINYASR
    auto *h = reinterpret_cast<LocalAsr *>(handle);
    if (h == nullptr || h->asr.empty() || pcm == nullptr) return nullptr;

    jsize total = env->GetArrayLength(pcm);
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) return nullptr; // e.g. OOM; nothing to release yet

    // Decide the single language to recognize in. TinyASR will not accept "".
    const char *langStr = (lang != nullptr) ? env->GetStringUTFChars(lang, nullptr) : nullptr;
    std::string chosen = (langStr != nullptr) ? langStr : "";
    if (lang != nullptr) env->ReleaseStringUTFChars(lang, langStr);

    if (chosen.empty()) {
        std::string cands = union_languages(h->asr);
        char detected[32] = {0};
        float p = 0.f;
        if (h->lid != nullptr && samples != nullptr &&
            tinylid_detect(h->lid, samples, (size_t) total,
                           cands.empty() ? nullptr : cands.c_str(),
                           detected, sizeof detected, &p) == 1) {
            chosen = detected;
            LOGI("tinylid picked '%s' (p=%.2f) among [%s]", detected, p, cands.c_str());
        }
    }

    // Route to the model that covers the chosen language. If the language is still
    // unknown or no model covers it, fall back to the first model's first language.
    tinyasr_models *models = pick_model(h->asr, chosen);
    if (models == nullptr) {
        models = h->asr.front();
        const char *first = tinyasr_lang(models, 0);
        std::string fb = (first != nullptr && first[0] != '\0') ? first : "en";
        LOGI("no model for '%s'; falling back to '%s'",
             chosen.empty() ? "?" : chosen.c_str(), fb.c_str());
        chosen = fb;
    }

    char err[512] = {0};
    tinyasr_file *file = tinyasr_file_new(models, chosen.c_str(), (uint32_t) beam, err, sizeof err);
    if (file == nullptr) {
        LOGE("tinyasr_file_new('%s') failed: %s", chosen.c_str(), err);
        env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
        return nullptr;
    }

    std::string out;
    auto drain = [&]() {
        const char *piece;
        while ((piece = tinyasr_file_next(file)) != nullptr) {
            if (!out.empty()) out.push_back('\n');
            out.append(piece);
        }
    };

    // Feed in ~1-second chunks, draining ready pieces as we go.
    const jsize chunk = 16000;
    for (jsize off = 0; off < total; off += chunk) {
        jsize n = (off + chunk <= total) ? chunk : (total - off);
        tinyasr_file_push(file, samples + off, (size_t) n);
        drain();
    }
    tinyasr_file_finish(file);
    drain();

    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    tinyasr_file_free(file);

    return env->NewStringUTF(out.c_str());
#else
    (void) env; (void) handle; (void) pcm; (void) lang; (void) beam;
    return nullptr;
#endif
}

} // extern "C"
