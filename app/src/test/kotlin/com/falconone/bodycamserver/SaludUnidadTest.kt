package com.falconone.bodycamserver

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.falconone.bodycamserver.EstadoIncidente.Etapa
import com.falconone.bodycamserver.SaludUnidad.Clase
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `health` del STATUS (TOR 110, presence.md «Bodycam health», 2026-12-02). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class SaludUnidadTest {

    private fun clase(
        entregado: Boolean = false, etapa: Etapa? = Etapa.CERRADO, retenido: Boolean = false,
        agotados: Boolean = false, cancelado: Boolean = false, declinado: Boolean = false,
    ) = SaludUnidad.clasificar(entregado, etapa, retenido, agotados, cancelado, declinado)

    @Test fun `clasificacion de la cola`() {
        assertEquals(Clase.PENDIENTE, clase())
        assertEquals(Clase.PENDIENTE, clase(etapa = null))                       // antiguo, sin marca
        assertEquals(Clase.NADA, clase(entregado = true, declinado = true))
        assertEquals(Clase.NADA, clase(etapa = Etapa.ABIERTO, retenido = true))   // grabando
        assertEquals(Clase.NADA, clase(etapa = Etapa.ENSAMBLADO, retenido = true)) // cerrándose
        assertEquals(Clase.CLOSE_FAILED, clase(etapa = Etapa.ENSAMBLADO, retenido = true, agotados = true))
        assertEquals(Clase.CLOSE_FAILED, clase(etapa = Etapa.FALLIDO, retenido = true, declinado = true))
        assertEquals(Clase.CANCELLED, clase(cancelado = true, declinado = true))
        assertEquals(Clase.DECLINED, clase(declinado = true))
    }

    @Test fun `objeto completo`() {
        val o = SaludUnidad.componer(
            cargando = false, libreMb = 41230, totalMb = 59600,
            cola = SaludUnidad.Cola(pendientes = 2, closeFailed = 0, declined = 1, cancelled = 0),
            subida = ProgresoSubida.Estado("INC_000032", ProgresoSubida.Situacion.REINTENTANDO, 45, "network"),
        )
        val esperado = JSONObject("""{"charging":false,"storage_free_mb":41230,"storage_total_mb":59600,
            "pending_uploads":2,"held_uploads":1,"held":{"close_failed":0,"declined":1,"cancelled":0},
            "upload":{"state":"retrying","incident_id":"INC_000032","progress":45,"reason":"network"}}""")
        assertEquals(esperado.toString(), JSONObject(o.toString()).let { reordenar(it, esperado) }.toString())
    }

    @Test fun `lo que no se sabe no va, nunca 0`() {
        val o = SaludUnidad.componer(cargando = null, libreMb = null, totalMb = null, cola = null, subida = null)
        assertFalse(o.has("charging"))
        assertFalse(o.has("storage_free_mb"))
        assertFalse(o.has("pending_uploads"))
        assertFalse(o.has("held_uploads"))
        assertEquals("""{"state":"idle"}""", o.getJSONObject("upload").toString())
        // Un disco imposible tampoco.
        assertFalse(SaludUnidad.componer(null, 10, 0, null, null).has("storage_free_mb"))
    }

    @Test fun `el STATUS lleva health solo si se le pasa`() {
        val sin = Rsp.status(false, 80, 100, true, true, "1.2.3.4", false, false, true, "ARMED", false, 1, "BWC-7D6F")
        assertFalse(sin.contains("\"health\""))
        val con = Rsp.status(false, 80, 100, true, true, "1.2.3.4", false, false, true, "ARMED", false, 1, "BWC-7D6F",
            health = """{"upload":{"state":"idle"}}""")
        assertTrue(con.contains(",\"health\":{\"upload\":{\"state\":\"idle\"}}}"))
        JSONObject(con.removePrefix("STATUS:").trim())   // JSON válido
    }

    /** Compara sin depender del orden de las claves. */
    private fun reordenar(o: JSONObject, modelo: JSONObject): JSONObject {
        val r = JSONObject()
        modelo.keys().forEach { k ->
            val v = o.get(k)
            r.put(k, if (v is JSONObject && modelo.get(k) is JSONObject) reordenar(v, modelo.getJSONObject(k)) else v)
        }
        assertEquals(modelo.length(), o.length())
        return r
    }
}
