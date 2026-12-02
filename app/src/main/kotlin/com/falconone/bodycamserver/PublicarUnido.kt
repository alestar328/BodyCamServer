package com.falconone.bodycamserver

import java.io.File
import java.io.RandomAccessFile

/**
 * Da al vídeo unido su nombre definitivo sin que la evidencia dependa en ningún
 * momento de un temporal. Sin Android, para poder probar cada corte en el PC.
 *
 * El vídeo final se llama igual que la primera pieza, así que no caben en la misma
 * carpeta. Las piezas se APARTAN (renombradas a `segmentos/`, no borradas) y se
 * borran al final, con el vídeo ya en su nombre y comprobado. Antes se borraban
 * primero, y un corte dejaba la evidencia solo en `assembling.tmp`.
 *
 * Un corte antes de ese borrado deja todas las piezas, en la carpeta o en
 * `segmentos/`. El incidente sigue `abierto` y [EstadoIncidente] lo retiene.
 */
class PublicarUnido(
    private val comprobar: (File) -> Boolean,
    private val renombrar: (File, File) -> Boolean = { de, a -> !a.exists() && de.renameTo(a) },
    private val borrar: (File) -> Boolean = { it.delete() },
    private val sincronizar: (File) -> Unit = { f -> RandomAccessFile(f, "rw").use { it.fd.sync() } },
) {
    sealed class Resultado {
        /** [sinBorrar]: piezas que siguen en `segmentos/`. Sobran, pero no estorban. */
        data class Hecho(val video: File, val sinBorrar: Int) : Resultado()
        data class Fallo(val motivo: String) : Resultado()
    }

    fun publicar(temporal: File, final: File, piezas: List<File>): Resultado {
        val guardado = runCatching { sincronizar(temporal) }
        guardado.exceptionOrNull()?.let {
            return Resultado.Fallo("no se pudo guardar el vídeo unido: ${it.message}")
        }
        val tamano = temporal.length()
        if (tamano <= 0 || !comprobar(temporal)) return Resultado.Fallo("el vídeo unido no está completo")

        val aparte = File(final.parentFile, EstadoIncidente.PIEZAS)
        if (!aparte.list().isNullOrEmpty()) return Resultado.Fallo("${aparte.name}/ ya tiene piezas")
        if (!aparte.isDirectory && !aparte.mkdirs()) return Resultado.Fallo("no se pudo crear ${aparte.name}/")

        val movidas = mutableListOf<Pair<File, File>>()
        for (pieza in piezas) {
            val destino = File(aparte, pieza.name)
            if (!renombrar(pieza, destino)) return deshacer("no se pudo apartar ${pieza.name}", movidas, aparte)
            movidas += pieza to destino
        }

        if (!renombrar(temporal, final)) {
            return deshacer("no se pudo poner el nombre definitivo", movidas, aparte)
        }
        if (final.length() != tamano || !comprobar(final)) {
            // Se le quita el nombre para que no pase por evidencia. No se borra.
            return if (renombrar(final, temporal)) {
                deshacer("el vídeo no se lee con su nombre definitivo", movidas, aparte)
            } else {
                Resultado.Fallo("el vídeo final no se lee; las piezas siguen en ${aparte.name}/")
            }
        }

        val sinBorrar = movidas.count { (_, destino) -> !borrar(destino) }
        if (sinBorrar == 0) borrar(aparte)
        return Resultado.Hecho(final, sinBorrar)
    }

    /** Devuelve las piezas a su sitio. La que no vuelve se queda en `segmentos/`. */
    private fun deshacer(motivo: String, movidas: List<Pair<File, File>>, aparte: File): Resultado {
        val atascadas = movidas.reversed().count { (original, destino) -> !renombrar(destino, original) }
        if (atascadas == 0) borrar(aparte)
        return Resultado.Fallo(
            if (atascadas == 0) motivo else "$motivo; $atascadas piezas siguen en ${aparte.name}/"
        )
    }
}
