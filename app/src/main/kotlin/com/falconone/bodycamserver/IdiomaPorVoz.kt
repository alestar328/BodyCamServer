package com.falconone.bodycamserver

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Con qué partes del audio se detecta el idioma. Sin Android ni Whisper: se prueba
 * en el PC.
 *
 * Hasta el 30-nov-2026 se usaban siempre los primeros 30 s, que en un incidente son
 * sobre todo pre-roll, donde puede no hablar nadie. INC_000050, en español, salió
 * como noruego. Ahora se eligen los tramos con más voz y se combinan.
 *
 * La voz se estima por energía: sube y baja sobre el ruido de fondo, y un ruido
 * constante no. Es una aproximación: un ruido a golpes también puede contar.
 */
object IdiomaPorVoz {

    const val TRAMO_SEGUNDOS = 30
    const val MAX_TRAMOS = 3

    /** Con menos voz, un tramo no ayuda a decidir. */
    private const val MIN_VOZ_SEGUNDOS = 1.0

    private const val MARCOS_POR_SEGUNDO = 50   // de 20 ms
    private const val SOBRE_EL_FONDO = 3f
    private const val RMS_MINIMO = 0.005f

    /** [voz] son los segundos con voz, y el peso del tramo al combinar. */
    data class Tramo(val desde: Long, val muestras: Int, val voz: Double)

    /**
     * Hasta [MAX_TRAMOS] tramos sin solaparse, de más a menos voz. Vacío si no se
     * encuentra voz. [leer] da las muestras desde una posición: se lee de segundo en
     * segundo para no cargar una grabación larga en memoria.
     */
    fun tramos(muestras: Long, hz: Int, leer: (Long, Int) -> FloatArray): List<Tramo> {
        val marco = hz / MARCOS_POR_SEGUNDO
        val rms = FloatArray((muestras / marco).toInt())
        var n = 0
        while (n < rms.size) {
            val cuantos = minOf(MARCOS_POR_SEGUNDO, rms.size - n)
            val trozo = leer(n.toLong() * marco, cuantos * marco)
            for (m in 0 until cuantos) {
                var e = 0.0
                for (i in m * marco until (m + 1) * marco) e += trozo[i] * trozo[i]
                rms[n + m] = sqrt(e / marco).toFloat()
            }
            n += cuantos
        }
        if (rms.isEmpty()) return emptyList()

        val fondo = rms.sortedArray()[rms.size / 5]
        val umbral = maxOf(RMS_MINIMO, fondo * SOBRE_EL_FONDO)
        val acumulado = IntArray(rms.size + 1)
        for (i in rms.indices) acumulado[i + 1] = acumulado[i] + if (rms[i] > umbral) 1 else 0

        val largo = minOf(TRAMO_SEGUNDOS * MARCOS_POR_SEGUNDO, rms.size)
        val ultimo = rms.size - largo
        // De segundo en segundo, y también el que acaba justo al final.
        val inicios = ((0..ultimo step MARCOS_POR_SEGUNDO) + ultimo).distinct()
            .sortedByDescending { acumulado[it + largo] - acumulado[it] }

        val elegidos = ArrayList<Int>()
        for (i in inicios) {
            if (elegidos.size == MAX_TRAMOS) break
            val voz = (acumulado[i + largo] - acumulado[i]).toDouble() / MARCOS_POR_SEGUNDO
            if (voz < MIN_VOZ_SEGUNDOS) break
            if (elegidos.none { abs(it - i) < largo }) elegidos.add(i)
        }
        return elegidos.map {
            Tramo(
                it.toLong() * marco, largo * marco,
                (acumulado[it + largo] - acumulado[it]).toDouble() / MARCOS_POR_SEGUNDO,
            )
        }
    }

    /**
     * El idioma más probable y su probabilidad, con la media de [resultados]: peso y
     * probabilidad de cada idioma. Null si no hay ninguno que sirva.
     */
    fun combinar(resultados: List<Pair<Double, FloatArray>>): Pair<Int, Double>? {
        val utiles = resultados.filter { it.first > 0 && it.second.isNotEmpty() }
        val idiomas = utiles.minOfOrNull { it.second.size } ?: return null
        val total = utiles.sumOf { it.first }
        val media = DoubleArray(idiomas) { id -> utiles.sumOf { (peso, p) -> peso * p[id] } / total }
        val mejor = media.indices.maxByOrNull { media[it] } ?: return null
        return mejor to media[mejor]
    }
}
