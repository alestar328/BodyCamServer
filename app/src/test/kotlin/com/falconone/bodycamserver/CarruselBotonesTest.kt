package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Carrusel de botones en pantalla (12-dic). */
class CarruselBotonesTest {

    @Test fun `paginas en orden, grabar primero`() {
        assertEquals(
            listOf(Pagina.GRABAR, Pagina.SOS, Pagina.PTT, Pagina.LINTERNA, Pagina.IR, Pagina.BLUETOOTH, Pagina.WIFI, Pagina.SESION),
            PAGINAS,
        )
    }

    @Test fun `el SOS pide mantener 2 s`() = assertEquals(2_000, SOS_MANTENER_MS)

    @Test fun `IR - auto, on, off y vuelta a auto`() {
        assertEquals(true, ModoNoche.siguienteIr(null))
        assertEquals(false, ModoNoche.siguienteIr(true))
        assertNull(ModoNoche.siguienteIr(false))
        assertEquals("AUTO", textoIr(null))
    }

    @Test fun `wifi - siguiente red guardada en circulo`() {
        val redes = listOf("Base", "Comisaria", "Movil")
        assertEquals("Comisaria", RadiosUnidad.siguienteDe(redes, "Base"))
        assertEquals("Base", RadiosUnidad.siguienteDe(redes, "Movil"))
        assertEquals("Base", RadiosUnidad.siguienteDe(redes, null))
        assertNull(RadiosUnidad.siguienteDe(listOf("Base"), "Base"))
        assertNull(RadiosUnidad.siguienteDe(emptyList(), null))
        assertEquals("Oficina", RadiosUnidad.limpiarSsid("\"Oficina\""))
        assertNull(RadiosUnidad.limpiarSsid("<unknown ssid>"))
    }

    @Test fun `grabando, la pantalla se duerme tras 20 s sin tocar`() {
        assertTrue(hayQueDormir(grabando = true, despierta = true, ultimoToque = 0, ahora = 20_001))
        assertFalse(hayQueDormir(grabando = true, despierta = true, ultimoToque = 0, ahora = 19_000))
        assertFalse(hayQueDormir(grabando = false, despierta = true, ultimoToque = 0, ahora = 60_000))
    }
}
