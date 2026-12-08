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
import java.io.File

/**
 * Decisiones del usuario del 7-dic-2026: TOR 1 (perfil desde Nexus), 91 (30 s + 30 s),
 * 125/151 (EVD-007 con recibo firmado) y 92 (posición en el SOS).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class DecisionesTor7DicTest {

    private val app get() = RuntimeEnvironment.getApplication()

    // ── TOR 91 ──

    @Test fun `pre-grabacion de 30 s y sin post-grabacion (8-dic)`() {
        assertEquals(30_000L, EvidenceStore.PRE_ROLL_MILLIS)
        // Decisión del usuario del 8-dic: parar termina ya. La constante se queda por la TOR 91.
        assertEquals(0L, RecordingActivity.POST_ROLL_MILLIS)
    }

    @Test fun `parar en el acto deja post_record_s en 0`() {
        val anotado = JSONObject().put("stop_pressed_epoch_ms", 100_000L)
        val b = EvidenceStore.bloqueGrabacion(anotado, preRollMs = 30_000, selladoMillis = 100_040)
        assertEquals(0, b.getLong("post_record_s"))
        assertEquals(30, b.getLong("pre_record_s"))
    }

    @Test fun `recording lleva perfil y los segundos reales antes y despues`() {
        val anotado = JSONObject().put("profile", "1080p").put("width", 1920).put("height", 1080)
            .put("stop_pressed_epoch_ms", 100_000L)
        val b = EvidenceStore.bloqueGrabacion(anotado, preRollMs = 37_500, selladoMillis = 130_400)
        assertEquals("1080p", b.getString("profile"))
        assertEquals(1920, b.getInt("width"))
        assertEquals(1080, b.getInt("height"))
        assertEquals(37, b.getLong("pre_record_s"))
        assertEquals(30, b.getLong("post_record_s"))
    }

    @Test fun `sin parada anotada (apagado) no hubo post-grabacion, y el pre puede ser corto`() {
        val b = EvidenceStore.bloqueGrabacion(JSONObject(), preRollMs = 4_000, selladoMillis = 50_000)
        assertEquals(4, b.getLong("pre_record_s"))
        assertEquals(0, b.getLong("post_record_s"))
        assertFalse(b.has("profile"))
    }

    @Test fun `STATUS en la post-grabacion dice recording false y post_roll_s`() {
        fun st(rec: Boolean, post: Int) = JSONObject(
            Rsp.status(rec, 50, 1, false, false, "", false, false, true, "RECORDING", false, 1, "BWC-X", postRollS = post)
                .removePrefix("STATUS:").trim(),
        )
        val enPost = st(false, 27)
        assertFalse(enPost.getBoolean("recording"))
        assertEquals(27, enPost.getInt("post_roll_s"))
        assertFalse(st(true, 0).has("post_roll_s"))
        assertEquals(0, RecordingActivity.postRollRestanteS())
    }

    @Test fun `en la post-grabacion la pantalla cuenta lo que falta`() {
        assertEquals("● REC  00:01:05", RecordingActivity.textoContador(65, 0))
        assertEquals("■ STOP IN 27s", RecordingActivity.textoContador(65, 27))
    }

    // ── TOR 1 ──

    @Test fun `REC_PROFILE guarda el perfil y repetirlo es OK`() {
        File(app.filesDir, "calidad_grabacion").delete()
        assertEquals(CalidadGrabacion.Calidad.P1080, CalidadGrabacion.actual(app))
        assertNull(CalidadGrabacion.ordenDelTelefono(app, "720p"))
        assertEquals(CalidadGrabacion.Calidad.P720, CalidadGrabacion.actual(app))
        assertNull(CalidadGrabacion.ordenDelTelefono(app, "720p"))
        assertEquals("unknown_profile", CalidadGrabacion.ordenDelTelefono(app, "4k"))
        assertEquals("unknown_profile", CalidadGrabacion.ordenDelTelefono(app, "720"))
        assertEquals(CalidadGrabacion.Calidad.P720, CalidadGrabacion.actual(app))
        assertNull(CalidadGrabacion.ordenDelTelefono(app, "1080p"))
        assertEquals("1080p", CalidadGrabacion.wire(CalidadGrabacion.actual(app)))
    }

    @Test fun `el perfil se deduce del alto visible`() {
        assertEquals(CalidadGrabacion.Calidad.P720, CalidadGrabacion.deAlto(720))
        assertEquals(CalidadGrabacion.Calidad.P1080, CalidadGrabacion.deAlto(1080))
    }

    @Test fun `health lleva recording_profile`() {
        val h = SaludUnidad.componer(null, null, null, null, null, perfil = "720p")
        assertEquals("720p", h.getString("recording_profile"))
        assertFalse(SaludUnidad.componer(null, null, null, null, null).has("recording_profile"))
    }

    @Test fun `respuestas de REC_PROFILE`() {
        assertEquals("REC_PROFILE_OK:720p\n", Rsp.perfilOk("720p"))
        assertEquals("REC_PROFILE_FAIL:not_encrypted\n", Rsp.perfilFallo("not_encrypted"))
    }

    // ── TOR 125/151 ──

    @Test fun `EVD-007 encendido y solo con recibo firmado`() {
        assertTrue(EvidenceCrypto.DELETE_PLAINTEXT)
        val firmado = JSONObject().put("status", "accepted").put("sha256_received", "ab")
            .put("kid", "rcpt-a746f706aa7228e8").put("signature", "MEQCIA==")
        assertTrue(ChunkedUploader.reciboFirmado(firmado))
        assertFalse(ChunkedUploader.reciboFirmado(JSONObject(firmado.toString()).apply { remove("signature") }))
        assertFalse(ChunkedUploader.reciboFirmado(JSONObject(firmado.toString()).put("kid", "")))
        assertFalse(ChunkedUploader.reciboFirmado(null))
    }

    // ── TOR 186/93 ──

    @Test fun `PHONE_UID acepta el uid sin signo de Agora`() {
        assertEquals(12345, Rsp.uidSinSigno("12345"))
        assertEquals(-1, Rsp.uidSinSigno("4294967295"))            // 0xFFFFFFFF como Int de Agora
        assertEquals(Int.MIN_VALUE, Rsp.uidSinSigno("2147483648"))
        assertNull(Rsp.uidSinSigno("0"))
        assertNull(Rsp.uidSinSigno("4294967296"))
        assertNull(Rsp.uidSinSigno("-5"))
        assertNull(Rsp.uidSinSigno("abc"))
        assertEquals("PHONE_UID_OK:4294967295\n", Rsp.uidTelefonoOk("4294967295"))
        assertEquals("PHONE_UID_FAIL:bad_uid\n", Rsp.uidTelefonoFallo("bad_uid"))
    }

    // ── TOR 92 ──

    @Test fun `SOS_POS lleva el mismo JSON que el gps del STATUS`() {
        PosicionGnss.fijarParaPrueba(null)
        val gps = PosicionGnss.campo(PosicionGnss.Fijo(14.651234, 121.049876, 8f, 0L), ahoraNanos = 12_000_000_000L)!!
        assertEquals("SOS_POS:$gps\n", Ntf.sosPos(gps))
        val o = JSONObject(gps)
        assertEquals(12, o.getInt("age_s"))
        assertEquals(14.651234, o.getDouble("lat"), 1e-6)
    }
}
