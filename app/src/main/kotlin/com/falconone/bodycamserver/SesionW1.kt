package com.falconone.bodycamserver

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "FalconSesionW1"

/**
 * Login en la W1 sin teléfono: placa y PIN de bodycam (aeria-contracts transport.md
 * §4.6, pedido por el usuario el 9-dic-2026).
 *
 * 1. `POST /api/iam/challenge` {purpose BODYCAM_LOGIN, subject_id BWC-xxxx}.
 * 2. La W1 firma los 32 bytes del reto con la clave de su certificado (Keystore,
 *    SHA256withECDSA): así Nexus sabe que la placa y el PIN los teclearon en ESTA W1.
 * 3. `POST /api/iam/bodycam/session` con placa y PIN. Cada intento, reto nuevo.
 *
 * Con un 200, la W1 sube con ese token (UploadConfig) y lo grabado va a nombre del
 * agente (AgenteDeServicio cae aquí cuando no hay atadura del teléfono), con
 * `binding_id` = el `WLOGIN-…` de la respuesta.
 *
 * El token vive solo en memoria: se pierde al reiniciar, que es lo que pide §4.6
 * («se borra al reiniciar»), y así no hay nada que proteger en disco.
 *
 * Lo que sigue yendo por el teléfono en esta versión: SOS hacia Nexus, directo,
 * PTT, visor y health.
 */
object SesionW1 {

    private const val TIMEOUT_MS = 15_000

    data class Activa(
        val token: String,
        val oficial: Officer,
        /** En reloj monótono: cambiar la hora no la alarga. */
        val hastaElapsed: Long,
    )

    /** Estado de Compose: el panel se repinta solo al entrar o salir. */
    var activa by mutableStateOf<Activa?>(null)
        private set

    /** Por qué se cerró la última sesión sin que el agente pulsara «Sign out», o null. */
    @Volatile var avisoCierre: String? = null
        private set

    /** Reloj monótono; los tests lo sustituyen. */
    @Volatile internal var reloj: () -> Long = { SystemClock.elapsedRealtime() }

    // ── Lo que preguntan los demás ────────────────────────────────────────────

    /** La sesión si sigue viva. Al caducar se cierra aquí (sin temporizador). */
    fun vigente(): Activa? {
        val a = activa ?: return null
        if (reloj() <= a.hastaElapsed) return a
        Log.i(TAG, "la sesión de ${a.oficial.userId} ha caducado")
        cerrarLocal("Session expired. Sign in again")
        return null
    }

    fun token(): String? = vigente()?.token
    fun oficial(): Officer? = vigente()?.oficial

    // ── Entrar ────────────────────────────────────────────────────────────────

    sealed class Resultado {
        data class Ok(val oficial: Officer) : Resultado()
        data class Error(val texto: String) : Resultado()
    }

    /** Respuesta HTTP mínima, para poder probar la lógica sin red. */
    data class Http(val codigo: Int, val json: JSONObject?)

