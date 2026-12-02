package com.falconone.bodycamserver

import com.falconone.bodycamserver.Repeticiones.Racha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeticionesTest {

    private fun veces(n: Int, t: String) = List(n) { t }

    @Test fun `ve la frase repetida de INC_000052`() {
        val textos = veces(28, "¿Qué es el que me gusta?") + "de los familia humanos" + "y en menos precio"
        assertEquals(listOf(Racha(0, 28)), Repeticiones.rachas(textos))
    }

    @Test fun `tres seguidas no bastan y cuatro si`() {
        assertTrue(Repeticiones.rachas(veces(3, "Alto") + "Suelte eso").isEmpty())
        assertEquals(listOf(Racha(1, 4)), Repeticiones.rachas(listOf("Policía") + veces(4, "Alto")))
    }

    @Test fun `no mira mayusculas ni signos`() {
        assertEquals(listOf(Racha(0, 4)), Repeticiones.rachas(listOf("¡Alto!", "alto", " Alto.", "ALTO")))
    }

    @Test fun `repetida pero no seguida no cuenta`() {
        assertTrue(Repeticiones.rachas(List(10) { if (it % 2 == 0) "Sí" else "No" }).isEmpty())
    }

    @Test fun `da todas las rachas`() {
        val textos = veces(5, "Uno") + "Dos" + veces(4, "Tres")
        assertEquals(listOf(Racha(0, 5), Racha(6, 4)), Repeticiones.rachas(textos))
    }

    @Test fun `sin texto no hay rachas`() {
        assertTrue(Repeticiones.rachas(emptyList()).isEmpty())
        assertTrue(Repeticiones.rachas(veces(6, "...")).isEmpty())
    }
}
