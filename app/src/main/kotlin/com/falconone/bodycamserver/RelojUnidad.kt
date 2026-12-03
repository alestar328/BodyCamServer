package com.falconone.bodycamserver

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

private const val TAG = "FalconReloj"

/**
 * Cuánto se desvía el reloj de la W1 de la hora de Nexus (TOR línea 169, 2026-12-03).
 * Contrato: `aeria-contracts/manifest-schema.md`, «device_clock».
 *
 * **La W1 no cambia su reloj.** Sin device owner no puede, y con él tampoco conviene:
 * la hora automática del sistema (NTP, `auto_time`) ya lo pone en hora cuando hay
 * red, y medido el 2-dic va bien al segundo. Lo que hace la app es **medir** la
 * desviación contra una fuente común —la cabecera `Date` del servidor de Nexus, en
 * la comprobación de conexión que ya hace cada 30 s— y **anotarla** en el manifest
 * de cada incidente. Las horas grabadas no se tocan nunca (cadena de custodia):
 * quien las enseña aplica la corrección y dice que la ha aplicado.
 *
 * `Date` va en segundos enteros: la medida lleva ±500 ms más la mitad del viaje de
 * ida y vuelta, que se anota como `uncertainty_ms`. Sobra para el umbral de 60 s
 * con el que Nexus corrige.
 *
 * Sin red no hay medida: se conserva la última, con su edad, y si nunca la hubo el
 * bloque no va. Nexus sigue midiendo también al recibir cada subida (`receipt`).
 */
object RelojUnidad {

    /** A partir de aquí se avisa en el log: es el umbral con el que Nexus corrige. */
    const val AVISO_MS = 60_000L

    /** [enMs] es el reloj monótono ([SystemClock.elapsedRealtime]) al medir. */
    data class Medida(val desviacionMs: Long, val incertidumbreMs: Long, val enMs: Long)

    @Volatile var ultima: Medida? = null
        private set

    /**
     * Una respuesta del servidor. [enviadoMs] y [recibidoMs] son el reloj de pared de
     * la W1 al pedir y al recibir; [fechaServidorMs], la cabecera `Date` (0 si no vino).
     * Devuelve la medida, o null si no sirve.
     */
    fun medir(enviadoMs: Long, recibidoMs: Long, fechaServidorMs: Long, ahoraMonotonoMs: Long = SystemClock.elapsedRealtime()): Medida? {
        val m = calcular(enviadoMs, recibidoMs, fechaServidorMs, ahoraMonotonoMs) ?: return null
        ultima = m
        if (kotlin.math.abs(m.desviacionMs) > AVISO_MS) {
            Log.w(TAG, "el reloj de la unidad se desvía ${m.desviacionMs} ms de Nexus (±${m.incertidumbreMs})")
        }
        return m
    }

    internal fun calcular(enviadoMs: Long, recibidoMs: Long, fechaServidorMs: Long, ahoraMonotonoMs: Long): Medida? {
        if (fechaServidorMs <= 0 || recibidoMs < enviadoMs) return null
        val viaje = recibidoMs - enviadoMs
        if (viaje > 10_000) return null                  // demasiado lento para fiarse
        val medio = enviadoMs + viaje / 2
        // Date trunca al segundo: el instante real del servidor cae en [Date, Date+1 s).
        val desviacion = fechaServidorMs + 500 - medio
        return Medida(desviacion, 500 + viaje / 2, ahoraMonotonoMs)
    }

    /**
     * El bloque `device_clock` del manifest, o null si nunca se midió.
     * `skew_ms` positivo: el reloj de la W1 va retrasado (mismo signo que el recibo).
     */
    fun bloque(context: Context?, ahoraMonotonoMs: Long = SystemClock.elapsedRealtime()): JSONObject? =
        bloque(ultima, autoTime(context), ahoraMonotonoMs)

    internal fun bloque(m: Medida?, autoTime: Boolean?, ahoraMonotonoMs: Long): JSONObject? {
        m ?: return null
        val edad = ahoraMonotonoMs - m.enMs
        if (edad < 0) return null                       // de otro arranque: no se puede fechar
        return JSONObject().apply {
            put("source", "server_date")
            put("skew_ms", m.desviacionMs)
            put("uncertainty_ms", m.incertidumbreMs)
            put("measured_age_s", edad / 1000)
            autoTime?.let { put("auto_time", it) }
        }
    }

    private fun autoTime(context: Context?): Boolean? = context?.let {
        runCatching { Settings.Global.getInt(it.contentResolver, Settings.Global.AUTO_TIME) == 1 }.getOrNull()
    }

    /** Solo para los tests. */
    internal fun reiniciarParaPrueba() { ultima = null }
}
