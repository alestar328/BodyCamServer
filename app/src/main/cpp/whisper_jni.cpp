// Puente JNI con whisper.cpp para WhisperNative.kt.
//
// Deliberadamente fino: el troceado del audio, el idioma, la pausa al grabar y el
// JSON del contrato (docs/TRANSCRIPT-FORMAT.md) viven en Kotlin. Aquí solo se
// carga el modelo, se transcribe un trozo de PCM y se leen los segmentos.

#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <vector>

#include "whisper.h"

#define TAG "WhisperJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Una sola transcripción a la vez (Transcriber usa un único hilo), así que basta
// con estado global. g_abort lo levanta Kotlin al empezar una grabación: grabar
// manda, y el trozo en curso se repite después.
static std::atomic<bool> g_abort{false};
static std::atomic<int>  g_progress{0};

// ── Modelo desde assets, sin copiarlo a disco ────────────────────────────────

static size_t asset_read(void * ctx, void * out, size_t n) {
    auto * asset = static_cast<AAsset *>(ctx);
    size_t total = 0;
    while (total < n) {
        int r = AAsset_read(asset, static_cast<char *>(out) + total, n - total);
        if (r <= 0) break;
        total += static_cast<size_t>(r);
    }
    return total;
}

static bool asset_eof(void * ctx) {
    return AAsset_getRemainingLength64(static_cast<AAsset *>(ctx)) <= 0;
}

static void asset_close(void * ctx) {
    AAsset_close(static_cast<AAsset *>(ctx));
}

static bool abort_cb(void *) {
    return g_abort.load();
}

static void progress_cb(whisper_context *, whisper_state *, int progress, void *) {
    g_progress.store(progress);
}

static whisper_context * as_ctx(jlong ptr) {
    return reinterpret_cast<whisper_context *>(ptr);
}

