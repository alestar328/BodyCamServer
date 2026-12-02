package com.falconone.bodycamserver

import android.hardware.camera2.CameraCharacteristics
import android.media.MediaRecorder

/**
 * Tamaño y bitrate con los que graba la unidad.
 *
 * El original va a 1080p (petición del manager, 2026-09-11) cuando la cámara se lo
 * ofrece al grabador, y si no al 720p de siempre. La W1 no ofrece 1920x1080 exacto
 * sino 1920x1088 (medido con `dumpsys media.camera`), la altura del bloque de 16
 * píxeles del codificador.
 *
 * Desde el 2026-12-02 (TOR línea 1) esas 8 líneas se ocultan con un recorte en la
 * cabecera H.264 ([SpsRecorte]): el vídeo se ve a 1920x1080 sin recodificar nada.
 * [height] es lo que codifica el códec; [visibleHeight], lo que se ve. También se
 * puede elegir 720p ([CalidadGrabacion]); por defecto, 1080p.
 */
data class RecordingProfile(
    val width: Int,
    val height: Int,
    val bitRate: Int,
    val visibleHeight: Int = height,
) {

    val label: String get() = "${width}x$visibleHeight"

    /** Líneas que se ocultan arriba: la mitad, en múltiplo de 2 (unidad de recorte 4:2:0). */
    val recorteArriba: Int get() = (height - visibleHeight) / 4 * 2

    val recorteAbajo: Int get() = height - visibleHeight - recorteArriba

    companion object {
        private val HD = RecordingProfile(1280, 720, 4_000_000)

        // 8 Mbps y no los ~15 de un teléfono: la unidad tiene poca tarjeta y poca
        // batería, y a 1080p esto ya son unos 60 MB por minuto.
        private const val FULL_HD_BITRATE = 8_000_000

        fun choose(characteristics: CameraCharacteristics, calidad: CalidadGrabacion.Calidad): RecordingProfile {
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)
                .orEmpty()
            return choose(sizes.map { it.width to it.height }, calidad)
        }

        /** La elección en sí, sin cámara, para poder probarla. */
        internal fun choose(sizes: List<Pair<Int, Int>>, calidad: CalidadGrabacion.Calidad): RecordingProfile {
            if (calidad == CalidadGrabacion.Calidad.P720) return HD
            if (sizes.any { it == 1920 to 1080 }) return RecordingProfile(1920, 1080, FULL_HD_BITRATE)
            // La W1: se codifica 1088 y se muestra 1080.
            if (sizes.any { it == 1920 to 1088 }) return RecordingProfile(1920, 1088, FULL_HD_BITRATE, visibleHeight = 1080)
            return HD
        }
    }
}
