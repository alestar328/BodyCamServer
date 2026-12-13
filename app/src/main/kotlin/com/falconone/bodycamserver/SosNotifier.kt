package com.falconone.bodycamserver

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val TAG = "FalconSos"

/**
 * Avisa al backend de que la unidad empieza, sigue y termina un SOS, para que lo
 * grabe con Agora Cloud Recording. Contrato: docs/BACKEND-PROXY-AND-SOS.md del repo
 * de Nexus, §2. Es el gemelo del SosNotifier del teléfono.
 *
 * Hace falta porque la unidad no puede grabar su propio SOS: la cámara es exclusiva
 * y el livestream se la quita al anillo (ver LivestreamService.yieldCamera). Lo que
 * dura la emisión solo queda guardado si lo graba el backend, y el backend solo sabe
 * que tiene que hacerlo por estos avisos: Agora no avisa de que alguien empieza a
 * publicar vídeo.
 *
 * Nunca frena el SOS: todo va en su propio hilo, con pocos reintentos.
 */
object SosNotifier {

    private const val REINTENTOS = 3
    private const val ESPERA_INICIAL_MILLIS = 2_000L
    private const val LATIDO_SEGUNDOS = 10L
    private const val TIMEOUT_MILLIS = 10_000

    private val hilo = Executors.newSingleThreadScheduledExecutor()
    private var sosId: String? = null
    private var latido: ScheduledFuture<*>? = null

    /**
     * Idempotente: el SOS puede salir al pedirlo o al volver la unidad al canal, y
     * el backend no debe ver dos emergencias.
     */
    @Synchronized
    fun inicio(context: Context) {
        if (sosId != null) return
        val id = UUID.randomUUID().toString()
        sosId = id
        val cuerpo = JSONObject()
            .put("sos_id", id)
            .put("source", "bodycam")
            .put("channel", AGORA_CHANNEL)
            .put("uid", BodycamIdentity.uidAgora(context))
            .put("bwc_id", BodycamIdentity.bwcId(context))
            .put("officer_code", AgenteDeServicio.oficial().badge)
            .put("device_id", androidId(context))
            .put("device_model", Build.MODEL)
            .put("started_at", ahoraIso())
        // TOR 92: la posición de la propia unidad si es reciente. Sin teléfono es la
        // única que hay. Sin fijo válido se omite (nunca 0,0).
        posicionSos(PosicionGnss.ultimoFijo(), SystemClock.elapsedRealtimeNanos())?.let { p ->
            p.keys().forEach { k -> cuerpo.put(k, p.get(k)) }
        }
        hilo.execute { enviar("sos/start", cuerpo, REINTENTOS) }
        latido = hilo.scheduleWithFixedDelay(
            { enviar("sos/heartbeat", JSONObject().put("sos_id", id).put("at", ahoraIso()), 0) },
            LATIDO_SEGUNDOS,
            LATIDO_SEGUNDOS,
            TimeUnit.SECONDS,
        )
    }

    /** Sin SOS avisado no hace nada: una sesión solo de PTT nunca fue una emergencia. */
    @Synchronized
    fun fin() {
        val id = sosId ?: return
        sosId = null
        latido?.cancel(false)
        latido = null
        val cuerpo = JSONObject()
            .put("sos_id", id)
            .put("stopped_at", ahoraIso())
            .put("reason", "cancelled")
        hilo.execute { enviar("sos/stop", cuerpo, REINTENTOS) }
    }

    private fun enviar(ruta: String, cuerpo: JSONObject, reintentos: Int) {
        val base = UploadConfig.apiUrl()
        if (base.isBlank()) return
        for (intento in 0..reintentos) {
            // En cada intento: el token puede cambiar o caducar entre ellos.
            val credencial = UploadConfig.credencialPara(base + ruta)
            if (credencial == null) {
                Log.w(TAG, "$ruta: sin credencial para ese destino — no se avisa al backend")
                return
            }
            if (post(base + ruta, cuerpo, credencial)) return
            if (intento < reintentos) Thread.sleep(ESPERA_INICIAL_MILLIS shl intento)
        }
        // Solo la ruta: el cuerpo lleva la placa del oficial.
        Log.w(TAG, "$ruta: el backend no ha contestado")
    }

    private fun post(url: String, cuerpo: JSONObject, credencial: SeleccionToken.Credencial): Boolean {
        val conexion = URL(url).openConnection() as HttpURLConnection
        return try {
            conexion.requestMethod = "POST"
            conexion.connectTimeout = TIMEOUT_MILLIS
            conexion.readTimeout = TIMEOUT_MILLIS
            conexion.doOutput = true
            conexion.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conexion.setRequestProperty("Authorization", "Bearer ${credencial.token}")
            conexion.outputStream.use { it.write(cuerpo.toString().toByteArray(Charsets.UTF_8)) }
            conexion.responseCode in 200..299
        } catch (e: IOException) {
            false
        } finally {
            conexion.disconnect()
        }
    }

    /**
     * Campos de posición de `sos/start` (sos-and-proxy.md §2.2): latitude, longitude,
     * position_source=bodycam y accuracy_m. Null sin fijo válido o con más de 10 min.
     */
    internal fun posicionSos(f: PosicionGnss.Fijo?, ahoraNanos: Long): JSONObject? {
        if (f == null || !PosicionGnss.valido(f)) return null
        val edadNanos = ahoraNanos - f.instanteNanos
        if (edadNanos < 0 || edadNanos > EDAD_MAXIMA_POSICION_S * 1_000_000_000L) return null
        return JSONObject()
            .put("latitude", f.lat)
            .put("longitude", f.lon)
            .put("position_source", "bodycam")
            .apply { f.precisionM?.takeIf { it >= 0f && !it.isNaN() }?.let { put("accuracy_m", it.toDouble()) } }
    }

    private const val EDAD_MAXIMA_POSICION_S = 600L

    // El mismo identificador que ya va en las subidas de la unidad.
    @SuppressLint("HardwareIds")
    private fun androidId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown-device"

    private fun ahoraIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
}
