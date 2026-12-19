package com.falconone.bodycamserver

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Carrusel de botones en pantalla (12-dic). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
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
        assertNull("tras la ultima toca leer un QR", RadiosUnidad.siguienteDe(redes, "Movil"))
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

    @Test fun `un toque con la pagina moviendose no cuenta`() {
        assertTrue(carruselQuieto(desplazando = false, fraccion = 0f))
        assertFalse(carruselQuieto(desplazando = true, fraccion = 0f))
        assertFalse(carruselQuieto(desplazando = false, fraccion = 0.3f))
        assertFalse(carruselQuieto(desplazando = false, fraccion = -0.05f))
    }

    @Test fun `PTT y SOS esperan a que el dedo se quede quieto`() {
        assertTrue(PULSACION_ARMADO_MS in 200L..500L)
    }

    @Test fun `linea del agente - nombre, placa y hora, o sin sesion`() {
        assertEquals("Carlos Mendez · 36975 · 14:32", lineaAgente("Carlos Mendez", "36975", "14:32"))
        assertEquals("Carlos Mendez · 14:32", lineaAgente("Carlos Mendez", "", "14:32"))
        assertEquals("No session initialized", lineaAgente(null, null, "14:32"))
    }
}
