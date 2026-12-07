package com.falconone.bodycamserver

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "Transcriber"

/**
 * Transcripción del audio de un incidente cerrado con Whisper, en la unidad.
 * Contrato del fichero y del flujo: docs/TRANSCRIPT-FORMAT.md.
 *
 * ## Flujo
 *
 * El vídeo ensamblado → PCM de 16 kHz ([AudioPcm]) → Whisper por trozos → JSON →
 * `.fev` → subida inmediata (`kind=transcript`, sin esperar a la decisión sobre el
 * vídeo) y aviso al teléfono por Bluetooth, que es donde el agente lo lee.
 *
 * ## Grabar manda
 *
 * Si empieza otro incidente mientras se transcribe, el trozo en curso se abandona
 * y se repite al parar: la CPU de la unidad (4× A53) no da para las dos cosas y
 * la grabación es la evidencia. Por eso se trocea el audio (~1 min): lo que se
 * pierde al abandonar es como mucho un trozo. El corte se hace en el medio
 * segundo más silencioso para no partir palabras.
 *
 * ## Persistencia
 *
 * Cada trabajo deja una marca (`transcript/pending.json`) hasta que el `.fev`
 * existe. [resumePending] relanza las que quedaron tras un reinicio; solo las
 * marcadas, para no ponerse a transcribir de golpe los incidentes antiguos,
 * anteriores a esta función. Si lo que falló fue el cifrado, el JSON ya está y
 * solo se repite el cifrado: la transcripción no se sube nunca en claro.
 */
object Transcriber {

    private const val SCHEMA = "falconone.transcript/1"
    private const val ENGINE = "whisper.cpp"
    private const val MODEL_SHA256 = "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"

    /** Los 4 núcleos: solo corre con la unidad sin grabar incidente. */
    private const val THREADS = 4
    private const val WINDOW_SECONDS = 60
    /** El último trozo se alarga hasta esto antes que dejar un resto minúsculo. */
    private const val LAST_WINDOW_SLACK_SECONDS = 15
    private const val CUT_SEARCH_SECONDS = 10
    private const val SR = WhisperNative.SAMPLE_RATE

    const val DIR = "transcript"
    private const val PENDING = "pending.json"
    const val RECEIPT_NAME = "upload.json"

    enum class Estado(val wire: String) { NONE("none"), WORKING("working"), READY("ready"), FAILED("failed") }