    /**
     * Placa y PIN. Hace red y firma: llamar fuera del hilo principal.
     * [post] queda inyectable para los tests; [firmar] también.
     */
    fun entrar(
        context: Context,
        placa: String,
        pin: String,
        post: (String, JSONObject, String?) -> Http? = ::postJson,
        firmar: (ByteArray) -> ByteArray = { BodycamIdentity.firmarCon(BodycamIdentity.aliasActivo(), it) },
        api: String = UploadConfig.apiUrl(),
        unidad: String? = null,
    ): Resultado {
        if (api.isBlank()) return Resultado.Error(SIN_RED)
        val bwc = (unidad ?: runCatching { BodycamIdentity.bwcId(context) }.getOrNull())?.takeIf { it.isNotBlank() }
            ?: return Resultado.Error(UNIDAD_NO_ACTIVA)

        // Un 401 sin code es reto caducado o firma mala: se repite UNA vez con reto nuevo.
        repeat(2) { intento ->
            val reto = post(api + "iam/challenge",
                JSONObject().put("purpose", "BODYCAM_LOGIN").put("subject_id", bwc), null)
                ?: return Resultado.Error(SIN_RED)
            if (reto.codigo != 200 || reto.json == null) return Resultado.Error(mensaje(reto))
            val nonceB64 = reto.json.optString("challenge")
            val nonce = runCatching { Base64.decode(nonceB64, Base64.DEFAULT) }.getOrNull()
                ?: return Resultado.Error(GENERICO)
            val firma = try { firmar(nonce) } catch (e: Exception) {
                Log.e(TAG, "no se pudo firmar el reto: ${e.message}")
                return Resultado.Error(UNIDAD_NO_ACTIVA)
            }
            val r = post(api + "iam/bodycam/session", JSONObject()
                .put("challenge_id", reto.json.optString("challenge_id"))
                .put("device_id", bwc)
                .put("nonce", nonceB64)
                .put("signature", Base64.encodeToString(firma, Base64.NO_WRAP))
                .put("badge", placa)
                .put("pin", pin)
                .put("app_version", BuildConfig.VERSION_NAME), null)
                ?: return Resultado.Error(SIN_RED)
            if (r.codigo == 200 && r.json != null) {
                val a = leerSesion(r.json, ahoraElapsed = reloj())
                    ?: return Resultado.Error(GENERICO)
                activa = a
                avisoCierre = null
                Log.i(TAG, "sesión propia de ${a.oficial.userId} (${a.oficial.bindingId})")
                return Resultado.Ok(a.oficial)
            }
            val sinCode = r.json?.optString("code").isNullOrBlank()
            if (!(r.codigo == 401 && sinCode && intento == 0)) return Resultado.Error(mensaje(r))
            Log.w(TAG, "401 sin code: reto caducado o firma mala, se repite con otro reto")
        }
        return Resultado.Error(GENERICO)
    }

    /** La respuesta 200 (§4.6) a sesión, o null si le falta lo esencial. */
    internal fun leerSesion(json: JSONObject, ahoraElapsed: Long): Activa? {
        val token = json.optString("access_token").takeIf { it.isNotBlank() } ?: return null
        val userId = json.optString("user_id").takeIf { it.isNotBlank() } ?: return null
        val perfil = json.optJSONObject("profile") ?: JSONObject()
        val nombre = perfil.optString("display_name").ifBlank { json.optString("display_name") }.ifBlank { userId }
        val segundos = json.optLong("expires_in", 43_200L).coerceIn(60L, 43_200L)
        return Activa(
            token = token,
            oficial = Officer(
                name = nombre,
                rank = perfil.optString("rank").ifBlank { "-" },
                badge = perfil.optString("badge").ifBlank { userId.substringBefore('.') },
                userId = userId,
                bindingId = json.optString("binding_id").ifBlank { null },
            ),
            hastaElapsed = ahoraElapsed + segundos * 1000,
        )
    }

    // ── Salir ─────────────────────────────────────────────────────────────────

    /**
     * «Sign out»: logout en Nexus (lo intenta; sin red, se cierra igual en local). Fuera del hilo principal.
     * [aviso] es lo que verá el siguiente en la pantalla de login; null si salió el propio agente.
     */
    fun salir(aviso: String? = null, post: (String, JSONObject, String?) -> Http? = ::postJson) {
        val a = activa ?: return
        cerrarLocal(aviso)
        val api = UploadConfig.apiUrl()
        if (api.isNotBlank()) post(api + "iam/session/logout", JSONObject(), a.token)
        Log.i(TAG, "sesión propia cerrada${aviso?.let { ": $it" } ?: " por el agente"}")
    }

    // ── Cierre al cargar o al ponerla en el dock (decidido por el usuario el 13-dic) ──

    /**
     * Poner la W1 a cargar es el gesto de fin de turno: si el agente no pulsó
     * «Sign out», lo que grabase el siguiente sin entrar quedaría a su nombre.
     *
     * Excepción de desarrollo: una build debug con la depuración USB activa no
     * cierra, porque conectamos la W1 al PC con la sesión abierta para probar. En
     * release adb queda cerrado por la política de propietario, así que allí cierra
     * siempre.
     */
    internal fun cerrarAlCargar(debug: Boolean, adbActivo: Boolean): Boolean = !(debug && adbActivo)

