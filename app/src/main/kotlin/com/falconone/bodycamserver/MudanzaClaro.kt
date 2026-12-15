package com.falconone.bodycamserver

import android.util.Log
import java.io.File

private const val TAG = "MudanzaClaro"

/**
 * Saca de /sdcard lo que las versiones anteriores dejaban en claro (16-dic-2026).
 * Desde esta versión el claro nace en privado ([EvidenceStore.claroRoot]). Esto
 * solo muda lo viejo, una vez, en segundo plano:
 *
 * - `FalconOne/buffer/`: el anillo es efímero y se borra, salvo los segmentos
 *   retenidos (no se pudieron adoptar), que se mueven al anillo nuevo.
 * - `FalconOne/incidents/<id>/`: los `.mp4`, el `assembling.tmp` y `segmentos/`.
 *   Mientras no se han movido, [EvidenceStore.incidentSegments] y
 *   [EstadoIncidente.leer] los siguen leyendo en su sitio viejo.
 * - los `.jpg` de `FalconOne/photos/`.
 *
 * Mover es copiar y borrar: /sdcard y /data/data son montajes distintos. Se copia a
 * `.mudanza`, se comprueba el tamaño, se renombra y solo entonces se borra el
 * original. Un corte deja, como mucho, un `.mudanza` que se rehace.
 */
object MudanzaClaro {

    private const val PARCIAL = ".mudanza"

    fun mudar() {
        runCatching { vaciarAnilloViejo() }.onFailure { Log.e(TAG, "anillo viejo", it) }
        EvidenceStore.incidentIds().forEach { id ->
            if (!tieneClaroPublico(id)) return@forEach
            // Nadie más lo toca mientras: el cierre usa la misma reserva. Solo se
            // reserva si hay algo que mover, para no cruzarse con un cierre nuevo.
            if (!CierreIncidente.reservar(id)) return@forEach
            try {
                runCatching { mudarIncidente(id) }.onFailure { Log.e(TAG, "$id", it) }
            } finally {
                CierreIncidente.liberar(id)
            }
        }
        runCatching {
            PhotoEvidence.dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
                ?.forEach { mover(it, File(PhotoEvidence.claroDir, it.name)) }
        }.onFailure { Log.e(TAG, "fotos", it) }
    }

    private fun vaciarAnilloViejo() {
        val viejo = EvidenceStore.bufferViejo
        val ficheros = viejo.listFiles() ?: return
        ficheros.filter { it.isFile }.forEach { f ->
            if (f.name.endsWith(".mp4") && EvidenceStore.esRetenido(f.name)) {
                mover(f, File(EvidenceStore.bufferDir, f.name))
            } else if (f.delete()) {
                Log.d(TAG, "anillo viejo: borrado ${f.name}")
            }
        }
        if (viejo.list().isNullOrEmpty() && viejo.delete()) Log.i(TAG, "anillo viejo retirado de /sdcard")
    }

    private fun tieneClaroPublico(id: String): Boolean {
        val publica = File(EvidenceStore.incidentsDir, id)
        return publica.listFiles { f -> f.isFile && (f.name.endsWith(".mp4") || f.name == EstadoIncidente.TEMPORAL) }
            ?.isNotEmpty() == true ||
            !File(publica, EstadoIncidente.PIEZAS).list().isNullOrEmpty() ||
            File(publica, EvidenceStore.PROXY_DIR).listFiles { f -> f.name.endsWith(".mp4") }?.isNotEmpty() == true
    }

    private fun mudarIncidente(id: String) {
        val publica = File(EvidenceStore.incidentsDir, id)
        val claro = EvidenceStore.claroSinCrear(id)
        publica.listFiles { f -> f.isFile && (f.name.endsWith(".mp4") || f.name == EstadoIncidente.TEMPORAL) }
            ?.forEach { mover(it, File(claro, it.name)) }
        val piezas = File(publica, EstadoIncidente.PIEZAS)
        piezas.listFiles { f -> f.isFile }?.forEach { mover(it, File(File(claro, EstadoIncidente.PIEZAS), it.name)) }
        if (piezas.isDirectory && piezas.list().isNullOrEmpty()) piezas.delete()
        // Un proxy en claro que un corte dejó a medias: se rehace si hace falta.
        File(publica, EvidenceStore.PROXY_DIR).listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.forEach { if (it.delete()) Log.i(TAG, "$id: borrado un proxy en claro de /sdcard") }
    }

    /** Copia [origen] a [destino], comprueba y borra el origen. */
    internal fun mover(origen: File, destino: File): Boolean {
        destino.parentFile?.mkdirs()
        if (destino.isFile && destino.length() == origen.length()) {
            // Ya estaba copiado (se cortó antes de borrar el original).
            return origen.delete()
        }
        if (origen.renameTo(destino)) return true
        val parcial = File(destino.parentFile, destino.name + PARCIAL)
        return try {
            origen.copyTo(parcial, overwrite = true)
            if (parcial.length() != origen.length() || !parcial.renameTo(destino)) {
                parcial.delete()
                Log.e(TAG, "no se pudo mudar ${origen.name}")
                false
            } else {
                origen.delete().also { Log.i(TAG, "mudado a privado: ${origen.name}") }
            }
        } catch (e: Exception) {
            parcial.delete()
            Log.e(TAG, "no se pudo mudar ${origen.name}: ${e.message}")
            false
        }
    }
}
