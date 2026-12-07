package com.falconone.bodycamserver

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** TOR 128 (app-updates.md) y los campos nuevos de health (TOR 110/114). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class ActualizacionYSaludTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val sha = "a".repeat(64)

    private fun anuncio(url: String = "https://nexus/api/app-releases/1/apk?sig=x", vc: Long = 6) = JSONObject(
        """{"app_update":{"app":"bodycam","release_id":"r1","version_name":"1.5","version_code":$vc,
           "sha256":"$sha","size_bytes":10,"url":"$url","required":false}}""",
    )

    @Test fun `el anuncio se lee y exige https y sha256`() {
        val a = ActualizacionApp.leerAnuncio(anuncio())!!
        assertEquals(6L, a.versionCode)
        assertEquals("1.5", a.versionName)
        assertNull(ActualizacionApp.leerAnuncio(anuncio(url = "http://nexus/apk")))
        assertNull(ActualizacionApp.leerAnuncio(JSONObject("""{"app_update":{"app":"phone","version_code":6,"sha256":"$sha","url":"https://x"}}""")))
        assertNull(ActualizacionApp.leerAnuncio(null))
    }

    @Test fun `comprobaciones del APK`() {
        val a = ActualizacionApp.leerAnuncio(anuncio())!!
        fun c(sha: String = this.sha, pkg: String? = "p", vArch: Long? = 6, fArch: String? = "F", vInst: Long? = 5, fInst: String? = "F") =
            ActualizacionApp.comprobar(a, sha, pkg, vArch, fArch, "p", vInst, fInst)
        assertNull(c())
        assertEquals("sha256", c(sha = "b".repeat(64)))
        assertEquals("not_an_apk", c(pkg = null))
        assertEquals("package", c(pkg = "otra"))
        assertEquals("version_code", c(vArch = 7))
        assertEquals("not_newer", c(vInst = 6))
        assertEquals("signer", c(fArch = "G"))
        assertEquals("signer_unknown", c(fInst = null))
    }

    @Test fun `nunca durante grabacion, SOS, directo o PTT, ni con poca bateria`() {
        fun m(rec: Boolean = false, post: Boolean = false, sos: Boolean = false, live: Boolean = false, ptt: Boolean = false, bat: Int = 80, carga: Boolean = false) =
            ActualizacionApp.motivoParaEsperar(rec, post, sos, live, ptt, bat, carga)
        assertNull(m())
        assertEquals("recording", m(rec = true))
        assertEquals("recording", m(post = true))
        assertEquals("sos", m(sos = true))
        assertEquals("live", m(live = true))
        assertEquals("ptt", m(ptt = true))
        assertEquals("battery", m(bat = 30))
        assertNull(m(bat = 31))
        assertNull(m(bat = 10, carga = true))
    }

    @Test fun `health lleva version, modelo, android, fallos y actualizacion`() {
        val h = SaludUnidad.componer(
            null, null, null, null, null,
            aparato = SaludUnidad.Aparato("1.4", 5, "W1", "9"),
            fallos = JSONObject().put("count", 2).put("last_reason", "storage_full"),
            actualizacion = ActualizacionApp.estadoParaSalud(ActualizacionApp.Estado(6, "deferred", "recording")),
        )
        assertEquals("1.4", h.getString("app_version"))
        assertEquals(5, h.getLong("app_version_code"))
        assertEquals("W1", h.getString("model"))
        assertEquals("9", h.getString("android_version"))
        assertEquals(2, h.getJSONObject("recording_errors").getInt("count"))
        assertEquals("deferred", h.getJSONObject("app_update").getString("state"))
        assertEquals("recording", h.getJSONObject("app_update").getString("detail"))
        assertFalse(SaludUnidad.componer(null, null, null, null, null).has("app_version"))
    }

    @Test fun `fallos de grabacion - motivo, contador y apagado con incidente abierto`() {
        app.getSharedPreferences("aeria_fallos_grabacion", 0).edit().clear().commit()
        assertEquals("storage_full", FallosGrabacion.motivoDe("grabador: write failed: ENOSPC"))
        assertEquals("camera_error", FallosGrabacion.motivoDe("Error de cámara 4"))
        assertEquals("recorder_error", FallosGrabacion.motivoDe("Grabador: escribir audio: x"))
        assertEquals(0, FallosGrabacion.bloque(app).getInt("count"))
        assertFalse(FallosGrabacion.bloque(app).has("last_reason"))

        FallosGrabacion.anotar(app, "camera_error", ahoraMs = 0L + 1_765_000_000_000L)
        val b = FallosGrabacion.bloque(app)
        assertEquals(1, b.getInt("count"))
        assertEquals("camera_error", b.getString("last_reason"))
        assertTrue(b.getString("last_at").endsWith("Z"))

        // Incidente abierto y la app muere: al arrancar cuenta como interrupted.
        FallosGrabacion.empezo(app, "INC_000070")
        FallosGrabacion.revisarAlArrancar(app)
        assertEquals(2, FallosGrabacion.bloque(app).getInt("count"))
        assertEquals("interrupted", FallosGrabacion.bloque(app).getString("last_reason"))
        // Cerrado bien: no cuenta.
        FallosGrabacion.empezo(app, "INC_000071")
        FallosGrabacion.termino(app)
        FallosGrabacion.revisarAlArrancar(app)
        assertEquals(2, FallosGrabacion.bloque(app).getInt("count"))
    }
}