    const val CERRADA_AL_CARGAR = "Signed out: bodycam on charge"

    /** La W1 se ha enchufado o puesto en el dock. Hace red: en el hilo que llama no. */
    fun alEnchufar(context: Context) {
        if (vigente() == null) return
        val adb = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)
        if (!cerrarAlCargar(BuildConfig.DEBUG, adb)) {
            Log.i(TAG, "enchufada con sesión abierta: debug con adb, se conserva")
            return
        }
        Thread { salir(CERRADA_AL_CARGAR) }.start()
    }

    /** Cierre sin red: caducidad, rechazo del backend u otro agente. */
    fun cerrarLocal(aviso: String?) {
        activa = null
        avisoCierre = aviso
    }

    /** El backend rechazó [token] en una subida (401/403): vuelta a la pantalla de login. */
    fun rechazado(token: String) {
        if (activa?.token != token) return
        Log.w(TAG, "el backend rechaza la sesión propia")
        cerrarLocal("Signed out by Nexus. Sign in again")
    }

    /**
     * Va a entrar el BIND del teléfono de [agente] (§4.6): si es otro agente, la
     * sesión propia se cierra antes; si es el mismo, se conserva.
     */
    fun antesDeBind(agente: String?) {
        val a = vigente() ?: return
        if (agente != null && agente == a.oficial.userId) return
        Log.i(TAG, "BIND de otro agente ($agente): logout de la sesión propia")
        val token = a.token
        cerrarLocal(null)
        Thread {
            val api = UploadConfig.apiUrl()
            if (api.isNotBlank()) postJson(api + "iam/session/logout", JSONObject(), token)
        }.start()
    }

    // ── Textos de pantalla (tabla de §4.6) ───────────────────────────────────

    const val SIN_RED = "No connection. Recording still works"
    const val UNIDAD_NO_ACTIVA = "This bodycam is not active"
    const val GENERICO = "Sign-in failed. Try again"

    internal fun mensaje(r: Http): String {
        val j = r.json
        val code = j?.optString("code").orEmpty()
        return when (code) {
            "bad_credentials" -> {
                val quedan = j?.optInt("attempts_left", -1) ?: -1
                if (quedan >= 0) "Wrong badge or PIN ($quedan left)" else "Wrong badge or PIN"
            }
            "pin_locked" -> {
                val s = j?.optLong("retry_after_s", 0L) ?: 0L
                val min = ((s + 59) / 60).coerceAtLeast(1)
                "PIN locked. Try again in $min min"
            }
            "pin_not_set" -> "No bodycam PIN. Set it in the phone app or ask your admin"
            "profile_suspended", "profile_revoked", "insufficient_scope" -> "This user cannot record"
            "peripheral_not_enrolled", "peripheral_revoked", "device_decommissioned", "device_quarantined" ->
                UNIDAD_NO_ACTIVA
            "unit_throttled" -> "Too many attempts. Wait 15 min"
            else -> if (r.codigo == 429) "Too many attempts. Wait 15 min" else GENERICO
        }
    }

    // ── HTTP ──────────────────────────────────────────────────────────────────

    private fun postJson(url: String, cuerpo: JSONObject, bearer: String?): Http? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.doOutput = true
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            bearer?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            val codigo = c.responseCode
            val texto = (if (codigo in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            Http(codigo, runCatching { JSONObject(texto) }.getOrNull())
        } catch (e: IOException) {
            Log.w(TAG, "POST $url: sin respuesta (${e.message})")
            null
        } finally {
            c.disconnect()
        }
    }

    /** Solo para los tests. */
    internal fun reiniciarParaPrueba() {
        activa = null; avisoCierre = null; reloj = { SystemClock.elapsedRealtime() }
    }
}