// UTF-8 → byte[]: whisper puede partir un carácter multibyte entre tokens, y
// NewStringUTF aborta la VM con UTF-8 inválido. Kotlin lo decodifica con reemplazo.
static jbyteArray to_bytes(JNIEnv * env, const char * s) {
    const jsize n = s ? static_cast<jsize>(strlen(s)) : 0;
    jbyteArray out = env->NewByteArray(n);
    if (n > 0) env->SetByteArrayRegion(out, 0, n, reinterpret_cast<const jbyte *>(s));
    return out;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeInit(
        JNIEnv * env, jclass, jobject asset_manager, jstring asset_path) {
    AAssetManager * mgr = AAssetManager_fromJava(env, asset_manager);
    const char * path = env->GetStringUTFChars(asset_path, nullptr);
    AAsset * asset = AAssetManager_open(mgr, path, AASSET_MODE_STREAMING);
    if (!asset) {
        LOGE("no está el modelo en assets: %s", path);
        env->ReleaseStringUTFChars(asset_path, path);
        return 0;
    }
    env->ReleaseStringUTFChars(asset_path, path);

    whisper_model_loader loader{};
    loader.context = asset;
    loader.read    = asset_read;
    loader.eof     = asset_eof;
    loader.close   = asset_close;   // whisper lo cierra al terminar, también si falla

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu    = false;
    cparams.flash_attn = false;

    whisper_context * ctx = whisper_init_with_params(&loader, cparams);
    if (!ctx) LOGE("whisper_init_with_params falló");
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeFree(JNIEnv *, jclass, jlong ctx) {
    if (ctx) whisper_free(as_ctx(ctx));
}

JNIEXPORT jstring JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeVersion(JNIEnv * env, jclass) {
    return env->NewStringUTF(whisper_version());
}

JNIEXPORT jstring JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSystemInfo(JNIEnv * env, jclass) {
    return env->NewStringUTF(whisper_print_system_info());
}

JNIEXPORT void JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSetAbort(JNIEnv *, jclass, jboolean abort) {
    g_abort.store(abort == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeProgress(JNIEnv *, jclass) {
    return g_progress.load();
}

/**
 * Detecta el idioma con los primeros 30 s de [pcm] (lo que mira Whisper).
 * Devuelve la probabilidad de cada idioma, por id, o null. Se hace aparte, y no con language="auto"
 * dentro de whisper_full, porque así se obtiene la probabilidad que pide el
 * contrato y el idioma queda fijo para todos los trozos del mismo vídeo.
 */
JNIEXPORT jfloatArray JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeDetectLanguage(
        JNIEnv * env, jclass, jlong ctx, jfloatArray pcm, jint threads) {
    const jsize n = env->GetArrayLength(pcm);
    const jsize use = std::min<jsize>(n, WHISPER_SAMPLE_RATE * 30);
    std::vector<float> samples(use);
    env->GetFloatArrayRegion(pcm, 0, use, samples.data());

    if (whisper_pcm_to_mel(as_ctx(ctx), samples.data(), use, threads) != 0) {
        LOGE("pcm_to_mel falló");
        return nullptr;
    }
    std::vector<float> probs(whisper_lang_max_id() + 1, 0.0f);
    const int id = whisper_lang_auto_detect(as_ctx(ctx), 0, threads, probs.data());
    if (id < 0) return nullptr;

    // Todas, no solo la mejor: Kotlin combina las de varios tramos (IdiomaPorVoz).
    const jsize total = static_cast<jsize>(probs.size());
    jfloatArray out = env->NewFloatArray(total);
    if (out == nullptr) return nullptr;
    env->SetFloatArrayRegion(out, 0, total, probs.data());
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeLangStr(JNIEnv * env, jclass, jint id) {
    const char * s = whisper_lang_str(id);
    return s ? env->NewStringUTF(s) : nullptr;
}

/**
 * Transcribe un trozo de PCM mono a 16 kHz en float [-1, 1]. 0 si fue bien;
 * cualquier otro valor es fallo o abandono (mirar el flag de abandono en Kotlin).
 * Los segmentos se leen después con nativeSegment*.
 */
JNIEXPORT jint JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeTranscribe(
        JNIEnv * env, jclass, jlong ctx, jfloatArray pcm, jstring language, jint threads) {
    const jsize n = env->GetArrayLength(pcm);
    std::vector<float> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());

    const char * lang = env->GetStringUTFChars(language, nullptr);

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads        = threads;
    p.language         = lang;
    p.detect_language  = false;
    p.translate        = false;
    p.no_context       = true;
    // no_context solo borra el contexto al empezar cada llamada. Dentro de ella, cada
    // parte de unos 30 s recibe el texto de la anterior: en INC_000052 (30-nov-2026)
    // una frase inventada en el silencio siguió repitiéndose sobre la voz y se perdió
    // un párrafo entero. Con 0 no se pasa nada. Puede seguir inventando en silencios.
    p.n_max_text_ctx   = 0;
    p.suppress_nst     = true;   // sin "[música]", "(risas)"… que no son habla
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_special    = false;
    p.print_timestamps = false;
    p.progress_callback = progress_cb;
    p.abort_callback    = abort_cb;

    g_progress.store(0);
    const int rc = whisper_full(as_ctx(ctx), p, samples.data(), n);
    env->ReleaseStringUTFChars(language, lang);
    if (rc != 0) LOGI("whisper_full rc=%d abort=%d", rc, g_abort.load() ? 1 : 0);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSegmentCount(JNIEnv *, jclass, jlong ctx) {
    return whisper_full_n_segments(as_ctx(ctx));
}

/** En centésimas de segundo, como las da whisper. */
JNIEXPORT jlong JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSegmentT0(JNIEnv *, jclass, jlong ctx, jint i) {
    return whisper_full_get_segment_t0(as_ctx(ctx), i);
}

JNIEXPORT jlong JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSegmentT1(JNIEnv *, jclass, jlong ctx, jint i) {
    return whisper_full_get_segment_t1(as_ctx(ctx), i);
}

JNIEXPORT jbyteArray JNICALL
Java_com_falconone_bodycamserver_WhisperNative_nativeSegmentText(JNIEnv * env, jclass, jlong ctx, jint i) {
    return to_bytes(env, whisper_full_get_segment_text(as_ctx(ctx), i));
}

} // extern "C"
