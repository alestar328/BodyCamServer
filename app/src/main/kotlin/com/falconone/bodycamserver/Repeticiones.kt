package com.falconone.bodycamserver

/**
 * Frases iguales seguidas en una transcripción. Whisper puede inventarlas cuando no
 * hay voz: en INC_000052 (30-nov-2026) repitió la misma 28 veces.
 *
 * Solo sirve para avisar en el log: no se quita nada. Una persona también repite
 * («¡alto, alto, alto!»), y esto no distingue una cosa de la otra. Tampoco ve una
 * frase inventada que sale una sola vez, ni la voz que falta.
 */
object Repeticiones {

    const val MIN_SEGUIDAS = 4

    /** La racha empieza en el segmento [desde] y tiene [veces] segmentos. */
    data class Racha(val desde: Int, val veces: Int)

    /** Las rachas de [MIN_SEGUIDAS] o más, sin mirar mayúsculas ni signos. */
    fun rachas(textos: List<String>): List<Racha> {
        val limpios = textos.map { t -> t.lowercase().filter { it.isLetterOrDigit() } }
        val rachas = ArrayList<Racha>()
        var i = 0
        while (i < limpios.size) {
            var j = i + 1
            while (j < limpios.size && limpios[j] == limpios[i]) j++
            if (j - i >= MIN_SEGUIDAS && limpios[i].isNotEmpty()) rachas.add(Racha(i, j - i))
            i = j
        }
        return rachas
    }
}
