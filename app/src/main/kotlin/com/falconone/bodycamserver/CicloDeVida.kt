package com.falconone.bodycamserver

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "CicloDeVida"

/**
 * Ciclo de vida de la credencial de la cámara (aeria-contracts/credential-lifecycle.md,
 * aprobado el 2-nov-2026; workflows 15, 19, 20, 53 y 56).
 *
 * - **Anclas** (§2.3): las CA de confianza y la clave pública de evidencia salen
 *   de `GET /api/iam/trust-anchors`, pedido por la propia cámara por HTTPS tras
 *   emparejar, una vez al día y antes de renovar. Nunca por Bluetooth: un
 *   teléfono comprometido podría colar una CA o una clave suya (decidido el 2-nov).
 * - **Renovación** (§1): con clave nueva, cuando faltan 30 días o menos, o
 *   cuando la CA que emitió el certificado de la cámara ya no emite (es su forma
 *   de enterarse de `renew_required`, porque la cámara no abre sesión).
 * - **Cuarentena** (§3): la cámara solo la ve al renovar. No reintenta ni borra.
 * - **Retirada** (§4): con `device_decommissioned` destruye sus claves y conserva
 *   los `.fev`.
 *
 * Todo en un hilo propio y nunca bloquea la grabación ni el Bluetooth. Sin red,
 * la cámara sigue con lo que tenía.
 */
object CicloDeVida {

    private const val PREFS = "aeria_bwc_ciclo"
    private const val CLAVE_RETIRADA = "retirada"
    private const val CLAVE_CUARENTENA = "cuarentena"
    private const val CLAVE_ULTIMA_RENOVACION = "ultimo_intento_renovacion"
    private const val CLAVE_ULTIMAS_ANCLAS = "ultimas_anclas"
    private const val CLAVE_RENOV_ALIAS = "renovacion_alias"
    private const val CLAVE_RENOV_CSR = "renovacion_csr"
    private const val FICHERO_EVKEY = "evidence-key.json"

    private const val DIA_MS = 24L * 3600 * 1000
    /** El cliente lo intenta con 30 días o menos (§1.1). */
    private const val RENOVAR_ANTES_MS = 30L * DIA_MS
    /** Plazo del certificado viejo tras renovar (§1.3). Se cuenta con el reloj propio. */
    private const val GRACIA_ANTERIOR_MS = 7L * DIA_MS
    private const val REVISION_CADA_HORAS = 6L
    private const val TIMEOUT_MS = 15_000

