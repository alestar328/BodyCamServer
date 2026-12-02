package com.falconone.bodycamserver

import android.util.Log
import java.io.File
import java.io.FileOutputStream

private const val TAG = "FalconNoSubir"

/**
 * La marca de «no subir» de un incidente cuya parada pregunta si se sube
 * (TRANSCRIPT-FORMAT.md §6, «Bodycam, "No"»).
 *
 * Se pone ANTES de preguntar y de cerrar el incidente, y solo la quitan un «Sí» o
 * UPLOAD_RESUME. Un «No», no contestar, grabar otra vez o un apagado la dejan como
 * está: no escriben nada, así que no pueden anular un UPLOAD_RESUME anterior.
 *
 * Frena el manifest, el proxy, el vídeo y la transcripción. No borra nada, y la
 * transcripción se hace igual. Es distinta de la de [UploadCancel], que no frena la
 * transcripción. Va en la carpeta privada: no se toca desde el PC ni con otra app.
 */
object NoSubir {

    const val MARCA = "no_subir"

    private fun marca(incidentId: String) = File(EvidenceStore.privadaSinCrear(incidentId), MARCA)

    /** exists() y no isFile: ante algo raro con ese nombre, no se sube. */
    fun frenado(incidentId: String): Boolean = marca(incidentId).exists()

    /** False si la marca no ha quedado en disco. */
    fun frenar(incidentId: String): Boolean = try {
        EvidenceStore.privateDir(incidentId)
        FileOutputStream(marca(incidentId)).use { out ->
            out.write("1\n".toByteArray())
            out.fd.sync()
        }
        frenado(incidentId)
    } catch (e: Exception) {
        Log.e(TAG, "$incidentId: no se pudo guardar la marca: ${e.message}")
        false
    }

    /** False si la marca sigue en disco: entonces no puede subirse nada. */
    fun permitir(incidentId: String): Boolean {
        runCatching { marca(incidentId).delete() }
        val quitada = !frenado(incidentId)
        if (quitada) Log.i(TAG, "$incidentId: se puede subir")
        else Log.e(TAG, "$incidentId: no se pudo quitar la marca — no se sube nada")
        return quitada
    }

    /**
     * El final de una grabación, en el orden que importa. Si hay que preguntar y la
     * marca no se puede guardar, ni se pregunta ni se cierra: el incidente se queda
     * `abierto`, con todo lo suyo, y solo se avisa. Un incidente `abierto` no se sube
     * y CierreIncidente.reanudar no lo retoma.
     */
    fun alParar(
        incidentId: String, hayQuePreguntar: Boolean,
        preguntar: () -> Unit, cerrar: () -> Unit, avisar: () -> Unit,
    ) {
        if (hayQuePreguntar) {
            if (!frenar(incidentId)) {
                avisar()
                return
            }
            preguntar()
        }
        cerrar()
    }
}
