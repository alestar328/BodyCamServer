package com.falconone.bodycamserver

import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

private const val TAG = "MicrofonoCompartido"

/**
 * El micrófono de la unidad tiene un solo dueño: el [GrabadorEvidencia] del anillo.
 *
 * En Android 9 el micro tiene un único cliente: si Agora lo abre con MediaRecorder
 * grabando, a uno de los dos le llega silencio (aviso 1033, medido el 2026-09-08).
 * Por eso no se abre dos veces. El grabador lee el PCM una vez, lo codifica para la
 * evidencia y lo reparte aquí a quien lo quiera oír (hoy, el directo de supervisión).
 *
 * Los oyentes corren en el hilo del micro: tienen que volver enseguida. Lo que tarde
 * más que una lectura (20 ms) retrasa la evidencia.
 */
object MicrofonoCompartido {

    const val HZ = GrabadorEvidencia.AUDIO_HZ
    const val CANALES = 1

    /** PCM 16 bits mono a [HZ]; `bytes` vale hasta `n`; `ptsUs` en el reloj de la cámara. */
    fun interface Oyente {
        fun oir(bytes: ByteArray, n: Int, ptsUs: Long)
    }

    private val oyentes = CopyOnWriteArrayList<Oyente>()

    /** El grabador está leyendo el micro ahora mismo. */
    @Volatile var activo = false
        internal set

    fun escuchar(o: Oyente) { oyentes.addIfAbsent(o) }
    fun dejar(o: Oyente) { oyentes.remove(o) }

    internal fun publicar(bytes: ByteArray, n: Int, ptsUs: Long) {
        for (o in oyentes) {
            try {
                o.oir(bytes, n, ptsUs)
            } catch (e: Exception) {
                // Un oyente roto no puede costarle el audio a la evidencia.
                Log.w(TAG, "oyente: ${e.message}")
            }
        }
    }
}
