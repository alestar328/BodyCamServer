package com.falconone.bodycamserver

import android.util.Log
import org.json.JSONObject
import java.io.File

private const val TAG = "FalconRetention"

/**
 * Borrado del claro una vez entregado su `.fev` (EVD-007, CRY-002).
 *
 * Dos condiciones, y hacen falta las dos:
 *
 *  1. [EvidenceCrypto.DELETE_PLAINTEXT], encendido desde el 7-dic-2026 (decisión del usuario);
 *  2. el recibo del servidor autoriza el borrado ([ChunkedUploader.permiteBorrar],
 *     `receipt-schema.md` §5) y viene firmado ([ChunkedUploader.reciboFirmado]).
 *
 * Solo se borra el claro, nunca el `.fev`: la unidad conserva su copia cifrada.
 *
 * Qué es «el claro» de un incidente: todos sus `.mp4`. El pre-roll no es un
 * fichero aparte: los segmentos del anillo se mueven al incidente al grabar y el
 * ensamblado los une en el vídeo único. Lo que queda en el anillo al desarmar ya
 * lo vacía RecordingActivity (clearRing), con o sin esta constante.
 */
object EvidenceRetention {

    /**
     * Borra los `.mp4` del incidente si el recibo de su `.fev` lo permite. No toca
     * nada mientras la transcripción siga trabajando sobre el vídeo: se vuelve a
     * intentar en el siguiente [UploadService.resumePending].
     */
    fun purgeIncident(incidentId: String, receipt: JSONObject?, sha256Cipher: String) {
        if (!EvidenceCrypto.DELETE_PLAINTEXT) return
        if (!ChunkedUploader.permiteBorrar(receipt, sha256Cipher)) {
            Log.d(TAG, "$incidentId: sin recibo que autorice el borrado — se conserva el claro")
            return
        }
        if (!ChunkedUploader.reciboFirmado(receipt)) {
            Log.w(TAG, "$incidentId: recibo sin firma — se conserva el claro")
            return
        }
        // El recibo es de un .fev, no del incidente: con una subida parcial autorizaría
        // a borrar también los trozos que nunca salieron (INC_000049).
        EvidenceStore.retencion(incidentId)?.let {
            Log.e(TAG, "$incidentId: retenido ($it) — se conserva el claro")
            return
        }
        if (Transcriber.necesitaElVideo(incidentId)) {
            Log.d(TAG, "$incidentId: la transcripción aún lee el vídeo — se borrará más tarde")
            return
        }
        EvidenceStore.incidentSegments(incidentId).forEach { borrar(incidentId, it) }
    }

    /** Lo mismo para una foto: su JPG en claro. */
    fun purgePhoto(photoId: String, plain: File?, receipt: JSONObject?, sha256Cipher: String) {
        if (!EvidenceCrypto.DELETE_PLAINTEXT || plain == null || !plain.isFile) return
        if (!ChunkedUploader.permiteBorrar(receipt, sha256Cipher)) return
        if (!ChunkedUploader.reciboFirmado(receipt)) return
        borrar(photoId, plain)
    }

    /**
     * Repasa lo ya entregado con su recibo guardado. Cubre lo que se entregó con
     * la transcripción en curso y lo de antes de activar [EvidenceCrypto.DELETE_PLAINTEXT].
     */
    fun purgeDelivered() {
        if (!EvidenceCrypto.DELETE_PLAINTEXT) return
        EvidenceStore.incidentIds().forEach { id ->
            val recibo = UploadService.savedReceipt(id) ?: return@forEach
            purgeIncident(id, recibo.optJSONObject("receipt"), recibo.optString("sha256_uploaded"))
        }
        PhotoEvidence.ids().forEach { id ->
            val meta = PhotoEvidence.meta(id) ?: return@forEach
            purgePhoto(
                id, PhotoEvidence.plainOf(id), meta.optJSONObject("receipt"),
                meta.optJSONObject("crypto")?.optString("sha256_cipher").orEmpty(),
            )
        }
    }

    private fun borrar(id: String, f: File) {
        if (f.delete()) Log.i(TAG, "$id: borrado el claro ${f.name} (recibo aceptado)")
        else Log.w(TAG, "$id: no se pudo borrar el claro ${f.name}")
    }
}