    /** Lo pone BtServerService: avisa al teléfono (`TRANSCRIPT_READY:<id>`). */
    @Volatile var onReady: ((String) -> Unit)? = null

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "Transcriber") }
    private val queued: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var current: String? = null
    /** Progreso del trabajo en curso, 0-100. */
    @Volatile private var progress = 0
    private lateinit var appContext: Context

    /**
     * Interruptor de la transcripción en la unidad (BuildConfig, ver build.gradle.kts).
     * Apagado: no se transcribe, no se marca nada como pendiente y no se sube ninguna
     * transcripción. El vídeo y todo lo demás siguen igual. Es `var` solo para los tests.
     */
    @Volatile var activa: Boolean = BuildConfig.TRANSCRIPCION_EN_LA_UNIDAD

    // ── API ──────────────────────────────────────────────────────────────────

    /** Encola la transcripción de [media], el MP4 ya ensamblado del incidente. */
    fun enqueue(context: Context, incidentId: String, media: File) {
        if (!activa) {
            Log.d(TAG, "$incidentId: transcripción apagada en esta build — no se transcribe")
            return
        }
        appContext = context.applicationContext
        try {
            File(dirOf(incidentId).also { it.mkdirs() }, PENDING).writeText(
                JSONObject().put("media", media.absolutePath).toString()
            )
        } catch (e: Exception) {
            Log.w(TAG, "$incidentId: no se pudo marcar como pendiente: ${e.message}")
        }
        submit(incidentId)
    }

    /** Relanza las transcripciones que un reinicio dejó a medias. */
    fun resumePending(context: Context) {
        if (!activa) return
        appContext = context.applicationContext
        EvidenceStore.incidentIds()
            .filter { File(dirOf(it), PENDING).isFile }
            .forEach { submit(it) }
    }

    fun estado(incidentId: String): Estado {
        if (incidentId == current || incidentId in queued) return Estado.WORKING
        // Sin el claro (si algún día se activa DELETE_PLAINTEXT) sigue estando hecha.
        val json = plainJson(incidentId) ?: return if (sealed(incidentId) != null) Estado.READY else Estado.NONE
        val status = runCatching { JSONObject(json.readText()).optString("status") }.getOrNull()
        return if (status == "failed") Estado.FAILED else Estado.READY
    }

    /** Ya no hay nada que esperar: hecha (bien o mal) o sin trabajo. */
    fun terminada(incidentId: String): Boolean = estado(incidentId) != Estado.WORKING

    /**
     * Si todavía puede necesitar el vídeo en claro: en curso, en cola o con la marca
     * de pendiente que sobrevive a un reinicio (antes de que [resumePending] la
     * vuelva a encolar, [estado] no la ve).
     */
    fun necesitaElVideo(incidentId: String): Boolean =
        // Apagada, una marca de pendiente de antes no debe retener el claro para siempre.
        activa && (!terminada(incidentId) || File(dirOf(incidentId), PENDING).isFile)

    /**
     * El JSON del contrato en claro: lo que se manda al teléfono (§7). Vive en el
     * almacenamiento privado de la app y no en la sdcard: lleva el texto de lo que
     * se habló (EVD-002, 25-oct-2026). Los de antes se mudan al leerlos.
     */
    fun plainJson(incidentId: String): File? {
        val privado = privateDirOf(incidentId)
        dirOf(incidentId).listFiles { f -> f.name.endsWith(JSON_SUFFIX) }?.forEach { viejo ->
            runCatching {
                val destino = File(privado, viejo.name)
                if (!destino.isFile) viejo.copyTo(destino)
                if (viejo.delete()) Log.i(TAG, "$incidentId: transcripción en claro pasa a almacenamiento privado")
            }.onFailure { Log.e(TAG, "$incidentId: no se pudo mudar ${viejo.name}: ${it.message}") }
        }
        return privado.listFiles { f -> f.name.endsWith(JSON_SUFFIX) }?.firstOrNull()
    }

    private fun privateDirOf(incidentId: String): File =
        File(EvidenceStore.privateDir(incidentId), DIR).also { it.mkdirs() }

    /** El `.fev` que se sube, si ya está cifrado. */
    fun sealed(incidentId: String): File? =
        dirOf(incidentId).listFiles { f -> f.name.endsWith(JSON_SUFFIX + EvidenceCrypto.EXTENSION) }
            ?.firstOrNull()

    fun dirOf(incidentId: String): File = File(EvidenceStore.incidentDir(incidentId), DIR)

    // ── Trabajo ──────────────────────────────────────────────────────────────

    private const val JSON_SUFFIX = ".transcript.json"

    private fun submit(incidentId: String) {
        if (!queued.add(incidentId)) return
        executor.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            current = incidentId
            progress = 0
            queued.remove(incidentId)
            try {
                run(incidentId)
            } catch (t: Throwable) {
                Log.e(TAG, "$incidentId: ${t.message}", t)
            } finally {
                current = null
            }
        }
    }

    /**
     * Whisper es lo más pesado que le queda a la unidad tras grabar: con la batería
     * escasa y sin cargar espera ([Bateria], 2026-12-02). La marca de pendiente sigue
     * en disco, así que un apagado mientras espera no pierde el trabajo.
     */
    private fun esperarCarga(incidentId: String) {
        if (!Bateria.escasa()) return
        Log.w(TAG, "$incidentId: batería ${Bateria.nivel}% sin cargar — la transcripción espera a la carga")
        while (Bateria.escasa()) Thread.sleep(30_000)
        Log.i(TAG, "$incidentId: batería ${Bateria.nivel}% — sigue la transcripción")
    }

    private fun run(incidentId: String) {
        val dir = dirOf(incidentId).also { it.mkdirs() }
        val pending = File(dir, PENDING)

        var json = plainJson(incidentId)
        if (json == null) {
            val media = runCatching { File(JSONObject(pending.readText()).getString("media")) }.getOrNull()
            if (media == null) {
                Log.e(TAG, "$incidentId: marca de pendiente ilegible — se descarta")
                pending.delete()
                return
            }
            esperarCarga(incidentId)
            json = File(privateDirOf(incidentId), media.name.removeSuffix(".mp4") + JSON_SUFFIX)
            json.writeText(transcribe(incidentId, media).toString())
            Log.d(TAG, "$incidentId: transcripción escrita (${json.length()} B)")
        }

        // Cifrado. Si falla, la marca se queda y el siguiente arranque lo reintenta:
        // a diferencia del vídeo, la transcripción no sale nunca en claro.
        // El .fev sí va a la sdcard, junto al resto de la evidencia cifrada.
        // Se cifra aparte y se renombra: un «Sí» o un arranque mientras se cifra no
        // deben encontrar un .fev a medias ([sealed] solo mira el nombre definitivo).
        if (sealed(incidentId) == null) {
            val definitivo = File(dir, json.name + EvidenceCrypto.EXTENSION)
            val temporal = File(dir, definitivo.name + ".tmp")
            if (EvidenceCrypto.seal(json, temporal) == null || !temporal.renameTo(definitivo)) {
                Log.e(TAG, "$incidentId: no se pudo cifrar la transcripción — se reintentará")
                return
            }
        }
        pending.delete()
        progress = 100

        onReady?.invoke(incidentId)
        UploadService.startTranscript(appContext, incidentId)
    }

    /** El JSON del contrato (§3). Nunca lanza: un fallo es `status=failed`. */
    private fun transcribe(incidentId: String, media: File): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val segments = JSONArray()
        var duration: Double? = null
        var language: String? = null
        var languageProb: Double? = null
        var status: String
        var error: String? = null
        var sha256Plain = ""

        val pcm = File(appContext.cacheDir, "transcript_$incidentId.pcm")
        var ctx = 0L
        try {
            if (!media.isFile) throw IllegalStateException("no está el vídeo en claro: ${media.name}")
            WhisperNative.loadError?.let { throw IllegalStateException("whisper no cargó: ${it.message}") }
            sha256Plain = EvidenceCrypto.sha256(media)

            duration = decodeWhenIdle(media, pcm)
            ctx = WhisperNative.nativeInit(appContext.assets, WhisperNative.MODEL_ASSET)
            if (ctx == 0L) throw IllegalStateException("no se pudo cargar el modelo")
            Log.d(TAG, "$incidentId: ${"%.1f".format(duration)} s de audio, ${WhisperNative.nativeSystemInfo()}")

            PcmFile(pcm).use { audio ->
                if (audio.samples >= SR / 2) {
                    detectarIdioma(ctx, audio)?.let { (id, prob) ->
                        language = WhisperNative.nativeLangStr(id)
                        languageProb = round2(prob)
                    }
                }
                Log.d(TAG, "$incidentId: idioma $language (${languageProb})")

                var pos = 0L
                while (pos < audio.samples) {
                    val rest = audio.samples - pos
                    val end = if (rest <= (WINDOW_SECONDS + LAST_WINDOW_SLACK_SECONDS).toLong() * SR) audio.samples
                              else audio.quietestCut(pos + WINDOW_SECONDS.toLong() * SR, CUT_SEARCH_SECONDS * SR)
                    val chunk = audio.read(pos, (end - pos).toInt())
                    transcribeWindowWhenIdle(ctx, chunk, language ?: "auto", pos, audio.samples)

                    val offset = pos.toDouble() / SR
                    for (i in 0 until WhisperNative.nativeSegmentCount(ctx)) {
                        val text = String(WhisperNative.nativeSegmentText(ctx, i), Charsets.UTF_8).trim()
                        if (text.isEmpty()) continue
                        segments.put(JSONObject().apply {
                            put("id", segments.length())
                            put("start", round2(offset + WhisperNative.nativeSegmentT0(ctx, i) / 100.0))
                            put("end", round2(offset + WhisperNative.nativeSegmentT1(ctx, i) / 100.0))
                            put("text", text)
                        })
                    }
                    pos = end
                }
            }
            status = if (segments.length() == 0) "no_speech" else "complete"
            // Solo se avisa, sin el texto: puede ser un invento o alguien que repite. Aparte,
            // para que un fallo aquí no convierta en failed una transcripción terminada.
            runCatching {
                Repeticiones.rachas(List(segments.length()) { segments.getJSONObject(it).getString("text") })
                    .forEach {
                        Log.w(TAG, "$incidentId: frase repetida ${it.veces} veces desde el segmento " +
                            "${it.desde} — puede ser inventada")
                    }
            }.onFailure { Log.w(TAG, "$incidentId: no se pudieron buscar repeticiones: ${it.javaClass.simpleName}") }
        } catch (e: AudioPcm.NoAudioTrack) {
            status = "failed"; error = e.message
        } catch (t: Throwable) {
            // OutOfMemoryError incluido: mejor un failed explicado que nada.
            Log.e(TAG, "$incidentId: fallo transcribiendo", t)
            status = "failed"; error = t.message ?: t.javaClass.simpleName
        } finally {
            if (ctx != 0L) WhisperNative.nativeFree(ctx)
            pcm.delete()
        }
        if (status == "failed") segments.let { while (it.length() > 0) it.remove(0) }

        val elapsed = (SystemClock.elapsedRealtime() - started) / 1000.0
        Log.d(TAG, "$incidentId: $status, ${segments.length()} segmentos en ${"%.0f".format(elapsed)} s")

        val unit = BodycamIdentity.bwcId(appContext)
        return JSONObject().apply {
            put("schema", SCHEMA)
            put("incident_id", "$unit/$incidentId")
            put("source", JSONObject().apply {
                put("sha256_plain", sha256Plain)
                put("duration", duration?.let { round2(it) } ?: JSONObject.NULL)
                put("recorded_at", iso(EvidenceStore.startMillisOf(media)))
                put("recorded_by", "bodycam")
            })
            put("device", JSONObject().apply {
                put("app", "bodycam")
                put("unit_id", unit)
                put("device_model", android.os.Build.MODEL)
            })
            put("engine", JSONObject().apply {
                put("name", ENGINE)
                put("version", if (WhisperNative.loadError == null) WhisperNative.nativeVersion() else JSONObject.NULL)
                put("model", WhisperNative.MODEL_NAME)
                put("model_sha256", MODEL_SHA256)
            })
            put("created_at", iso(System.currentTimeMillis()))
            put("processing_seconds", round2(elapsed))
            put("status", status)
            put("error", error ?: JSONObject.NULL)
            put("language", language ?: JSONObject.NULL)
            put("language_probability", languageProb ?: JSONObject.NULL)
            put("text", (0 until segments.length()).joinToString(" ") { segments.getJSONObject(it).getString("text") })
            put("segments", segments)
        }
    }

    // ── Ceder la CPU a la grabación ──────────────────────────────────────────

    private fun busy() = RecordingActivity.isRecording

    private fun waitWhileBusy() {
        var logged = false
        while (busy()) {
            if (!logged) { Log.d(TAG, "grabando: transcripción en pausa"); logged = true }
            Thread.sleep(1_000)
        }
    }

    private fun decodeWhenIdle(media: File, pcm: File): Double {
        while (true) {
            waitWhileBusy()
            try {
                return AudioPcm.decodeToPcm16k(media, pcm, shouldStop = ::busy)
            } catch (_: InterruptedException) {
                pcm.delete()   // a medias no sirve: se repite entero, son segundos
            }
        }
    }

    /**
     * El idioma, con los tramos con más voz ([IdiomaPorVoz]); si no se encuentra voz,
     * con los primeros 30 s, como antes. Cada tramo es una pasada más de Whisper: entre
     * una y otra se espera si se está grabando, pero una ya empezada no se corta.
     */
    private fun detectarIdioma(ctx: Long, audio: PcmFile): Pair<Int, Double>? {
        val inicio = SystemClock.elapsedRealtime()
        val primeros = minOf(audio.samples, IdiomaPorVoz.TRAMO_SEGUNDOS.toLong() * SR).toInt()
        val tramos = IdiomaPorVoz.tramos(audio.samples, SR) { desde, n -> audio.read(desde, n) }
            .ifEmpty { listOf(IdiomaPorVoz.Tramo(0, primeros, 1.0)) }
        val resultados = tramos.mapNotNull { t ->
            waitWhileBusy()
            WhisperNative.nativeDetectLanguage(ctx, audio.read(t.desde, t.muestras), THREADS)
                ?.let { probs -> t.voz to probs }
        }
        // Con las esperas incluidas. Para medir en la unidad lo que añade la detección.
        Log.d(TAG, "idioma con ${resultados.size} de ${tramos.size} tramos (segundo+voz): " +
            "${tramos.map { "${it.desde / SR}+${round2(it.voz)}" }}, " +
            "${SystemClock.elapsedRealtime() - inicio} ms")
        return IdiomaPorVoz.combinar(resultados)
    }

    /**
     * Un trozo, repitiéndolo si una grabación lo interrumpe. Un vigía levanta el
     * abandono en whisper en cuanto empieza a grabarse otro incidente.
     */
    private fun transcribeWindowWhenIdle(ctx: Long, chunk: FloatArray, lang: String, pos: Long, total: Long) {
        while (true) {
            waitWhileBusy()
            WhisperNative.nativeSetAbort(false)
            val running = AtomicBoolean(true)
            val watchdog = Thread {
                while (running.get()) {
                    if (busy()) { WhisperNative.nativeSetAbort(true); return@Thread }
                    progress = ((pos + chunk.size * WhisperNative.nativeProgress() / 100.0) * 100 / total)
                        .toInt().coerceIn(0, 99)
                    try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                }
            }.apply { name = "Transcriber-vigia"; start() }

            val rc = try {
                WhisperNative.nativeTranscribe(ctx, chunk, lang, THREADS)
            } finally {
                running.set(false)
                watchdog.interrupt()
                watchdog.join()
            }
            if (rc == 0) return
            if (busy()) {
                Log.d(TAG, "trozo abandonado por una grabación: se repite al parar")
                continue
            }
            throw IllegalStateException("whisper_full devolvió $rc")
        }
    }

    // ── Utilidades ───────────────────────────────────────────────────────────

    private fun round2(v: Double) = Math.round(v * 100) / 100.0

    private fun iso(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))
}
