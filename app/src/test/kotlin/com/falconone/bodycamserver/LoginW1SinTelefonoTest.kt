package com.falconone.bodycamserver

import android.util.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Login en la W1 sin teléfono (aeria-contracts transport.md §4.6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class LoginW1SinTelefonoTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private var ahora = 1_000_000L
    private val reto = Base64.encodeToString(ByteArray(32) { it.toByte() }, Base64.NO_WRAP)

    @Before fun antes() { SesionW1.reiniciarParaPrueba(); SesionW1.reloj = { ahora } }
    @After fun despues() { SesionW1.reiniciarParaPrueba(); AgenteDeServicio.soltar() }

    private fun okSesion() = JSONObject(
        """{"access_token":"JWT1","expires_in":43200,"user_id":"cmendez.aeriaone.com","display_name":"Carlos Mendez",
           "profile":{"display_name":"Carlos Mendez","rank":"Officer","badge":"36975"},"device_id":"BWC-7D6F","binding_id":"WLOGIN-1"}""",
    )

    private fun entrar(respuestas: MutableList<SesionW1.Http?>, pedidas: MutableList<Pair<String, JSONObject>> = mutableListOf()) =
        SesionW1.entrar(
            app, "36975", "482913",
            post = { url, cuerpo, _ -> pedidas += url to cuerpo; respuestas.removeAt(0) },
            firmar = { byteArrayOf(1, 2, 3) },
            api = "https://nexus/api/", unidad = "BWC-7D6F",
        )

    private fun retoOk() = SesionW1.Http(200, JSONObject().put("challenge_id", "c1").put("challenge", reto))

    @Test fun `reto firmado, sesion y agente para el manifest`() {
        val pedidas = mutableListOf<Pair<String, JSONObject>>()
        val r = entrar(mutableListOf(retoOk(), SesionW1.Http(200, okSesion())), pedidas)
        assertTrue(r is SesionW1.Resultado.Ok)
        assertEquals("https://nexus/api/iam/challenge", pedidas[0].first)
        assertEquals("BODYCAM_LOGIN", pedidas[0].second.getString("purpose"))
        assertEquals("BWC-7D6F", pedidas[0].second.getString("subject_id"))
        val s = pedidas[1].second
        assertEquals("https://nexus/api/iam/bodycam/session", pedidas[1].first)
        assertEquals("c1", s.getString("challenge_id"))
        assertEquals(reto, s.getString("nonce"))
        assertEquals("36975", s.getString("badge"))
        assertEquals("482913", s.getString("pin"))
        assertEquals("BWC-7D6F", s.getString("device_id"))
        assertTrue(s.getString("signature").isNotBlank())

        assertEquals("JWT1", SesionW1.token())
        val o = AgenteDeServicio.oficial()
        assertEquals("cmendez.aeriaone.com", o.userId)
        assertEquals("WLOGIN-1", o.bindingId)
        assertEquals("36975", o.badge)
        assertEquals("Officer", o.rank)
    }

    @Test fun `caduca a las 12 h y vuelve SIGN IN`() {
        entrar(mutableListOf(retoOk(), SesionW1.Http(200, okSesion())))
        ahora += 43_200_001
        assertNull(SesionW1.token())
        assertEquals("UNASSIGNED", AgenteDeServicio.oficial().name)
    }

    @Test fun `401 sin code repite una vez con reto nuevo`() {
        val r = entrar(mutableListOf(retoOk(), SesionW1.Http(401, JSONObject()), retoOk(), SesionW1.Http(200, okSesion())))
        assertTrue(r is SesionW1.Resultado.Ok)
    }

    @Test fun `errores con su texto de la tabla`() {
        fun err(codigo: Int, j: String) = (entrar(mutableListOf(retoOk(), SesionW1.Http(codigo, JSONObject(j)))) as SesionW1.Resultado.Error).texto
        assertEquals("Wrong badge or PIN (3 left)", err(401, """{"code":"bad_credentials","attempts_left":3}"""))
        assertEquals("Wrong badge or PIN", err(401, """{"code":"bad_credentials"}"""))
        assertEquals("PIN locked. Try again in 15 min", err(403, """{"code":"pin_locked","retry_after_s":900}"""))
        assertEquals("No bodycam PIN. Set it in the phone app or ask your admin", err(403, """{"code":"pin_not_set"}"""))
        assertEquals("This user cannot record", err(403, """{"code":"profile_suspended"}"""))
        assertEquals("This bodycam is not active", err(403, """{"code":"device_quarantined"}"""))
        assertEquals("Too many attempts. Wait 15 min", err(429, """{"code":"unit_throttled"}"""))
        assertEquals(SesionW1.SIN_RED, (entrar(mutableListOf(null)) as SesionW1.Resultado.Error).texto)
    }

    @Test fun `BIND de otro agente cierra la sesion propia, el mismo la conserva`() {
        entrar(mutableListOf(retoOk(), SesionW1.Http(200, okSesion())))
        SesionW1.antesDeBind("cmendez.aeriaone.com")
        assertEquals("JWT1", SesionW1.token())
        SesionW1.antesDeBind("otro.aeriaone.com")
        assertNull(SesionW1.token())
    }

    @Test fun `un rechazo del backend cierra la sesion`() {
        entrar(mutableListOf(retoOk(), SesionW1.Http(200, okSesion())))
        UploadConfig.rechazar("JWT1", "token_revoked")
        assertNull(SesionW1.token())
        assertTrue(SesionW1.avisoCierre!!.contains("Sign in again"))
    }

    @Test fun `teclado - placa, PIN en puntos, borrar y enviar`() {
        val t = TecladoLogin()
        assertEquals(TecladoLogin.Accion.NADA, t.pulsar(TecladoLogin.OK))   // placa vacía: no avanza
        "36975".forEach { t.pulsar(it) }
        assertEquals("Badge number: 36975", t.pantalla())
        t.pulsar(TecladoLogin.OK)
        assertEquals(TecladoLogin.Paso.PIN, t.paso)
        "48291".forEach { t.pulsar(it) }
        assertEquals(TecladoLogin.Accion.NADA, t.pulsar(TecladoLogin.OK))   // 5 dígitos: no envía
        assertEquals("PIN: ●●●●●○", t.pantalla())
        t.pulsar('3'); t.pulsar('9')                                         // el 7.º no entra
        assertEquals("482913", t.pin)
        assertEquals(TecladoLogin.Accion.ENVIAR, t.pulsar(TecladoLogin.OK))
        t.limpiarPin()
        t.pulsar(TecladoLogin.BORRAR)                                        // PIN vacío: vuelve a la placa
        assertEquals(TecladoLogin.Paso.PLACA, t.paso)
        repeat(5) { t.pulsar(TecladoLogin.BORRAR) }
        assertEquals(TecladoLogin.Accion.CERRAR, t.pulsar(TecladoLogin.BORRAR))
    }

    @Test fun `al cargar se cierra, salvo debug con adb (desarrollo con el PC)`() {
        assertTrue(SesionW1.cerrarAlCargar(debug = false, adbActivo = false))
        assertTrue(SesionW1.cerrarAlCargar(debug = false, adbActivo = true))
        assertTrue(SesionW1.cerrarAlCargar(debug = true, adbActivo = false))
        assertFalse(SesionW1.cerrarAlCargar(debug = true, adbActivo = true))
    }

    @Test fun `cierre al cargar - sesion cerrada y aviso para el siguiente`() {
        entrar(mutableListOf(retoOk(), SesionW1.Http(200, okSesion())))
        val pedidas = mutableListOf<Pair<String, String?>>()
        SesionW1.salir(SesionW1.CERRADA_AL_CARGAR) { url, _, token -> pedidas += url to token; SesionW1.Http(200, null) }
        assertNull(SesionW1.token())
        assertEquals(SesionW1.CERRADA_AL_CARGAR, SesionW1.avisoCierre)
        // Sin api_url (como en los tests) se cierra igual en local; con ella, el logout lleva el token cerrado.
        pedidas.forEach { (url, token) -> assertTrue(url.endsWith("iam/session/logout")); assertEquals("JWT1", token) }
    }

    @Test fun `SOS sin telefono - posicion propia reciente, nunca 0,0 ni vieja`() {
        val s = 1_000_000_000L
        val p = SosNotifier.posicionSos(PosicionGnss.Fijo(14.676, 121.0437, 8.5f, 0L), 30 * s)!!
        assertEquals(14.676, p.getDouble("latitude"), 1e-9)
        assertEquals(121.0437, p.getDouble("longitude"), 1e-9)
        assertEquals("bodycam", p.getString("position_source"))
        assertEquals(8.5, p.getDouble("accuracy_m"), 1e-6)
        assertFalse(SosNotifier.posicionSos(PosicionGnss.Fijo(14.676, 121.0437, null, 0L), 30 * s)!!.has("accuracy_m"))
        assertNull(SosNotifier.posicionSos(PosicionGnss.Fijo(14.676, 121.0437, 8.5f, 0L), 601 * s))
        assertNull(SosNotifier.posicionSos(PosicionGnss.Fijo(0.0, 0.0, 8.5f, 0L), s))
        assertNull(SosNotifier.posicionSos(null, s))
    }

    @Test fun `Agora propia - token y claves en lineas relativas a la hora del servidor`() {
        val ahora = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).parse("2026-12-13T10:00:00Z")!!.time
        val hex = "a".repeat(64)
        val j = JSONObject("""{"uid":42350,"token":"007eJx","expires_at":"2026-12-13T22:00:00Z",
            "encryption":{"mode":"AES_256_GCM2",
              "current":{"key_id":"2026-W50","key":"$hex","salt":"c2FsdA==","valid_from":"2026-12-08T00:00:00Z","valid_until":"2026-12-15T00:00:00Z"},
              "next":{"key_id":"2026-W51","key":"$hex","salt":"c2FsdA==","valid_from":"2026-12-15T00:00:00Z","valid_until":"2026-12-22T00:00:00Z"}}}""")
        val l = AgoraDesdeNexus.lineas(j, ahora)
        assertEquals("AGTOKEN:007eJx:43200", l[0])
        assertEquals("AGKEY:2026-W50:$hex:c2FsdA==:0:136800", l[1])
        assertEquals("AGKEY:2026-W51:$hex:c2FsdA==:136800:741600", l[2])
        // Sin certificado: token null = entrar sin token; sin encryption = en claro.
        assertEquals(listOf("AGTOKEN::43200"), AgoraDesdeNexus.lineas(JSONObject("""{"token":null,"expires_at":"2026-12-13T22:00:00Z"}"""), ahora))
    }
}
