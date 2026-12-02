package com.falconone.bodycamserver

import android.content.res.AssetManager

/**
 * Llamadas a whisper.cpp (src/main/cpp/whisper_jni.cpp). Solo lo imprescindible:
 * quien sabe trocear, pausar y escribir el contrato es [Transcriber].
 *
 * Los textos vuelven como bytes UTF-8 y no como String: whisper puede cortar un
 * carácter multibyte entre dos tokens, y un String JNI con UTF-8 inválido tumba
 * la app entera.
 */
object WhisperNative {

    /** Modelo dentro del APK. Multilingüe (el contrato pide autodetección), tiny por la CPU de la unidad. */
    const val MODEL_ASSET = "whisper/ggml-tiny-q5_1.bin"
    const val MODEL_NAME = "ggml-tiny-q5_1"

    /** Lo que espera whisper: mono, 16 kHz, float en [-1, 1]. */
    const val SAMPLE_RATE = 16_000

    /** Null si la .so no está (ABI sin compilar): la app sigue, sin transcribir. */
    val loadError: Throwable? = try {
        System.loadLibrary("whisper_jni")
        null
    } catch (t: Throwable) {
        t
    }

    @JvmStatic external fun nativeInit(assets: AssetManager, assetPath: String): Long
    @JvmStatic external fun nativeFree(ctx: Long)
    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeSystemInfo(): String
    @JvmStatic external fun nativeSetAbort(abort: Boolean)
    @JvmStatic external fun nativeProgress(): Int
    /** La probabilidad de cada idioma, por id, con los primeros 30 s de [pcm], o null. */
    @JvmStatic external fun nativeDetectLanguage(ctx: Long, pcm: FloatArray, threads: Int): FloatArray?
    @JvmStatic external fun nativeLangStr(id: Int): String?
    /** 0 si fue bien. */
    @JvmStatic external fun nativeTranscribe(ctx: Long, pcm: FloatArray, language: String, threads: Int): Int
    @JvmStatic external fun nativeSegmentCount(ctx: Long): Int
    /** Centésimas de segundo desde el inicio del trozo. */
    @JvmStatic external fun nativeSegmentT0(ctx: Long, i: Int): Long
    @JvmStatic external fun nativeSegmentT1(ctx: Long, i: Int): Long
    @JvmStatic external fun nativeSegmentText(ctx: Long, i: Int): ByteArray
}
