package com.falconone.bodycamserver

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Posición asociada a cada grabación, bloque `location` del manifest (TOR 172, 2026-12-02). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class RecorridoIncidenteTest {

    @get:Rule val tmp = TemporaryFolder()
    private val R = RecorridoIncidente
    private val S = 1_000_000_000L          // un segundo en nanos
    private val disparo = 10_000L * S

    private fun fijo(segDesdeDisparo: Long, lat: Double = 14.5995, lon: Double = 120.9842, acc: Float? = 4.2f) =
        PosicionGnss.Fijo(lat, lon, acc, disparo + segDesdeDisparo * S)

    @Before fun antes() = R.reiniciarParaPrueba()
    @After fun despues() = R.reiniciarParaPrueba()

    @Test fun `un punto cada 30 s como mucho y el ultimo al parar`() {
        val dir = tmp.newFolder()
        R.empezar("INC_000080", dir, disparo, previo = null)
        listOf(0L, 5, 29, 30, 45, 61, 70).forEach { R.anotar(fijo(it)) }
        R.terminar("INC_000080", fijo(75))
        assertEquals(listOf(0L, 30_000, 61_000, 75_000), R.leer(dir).map { it.tMs })
    }

    @Test fun `vale una posicion previa de menos de 10 min y no una mas vieja`() {
        val a = tmp.newFolder()
        R.empezar("INC_000081", a, disparo, previo = fijo(-120))
        R.terminar("INC_000081", null)
        assertEquals(listOf(-120_000L), R.leer(a).map { it.tMs })

        val b = tmp.newFolder()
        R.empezar("INC_000082", b, disparo, previo = fijo(-601))
        R.terminar("INC_000082", null)
        assertEquals(emptyList<RecorridoIncidente.Punto>(), R.leer(b))
    }

    @Test fun `nunca 0,0 ni fuera de rango`() {
        val dir = tmp.newFolder()
        R.empezar("INC_000083", dir, disparo, previo = null)
        R.anotar(fijo(0, lat = 0.0, lon = 0.0))
        R.anotar(fijo(40, lat = 95.0))
        R.terminar("INC_000083", null)
        assertNull(R.bloque(R.leer(dir), 20_000))
    }

    @Test fun `sin incidente en curso no se anota nada`() {
        R.anotar(fijo(0))
        R.terminar("INC_000084", fijo(10))   // otro id: no hace nada
    }

    @Test fun `el bloque del manifest usa la linea de tiempo del incidente`() {
        val puntos = listOf(
            RecorridoIncidente.Punto(14.59951234, 120.98421234, 4.25f, -5_000),
            RecorridoIncidente.Punto(14.6, 120.99, null, 30_000),
        )
        val b = R.bloque(puntos, disparoOffsetMs = 22_000)!!
        assertEquals("gnss", b.getString("source"))
        val p = b.getJSONArray("points")
        assertEquals(2, p.length())
        assertEquals(17_000L, p.getJSONObject(0).getLong("offset_ms"))
        assertEquals(14.599512, p.getJSONObject(0).getDouble("lat"), 1e-9)
        assertEquals(4.3, p.getJSONObject(0).getDouble("acc_m"), 1e-9)
        assertEquals(52_000L, p.getJSONObject(1).getLong("offset_ms"))
        assertEquals(false, p.getJSONObject(1).has("acc_m"))
    }

    @Test fun `lleno conserva el final`() {
        val dir = tmp.newFolder()
        R.empezar("INC_000085", dir, disparo, previo = null)
        for (i in 0 until RecorridoIncidente.MAX_PUNTOS + 10) R.anotar(fijo(i * 30L))
        R.terminar("INC_000085", fijo(RecorridoIncidente.MAX_PUNTOS * 30L + 1_000))
        val puntos = R.leer(dir)
        assertEquals(RecorridoIncidente.MAX_PUNTOS, puntos.size)
        assertEquals((RecorridoIncidente.MAX_PUNTOS * 30L + 1_000) * 1000, puntos.last().tMs)
    }
}
