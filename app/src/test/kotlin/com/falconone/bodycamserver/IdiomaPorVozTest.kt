package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** Audio inventado: comprueba qué tramos se eligen, no si Whisper acierta el idioma. */
class IdiomaPorVozTest {

    private val hz = 16_000

    /** Ruido constante de fondo y, en [voz] (segundos), tono a golpes, como sílabas. */
    private fun audio(segundos: Int, fondo: Float, vararg voz: IntRange) = FloatArray(segundos * hz) { i ->
        val s = i / hz
        val silaba = (i / (hz / 5)) % 2 == 0
        val ruido = if (i % 2 == 0) fondo else -fondo
        if (silaba && voz.any { s in it }) ruido + 0.6f * sin(2 * PI * 200 * i / hz).toFloat() else ruido
    }

    private fun tramos(a: FloatArray) =
        IdiomaPorVoz.tramos(a.size.toLong(), hz) { desde, n -> a.copyOfRange(desde.toInt(), desde.toInt() + n) }

    @Test fun `con el principio en silencio elige donde se habla`() {
        // Como INC_000050: 90 s, sin voz en los primeros 37.
        val t = tramos(audio(90, 0.001f, 37..88))
        assertTrue("$t", t.first().desde >= 30L * hz)
        assertTrue("$t", t.all { it.desde + it.muestras > 37L * hz })
    }

    @Test fun `un ruido constante no pasa por voz`() {
        val t = tramos(audio(120, 0.1f, 70..99))
        assertTrue("$t", t.first().desde in 65L * hz..75L * hz)
        assertTrue("solo ruido", tramos(audio(60, 0.1f)).isEmpty())
    }

    @Test fun `sin voz no hay tramos`() {
        assertTrue(tramos(FloatArray(60 * hz)).isEmpty())
        assertTrue(tramos(FloatArray(0)).isEmpty())
    }

    @Test fun `como mucho tres, sin solaparse y de mas a menos voz`() {
        val t = tramos(audio(300, 0.001f, 10..39, 100..120, 200..210, 260..264))
        assertEquals(IdiomaPorVoz.MAX_TRAMOS, t.size)
        val porInicio = t.sortedBy { it.desde }
        assertTrue("$t", porInicio.zipWithNext().all { (a, b) -> a.desde + a.muestras <= b.desde })
        assertEquals(t.map { it.voz }.sortedDescending(), t.map { it.voz })
        assertTrue("$t", t.all { it.desde >= 0 && it.desde + it.muestras <= 300L * hz })
    }

    @Test fun `un audio corto se usa entero`() {
        val t = tramos(audio(8, 0.001f, 2..6))
        assertEquals(1, t.size)
        assertEquals(0L, t.single().desde)
        assertEquals(8 * hz, t.single().muestras)
    }

    @Test fun `manda el tramo con mas voz`() {
        val poca = 2.0 to floatArrayOf(0.1f, 0.9f)
        val mucha = 15.0 to floatArrayOf(0.8f, 0.2f)
        val (id, p) = IdiomaPorVoz.combinar(listOf(poca, mucha))!!
        assertEquals(0, id)
        assertEquals((2 * 0.1 + 15 * 0.8) / 17, p, 1e-6)
    }

    @Test fun `sin resultados no hay idioma`() {
        assertNull(IdiomaPorVoz.combinar(emptyList()))
        assertNull(IdiomaPorVoz.combinar(listOf(0.0 to floatArrayOf(1f), 3.0 to FloatArray(0))))
    }
}
