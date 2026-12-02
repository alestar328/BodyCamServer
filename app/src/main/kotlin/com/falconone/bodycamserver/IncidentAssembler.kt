package com.falconone.bodycamserver

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

private const val TAG = "FalconAssembler"

/**
 * Ensambla los segmentos de un incidente en **un único MP4**.
 *
 * Así funcionan las bodycam policiales: la unidad graba continuamente en
 * segmentos internos (el anillo), pero la evidencia que ve el mundo es un solo
 * vídeo que arranca ~20 s antes de la pulsación y termina al parar. Los
 * segmentos son un detalle del mecanismo de buffer y desaparecen al cerrar.
 *
 * **No recodifica.** Todos los segmentos de un incidente salen de la misma
 * sesión de MediaRecorder (rotación por setNextOutputFile), así que comparten
 * configuración de códec: basta copiar las muestras H.264/AAC al fichero final
 * desplazando sus marcas de tiempo (remux). El coste es de I/O — del orden de
 * copiar el fichero — no de CPU, que en este SoC es lo que no sobra.
 *
 * Hasta el 2026-09-11 aquí se quemaba también el rótulo del oficial, y eso SÍ
 * recodificaba: la evidencia sellada era una segunda generación del vídeo. El
 * rótulo pasó al proxy (IncidentProxy); el original sale como lo grabó la cámara.
 *
 * Corre en un hilo propio tras cerrar el grabador: el anillo ya está rearmado
 * y escribe en buffer/, esto solo lee y escribe en incidents/<id>/.
 */
object IncidentAssembler {

    /**
     * Une los segmentos del incidente en un único MP4 con nombre de evidencia
     * (placa_fecha_hora del primer segmento). Las piezas se borran solo cuando el
     * vídeo ya tiene su nombre definitivo y se ha comprobado (ver [PublicarUnido]).
     *
     * Devuelve el fichero final, o null si algo falló. En ese caso las piezas se
     * conservan, en la carpeta del incidente o en `segmentos/`.
     */
    fun assemble(incidentId: String): File? {
        val segments = EvidenceStore.incidentSegments(incidentId)
        if (segments.isEmpty()) {
            Log.w(TAG, "incidente sin segmentos: $incidentId")
            return null
        }

        val startMillis = EvidenceStore.startMillisOf(segments.first())
        // Un solo segmento ya es el vídeo final, con su nombre de evidencia: no hay
        // nada que coser, pero sí que comprobar que se puede leer.
        if (segments.size == 1) {
            if ((contar(segments[0])?.video ?: 0) > 0) return segments[0]
            Log.e(TAG, "$incidentId: ${segments[0].name} no tiene vídeo legible — se conserva")
            return null
        }

        // Extensión .tmp mientras se construye: incidentSegments() y el servidor
        // HTTP solo miran .mp4, así que nadie puede listar ni subir un vídeo a
        // medio coser.
        val work = File(EvidenceStore.incidentDir(incidentId), EstadoIncidente.TEMPORAL)
        if (work.exists()) {
            // Puede ser la única copia de un cierre cortado: no se pisa.
            Log.e(TAG, "$incidentId: ya hay un ${work.name} — no se toca nada")
            return null
        }
        val escritas = try {
            remux(segments, work)
        } catch (e: Exception) {
            Log.e(TAG, "ensamblado de $incidentId falló: ${e.message} — se conservan los segmentos")
            work.delete()
            return null
        }

        val final = File(EvidenceStore.incidentDir(incidentId), EvidenceStore.evidenceName(incidentId, startMillis))
        val publicador = PublicarUnido(comprobar = { f ->
            val leidas = contar(f)
            if (leidas != escritas) Log.e(TAG, "$incidentId: ${f.name} tiene $leidas y se escribieron $escritas")
            leidas == escritas
        })
        return when (val r = publicador.publicar(work, final, segments)) {
            is PublicarUnido.Resultado.Hecho -> {
                if (r.sinBorrar > 0) Log.w(TAG, "$incidentId: ${r.sinBorrar} piezas sin borrar")
                Log.d(TAG, "$incidentId ensamblado: ${final.name} (${final.length() / 1_048_576} MB, $escritas)")
                r.video
            }
            is PublicarUnido.Resultado.Fallo -> {
                Log.e(TAG, "ensamblado de $incidentId falló: ${r.motivo} — se conservan las piezas")
                null
            }
        }
    }

