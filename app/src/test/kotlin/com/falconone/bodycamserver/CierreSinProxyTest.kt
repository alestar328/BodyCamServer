package com.falconone.bodycamserver

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.falconone.bodycamserver.ProgresoSubida.Situacion as S
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Cierre sin proxy en la unidad, estados closing / waiting_charge y batería escasa
 * (2026-12-02, aprobado por el usuario tras INC_000058).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class CierreSinProxyTest {

    private val avisos = mutableListOf<String>()
    private val P = ProgresoSubida

    @Before fun antes() {
        P.reiniciarParaPrueba()
        Bateria.reiniciarParaPrueba()
        P.alCambiar = { avisos += Ntf.uploadProgress(it).trim() }
    }

    @After fun despues() {
        P.reiniciarParaPrueba()
        Bateria.reiniciarParaPrueba()
    }

    @Test fun `la unidad ya no hace el proxy al cerrar`() {
        assertFalse(IncidentProxy.EN_LA_UNIDAD)
    }

    @Test fun `closing va al 0 y luego pasa a subir`() {
        P.cerrando("INC_000070")
        P.cambiar("INC_000070", S.SUBIENDO, 0)
        assertEquals(listOf(
            "UPLOAD_PROGRESS:INC_000070:0:closing",
            "UPLOAD_PROGRESS:INC_000070:0:uploading",
        ), avisos)
        assertEquals("UPLOAD 0%", P.textoPantalla())
    }

    @Test fun `un cierre fallido avisa con close_failed y se queda en pantalla`() {
        P.cerrando("INC_000071")
        P.cierreFallido("INC_000071")
        assertEquals("UPLOAD_PROGRESS:INC_000071:0:failed:close_failed", avisos.last())
        assertEquals("UPLOAD PENDING", P.textoPantalla())
    }

    @Test fun `el cierre de otro incidente no quita la pantalla a la subida en curso`() {
        P.progreso("INC_000072", 40, 100)
        P.cerrando("INC_000073")
        assertEquals("UPLOAD_PROGRESS:INC_000073:0:closing", avisos.last())
        assertEquals("INC_000072", P.actual!!.id)
        assertEquals("UPLOAD 40%", P.textoPantalla())
        // La subida sigue avisando con normalidad.
        P.progreso("INC_000072", 45, 100)
        assertEquals("UPLOAD_PROGRESS:INC_000072:45:uploading", avisos.last())
    }

    @Test fun `sin otra subida el cierre ocupa la pantalla`() {
        P.cerrando("INC_000074")
        assertEquals("SAVING", P.textoPantalla())
    }

    @Test fun `bateria escasa con histeresis y sin aplazar al cargar`() {
        val b = Bateria
        assertFalse(b.evaluar(false, -1, false))                 // sin dato no se aplaza
        assertTrue(b.evaluar(false, b.ESCASA - 1, false))
        assertFalse(b.evaluar(false, b.ESCASA, false))
        assertTrue(b.evaluar(true, b.RECUPERADA - 1, false))     // sigue escasa hasta recuperar
        assertFalse(b.evaluar(true, b.RECUPERADA, false))
        assertFalse(b.evaluar(true, 5, true))                    // enchufada: nunca
    }

    @Test fun `con bateria escasa la subida espera a la carga y lo avisa`() {
        Bateria.actualizar(20, enchufada = false)
        val motivo = P.motivoDePausa()
        assertEquals("low_battery", motivo)
        P.progreso("INC_000075", 30, 100)
        P.cambiar("INC_000075", P.situacionDePausa(motivo!!), motivo = motivo)
        assertEquals("UPLOAD_PROGRESS:INC_000075:30:waiting_charge:low_battery", avisos.last())
        assertEquals("LOW BATT 30%", P.textoPantalla())

        Bateria.actualizar(22, enchufada = true)
        assertEquals(null, P.motivoDePausa())
    }

    @Test fun `las otras pausas siguen siendo paused`() {
        assertEquals(S.EN_PAUSA, P.situacionDePausa("sos"))
        assertEquals(S.ESPERANDO_CARGA, P.situacionDePausa("low_battery"))
    }
}