    private val hilo = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ciclo-de-vida").apply { isDaemon = true }
    }
    private val programado = AtomicBoolean(false)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** La cámara se retiró del servicio: no sube ni firma hasta que se dé de alta otra vez. */
    fun retirada(context: Context = FalconApp.context): Boolean =
        prefs(context).getBoolean(CLAVE_RETIRADA, false)

    fun enCuarentena(context: Context = FalconApp.context): Boolean =
        prefs(context).getBoolean(CLAVE_CUARENTENA, false)

    /** Una alta nueva (certificado instalado por adb) deja atrás la retirada. */
    fun olvidarRetirada(context: Context) {
        prefs(context).edit().remove(CLAVE_RETIRADA).remove(CLAVE_CUARENTENA).apply()
    }

    /** Arranca la revisión periódica. Idempotente. */
    fun programar(context: Context) {
        if (!programado.compareAndSet(false, true)) return
        val app = context.applicationContext
        hilo.scheduleWithFixedDelay({ revisar(app, forzarAnclas = false) }, 1, REVISION_CADA_HORAS * 60, TimeUnit.MINUTES)
    }

    /** Tras emparejar: anclas al día antes de que el teléfono pida nada más. */
    fun trasEmparejar(context: Context) {
        val app = context.applicationContext
        hilo.execute { revisar(app, forzarAnclas = true) }
    }

    // ── Revisión ────────────────────────────────────────────────────────────

    private fun revisar(context: Context, forzarAnclas: Boolean) {
        try {
            if (retirada(context)) return
            val api = UploadConfig.apiUrl()
            if (api.isBlank()) return
            BodycamIdentity.soltarAnterior(soloSiVencida = true)

            val p = prefs(context)
            val ahora = System.currentTimeMillis()
            val ultimas = p.getLong(CLAVE_ULTIMAS_ANCLAS, 0L)
            var emisoraCambiada = false
            if (forzarAnclas || ahora - ultimas >= DIA_MS || ahora < ultimas) {
                emisoraCambiada = actualizarAnclas(context, api) ?: false
            }
            if (debeRenovar(context, emisoraCambiada)) {
                // Antes de renovar, anclas frescas (§2.3) si no se acaban de pedir.
                if (!forzarAnclas && ahora - ultimas < DIA_MS) actualizarAnclas(context, api)
                renovar(context, api)
            }
        } catch (e: Exception) {
            Log.e(TAG, "revisión fallida: ${e.message}", e)
        }
    }

    /**
     * Pide las anclas y las instala. @return si la CA que emitió el certificado de
     * la cámara ya no es la que emite; null si no se pudo preguntar.
     */
    private fun actualizarAnclas(context: Context, api: String): Boolean? {
        val r = peticion("GET", api + "iam/trust-anchors", null) ?: return null
        if (r.codigo != 200) {
            Log.w(TAG, "trust-anchors: HTTP ${r.codigo}")
            return null
        }
        val json = r.json ?: return null
        BodycamIdentity.sustituirAnclas(context, deUsuario = false, pems = lista(json, "device_ca_pems", "device_ca_pem"))
        BodycamIdentity.sustituirAnclas(context, deUsuario = true, pems = lista(json, "user_ca_pems", "user_ca_pem"))
        json.optJSONObject("evidence_key")?.let { guardarClaveDeEvidencia(context, it) }
        prefs(context).edit().putLong(CLAVE_ULTIMAS_ANCLAS, System.currentTimeMillis()).apply()
        // TOR 128: el anuncio de versión va a la vez que las anclas (app-updates.md §2).
        runCatching { ActualizacionApp.revisar(context, api) }
            .onFailure { Log.w(TAG, "revisión de versión fallida: ${it.message}") }

        val emisora = json.optJSONObject("issuing")?.optString("device").orEmpty().lowercase().trimStart('0')
        if (emisora.isBlank()) return false
        val mia = emisoraDeMiCertificado(context) ?: return false
        if (mia != emisora) {
            Log.i(TAG, "la CA que emitió el certificado de la cámara ($mia) ya no emite ($emisora): toca renovar")
            return true
        }
        return false
    }

    /** Serie en hex de la CA de dispositivo que firmó el certificado de la cámara. */
    private fun emisoraDeMiCertificado(context: Context): String? {
        val mio = BodycamIdentity.certificado() ?: return null
        return BodycamIdentity.anclasDeConfianza(context).firstOrNull { ca ->
            runCatching { mio.verify(ca.publicKey); true }.getOrDefault(false)
        }?.serialNumber?.toString(16)
    }

    private fun debeRenovar(context: Context, emisoraCambiada: Boolean): Boolean {
        val cert = BodycamIdentity.certificado() ?: return false
        if (!esCertificadoEmitido(cert)) return false
        val ahora = System.currentTimeMillis()
        val fin = cert.notAfter.time
        if (ahora > fin) {
            // §1.1: un certificado caducado no se renueva; hay que volver a dar de alta.
            Log.e(TAG, "certificado caducado: hay que dar de alta la cámara otra vez")
            return false
        }
        if (fin - ahora > RENOVAR_ANTES_MS && !emisoraCambiada) return false
        // Una vez al día como mucho, también en cuarentena (se puede levantar).
        val ultimo = prefs(context).getLong(CLAVE_ULTIMA_RENOVACION, 0L)
        return ahora - ultimo >= DIA_MS || ahora < ultimo
    }

    private fun esCertificadoEmitido(cert: X509Certificate): Boolean =
        cert.issuerX500Principal != cert.subjectX500Principal

    // ── Renovación (§1.2) ───────────────────────────────────────────────────

    private fun renovar(context: Context, api: String) {
        val p = prefs(context)
        p.edit().putLong(CLAVE_ULTIMA_RENOVACION, System.currentTimeMillis()).apply()
        val vigente = BodycamIdentity.certificado() ?: return
        val cn = cnDe(vigente) ?: return

        // El mismo par y el mismo CSR en cada reintento: el servidor devuelve el
        // mismo certificado si la respuesta se perdió (§1.3). La firma ECDSA es
        // aleatoria, así que el CSR se guarda y no se rehace.
        val alias = p.getString(CLAVE_RENOV_ALIAS, null)?.takeIf { BodycamIdentity.existeAlias(it) }
            ?: BodycamIdentity.aliasDeRenovacion()
        BodycamIdentity.generarParDeRenovacion(alias)
        val csr = p.getString(CLAVE_RENOV_CSR, null)
            ?.takeIf { p.getString(CLAVE_RENOV_ALIAS, null) == alias }
            ?.let { Base64.decode(it, Base64.NO_WRAP) }
            ?: BodycamIdentity.csrDeRenovacion(alias)
        p.edit()
            .putString(CLAVE_RENOV_ALIAS, alias)
            .putString(CLAVE_RENOV_CSR, Base64.encodeToString(csr, Base64.NO_WRAP))
            .commit()

        val reto = peticion("POST", api + "iam/challenge", JSONObject()
            .put("purpose", "RENOVACION").put("subject_id", cn))
        if (reto == null || reto.codigo != 200 || reto.json == null) {
            if (reto != null) atenderError(context, "reto", reto)
            return
        }
        val nonce = Base64.decode(reto.json.optString("challenge"), Base64.DEFAULT)
        val firma = BodycamIdentity.firmarCon(BodycamIdentity.aliasActivo(), nonce + csr)
        val cuerpo = JSONObject()
            .put("challenge_id", reto.json.optString("challenge_id"))
            .put("nonce", Base64.encodeToString(nonce, Base64.NO_WRAP))
            .put("kind", "device")
            .put("subject_cn", cn)
            .put("current_serial", vigente.serialNumber.toString(16))
            .put("csr_pem", pemDeCsr(csr))
            .put("signature", Base64.encodeToString(firma, Base64.NO_WRAP))

        val r = peticion("POST", api + "iam/certificates/renew", cuerpo) ?: return
        if (r.codigo != 200 || r.json == null) {
            atenderError(context, "renovación", r)
            return
        }
        val cadena = buildString {
            append(r.json.optString("certificate_pem"))
            r.json.optJSONArray("chain_pem")?.let { for (i in 0 until it.length()) append('\n').append(it.optString(i)) }
        }
        BodycamIdentity.activarRenovado(alias, cadena, System.currentTimeMillis() + GRACIA_ANTERIOR_MS)
        BodycamIdentity.sustituirAnclas(context, false, lista(r.json, "device_ca_pems", "device_ca_pem"))
        BodycamIdentity.sustituirAnclas(context, true, lista(r.json, "user_ca_pems", "user_ca_pem"))
        p.edit().remove(CLAVE_RENOV_ALIAS).remove(CLAVE_RENOV_CSR).remove(CLAVE_CUARENTENA).apply()
        Log.i(TAG, "certificado de la cámara renovado")
    }

    private fun atenderError(context: Context, paso: String, r: Respuesta) {
        val code = r.code
        when (code) {
            "renewal_not_due" -> Log.i(TAG, "$paso: aún no toca renovar")
            "device_quarantined" -> {
                prefs(context).edit().putBoolean(CLAVE_CUARENTENA, true).apply()
                Log.w(TAG, "$paso: cámara en cuarentena — se conserva todo y no se reintenta hoy")
            }
            "device_decommissioned" -> retirar(context)
            "certificate_expired", "certificate_superseded" ->
                Log.e(TAG, "$paso: $code — hay que dar de alta la cámara otra vez")
            else -> Log.w(TAG, "$paso: HTTP ${r.codigo} ${code ?: ""}")
        }
    }

    // ── Retirada (§4) ───────────────────────────────────────────────────────

    /**
     * `device_decommissioned`: destruye claves e identidad; los `.fev` se quedan.
     * Solo con ese código, nunca con un `peripheral_revoked`, que se puede levantar.
     */
    fun retirar(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(CLAVE_RETIRADA, false)) return
        p.edit().putBoolean(CLAVE_RETIRADA, true)
            .remove(CLAVE_RENOV_ALIAS).remove(CLAVE_RENOV_CSR).commit()
        BodycamIdentity.destruir(context)
        Log.e(TAG, "CÁMARA RETIRADA DEL SERVICIO: claves destruidas, evidencia conservada")
    }

    // ── Clave de evidencia (§2.4) ───────────────────────────────────────────

    private fun guardarClaveDeEvidencia(context: Context, json: JSONObject) {
        val kid = json.optString("kid")
        val pem = json.optString("public_key_pem")
        if (!kid.startsWith("srv:") || pem.isBlank()) return
        val fichero = ficheroClaveDeEvidencia(context)
        val nuevo = JSONObject().put("kid", kid).put("public_key_pem", pem).toString()
        if (fichero.isFile && fichero.readText() == nuevo) return
        fichero.parentFile?.mkdirs()
        fichero.writeText(nuevo)
        Log.i(TAG, "clave de evidencia del servidor: $kid")
    }

    /** `(kid sin "srv:", SPKI DER)` de la clave que dio el servidor, o null. */
    fun claveDeEvidencia(context: Context = FalconApp.context): Pair<String, ByteArray>? = try {
        val f = ficheroClaveDeEvidencia(context)
        if (!f.isFile) null else {
            val json = JSONObject(f.readText())
            val b64 = json.optString("public_key_pem")
                .replace(Regex("-----[A-Z ]+-----"), "").filterNot { it.isWhitespace() }
            json.optString("kid").removePrefix("srv:") to Base64.decode(b64, Base64.DEFAULT)
        }
    } catch (e: Exception) {
        Log.e(TAG, "clave de evidencia guardada ilegible: ${e.message}")
        null
    }

    private fun ficheroClaveDeEvidencia(context: Context) =
        File(File(context.filesDir, "ciclo"), FICHERO_EVKEY)

    // ── HTTP ────────────────────────────────────────────────────────────────

    private class Respuesta(val codigo: Int, val json: JSONObject?, val code: String?)

    /** Sin credencial: estos endpoints son públicos (los autentica la firma). */
    private fun peticion(metodo: String, url: String, cuerpo: JSONObject?): Respuesta? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = metodo
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("Accept", "application/json")
            if (cuerpo != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            }
            val codigo = c.responseCode
            val texto = (if (codigo in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(texto) }.getOrNull()
            val code = c.getHeaderField("X-Error-Code")?.takeIf { it.isNotBlank() }
                ?: json?.optString("code")?.takeIf { it.isNotBlank() }
            Respuesta(codigo, json, code)
        } catch (e: IOException) {
            Log.w(TAG, "$metodo $url: sin respuesta (${e.message})")
            null
        } finally {
            c.disconnect()
        }
    }

    private fun lista(json: JSONObject, clave: String, suelta: String): List<String> {
        val arr: JSONArray? = json.optJSONArray(clave)
        val pems = if (arr != null) (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                   else emptyList()
        return pems.ifEmpty { listOfNotNull(json.optString(suelta).takeIf { it.isNotBlank() }) }
    }

    private fun cnDe(cert: X509Certificate): String? =
        cert.subjectX500Principal.name.split(',').map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }?.substring(3)

    private fun pemDeCsr(der: ByteArray): String =
        "-----BEGIN CERTIFICATE REQUEST-----\n" +
            Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).joinToString("\n") +
            "\n-----END CERTIFICATE REQUEST-----\n"
}