    /** Muestras por pista: lo que se escribió tiene que ser lo que se lee después. */
    private data class Muestras(val video: Int, val audio: Int)

    /** Recorre [file] entero. Null si no se puede leer. */
    private fun contar(file: File): Muestras? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val esVideo = HashMap<Int, Boolean>()
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                esVideo[i] = mime.startsWith("video/")
                extractor.selectTrack(i)
            }
            val buffer = ByteBuffer.allocateDirect(1 shl 20)
            var video = 0
            var audio = 0
            while (extractor.readSampleData(buffer, 0) >= 0) {
                if (esVideo[extractor.sampleTrackIndex] == true) video++ else audio++
                extractor.advance()
            }
            Muestras(video, audio)
        } catch (e: Exception) {
            Log.e(TAG, "${file.name} no se puede leer: ${e.message}")
            null
        } finally {
            extractor.release()
        }
    }

    /**
     * Copia las muestras de todos los segmentos, en orden, a un único MP4. Lanza si
     * algún segmento no aporta vídeo: el resultado tendría un hueco.
     */
    private fun remux(segments: List<File>, out: File): Muestras {
        var video = 0
        var audio = 0
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        // La rotación vive en los metadatos del MP4, no en los frames: hay que
        // copiarla o el vídeo final saldría tumbado.
        muxer.setOrientationHint(rotationOf(segments.first()))

        var videoTrack = -1
        var audioTrack = -1
        var offsetUs = 0L
        val buffer = ByteBuffer.allocateDirect(1 shl 20)  // 1 MB: sobra para un keyframe 720p
        val info = MediaCodec.BufferInfo()
        var started = false

        try {
            for (segment in segments) {
                val extractor = MediaExtractor()
                extractor.setDataSource(segment.absolutePath)
                try {
                    // Las pistas del muxer se crean con los formatos del PRIMER
                    // segmento; los demás comparten códec por venir de la misma
                    // sesión de grabación, así que solo se mapean.
                    val trackMap = HashMap<Int, Int>()
                    var segmentEndUs = 0L
                    for (i in 0 until extractor.trackCount) {
                        val format = extractor.getTrackFormat(i)
                        val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                        when {
                            mime.startsWith("video/") -> {
                                if (videoTrack < 0) videoTrack = muxer.addTrack(format)
                                trackMap[i] = videoTrack
                            }
                            mime.startsWith("audio/") -> {
                                if (audioTrack < 0) audioTrack = muxer.addTrack(format)
                                trackMap[i] = audioTrack
                            }
                        }
                        if (trackMap.containsKey(i)) {
                            extractor.selectTrack(i)
                            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                                segmentEndUs = maxOf(segmentEndUs, format.getLong(MediaFormat.KEY_DURATION))
                            }
                        }
                    }
                    if (!started) { muxer.start(); started = true }
                    val videoAntes = video

                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val track = trackMap[extractor.sampleTrackIndex]
                        if (track != null) {
                            info.offset = 0
                            info.size = size
                            info.presentationTimeUs = extractor.sampleTime + offsetUs
                            info.flags =
                                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            muxer.writeSampleData(track, buffer, info)
                            if (track == videoTrack) video++ else audio++
                            segmentEndUs = maxOf(segmentEndUs, extractor.sampleTime)
                        }
                        extractor.advance()
                    }
                    check(video > videoAntes) { "${segment.name} no tiene vídeo" }
                    // El siguiente segmento continúa donde este terminó de verdad
                    // (su duración real, no la nominal): así no hay saltos ni
                    // solapes en la línea de tiempo del vídeo final.
                    offsetUs += segmentEndUs
                } finally {
                    extractor.release()
                }
            }
            muxer.stop()
        } finally {
            try { muxer.release() } catch (_: Exception) {}
        }
        return Muestras(video, audio)
    }

    /** Rotación que el MP4 declara en sus metadatos. La usa también el proxy. */
    fun rotationOf(segment: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(segment.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
