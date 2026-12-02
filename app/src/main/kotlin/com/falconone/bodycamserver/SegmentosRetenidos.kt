package com.falconone.bodycamserver

import java.io.File
import java.util.Collections

/**
 * Segmentos del anillo que son de un incidente y no se pudieron mover a su carpeta.
 *
 * Se quedan en `buffer/`, pero fuera del anillo: ni se borran al recortarlo o
 * vaciarlo, ni pasan a otro incidente como pre-roll o como cola. Hasta el
 * 29-nov-2026 el siguiente vaciado del anillo los borraba.
 *
 * Una marca por segmento, con su incidente dentro. Basta con que exista: no hay una
 * lista que se pueda quedar a medias. Si ni la marca se puede escribir, queda en
 * memoria, que protege hasta que la app se reinicie.
 */
class SegmentosRetenidos(private val carpeta: () -> File) {

    private val enMemoria = Collections.synchronizedSet(HashSet<String>())

    /** False si la marca no se pudo guardar y solo queda en memoria. */
    fun retener(segmento: String, incidentId: String): Boolean {
        enMemoria += segmento
        return runCatching {
            val dir = carpeta().also { it.mkdirs() }
            File(dir, segmento).writeText(incidentId)
        }.isSuccess
    }

    fun contiene(segmento: String): Boolean =
        segmento in enMemoria || File(carpeta(), segmento).exists()
}
