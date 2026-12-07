package com.falconone.bodycamserver

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "FalconFallos"

/**
 * Grabaciones que se cortaron solas, para las alertas de Nexus (TOR 114):
 * `health.recording_errors` = `{"count", "last_reason", "last_at"}`.
 *
 * Motivos: `storage_full`, `camera_error`, `recorder_error` e `interrupted` (la app
 * o la unidad se apagaron con un incidente abierto: se ve al arrancar, porque la
 * marca de «grabando» sigue puesta). El contador es desde que se instaló la app y
 * no se pone a cero: Nexus compara con el último que vio.
 */
object FallosGrabacion {

    private const val PREFS = "aeria_fallos_grabacion"
    private const val MARCA = "grabando"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Del texto del error al motivo del contrato. */
    internal fun motivoDe(texto: String): String {
        val t = texto.lowercase()
        return when {
            "enospc" in t || "no space" in t || "espacio" in t -> "storage_full"
            "cámara" in t || "camara" in t || "camera" in t || "capturesession" in t -> "camera_error"
            else -> "recorder_error"
        }
    }

    /** La grabación de un incidente se cortó sola. */
    fun anotar(context: Context, motivo: String, ahoraMs: Long = System.currentTimeMillis()) {
        val p = prefs(context)
        p.edit()
            .putInt("count", p.getInt("count", 0) + 1)
            .putString("last_reason", motivo)
            .putLong("last_at", ahoraMs)
            .remove(MARCA)   // ya contado: que el arranque no lo cuente otra vez
            .apply()
        Log.w(TAG, "grabación cortada: $motivo")
    }

    fun empezo(context: Context, id: String) = prefs(context).edit().putString(MARCA, id).apply()
    fun termino(context: Context) = prefs(context).edit().remove(MARCA).apply()

    /** Al arrancar la app: si quedó un incidente abierto, se cortó por apagado o reinicio. */
    fun revisarAlArrancar(context: Context) {
        val id = prefs(context).getString(MARCA, null) ?: return
        Log.w(TAG, "$id quedó abierto al apagarse")
        anotar(context, "interrupted")
    }

    /** El bloque para `health`; siempre con `count`, aunque sea 0. */
    fun bloque(context: Context): JSONObject {
        val p = prefs(context)
        val o = JSONObject().put("count", p.getInt("count", 0))
        p.getString("last_reason", null)?.let { o.put("last_reason", it) }
        p.getLong("last_at", 0L).takeIf { it > 0 }?.let { o.put("last_at", iso(it)) }
        return o
    }

    private fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
}
