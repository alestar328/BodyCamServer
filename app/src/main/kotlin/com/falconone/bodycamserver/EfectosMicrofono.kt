package com.falconone.bodycamserver

import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import org.json.JSONObject

private const val TAG = "FalconMic"

/**
 * Cancelación de ruido del micrófono (TOR línea 5, 2026-12-07).
 *
 * Se graba con `AudioSource.MIC` y un solo AudioRecord ([GrabadorEvidencia]) que reparte
 * el PCM también al directo ([MicrofonoCompartido]). No se cambia la fuente a
 * VOICE_COMMUNICATION, que en muchos equipos también cambia el enrutado y la
 * ganancia. Lo que se hace es colgar del AudioRecord, por su sesión, los efectos que
 * Android ofrezca: supresión de ruido (NS), cancelación de eco (AEC) y control
 * automático de ganancia (AGC). Así el directo y la evidencia oyen lo mismo.
 *
 * El 2-dic, audio_flinger de la W1 mostraba `preprocessors:0`. Puede que el equipo no
 * ofrezca ninguno: entonces se graba como antes y el manifest lo dice
 * (`unavailable`). Un efecto que falla no para la grabación.
 *
 * El manifest lleva el estado del último micro abierto. Es el del anillo que grabó el
 * incidente, salvo que la cámara se volviera a armar justo en medio.
 */
object EfectosMicrofono {

    /** Interruptor general: false = grabar sin efectos, como antes del 7-dic. */
    const val ACTIVAR = true

    enum class Estado(val wire: String) { ON("on"), OFF("off"), UNAVAILABLE("unavailable") }

    data class Resultado(
        val ruido: Estado,
        val eco: Estado,
        val ganancia: Estado,
    )

    /** Los efectos de un micro abierto, para soltarlos con él. */
    class Abiertos internal constructor(private val efectos: List<AudioEffect>) {
        fun liberar() = efectos.forEach { runCatching { it.release() } }
    }

    /** El estado del último micro abierto: lo lee el manifest. */
    @Volatile var ultimo: Resultado? = null
        private set

    /** Cuelga los efectos disponibles de la sesión del AudioRecord. Nunca lanza. */
    fun activar(sesionAudio: Int): Abiertos {
        val abiertos = mutableListOf<AudioEffect>()
        fun uno(nombre: String, disponible: () -> Boolean, crear: () -> AudioEffect?): Estado {
            val hay = runCatching { disponible() }.getOrDefault(false)
            if (!hay) return Estado.UNAVAILABLE
            if (!ACTIVAR) return Estado.OFF
            return try {
                val efecto = crear() ?: return Estado.UNAVAILABLE
                abiertos += efecto
                if (efecto.setEnabled(true) == AudioEffect.SUCCESS && efecto.enabled) Estado.ON else Estado.OFF
            } catch (e: Exception) {
                Log.w(TAG, "$nombre no se pudo activar: ${e.message}")
                Estado.OFF
            }
        }
        val r = Resultado(
            ruido = uno("NS", { NoiseSuppressor.isAvailable() }, { NoiseSuppressor.create(sesionAudio) }),
            eco = uno("AEC", { AcousticEchoCanceler.isAvailable() }, { AcousticEchoCanceler.create(sesionAudio) }),
            ganancia = uno("AGC", { AutomaticGainControl.isAvailable() }, { AutomaticGainControl.create(sesionAudio) }),
        )
        ultimo = r
        Log.i(TAG, "efectos del micro: ruido=${r.ruido.wire} eco=${r.eco.wire} ganancia=${r.ganancia.wire}")
        return Abiertos(abiertos)
    }

    /** Bloque `audio_processing` del manifest. Sin micro abierto todavía, no va. */
    fun bloque(r: Resultado? = ultimo): JSONObject? = r?.let {
        JSONObject().apply {
            put("source", "mic")
            put("noise_suppression", it.ruido.wire)
            put("echo_cancellation", it.eco.wire)
            put("auto_gain", it.ganancia.wire)
        }
    }
}
