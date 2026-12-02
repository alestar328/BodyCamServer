package com.falconone.bodycamserver

import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.falconone.bodycamserver.ProgresoSubida.Situacion as S
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Subida con porcentaje, avisos de fallo y pausa por SOS/PTT/directo (2026-12-02). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class ProgresoSubidaTest {

    private val avisos = mutableListOf<String>()
    private val P = ProgresoSubida

    @Before fun antes() {
        P.reiniciarParaPrueba()
        P.alCambiar = { avisos += Ntf.uploadProgress(it).trim() }
    }

    @After fun despues() = P.reiniciarParaPrueba()

    @Test fun `el telefono recibe un aviso cada 5 por ciento y en cada cambio`() {
        P.cambiar("INC_000060", S.SUBIENDO, 0)
        for (enviados in 0L..100L) P.progreso("INC_000060", enviados, 100)
        assertEquals(21, avisos.size)   // 0 y cada 5 % hasta 100
        assertEquals("UPLOAD_PROGRESS:INC_000060:0:uploading", avisos.first())
        assertEquals("UPLOAD_PROGRESS:INC_000060:100:uploading", avisos.last())
    }

    @Test fun `fallo de red, pausa y vuelta llevan motivo y conservan el porcentaje`() {
        P.progreso("INC_000060", 45, 100)
        P.cambiar("INC_000060", S.REINTENTANDO, motivo = P.motivoDeError("Unable to resolve host \"api\""))
        P.cambiar("INC_000060", S.REINTENTANDO, motivo = "network")   // repetido: no se avisa otra vez
        P.cambiar("INC_000060", S.EN_PAUSA, motivo = "sos")
        P.cambiar("INC_000060", S.SUBIENDO)
        assertEquals(listOf(
            "UPLOAD_PROGRESS:INC_000060:45:uploading",
            "UPLOAD_PROGRESS:INC_000060:45:retrying:network",
            "UPLOAD_PROGRESS:INC_000060:45:paused:sos",
            "UPLOAD_PROGRESS:INC_000060:45:uploading",
        ), avisos)
    }

    @Test fun `motivos cortos y sin dos puntos`() {
        assertEquals("network", P.motivoDeError("failed to connect to /10.0.0.2 (port 8080)"))
        assertEquals("network", P.motivoDeError("timeout"))
        assertEquals("server_error", P.motivoDeError("PATCH respondió 503"))
        assertEquals("error", P.motivoDeError(null))
        P.cambiar("INC_000061", S.RECHAZADO, motivo = "Profile:Suspended")
        assertEquals("profile_suspended", P.actual!!.motivo)
    }

    @Test fun `texto de la pantalla de la unidad`() {
        fun e(s: ProgresoSubida.Situacion, pct: Int = 45, desde: Long = 0) = ProgresoSubida.Estado("INC_1", s, pct, desdeMs = desde)
        assertEquals("UPLOAD 45%", P.textoPantalla(e(S.SUBIENDO), 0))
        assertEquals("NO NETWORK 45%", P.textoPantalla(e(S.REINTENTANDO), 0))
        assertEquals("PAUSED 45%", P.textoPantalla(e(S.EN_PAUSA), 0))
        assertEquals("UPLOADED", P.textoPantalla(e(S.ENTREGADO, 100), 59_000))
        assertNull(P.textoPantalla(e(S.ENTREGADO, 100), 61_000))
        assertEquals("UPLOAD PENDING", P.textoPantalla(e(S.FALLIDO), 10_000_000))
        assertNull(P.textoPantalla(null, 0))
    }

    @Test fun `sin SOS ni PTT ni directo no hay pausa`() {
        assertNull(P.motivoDePausa())
    }

    @Test fun `UPLOADS lleva el estado solo en la entrada que sube`() {
        P.progreso("INC_000060", 30, 100)
        val cuerpo = "[" + listOf("INC_000059", "INC_000060").joinToString(",") {
            """{"id":"$it",""" + Rsp.progresoDe(it)
        } + "]"
        val a = JSONArray(cuerpo)
        assertEquals("", a.getJSONObject(0).getString("upload_state"))
        assertEquals(0, a.getJSONObject(0).getInt("progress"))
        assertEquals("uploading", a.getJSONObject(1).getString("upload_state"))
        assertEquals(30, a.getJSONObject(1).getInt("progress"))
        assertEquals("", a.getJSONObject(1).getString("upload_error"))
    }
}
