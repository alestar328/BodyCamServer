package com.falconone.bodycamserver

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log

private const val TAG = "FalconRadios"

/**
 * Bluetooth y wifi desde nuestra pantalla (12-dic). Con el quiosco la barra del
 * sistema queda bloqueada, así que el agente los gobierna desde el carrusel.
 *
 * Android 9 (targetSdk 28) aún deja a una app encender y apagar las dos radios y
 * elegir entre las redes wifi guardadas. Las redes nuevas no se teclean (no caben en
 * 3 cm): se leen de un QR con la cámara o de un wifi.conf de la Raspberry ([RedWifi]).
 *
 * Apagar el Bluetooth corta el enlace con el teléfono. Al encenderlo, el servidor
 * vuelve a escuchar solo (BtServerService.acceptLoop reintenta cada segundo).
 */
object RadiosUnidad {

    private val bt: BluetoothAdapter? get() = BluetoothAdapter.getDefaultAdapter()
    private fun wifi(context: Context) =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    fun bluetoothEncendido(): Boolean = bt?.isEnabled == true

    /** Conmuta el Bluetooth. Devuelve si la orden se aceptó. */
    fun conmutarBluetooth(): Boolean {
        val a = bt ?: return false
        val ok = if (a.isEnabled) a.disable() else a.enable()
        Log.i(TAG, "Bluetooth → ${if (a.isEnabled) "apagando" else "encendiendo"} ($ok)")
        return ok
    }

    fun wifiEncendido(context: Context): Boolean = runCatching { wifi(context).isWifiEnabled }.getOrDefault(false)

    @Suppress("DEPRECATION")
    fun conmutarWifi(context: Context): Boolean = runCatching {
        val w = wifi(context)
        val ok = w.setWifiEnabled(!w.isWifiEnabled)
        Log.i(TAG, "wifi → ${!w.isWifiEnabled} ($ok)")
        ok
    }.getOrDefault(false)

    /** Nombre de la red a la que está conectada, o null. */
    @Suppress("DEPRECATION")
    fun redActual(context: Context): String? = runCatching {
        wifi(context).connectionInfo?.ssid?.let(::limpiarSsid)
    }.getOrNull()

    /** Salta a la siguiente red guardada. Devuelve su nombre, o null si toca leer un QR (tras la última). */
    @Suppress("DEPRECATION")
    fun siguienteRed(context: Context): String? = runCatching {
        val w = wifi(context)
        val redes = w.configuredNetworks.orEmpty()
            .mapNotNull { c -> limpiarSsid(c.SSID)?.let { it to c.networkId } }
            .distinctBy { it.first }.sortedBy { it.first }
        val destino = siguienteDe(redes.map { it.first }, redActual(context)) ?: return@runCatching null
        val id = redes.first { it.first == destino }.second
        val ok = w.enableNetwork(id, true) && w.reconnect()
        Log.i(TAG, "wifi → red $destino ($ok)")
        destino
    }.getOrNull()

    /**
     * La red que va después de [actual] en [redes]. Tras la última (o sin ninguna),
     * null: el siguiente paso del ciclo es «añadir una red por QR». Pura, para los tests.
     */
    internal fun siguienteDe(redes: List<String>, actual: String?): String? {
        val i = redes.indexOf(actual)
        return redes.getOrNull(i + 1)
    }

    /** `"Oficina"` → `Oficina`; las vacías y `<unknown ssid>` → null. */
    internal fun limpiarSsid(ssid: String?): String? =
        ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
}
