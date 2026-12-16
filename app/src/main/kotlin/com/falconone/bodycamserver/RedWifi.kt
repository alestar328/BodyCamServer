package com.falconone.bodycamserver

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Environment
import android.util.Log
import java.io.File

private const val TAG = "FalconWifi"

/**
 * Redes wifi nuevas en la W1 (decisión del usuario, 16-dic-2026: las dos vías).
 *
 * Las dos hablan el mismo formato, el del QR de «Compartir red» de Android e iOS:
 *
 *     WIFI:T:WPA;S:Comisaria;P:la clave;H:false;;
 *
 * - **QR** leído con la cámara de la propia W1 ([EscanerQrWifi]), desde la página
 *   WIFI del carrusel: para añadir una red en la calle.
 * - **Fichero** `/sdcard/FalconOne/wifi.conf`, una red por línea, que deja la
 *   Raspberry al aprovisionar: la red de la comisaría. Se importa al arrancar y al
 *   desenchufar, y **se borra** después (lleva claves y MTP lo ve).
 *
 * Las claves no se escriben nunca en el log.
 */
object RedWifi {

    enum class Seguridad { WPA, WEP, ABIERTA }

    data class Red(val ssid: String, val clave: String?, val seguridad: Seguridad, val oculta: Boolean = false) {
        override fun toString() = "Red($ssid, $seguridad)"   // sin la clave
    }

    const val FICHERO = "wifi.conf"

    /** Lee un `WIFI:…;;`. Null si no es una red wifi válida. */
    internal fun leerQr(texto: String): Red? {
        val t = texto.trim()
        if (!t.startsWith("WIFI:", ignoreCase = true)) return null
        val campos = HashMap<String, String>()
        var clave: String? = null
        val valor = StringBuilder()
        var escape = false
        var i = 5
        // Campos «K:valor;» con \ escapando ; , : \ y ".
        while (i < t.length) {
            val c = t[i]
            when {
                escape -> { valor.append(c); escape = false }
                c == '\\' -> escape = true
                clave == null && c == ':' -> { clave = valor.toString().uppercase(); valor.clear() }
                c == ';' -> {
                    clave?.let { campos[it] = valor.toString() }
                    clave = null; valor.clear()
                }
                else -> valor.append(c)
            }
            i++
        }
        clave?.let { campos[it] = valor.toString() }
        val ssid = campos["S"]?.takeIf { it.isNotEmpty() } ?: return null
        val tipo = campos["T"]?.uppercase().orEmpty()
        val pass = campos["P"]?.takeIf { it.isNotEmpty() }
        val seguridad = when {
            tipo == "WEP" -> Seguridad.WEP
            tipo == "NOPASS" || (tipo.isEmpty() && pass == null) -> Seguridad.ABIERTA
            tipo.startsWith("WPA") || tipo == "SAE" || tipo.isEmpty() -> Seguridad.WPA
            else -> return null
        }
        if (seguridad != Seguridad.ABIERTA && pass == null) return null
        if (seguridad == Seguridad.WPA && pass!!.length !in 8..63) return null
        return Red(ssid, pass, seguridad, campos["H"].equals("true", ignoreCase = true))
    }

    /** Las líneas `WIFI:` de un wifi.conf; las demás (comentarios, vacías) se ignoran. */
    internal fun leerFichero(texto: String): List<Red> =
        texto.lineSequence().mapNotNull { leerQr(it) }.toList()

    @Suppress("DEPRECATION")
    internal fun configuracion(red: Red): WifiConfiguration = WifiConfiguration().apply {
        SSID = "\"${red.ssid}\""
        hiddenSSID = red.oculta
        when (red.seguridad) {
            Seguridad.WPA -> preSharedKey = "\"${red.clave}\""
            Seguridad.WEP -> {
                val k = red.clave!!
                // Hexadecimal (10, 26 o 58 dígitos) va sin comillas; ASCII, con.
                wepKeys[0] = if (k.length in setOf(10, 26, 58) && k.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) k else "\"$k\""
                wepTxKeyIndex = 0
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN)
                allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.SHARED)
            }
            Seguridad.ABIERTA -> allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        }
    }

    /**
     * Guarda la red (sustituye la que tenga el mismo nombre: así se cambia una clave)
     * y, si [conectar], se pasa a ella. Devuelve si quedó guardada.
     */
    @Suppress("DEPRECATION")
    fun anadir(context: Context, red: Red, conectar: Boolean): Boolean = runCatching {
        val w = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!w.isWifiEnabled) w.setWifiEnabled(true)
        w.configuredNetworks.orEmpty()
            .filter { RadiosUnidad.limpiarSsid(it.SSID) == red.ssid }
            .forEach { w.removeNetwork(it.networkId) }
        val id = w.addNetwork(configuracion(red))
        if (id == -1) {
            Log.e(TAG, "el sistema no aceptó la red ${red.ssid}")
            return@runCatching false
        }
        w.saveConfiguration()
        if (conectar) {
            w.enableNetwork(id, true)
            w.reconnect()
        } else {
            w.enableNetwork(id, false)
        }
        Log.i(TAG, "red guardada: ${red.ssid} (${red.seguridad})${if (conectar) ", conectando" else ""}")
        true
    }.onFailure { Log.e(TAG, "no se pudo guardar la red ${red.ssid}: ${it.message}") }.getOrDefault(false)

    private val fichero: File
        get() = File(File(Environment.getExternalStorageDirectory(), "FalconOne"), FICHERO)

    /** Importa y borra el wifi.conf que deja la Raspberry. Devuelve cuántas redes guardó. */
    @Synchronized
    fun importarFichero(context: Context): Int {
        val f = fichero
        if (!f.isFile) return 0
        val redes = runCatching { leerFichero(f.readText()) }.getOrDefault(emptyList())
        // La primera es a la que se conecta (la de la comisaría); las demás quedan guardadas.
        val hechas = redes.withIndex().count { (i, r) -> anadir(context, r, conectar = i == 0) }
        // Se borra siempre: lleva claves en claro y /sdcard se ve por MTP.
        if (!f.delete()) Log.e(TAG, "no se pudo borrar $FICHERO: sigue en /sdcard con claves")
        Log.i(TAG, "$FICHERO importado: $hechas de ${redes.size} redes")
        return hechas
    }
}
