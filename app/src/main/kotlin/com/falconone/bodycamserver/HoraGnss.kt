package com.falconone.bodycamserver

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs

private const val TAG = "HoraGnss"

/**
 * Hora de la unidad desde los satélites (decisión del usuario, 16-dic-2026).
 *
 * Una W1 restablecida de fábrica arranca en 2024-01-01: no tiene wifi guardada, sin
 * SIM no hay NITZ, y en release la orden de hora por intent está cerrada. Hasta que
 * viera una red, toda su evidencia salía con fechas falsas. El GNSS da la hora UTC
 * sin red y sin que nadie la teclee: con un fijo en vivo, si el reloj se aparta más
 * de [DESVIO_MAXIMO_MS], se pone en hora con `setTime` (solo como propietario).
 *
 * - Solo fijos en vivo: la «última conocida» puede ser de un arranque anterior.
 * - Nunca durante una grabación: el salto partiría las horas del incidente.
 *   Se espera al siguiente fijo con la grabación parada.
 * - Una hora GNSS anterior a [MINIMO_VALIDO_MS] se descarta: hay receptores con el
 *   fallo de la semana GPS que dan fechas de hace 19,6 años.
 * - La hora automática (NTP) se vuelve a encender en el acto: con red, manda NTP.
 *
 * El receptor se enciende para esto al arrancar el servicio y al desenchufar la
 * unidad (sale del dock, lo normal es que vaya a la calle), como mucho [VENTANA_MS].
 * Además se mira cada fijo que llegue por otros usos (teléfono enlazado, grabación).
 */
object HoraGnss {

    const val USO_HORA = "hora"

    /** Por debajo no se toca: es ruido, y con red lo afina NTP. */
    const val DESVIO_MAXIMO_MS = 120_000L

    /** Un fijo más viejo que esto no vale para dar la hora. */
    const val EDAD_MAXIMA_MS = 30_000L

    /** 2026-12-01T00:00Z. Ninguna hora real puede ser anterior a esta versión. */
    const val MINIMO_VALIDO_MS = 1_796_083_200_000L

    /** Lo que dura cada búsqueda si no hay fijo (bajo techo nunca llega). */
    private const val VENTANA_MS = 15 * 60_000L

    /** Entre dos intentos fallidos de `setTime`, para no insistir cada 5 s. */
    private const val REINTENTO_MS = 60_000L

    enum class Decision { INVALIDA, EN_HORA, AJUSTAR, ESPERAR }

    /** Ya se vio el reloj en hora (o se puso) en este arranque: no hace falta buscar. */
    @Volatile var comprobada = false
        private set

    @Volatile private var buscando = false
    @Volatile private var ultimoIntento = 0L
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val fin = Runnable { soltar("sin fijo GNSS en ${VENTANA_MS / 60_000} min") }

    /** Enciende el receptor un rato para comprobar la hora, si aún no se ha hecho. */
    fun buscar(context: Context) {
        if (comprobada) return
        if (!DeviceOwner.esPropietario(context)) {
            Log.d(TAG, "sin rol de propietario: no se puede poner la hora")
            return
        }
        val app = context.applicationContext
        handler.post {
            if (buscando || comprobada) return@post
            buscando = true
            PosicionGnss.arrancar(app, USO_HORA)
            handler.postDelayed(fin, VENTANA_MS)
            Log.i(TAG, "buscando la hora en el GNSS")
        }
    }

    private fun soltar(motivo: String) {
        handler.removeCallbacks(fin)
        if (!buscando) return
        buscando = false
        FalconApp.contextoSiHay()?.let { PosicionGnss.parar(it, USO_HORA) }
        Log.i(TAG, "búsqueda de hora terminada: $motivo")
    }

    /** Lo llama [PosicionGnss] con cada posición, en el hilo principal. */
    fun alFijo(l: Location, enVivo: Boolean) {
        if (!enVivo) return
        val gnss = horaGnss(l.time, l.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos())
        val reloj = System.currentTimeMillis()
        when (decidir(reloj, gnss, RecordingActivity.state == CaptureState.RECORDING)) {
            Decision.INVALIDA, Decision.ESPERAR -> Unit
            Decision.EN_HORA -> if (!comprobada) {
                comprobada = true
                soltar("el reloj ya estaba en hora")
            }
            Decision.AJUSTAR -> {
                val ahora = SystemClock.elapsedRealtime()
                if (ultimoIntento != 0L && ahora - ultimoIntento < REINTENTO_MS) return
                ultimoIntento = ahora
                val ctx = FalconApp.contextoSiHay() ?: return
                // Se recalcula justo antes: entre medias pueden haber pasado milisegundos.
                val destino = horaGnss(l.time, l.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos()) ?: return
                Log.w(TAG, "reloj desviado ${(destino - reloj) / 1000} s respecto al GNSS: se ajusta")
                if (DeviceOwner.ajustarHora(ctx, destino, volverAAutomatica = true)) {
                    comprobada = true
                    soltar("hora ajustada")
                }
            }
        }
    }

    /** La hora GNSS llevada al instante actual, o null si el fijo es viejo o raro. */
    internal fun horaGnss(gnssMs: Long, fijoNanos: Long, ahoraNanos: Long): Long? {
        if (gnssMs <= 0L) return null
        val edadNanos = ahoraNanos - fijoNanos
        if (edadNanos < 0) return null
        val edadMs = edadNanos / 1_000_000L
        if (edadMs > EDAD_MAXIMA_MS) return null
        return gnssMs + edadMs
    }

    internal fun decidir(relojMs: Long, gnssMs: Long?, grabando: Boolean): Decision = when {
        gnssMs == null || gnssMs < MINIMO_VALIDO_MS -> Decision.INVALIDA
        abs(gnssMs - relojMs) <= DESVIO_MAXIMO_MS -> Decision.EN_HORA
        grabando -> Decision.ESPERAR
        else -> Decision.AJUSTAR
    }
}
