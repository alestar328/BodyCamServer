package com.falconone.bodycamserver

import com.falconone.bodycamserver.EfectosMicrofono.Estado
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Efectos del micro y bloque `audio_processing` del manifest (TOR 5, 2026-12-07). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class EfectosMicrofonoTest {

    @Test fun `el bloque dice que efecto iba en cada caso`() {
        val b = EfectosMicrofono.bloque(
            EfectosMicrofono.Resultado(ruido = Estado.ON, eco = Estado.UNAVAILABLE, ganancia = Estado.OFF),
        )!!
        assertEquals("mic", b.getString("source"))
        assertEquals("on", b.getString("noise_suppression"))
        assertEquals("unavailable", b.getString("echo_cancellation"))
        assertEquals("off", b.getString("auto_gain"))
    }

    @Test fun `sin resultado no hay bloque`() {
        assertNull(EfectosMicrofono.bloque(null))
    }

    @Test fun `activar no lanza aunque el equipo no ofrezca efectos, y deja constancia`() {
        // Robolectric no trae efectos: es el caso de una W1 con preprocessors:0.
        EfectosMicrofono.activar(sesionAudio = 1).liberar()
        val r = assertNotNull(EfectosMicrofono.ultimo).let { EfectosMicrofono.ultimo!! }
        listOf(r.ruido, r.eco, r.ganancia).forEach { assertEquals(Estado.UNAVAILABLE, it) }
        assertNotNull(EfectosMicrofono.bloque())
    }
}
