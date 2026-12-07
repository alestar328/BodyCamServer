package com.falconone.bodycamserver

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

private const val TAG = "GrabadorEvidencia"

/**
 * El grabador del anillo y del incidente. Sustituye a MediaRecorder desde el
 * 2026-11-22 para que el micrófono tenga un solo dueño ([MicrofonoCompartido]).
 *
 *     cámara ──> [surface] ──> H.264 (MediaCodec) ──┐
 *                                                   ├─> MediaMuxer ─> SEG_<inicio>.mp4
 *     micro ──> AudioRecord ──> AAC (MediaCodec) ───┘
 *                     └──────> MicrofonoCompartido ─> directo de supervisión
 *
 * **Segmentos.** Con MediaRecorder el corte era por tamaño (setNextOutputFile).
 * Aquí es por tiempo: en el primer fotograma clave a partir de [SEGMENTO_US], con un
 * clave por segundo. Así cada segmento empieza en un clave, como antes, y el audio
 * se reparte por marca de tiempo: lo anterior al clave se queda en el segmento que
 * se cierra y lo demás pasa al nuevo. No se pierde ni se repite ninguna muestra.
 *
 * Los avisos imitan los de MediaRecorder para que [RecordingActivity] y
 * [EvidenceStore] sigan igual:
 *  - [alAbrir] (síncrono, antes de crear el fichero) = setNextOutputFile: el
 *    fichero nuevo ya es intocable para el anillo;
 *  - [alSellar] (síncrono, el nuevo ya escribe) = NEXT_OUTPUT_FILE_STARTED: el
 *    viejo está cerrado y completo.
 *
 * El último segmento no se avisa: lo cierra [parar], igual que MediaRecorder.stop().
 *
 * **Relojes.** El vídeo lleva la marca de la cámara. El audio se pone en ese mismo
 * reloj ([relojRealtime]: la cámara usa elapsedRealtime; si no, el monotónico) y
 * se cuenta por muestras, reanclando si se aleja más de 100 ms del reloj.
 */
