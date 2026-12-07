package com.falconone.bodycamserver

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
import org.robolectric.annotation.Config
import java.util.Base64

/** Login de la W1 (TOR 124/150, aeria-contracts transport.md §4.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class SesionLoginTest {

    private var ahora = 1_000_000L
    private val tel = "DEV-A"

    @Before fun antes() {
        SesionLogin.reiniciarParaPrueba()
        SesionLogin.reloj = { ahora }
        SesionLogin.EXIGIDO = false
    }

    @After fun despues() {
        SesionLogin.reiniciarParaPrueba()
        SesionLogin.EXIGIDO = false
    }

    private fun entrar(t: String = tel): String {
        assertEquals("LOGIN_SHOWN:60\n", SesionLogin.empezar(t, cifrado = true))
        return SesionLogin.comprobar(t, true, SesionLogin.codigoEnPantalla()!!)
    }

    @Test fun `codigo de 6 digitos, login y 12 h`() {
        assertEquals("none", SesionLogin.estado(tel))
        SesionLogin.empezar(tel, true)
        val c = SesionLogin.codigoEnPantalla()!!
        assertTrue(c.matches(Regex("\\d{6}")))
        assertEquals("pending", SesionLogin.estado(tel))
        assertEquals("LOGIN_OK:43200\n", SesionLogin.comprobar(tel, true, c))
        assertNull(SesionLogin.codigoEnPantalla())
        assertEquals("ok", SesionLogin.estado(tel))
        assertEquals(43_200L, SesionLogin.restanteS(tel))
        // De un solo uso.
        assertEquals("LOGIN_FAIL:no_code\n", SesionLogin.comprobar(tel, true, c))
    }

    @Test fun `solo por v2 y con el telefono acreditado`() {
        assertEquals("LOGIN_FAIL:not_encrypted\n", SesionLogin.empezar(tel, cifrado = false))
        assertEquals("LOGIN_FAIL:not_authenticated\n", SesionLogin.empezar(null, cifrado = true))
        assertEquals("LOGIN_FAIL:not_encrypted\n", SesionLogin.comprobar(tel, false, "123456"))
    }

    @Test fun `tres intentos y el codigo muere`() {
        SesionLogin.empezar(tel, true)
        val bueno = SesionLogin.codigoEnPantalla()!!
        val malo = if (bueno == "000000") "111111" else "000000"
        assertEquals("LOGIN_FAIL:bad_code\n", SesionLogin.comprobar(tel, true, malo))
        assertEquals("LOGIN_FAIL:bad_code\n", SesionLogin.comprobar(tel, true, malo))
        assertEquals("LOGIN_FAIL:too_many\n", SesionLogin.comprobar(tel, true, malo))
        assertNull(SesionLogin.codigoEnPantalla())
        assertEquals("LOGIN_FAIL:no_code\n", SesionLogin.comprobar(tel, true, bueno))
    }

    @Test fun `el codigo caduca a los 60 s`() {
        SesionLogin.empezar(tel, true)
        val c = SesionLogin.codigoEnPantalla()!!
        ahora += 60_001
        assertNull(SesionLogin.codigoEnPantalla())
        assertEquals("LOGIN_FAIL:expired\n", SesionLogin.comprobar(tel, true, c))
    }

    @Test fun `el mismo telefono no repite el login, y a las 12 h caduca una vez`() {
        assertTrue(entrar().startsWith("LOGIN_OK"))
        ahora += 3_600_000
        assertEquals("LOGIN_NOT_NEEDED:39600\n", SesionLogin.empezar(tel, true))
        assertFalse(SesionLogin.recienCaducada())
        ahora += SesionLogin.SESION_MS
        assertEquals("none", SesionLogin.estado(tel))
        assertTrue(SesionLogin.recienCaducada())
        assertFalse(SesionLogin.recienCaducada())
    }

    @Test fun `otro telefono recibe codigo nuevo y su login sustituye la sesion`() {
        entrar()
        assertEquals("LOGIN_SHOWN:60\n", SesionLogin.empezar("DEV-B", true))
        // Mientras no acierte, la sesión del primero sigue.
        assertTrue(SesionLogin.tieneSesion(tel))
        assertEquals("LOGIN_FAIL:no_code\n", SesionLogin.comprobar(tel, true, "123456"))
        assertTrue(SesionLogin.comprobar("DEV-B", true, SesionLogin.codigoEnPantalla()!!).startsWith("LOGIN_OK"))
        assertFalse(SesionLogin.tieneSesion(tel))
        assertTrue(SesionLogin.tieneSesion("DEV-B"))
    }

    @Test fun `el primer BIND fija el agente y otro agente pide login si se exige`() {
        SesionLogin.EXIGIDO = true
        assertEquals("BIND_FAIL:login_required\n", SesionLogin.antesDeAtar(tel, "ana"))
        entrar()
        assertNull(SesionLogin.antesDeAtar(tel, "ana"))
        SesionLogin.atado(tel, "ana")
        assertNull(SesionLogin.antesDeAtar(tel, "ana"))
        assertEquals("BIND_FAIL:login_required\n", SesionLogin.antesDeAtar(tel, "luis"))
        // Login nuevo: la sesión vuelve sin agente y el siguiente BIND la fija.
        SesionLogin.cerrar(tel)
        entrar()
        assertNull(SesionLogin.antesDeAtar(tel, "luis"))
    }

    @Test fun `con la exigencia apagada no se bloquea nada`() {
        assertNull(SesionLogin.antesDeAtar(tel, "ana"))
        assertTrue(SesionLogin.permitida("REC_STOP", tel))
        assertTrue(SesionLogin.permitida("LIVE_START:x", null))
    }

    @Test fun `antes del login solo pasan AUTH, LOGIN, BIND, STATUS y PING`() {
        SesionLogin.EXIGIDO = true
        for (c in listOf("AUTH_HELLO:x", "LOGIN_START", "LOGIN_CODE:123456", "LOGOUT", "BIND:a:b:c", "UNBIND:a:b", "STATUS", "PING")) {
            assertTrue(c, SesionLogin.permitida(c, tel))
        }
        for (c in listOf("REC_STOP", "REC_START", "LIVE_START:1:2", "PREVIEW_START", "PREVIEW_TOKEN", "UPLOAD_LIST", "LEGACY_LIST", "TOKEN:x:1", "REC_PROFILE:720p")) {
            assertFalse(c, SesionLogin.permitida(c, tel))
        }
        entrar()
        assertTrue(SesionLogin.permitida("REC_STOP", tel))
        assertFalse(SesionLogin.permitida("REC_STOP", "DEV-OTRO"))
        assertFalse(SesionLogin.permitida("rec_stop", "DEV-OTRO"))
    }

    @Test fun `LOGOUT cierra la sesion`() {
        entrar()
        assertEquals("LOGOUT_OK\n", SesionLogin.cerrar("DEV-OTRO"))
        assertTrue(SesionLogin.tieneSesion(tel))   // otro teléfono no la cierra
        assertEquals("LOGOUT_OK\n", SesionLogin.cerrar(tel))
        assertFalse(SesionLogin.haySesion())
        assertFalse(SesionLogin.recienCaducada())
    }

    @Test fun `STATUS lleva login y login_s solo con ok`() {
        fun st(login: String?, s: Long?) = JSONObject(
            Rsp.status(false, 50, 1, false, false, "", false, false, true, "ARMED", false, 1, "BWC-X", login = login, loginS = s)
                .removePrefix("STATUS:").trim(),
        )
        assertEquals("ok", st("ok", 100).getString("login"))
        assertEquals(100, st("ok", 100).getLong("login_s"))
        assertFalse(st("pending", 100).has("login_s"))
        assertFalse(st(null, null).has("login"))
    }

    @Test fun `el agente declarado se lee del BIND`() {
        val decl = Base64.getEncoder().encodeToString("""{"user_id":"cmendez.aeriaone.com"}""".toByteArray())
        assertEquals("cmendez.aeriaone.com", BindingAgente.agenteDeclarado("BIND:$decl:firma:cert"))
        assertNull(BindingAgente.agenteDeclarado("BIND:@@@:x:y"))
    }

    @Test fun `el codigo se pinta en dos grupos`() {
        assertEquals("482 913", textoCodigoLogin("482913"))
        assertEquals("LOGIN_EXPIRED\n", Ntf.LOGIN_EXPIRED)
    }
}
