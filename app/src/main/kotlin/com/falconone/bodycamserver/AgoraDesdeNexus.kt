package com.falconone.bodycamserver

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val TAG = "FalconAgoraNexus"

/**
 * Token y claves de Agora pedidos por la propia W1 cuando no hay teléfono
 * (aeria-contracts sos-and-proxy.md §2.8, 13-dic-2026). Sin esto, una W1 con
 * sesión de placa y PIN (§4.6) avisa del SOS pero no puede emitir el vídeo
 * si el proyecto de Agora exige token.
 *
 * `POST /api/agora/token` con el token de la sesión propia y **sin `bwc_id`**:
 * el backend toma la unidad de la sesión y devuelve su uid de cámara. Se pide
 * siempre, aunque el proyecto no tenga certificado: con `token: null` se entra
 * sin token, como hasta ahora.
 *
 * La respuesta trae horas absolutas, pero la W1 cuenta con su reloj monótono
 * (AgoraCredenciales). Se convierten a segundos relativos con la hora del propio
 * servidor (cabecera `Date`), no con la de la W1, que se ha llegado a desfasar 6 h.
 * El resultado son las mismas líneas `AGTOKEN:` y `AGKEY:` que manda el teléfono,
 * y se aplican por el mismo camino.
 */
object AgoraDesdeNexus {

    private const val TIMEOUT_MS = 15_000

    /** Pide y aplica las credenciales, en su propio hilo. No hace nada sin sesión propia. */
    fun pedir(context: Context) {
        val sesion = SesionW1.token() ?: return
        val api = UploadConfig.apiUrl().takeIf { it.isNotBlank() } ?: return
        Thread {
            val r = post(api + "agora/token", JSONObject().put("role", "publisher"), sesion)
            if (r == null) {
                Log.w(TAG, "agora/token: sin respuesta")
                return@Thread
            }
            if (r.codigo != 200 || r.json == null) {
                Log.w(TAG, "agora/token: ${r.codigo} ${r.json?.optString("code").orEmpty()}")
                return@Thread
            }
            val uid = r.json.optLong("uid", -1)
            val propio = BodycamIdentity.uidAgora(context).toLong()
            if (uid >= 0 && uid != propio) Log.w(TAG, "el backend da el uid $uid y la unidad usa $propio")
            aplicar(lineas(r.json, r.fechaServidorMs ?: System.currentTimeMillis()))
        }.start()
    }

    private fun aplicar(lineas: List<String>) {
        for (l in lineas) {
            val fallo = if (l.startsWith("AGTOKEN:")) AgoraCredenciales.recibirToken(l) else AgoraCredenciales.recibirClave(l)
            if (fallo != null) Log.w(TAG, "${l.substringBefore(':')} rechazada: $fallo")
        }
        Log.i(TAG, "credenciales de Agora propias aplicadas (${lineas.size} líneas)")
        LivestreamService.renovarToken()
        LivestreamService.revisarClave()
    }

    /**
     * La respuesta de `agora/token` en líneas `AGTOKEN:`/`AGKEY:` con tiempos
     * relativos a [ahoraServidorMs]. Lo que ya ha caducado o está mal formado se omite.
     */
    internal fun lineas(json: JSONObject, ahoraServidorMs: Long): List<String> {
        val out = mutableListOf<String>()
        val token = if (json.isNull("token")) "" else json.optString("token")
        val caducaToken = segundosHasta(json.optString("expires_at"), ahoraServidorMs) ?: DOCE_HORAS_S
        if (caducaToken > 0) out += "AGTOKEN:$token:$caducaToken"
        val cifrado = json.optJSONObject("encryption")
        for (nombre in listOf("current", "next")) {
            val c = cifrado?.optJSONObject(nombre) ?: continue
            val id = c.optString("key_id").takeIf { it.isNotBlank() } ?: continue
            val key = c.optString("key").takeIf { it.isNotBlank() } ?: continue
            val salt = c.optString("salt").takeIf { it.isNotBlank() } ?: continue
            val acaba = segundosHasta(c.optString("valid_until"), ahoraServidorMs) ?: continue
            val empieza = (segundosHasta(c.optString("valid_from"), ahoraServidorMs) ?: 0L).coerceAtLeast(0L)
            if (acaba <= empieza) continue
            out += "AGKEY:$id:$key:$salt:$empieza:$acaba"
        }
        return out
    }

    private const val DOCE_HORAS_S = 43_200L

    private fun segundosHasta(iso: String?, ahoraMs: Long): Long? {
        if (iso.isNullOrBlank()) return null
        val ms = parsearIso(iso) ?: return null
        return (ms - ahoraMs) / 1_000
    }

    private fun parsearIso(iso: String): Long? {
        for (patron in listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")) {
            val f = SimpleDateFormat(patron, Locale.US).apply { isLenient = false }
            runCatching { return f.parse(iso)?.time }
        }
        return null
    }

    private class Respuesta(val codigo: Int, val json: JSONObject?, val fechaServidorMs: Long?)

    private fun post(url: String, cuerpo: JSONObject, bearer: String): Respuesta? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("Authorization", "Bearer $bearer")
            c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            val codigo = c.responseCode
            val texto = (if (codigo < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }
            val fecha = c.getHeaderField("Date")?.let { d ->
                runCatching {
                    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(d)?.time
                }.getOrNull()
            }
            Respuesta(codigo, texto?.let { runCatching { JSONObject(it) }.getOrNull() }, fecha)
        } catch (e: IOException) {
            null
        } finally {
            c.disconnect()
        }
    }
}
