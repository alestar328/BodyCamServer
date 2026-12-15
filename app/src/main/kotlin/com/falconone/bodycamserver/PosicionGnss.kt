package com.falconone.bodycamserver

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.Locale

private const val TAG = "PosicionGnss"

/**
 * Posición de la unidad para el `STATUS` (TOR línea 10, 2026-12-02). Contrato:
 * `aeria-contracts/presence.md`, «W1 → phone: `gps` in `STATUS`».
 *
 * - Solo del receptor GNSS propio (`GPS_PROVIDER`), nunca de Wi-Fi ni de la red.
 * - `age_s` es relativo y se cuenta con el reloj monótono: el reloj de pared de la
 *   W1 se ha visto 6 h desviado.
 * - Sin posición, o con una de más de 10 min, el campo no va. Nunca `0, 0`.
 * - Las coordenadas no se escriben en el log.
 *
 * El receptor va encendido mientras hay un teléfono enlazado (el `STATUS` solo sale
 * entonces) o mientras se graba un incidente ([RecorridoIncidente], TOR 172). Cada
 * uno lo pide con su [arrancar] y lo suelta con su [parar]; se apaga cuando no queda
 * nadie. Tenerlo siempre encendido gastaría batería sin que nadie lo lea.
 * La primera posición tras encenderlo puede tardar (arranque en frío, y más bajo
 * techo); hasta entonces el campo simplemente no va.
 */
object PosicionGnss {

    /** Una posición, con su instante en el reloj monótono ([SystemClock.elapsedRealtimeNanos]). */
    data class Fijo(val lat: Double, val lon: Double, val precisionM: Float?, val instanteNanos: Long)

    private const val EDAD_MAXIMA_S = 600L
    private const val INTERVALO_MS = 5_000L

    const val USO_TELEFONO = "telefono"
    const val USO_GRABACION = "grabacion"

    @Volatile private var ultimo: Fijo? = null
    private var escuchando = false
    private val usos = mutableSetOf<String>()

    /** La última posición recibida, válida o no; la edad la juzga quien la usa. */
    fun ultimoFijo(): Fijo? = ultimo

    /** Coordenadas utilizables: en rango, no NaN y nunca `0, 0`. */
    fun valido(f: Fijo): Boolean =
        !f.lat.isNaN() && !f.lon.isNaN() && f.lat in -90.0..90.0 && f.lon in -180.0..180.0 &&
            !(f.lat == 0.0 && f.lon == 0.0)

    private fun anotar(l: Location, enVivo: Boolean) {
        val f = Fijo(
            l.latitude, l.longitude,
            if (l.hasAccuracy()) l.accuracy else null,
            l.elapsedRealtimeNanos,
        )
        ultimo = f
        RecorridoIncidente.anotar(f)
        // La hora de la unidad sale de aquí cuando no tiene red (HoraGnss, 16-dic).
        HoraGnss.alFijo(l, enVivo)
    }

    private val oyente = object : LocationListener {
        override fun onLocationChanged(l: Location) = anotar(l, enVivo = true)
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) { Log.i(TAG, "GNSS activado") }
        override fun onProviderDisabled(provider: String) { Log.w(TAG, "GNSS desactivado en el sistema") }
    }

    /** Enciende la escucha. Sin permiso o sin receptor, solo avisa: el STATUS sigue igual. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun arrancar(context: Context, uso: String = USO_TELEFONO) {
        usos += uso
        if (escuchando) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "sin permiso de ubicación: el STATUS irá sin gps")
            return
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        if (LocationManager.GPS_PROVIDER !in lm.allProviders) {
            Log.w(TAG, "la unidad no tiene proveedor GPS")
            return
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, INTERVALO_MS, 0f, oyente, Looper.getMainLooper())
            escuchando = true
            // La última conocida sirve si es reciente: [paraStatus] descarta las viejas.
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { anotar(it, enVivo = false) }
            Log.i(TAG, "escucha GNSS encendida")
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo pedir la posición: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun parar(context: Context, uso: String = USO_TELEFONO) {
        usos -= uso
        if (usos.isNotEmpty() || !escuchando) return
        runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(oyente) }
        escuchando = false
        Log.i(TAG, "escucha GNSS apagada")
    }

    /** El campo `"gps":{...}` para el STATUS, o null si no debe ir. */
    fun paraStatus(): String? = campo(ultimo, SystemClock.elapsedRealtimeNanos())

    /** La regla en sí, sin Android, para poder probarla. */
    internal fun campo(f: Fijo?, ahoraNanos: Long): String? {
        if (f == null || !valido(f)) return null
        val edadNanos = ahoraNanos - f.instanteNanos
        if (edadNanos < 0) return null
        val edad = edadNanos / 1_000_000_000L   // redondeo hacia abajo
        if (edad > EDAD_MAXIMA_S) return null
        val precision = f.precisionM?.takeIf { it >= 0f && !it.isNaN() }
            ?.let { String.format(Locale.US, ",\"acc_m\":%.1f", it) }.orEmpty()
        return String.format(Locale.US, "{\"lat\":%.6f,\"lon\":%.6f%s,\"age_s\":%d}", f.lat, f.lon, precision, edad)
    }

    /** Solo para los tests. */
    internal fun fijarParaPrueba(f: Fijo?) { ultimo = f }
}
