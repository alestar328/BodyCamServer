package com.falconone.bodycamserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import java.io.File

private const val TAG = "CalidadGrabacion"

/**
 * Calidad de la grabación de evidencia: 1080p (por defecto) o 720p. TOR línea 1,
 * pedido por el usuario el 2026-12-02.
 *
 * Se guarda en un fichero propio de la app y se aplica al **armar** la próxima vez:
 * nunca cambia un incidente ni un anillo que ya están grabando, porque todos los
 * segmentos de un incidente tienen que tener el mismo tamaño para poder unirlos.
 *
 * DÓNDE SE ELIGE, sin decidir: de momento solo hay un ajuste de debug por adb
 * (abajo). La vía real (panel de Nexus, app del móvil o la propia unidad) la decide
 * el usuario, y necesitará su línea en el contrato.
 *
 *     adb -s <serial> shell am broadcast -a com.falconone.bodycamserver.CALIDAD_GRABACION --es calidad 720
 */
object CalidadGrabacion {

    enum class Calidad(val texto: String) { P1080("1080"), P720("720") }

    private const val FICHERO = "calidad_grabacion"
    private const val ACCION = "com.falconone.bodycamserver.CALIDAD_GRABACION"

    /** La calidad guardada, o 1080p si no hay nada o no se entiende. */
    fun actual(context: Context): Calidad {
        val texto = runCatching { File(context.filesDir, FICHERO).readText().trim() }.getOrNull()
        return desde(texto) ?: Calidad.P1080
    }

    fun desde(texto: String?): Calidad? = Calidad.values().firstOrNull { it.texto == texto }

    /** Nombre en el contrato (`1080p` / `720p`): REC_PROFILE, health y manifest. */
    fun wire(c: Calidad): String = "${c.texto}p"

    /** Desde el nombre del contrato. Null si no es ninguno de los dos. */
    fun desdeWire(texto: String?): Calidad? = Calidad.values().firstOrNull { wire(it) == texto }

    /** El perfil que corresponde a un alto visible de vídeo (720 → 720p; lo demás, 1080p). */
    fun deAlto(altoVisible: Int): Calidad = if (altoVisible <= 720) Calidad.P720 else Calidad.P1080

    /**
     * REC_PROFILE del teléfono (TOR 1, transport.md). Guarda el perfil para la siguiente
     * grabación y avisa a la cámara. Devuelve null si va bien o el motivo del FAIL.
     */
    fun ordenDelTelefono(context: Context, texto: String): String? {
        val calidad = desdeWire(texto.trim()) ?: return "unknown_profile"
        if (calidad == actual(context)) return null   // la misma orden: OK, nada que hacer
        if (!fijar(context, calidad)) return "storage"
        RecordingActivity.perfilCambiado(context)
        return null
    }

    /** Guarda la calidad para el próximo armado. False si no se pudo escribir. */
    fun fijar(context: Context, calidad: Calidad): Boolean = try {
        val tmp = File(context.filesDir, "$FICHERO.tmp")
        tmp.writeText(calidad.texto)
        val ok = tmp.renameTo(File(context.filesDir, FICHERO))
        if (ok) Log.i(TAG, "calidad ${calidad.texto}p: se aplica al próximo armado")
        ok
    } catch (e: Exception) {
        Log.w(TAG, "no se pudo guardar la calidad: ${e.message}")
        false
    }

    /** Solo debug: elegirla por adb mientras no haya otra vía acordada. */
    fun registrarDebug(context: Context) {
        if (!BuildConfig.DEBUG) return
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val calidad = desde(i.getStringExtra("calidad"))
                if (calidad == null) {
                    Log.w(TAG, "calidad no válida: ${i.getStringExtra("calidad")} (720 o 1080)")
                    return
                }
                fijar(c.applicationContext, calidad)
            }
        }, IntentFilter(ACCION))
    }
}
