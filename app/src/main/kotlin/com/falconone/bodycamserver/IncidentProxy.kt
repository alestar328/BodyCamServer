package com.falconone.bodycamserver

import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File

private const val TAG = "FalconProxy"

/**
 * Proxy de un incidente: la copia ligera que el backend pasa por un LLM para
 * transcribir lo que ocurre. 720 de lado corto, 15 fps y el rótulo del oficial.
 * Contrato: docs/BACKEND-PROXY-AND-SOS.md del repo de Nexus, §1.
 *
 * El proxy no es evidencia. Se cifra igual que el original porque viaja por red,
 * pero su claro no se conserva nunca (el del original sí, por EVD-007), y el .fev se
 * borra en cuanto se entrega (ver UploadService).
 */
object IncidentProxy {

    /**
     * Si la unidad hace el proxy al cerrar. `false` desde el 2026-12-02, por decisión
     * del usuario: con un vídeo de 10 min a 720p el proxy alargaba el cierre unos
     * 15 min, y un apagado en ese rato lo cortaba (INC_000058). Nexus analiza el
     * original si no hay proxy y el rótulo del oficial lo dibuja el panel al
     * reproducir (aeria-contracts: upload-protocol §6, sos-and-proxy §1.4).
     *
     * El código se queda: los incidentes de antes pueden tener su proxy pendiente
     * de subir, y volver a hacerlo en la unidad es esta línea.
     */
    const val EN_LA_UNIDAD = false

    /** Proxy ya cifrado y lo que hay que declarar de él en el manifest y al subirlo. */
    data class Result(
        val sealed: EvidenceCrypto.Sealed,
        /** `sha256_plain` del ORIGINAL: lo que une las dos piezas en el backend. */
        val proxyOf: String,
        val width: Int,
        val height: Int,
        val fps: Int,
    )

    /**
     * Hace y cifra el proxy de [original]. Null si falla: el incidente sigue su curso
     * sin él, y el backend puede sacar su copia del original.
     */
    fun make(incidentId: String, original: File, proxyOf: String): Result? {
        val dir = EvidenceStore.proxyDir(incidentId).also { it.mkdirs() }
        // El proxy en claro se hace en privado (en una subcarpeta: no es un vídeo del
        // incidente) y solo su .fev va a la carpeta pública.
        val plain = File(File(EvidenceStore.claroDir(incidentId), EvidenceStore.PROXY_DIR).also { it.mkdirs() },
            original.name.removeSuffix(".mp4") + "_proxy.mp4")
        plain.delete()

        val started = System.currentTimeMillis()
        val made = try {
            VideoStamper.makeProxy(original, plain, EvidenceStore.oficialDe(incidentId), IncidentAssembler.rotationOf(original))
        } catch (e: Exception) {
            Log.e(TAG, "$incidentId: el proxy falló: ${e.message}")
            false
        }
        val size = if (made) videoSizeOf(plain) else null
        val sealed = if (made) EvidenceCrypto.seal(plain, File(dir, plain.name + EvidenceCrypto.EXTENSION)) else null
        plain.delete()

        if (size == null || sealed == null) {
            Log.w(TAG, "$incidentId: sin proxy — el backend tendrá que sacarlo del original")
            return null
        }
        Log.d(
            TAG,
            "$incidentId: proxy ${size.first}x${size.second} a ${VideoStamper.PROXY_FPS} fps, " +
                "${sealed.plainBytes / 1024} KB (original ${original.length() / 1024} KB) " +
                "en ${System.currentTimeMillis() - started} ms",
        )
        return Result(sealed, proxyOf, size.first, size.second, VideoStamper.PROXY_FPS)
    }

    /** El proxy cifrado que falta por entregar, o null si no hay o ya se entregó. */
    fun pending(incidentId: String): File? =
        EvidenceStore.proxyDir(incidentId)
            .listFiles { f -> f.isFile && f.name.endsWith(EvidenceCrypto.EXTENSION) }
            ?.firstOrNull { !deliveredMark(incidentId, it).isFile }

    /**
     * Entregado pero sin recibo que permita borrarlo (el stub no lo manda, o el
     * servidor no lo aceptó como `accepted`): no se borra, pero tampoco vuelve a
     * subirse en cada arranque. La marca va en almacenamiento privado porque
     * guarda el recibo, que lleva la identidad de quien subió.
     */
    fun markDelivered(incidentId: String, fev: File, receipt: org.json.JSONObject?) {
        runCatching {
            deliveredMark(incidentId, fev).writeText(
                org.json.JSONObject()
                    .put("filename", fev.name)
                    .put("receipt", receipt ?: org.json.JSONObject.NULL)
                    .put("at_epoch_ms", System.currentTimeMillis())
                    .toString(2)
            )
        }.onFailure { Log.w(TAG, "$incidentId: no se pudo marcar el proxy como entregado: ${it.message}") }
    }

    private fun deliveredMark(incidentId: String, fev: File): File =
        File(EvidenceStore.privateDir(incidentId), "proxy_${fev.name}.delivered.json")

    private fun videoSizeOf(video: File): Pair<Int, Int>? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (width == null || height == null) null else width to height
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