internal class GrabadorEvidencia(
    private val perfil: RecordingProfile,
    private val orientacion: Int,
    private val relojRealtime: Boolean,
    primerFichero: File,
    private val nuevoFichero: () -> File,
    private val alAbrir: (File) -> Unit,
    private val alSellar: (File) -> Unit,
    private val alFallar: (String) -> Unit,
) {
    companion object {
        const val AUDIO_HZ = 48_000
        private const val AUDIO_BITRATE = 64_000
        private const val FPS = 30
        private const val CLAVE_CADA_S = 1
        const val SEGMENTO_US = 15_000_000L

        /** 20 ms por lectura: múltiplo de los 10 ms que espera Agora. */
        private const val MUESTRAS_POR_LECTURA = AUDIO_HZ / 50

        /** Más allá de esto el audio no espera al vídeo (cámara parada): se escribe igual. */
        private const val AUDIO_ADELANTADO_MAX_US = 3_000_000L
        private const val REANCLA_US = 100_000L
    }

    /** El destino de la cámara para la grabación (en lugar de MediaRecorder.getSurface()). */
    lateinit var surface: Surface
        private set

    /** El fichero que se está escribiendo ahora mismo. */
    @Volatile var actual: File = primerFichero
        private set

    private var video: MediaCodec? = null
    private var audio: MediaCodec? = null
    private var mic: AudioRecord? = null
    private var efectos: EfectosMicrofono.Abiertos? = null

    private class Muestra(val datos: ByteArray, val ptsUs: Long, val flags: Int)

    // Todo lo del muxer va bajo este cerrojo: escriben el hilo del vídeo y el del audio.
    private val cerrojo = Any()
    private var muxer: MediaMuxer? = null
    private var pistaVideo = -1
    private var pistaAudio = -1
    private var formatoVideo: MediaFormat? = null
    /** El del códec tal cual, por si el muxer no acepta el recortado. */
    private var formatoVideoSinRecorte: MediaFormat? = null
    private var formatoAudio: MediaFormat? = null
    private var inicioSegmentoUs = -1L
    private var ultimoVideoUs = -1L
    private var ultimoAudioEscritoUs = -1L
    private var muestrasDelSegmento = 0
    private val colaAudio = ArrayDeque<Muestra>()
    private var claveYaPedido = false
    @Volatile private var roto = false

    @Volatile private var corriendo = false
    private var hiloVideo: Thread? = null
    private var hiloAudio: Thread? = null

    /** Para el log al parar. */
    private var segmentosCerrados = 0
    private var lecturasSinHueco = 0L
    private var aacDescartados = 0L

    /** Monta los dos códecs y el micro. Lanza si algo falla, sin dejar nada abierto. */
    fun preparar() {
        try {
            val fv = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, perfil.width, perfil.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, perfil.bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, CLAVE_CADA_S)
            }
            video = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                it.configure(fv, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = it.createInputSurface()
            }
            val fa = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_HZ, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MUESTRAS_POR_LECTURA * 2 * 4)
            }
            audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(fa, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val minimo = AudioRecord.getMinBufferSize(AUDIO_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            mic = AudioRecord(
                MediaRecorder.AudioSource.MIC, AUDIO_HZ, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minimo * 4, AUDIO_HZ * 2 / 2),
            ).also {
                check(it.state == AudioRecord.STATE_INITIALIZED) { "el micro no se pudo abrir (¿lo tiene otro?)" }
                // TOR 5: supresión de ruido y demás, si el equipo los ofrece. Nunca lanza.
                efectos = EfectosMicrofono.activar(it.audioSessionId)
            }
            Log.d(TAG, "preparado ${perfil.label} ${perfil.bitRate / 1000} kbps + AAC ${AUDIO_HZ / 1000} kHz, " +
                "reloj ${if (relojRealtime) "realtime" else "monotónico"}")
        } catch (e: Exception) {
            liberar()
            throw e
        }
    }

    fun empezar() {
        val v = video ?: error("sin preparar")
        val a = audio ?: error("sin preparar")
        val m = mic ?: error("sin preparar")
        v.start()
        a.start()
        m.startRecording()
        if (m.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            liberar()
            error("el micro no empezó a grabar (¿lo tiene otro?)")
        }
        corriendo = true
        MicrofonoCompartido.activo = true
        hiloVideo = Thread({ bucleVideo(v) }, "FalconVideoEnc").also { it.start() }
        hiloAudio = Thread({ bucleAudio(m, a) }, "FalconMic").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
    }

    /**
     * Cierra el segmento en curso y lo deja completo en disco. Bloquea hasta que
     * está escrito, como MediaRecorder.stop(): quien llama lo mueve justo después.
     * La cámara tiene que haber dejado de mandar fotogramas antes.
     */
    fun parar() {
        if (!corriendo) { liberar(); return }
        val t0 = SystemClock.elapsedRealtime()
        corriendo = false
        MicrofonoCompartido.activo = false
        runCatching { mic?.stop() }               // desbloquea el read()
        hiloAudio?.join(2_000)
        val t1 = SystemClock.elapsedRealtime()
        runCatching { video?.signalEndOfInputStream() }
        hiloVideo?.join(3_000)
        val t2 = SystemClock.elapsedRealtime()
        synchronized(cerrojo) {
            volcarAudioHasta(Long.MAX_VALUE)
            cerrarMuxer()
        }
        val t3 = SystemClock.elapsedRealtime()
        liberar()
        Log.d(TAG, "parado en ${SystemClock.elapsedRealtime() - t0} ms (micro ${t1 - t0}, " +
            "vídeo ${t2 - t1}${if (hiloVideo?.isAlive == true) " SIN FIN" else ""}, cierre ${t3 - t2}): " +
            "$segmentosCerrados segmentos, último ${actual.name}, $lecturasSinHueco lecturas de micro, " +
            "$aacDescartados bloques AAC descartados")
    }

    private fun liberar() {
        MicrofonoCompartido.activo = false
        efectos?.liberar(); efectos = null   // antes que el micro, que es su sesión
        runCatching { mic?.release() }
        runCatching { video?.stop() }
        runCatching { video?.release() }
        runCatching { audio?.stop() }
        runCatching { audio?.release() }
        if (::surface.isInitialized) runCatching { surface.release() }
        mic = null; video = null; audio = null
    }

    // ── Vídeo ────────────────────────────────────────────────────────────────

    private fun bucleVideo(v: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var finPedidoEn = 0L
        try {
            while (true) {
                if (!corriendo) {
                    if (finPedidoEn == 0L) finPedidoEn = SystemClock.elapsedRealtime()
                    else if (SystemClock.elapsedRealtime() - finPedidoEn > 2_500) break
                }
                val i = v.dequeueOutputBuffer(info, 10_000)
                when {
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = v.outputFormat
                        val recortado = recortar(f)
                        synchronized(cerrojo) {
                            formatoVideoSinRecorte = f
                            formatoVideo = recortado ?: f
                        }
                    }
                    i >= 0 -> {
                        val buf = v.getOutputBuffer(i)
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buf != null && !config && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            synchronized(cerrojo) { escribirVideo(v, buf, info) }
                        }
                        v.releaseOutputBuffer(i, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (e: Exception) {
            if (corriendo) fallar("codificador de vídeo: ${e.message}")
        }
    }

    /** Bajo [cerrojo]. */
    private fun escribirVideo(v: MediaCodec, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (roto) return
        val clave = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val pts = info.presentationTimeUs
        if (muxer == null) {
            // El primer segmento arranca en un clave y con las dos pistas conocidas.
            if (!clave || formatoAudio == null || formatoVideo == null) {
                if (!claveYaPedido && formatoAudio != null) {
                    claveYaPedido = true
                    pedirClave(v)
                }
                return
            }
            abrirMuxer(actual, pts)
        } else if (clave && pts - inicioSegmentoUs >= SEGMENTO_US) {
            rotar(pts)
            if (roto) return
        }
        volcarAudioHasta(pts)
        try {
            muxer?.writeSampleData(pistaVideo, buf, info)
            ultimoVideoUs = pts
            muestrasDelSegmento++
        } catch (e: Exception) {
            fallar("escribir vídeo: ${e.message}")
        }
    }

    private fun pedirClave(v: MediaCodec) {
        runCatching { v.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /** Bajo [cerrojo]. El audio anterior al clave se queda en el viejo. */
    private fun rotar(clavePts: Long) {
        volcarAudioHasta(clavePts - 1)
        val viejo = actual
        cerrarMuxer()
        val nuevo = nuevoFichero()
        alAbrir(nuevo)
        actual = nuevo
        abrirMuxer(nuevo, clavePts)
        Log.d(TAG, "rotación: ${viejo.name} cerrado, sigue ${nuevo.name}")
        if (!roto) alSellar(viejo)
    }

    /**
     * Una copia del formato del códec con el SPS recortado a [RecordingProfile.visibleHeight]
     * (TOR línea 1), o null si no hace falta o no se puede: entonces se graba como
     * siempre. Un fallo aquí nunca para la grabación.
     */
    private fun recortar(original: MediaFormat): MediaFormat? {
        if (perfil.visibleHeight == perfil.height) return null
        return try {
            val csd = original.getByteBuffer("csd-0") ?: run {
                Log.w(TAG, "sin csd-0: se graba ${perfil.width}x${perfil.height} sin recorte")
                return null
            }
            val bytes = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
            val nuevo = SpsRecorte.recortarCsd(bytes, perfil.recorteArriba, perfil.recorteAbajo) ?: run {
                Log.w(TAG, "SPS no recortable: se graba ${perfil.width}x${perfil.height} sin recorte")
                return null
            }
            // getOutputFormat() devuelve un objeto nuevo en cada llamada: este es solo nuestro.
            MediaFormat.createVideoFormat(
                original.getString(MediaFormat.KEY_MIME) ?: MediaFormat.MIMETYPE_VIDEO_AVC,
                perfil.width, perfil.visibleHeight,
            ).apply {
                setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(nuevo))
                original.getByteBuffer("csd-1")?.let { setByteBuffer("csd-1", it.duplicate()) }
            }.also { Log.i(TAG, "SPS recortado: ${perfil.width}x${perfil.height} → ${perfil.label}") }
        } catch (e: Exception) {
            Log.w(TAG, "recorte del SPS: ${e.message}; se graba sin recorte")
            null
        }
    }

    private fun abrirMuxer(f: File, inicioUs: Long) {
        try {
            val m = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientacion)
            pistaVideo = try {
                m.addTrack(formatoVideo!!)
            } catch (e: Exception) {
                // El recorte no puede costar la evidencia: se vuelve al formato del
                // códec, y ya para el resto de esta grabación.
                val original = formatoVideoSinRecorte
                if (original == null || original === formatoVideo) throw e
                Log.e(TAG, "el muxer no acepta el SPS recortado (${e.message}): se graba sin recorte")
                formatoVideo = original
                m.addTrack(original)
            }
            pistaAudio = m.addTrack(formatoAudio!!)
            m.start()
            muxer = m
            inicioSegmentoUs = inicioUs
            muestrasDelSegmento = 0
        } catch (e: Exception) {
            muxer = null
            fallar("abrir ${f.name}: ${e.message}")
        }
    }

    private fun cerrarMuxer() {
        val m = muxer ?: return
        muxer = null
        val vacio = muestrasDelSegmento == 0
        try {
            if (!vacio) m.stop()
            segmentosCerrados++
        } catch (e: Exception) {
            Log.e(TAG, "cerrar ${actual.name}: ${e.message}")
        } finally {
            runCatching { m.release() }
        }
        // Un MP4 sin muestras no se puede abrir: mejor no dejarlo como evidencia rota.
        if (vacio && actual.delete()) Log.w(TAG, "${actual.name} sin muestras: borrado")
    }

    // ── Audio ────────────────────────────────────────────────────────────────

    private fun relojUs(): Long =
        if (relojRealtime) SystemClock.elapsedRealtimeNanos() / 1000 else System.nanoTime() / 1000

    private fun bucleAudio(m: AudioRecord, a: MediaCodec) {
        val pcm = ByteArray(MUESTRAS_POR_LECTURA * 2)
        val info = MediaCodec.BufferInfo()
        var total = 0L
        var anclaUs = -1L
        var ultimoPts = -1L
        try {
            while (corriendo) {
                val n = m.read(pcm, 0, pcm.size)
                if (n <= 0) {
                    if (n < 0 && corriendo) Log.w(TAG, "read del micro: $n")
                    continue
                }
                val muestras = n / 2
                // Marca del principio de este bloque: lo que acaba de llegar menos lo que dura.
                val esperado = relojUs() - muestras * 1_000_000L / AUDIO_HZ
                if (anclaUs < 0) anclaUs = esperado - total * 1_000_000L / AUDIO_HZ
                var pts = anclaUs + total * 1_000_000L / AUDIO_HZ
                if (abs(pts - esperado) > REANCLA_US) {
                    anclaUs = esperado - total * 1_000_000L / AUDIO_HZ
                    pts = esperado
                }
                if (pts <= ultimoPts) pts = ultimoPts + 1
                ultimoPts = pts
                total += muestras
                lecturasSinHueco++

                MicrofonoCompartido.publicar(pcm, n, pts)
                alimentarAac(a, pcm, n, pts, fin = false)
                drenarAac(a, info)
            }
            // Fin: que el AAC suelte lo que le quede.
            alimentarAac(a, pcm, 0, ultimoPts + 1, fin = true)
            val hasta = SystemClock.elapsedRealtime() + 1_000
            while (SystemClock.elapsedRealtime() < hasta) {
                if (drenarAac(a, info)) break
                Thread.sleep(5)
            }
        } catch (e: Exception) {
            if (corriendo) fallar("micro/AAC: ${e.message}")
        }
    }

    private fun alimentarAac(a: MediaCodec, pcm: ByteArray, n: Int, pts: Long, fin: Boolean) {
        val i = a.dequeueInputBuffer(if (fin) 50_000 else 10_000)
        if (i < 0) { aacDescartados++; return }
        val buf = a.getInputBuffer(i) ?: return
        buf.clear()
        if (n > 0) buf.put(pcm, 0, n)
        a.queueInputBuffer(i, 0, n, pts, if (fin) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
    }

    /** Devuelve true al ver el fin de flujo. */
    private fun drenarAac(a: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        while (true) {
            val i = a.dequeueOutputBuffer(info, 0)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    synchronized(cerrojo) { formatoAudio = a.outputFormat }
                i >= 0 -> {
                    val buf = a.getOutputBuffer(i)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && !config && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val datos = ByteArray(info.size).also { buf.get(it) }
                        synchronized(cerrojo) {
                            colaAudio.addLast(Muestra(datos, info.presentationTimeUs, info.flags))
                            // Sin imagen aún (la cámara arrancando): no se acumula sin fin.
                            if (muxer == null && colaAudio.size > 300) colaAudio.removeFirst()
                            // Sin vídeo que lo empuje (cámara parada), el audio no espera para siempre.
                            if (ultimoVideoUs >= 0 && info.presentationTimeUs - ultimoVideoUs > AUDIO_ADELANTADO_MAX_US) {
                                volcarAudioHasta(info.presentationTimeUs)
                            }
                        }
                    }
                    a.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    /**
     * Bajo [cerrojo]. Escribe el audio que el vídeo ya ha alcanzado. Lo anterior al
     * principio del primer segmento se tira: es de antes de que hubiera imagen.
     */
    private fun volcarAudioHasta(limiteUs: Long) {
        val info = MediaCodec.BufferInfo()
        while (colaAudio.isNotEmpty() && colaAudio.first().ptsUs <= limiteUs) {
            val s = colaAudio.removeFirst()
            val m = muxer ?: continue
            if (roto || s.ptsUs < inicioSegmentoUs || s.ptsUs <= ultimoAudioEscritoUs) continue
            info.set(0, s.datos.size, s.ptsUs, s.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv())
            try {
                m.writeSampleData(pistaAudio, ByteBuffer.wrap(s.datos), info)
                ultimoAudioEscritoUs = s.ptsUs
                muestrasDelSegmento++
            } catch (e: Exception) {
                fallar("escribir audio: ${e.message}")
                return
            }
        }
    }

    private fun fallar(motivo: String) {
        if (roto) return
        roto = true
        Log.e(TAG, motivo)
        alFallar(motivo)
    }
}
