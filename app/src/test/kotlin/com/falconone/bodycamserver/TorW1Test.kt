package com.falconone.bodycamserver

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Encargo TOR del 2026-12-02: líneas 1 (1080/720), 10 (gps en STATUS) y 21 (batería). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class TorW1Test {

    // ── Línea 1 ──────────────────────────────────────────────────────────────

    private val w1 = listOf(1920 to 1088, 1280 to 720, 640 to 480)

    @Test fun `la W1 graba 1088 codificado y 1080 visible por defecto`() {
        val p = RecordingProfile.choose(w1, CalidadGrabacion.Calidad.P1080)
        assertEquals(1920, p.width)
        assertEquals(1088, p.height)
        assertEquals(1080, p.visibleHeight)
        assertEquals("1920x1080", p.label)
        assertEquals(4, p.recorteArriba)
        assertEquals(4, p.recorteAbajo)
    }

    @Test fun `con 1080 exacto no hay recorte`() {
        val p = RecordingProfile.choose(listOf(1920 to 1080, 1920 to 1088), CalidadGrabacion.Calidad.P1080)
        assertEquals(1080, p.height)
        assertEquals(0, p.recorteArriba + p.recorteAbajo)
    }

    @Test fun `elegir 720 graba 1280x720 sin recorte`() {
        val p = RecordingProfile.choose(w1, CalidadGrabacion.Calidad.P720)
        assertEquals(1280 to 720, p.width to p.height)
        assertEquals(720, p.visibleHeight)
    }

    @Test fun `sin 1080 se cae a 720`() {
        assertEquals(720, RecordingProfile.choose(listOf(1280 to 720), CalidadGrabacion.Calidad.P1080).height)
    }

    @Test fun `la calidad por defecto es 1080 y se guarda`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        java.io.File(ctx.filesDir, "calidad_grabacion").delete()
        assertEquals(CalidadGrabacion.Calidad.P1080, CalidadGrabacion.actual(ctx))
        assertTrue(CalidadGrabacion.fijar(ctx, CalidadGrabacion.Calidad.P720))
        assertEquals(CalidadGrabacion.Calidad.P720, CalidadGrabacion.actual(ctx))
        java.io.File(ctx.filesDir, "calidad_grabacion").writeText("4k")
        assertEquals(CalidadGrabacion.Calidad.P1080, CalidadGrabacion.actual(ctx))
    }

    // ── Línea 21 ─────────────────────────────────────────────────────────────

    @Test fun `texto de bateria`() {
        assertEquals("BAT 64%", textoBateria(64))
        assertEquals("BAT 100%", textoBateria(100))
        assertNull(textoBateria(-1))
        assertNull(textoBateria(null))
        assertNull(textoBateria(140))
    }

    // ── Línea 10 ─────────────────────────────────────────────────────────────

    private val s = 1_000_000_000L
    private val manila = PosicionGnss.Fijo(14.65431, 121.03312, 8f, 100 * s)

    @Test fun `gps con edad redondeada hacia abajo`() {
        val j = JSONObject(PosicionGnss.campo(manila, 103 * s + 999_000_000)!!)
        assertEquals(14.65431, j.getDouble("lat"), 1e-9)
        assertEquals(121.03312, j.getDouble("lon"), 1e-9)
        assertEquals(8.0, j.getDouble("acc_m"), 1e-9)
        assertEquals(3, j.getInt("age_s"))
        assertEquals(setOf("lat", "lon", "acc_m", "age_s"), j.keys().asSequence().toSet())
    }

    @Test fun `sin precision no va acc_m`() {
        val j = JSONObject(PosicionGnss.campo(manila.copy(precisionM = null), 100 * s)!!)
        assertFalse(j.has("acc_m"))
        assertEquals(0, j.getInt("age_s"))
    }

    @Test fun `se omite sin posicion, vieja, 0 0, fuera de rango o del futuro`() {
        assertNull(PosicionGnss.campo(null, 100 * s))
        assertEquals(600, JSONObject(PosicionGnss.campo(manila, 700 * s)!!).getInt("age_s"))
        assertNull(PosicionGnss.campo(manila, 701 * s))
        assertNull(PosicionGnss.campo(manila.copy(lat = 0.0, lon = 0.0), 100 * s))
        assertNull(PosicionGnss.campo(manila.copy(lat = 91.0), 100 * s))
        assertNull(PosicionGnss.campo(manila.copy(lon = Double.NaN), 100 * s))
        assertNull(PosicionGnss.campo(manila, 99 * s))
    }

    @Test fun `el STATUS lleva gps solo si se le pasa, y sigue siendo JSON`() {
        fun st(gps: String?) = JSONObject(Rsp.status(false, 80, 1000, true, true, "1.2.3.4", false, false, true,
            "ARMED", false, 7, "BWC-7D6F", gps).removePrefix("STATUS:").trim())
        assertFalse(st(null).has("gps"))
        val con = st(PosicionGnss.campo(manila, 105 * s))
        assertEquals("BWC-7D6F", con.getString("unit_id"))
        assertEquals(5, con.getJSONObject("gps").getInt("age_s"))
    }
}
