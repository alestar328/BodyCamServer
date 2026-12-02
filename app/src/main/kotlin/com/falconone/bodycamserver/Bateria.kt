package com.falconone.bodycamserver

import android.content.Intent
import android.os.BatteryManager

/**
 * Si la batería da para el trabajo pesado que puede esperar: la transcripción
 * (Whisper) y la subida de evidencia. Pedido por el usuario el 2026-12-02: con
 * poca batería y sin cargar, eso se aplaza hasta que la unidad cargue, para que
 * lo que queda sirva para grabar, y el agente se entera en el teléfono
 * (`UPLOAD_PROGRESS …:waiting_charge:low_battery`).
 *
 * Grabar, el SOS, el PTT y el directo no miran esto nunca.
 *
 * Lo alimenta el receptor de `ACTION_BATTERY_CHANGED` de [BtServerService], igual que
 * el LED. Hay histéresis para no alternar con cada punto: se aplaza por debajo de
 * [ESCASA] y se sigue desde [RECUPERADA], o en cuanto se enchufa.
 */
object Bateria {

    const val ESCASA = 25
    const val RECUPERADA = 30

    /** Motivo corto del contrato (upload-protocol.md §5.4). */
    const val MOTIVO = "low_battery"

    @Volatile var nivel = -1
        private set
    @Volatile var enchufada = false
        private set
    @Volatile private var escasa = false

    fun actualizar(intent: Intent?, nivel: Int) {
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        actualizar(nivel, plugged != 0)
    }

    @Synchronized
    fun actualizar(nivel: Int, enchufada: Boolean) {
        this.nivel = nivel
        this.enchufada = enchufada
        escasa = evaluar(escasa, nivel, enchufada)
    }

    /** True si el trabajo pesado debe esperar a la carga. */
    fun escasa(): Boolean = escasa

    /**
     * Sin nivel conocido (-1) no se aplaza nada: más vale gastar que dejar la
     * evidencia parada por un dato que no ha llegado.
     */
    internal fun evaluar(previa: Boolean, nivel: Int, enchufada: Boolean): Boolean = when {
        enchufada || nivel < 0 -> false
        nivel < ESCASA -> true
        nivel >= RECUPERADA -> false
        else -> previa
    }

    /** Solo para los tests. */
    @Synchronized
    internal fun reiniciarParaPrueba() { nivel = -1; enchufada = false; escasa = false }
}
