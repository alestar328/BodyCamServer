package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Desviación del reloj de la W1 frente a Nexus, bloque `device_clock` (TOR 169, 2026-12-03). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class RelojUnidadTest {

    private val R = RelojUnidad

    @Test fun `reloj en hora`() {
        // Pide a las 1000 y recibe a las 1200 (pared); el servidor dice 1000 (Date en segundos).
        val m = R.calcular(1_000, 1_200, 1_000, ahoraMonotonoMs = 50)!!
        assertEquals(400L, m.desviacionMs)        // 1000 + 500 - 1100
        assertEquals(600L, m.incertidumbreMs)     // 500 + 100
    }

    @Test fun `reloj de la unidad retrasado 2 minutos da desviacion positiva`() {
        val m = R.calcular(0, 0, 120_000, 0)!!
        assertEquals(120_500L, m.desviacionMs)
    }

    @Test fun `sin Date, con viaje imposible o demasiado lento no hay medida`() {
        assertNull(R.calcular(1_000, 1_200, 0, 0))
        assertNull(R.calcular(1_200, 1_000, 5_000, 0))
        assertNull(R.calcular(0, 10_001, 5_000, 0))
    }

    @Test fun `bloque del manifest con la edad de la medida`() {
        val b = R.bloque(RelojUnidad.Medida(-3_000, 700, enMs = 10_000), autoTime = true, ahoraMonotonoMs = 75_500)!!
        assertEquals("server_date", b.getString("source"))
        assertEquals(-3_000L, b.getLong("skew_ms"))
        assertEquals(700L, b.getLong("uncertainty_ms"))
        assertEquals(65L, b.getLong("measured_age_s"))
        assertEquals(true, b.getBoolean("auto_time"))
    }

    @Test fun `sin medida, o de otro arranque, no va`() {
        assertNull(R.bloque(null, true, 0))
        assertNull(R.bloque(RelojUnidad.Medida(0, 500, enMs = 10_000), null, ahoraMonotonoMs = 5_000))
    }
}
