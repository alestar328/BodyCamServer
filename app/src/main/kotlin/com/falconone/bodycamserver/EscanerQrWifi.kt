package com.falconone.bodycamserver

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

private const val TAG = "EscanerQrWifi"

/**
 * Lee el QR de una red wifi con la cámara de la W1 (16-dic-2026). Lo que se enseña
 * es el «Compartir red» de cualquier teléfono (Ajustes → Wi-Fi → la red → QR).
 *
 * No abre la cámara: la tiene RecordingActivity, con el anillo de pre-roll grabando.
 * Usa los fotogramas del visor ([RecordingActivity.pideVisor] / `latestJpeg`, 640 px,
 * ~10 fps), así que **no se corta el pre-roll** ni una grabación en curso. El QR se
 * lee igual girado, por eso no importa la orientación del visor.
 */
object EscanerQrWifi {

    private const val DURACION_MS = 60_000L
    private const val PAUSA_MS = 200L

    @Volatile var activo = false
        private set
    @Volatile private var cancelado = false

    sealed class Fin {
        data class Guardada(val ssid: String) : Fin()
        object NoEsWifi : Fin()
        object SinCamara : Fin()
        object Agotado : Fin()
        object Cancelado : Fin()
        data class Fallo(val ssid: String) : Fin()
    }

    fun cancelar() { cancelado = true }

    /** Busca un QR wifi hasta [DURACION_MS]; al encontrarlo guarda la red y se conecta. */
    fun escanear(context: Context, alTerminar: (Fin) -> Unit) {
        if (activo) return
        activo = true
        cancelado = false
        val app = context.applicationContext
        Thread({
            val fin = try { buscar(app) } finally { activo = false }
            Log.i(TAG, "fin: ${fin.javaClass.simpleName}")
            alTerminar(fin)
        }, "qr-wifi").start()
    }

    private fun buscar(context: Context): Fin {
        val lector = QRCodeReader()
        val pistas = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        )
        val hasta = System.currentTimeMillis() + DURACION_MS
        var sinImagen = 0
        var otroQr = false
        while (System.currentTimeMillis() < hasta) {
            if (cancelado) return Fin.Cancelado
            RecordingActivity.pideVisor()
            val jpeg = RecordingActivity.latestJpeg()
            if (jpeg == null) {
                // Unos segundos para que el visor arranque; si no llega, no hay cámara.
                if (++sinImagen > 25) return Fin.SinCamara
            } else {
                sinImagen = 0
                val texto = leer(lector, pistas, jpeg)
                if (texto != null) {
                    val red = RedWifi.leerQr(texto)
                    if (red == null) {
                        otroQr = true
                    } else {
                        return if (RedWifi.anadir(context, red, conectar = true)) Fin.Guardada(red.ssid) else Fin.Fallo(red.ssid)
                    }
                }
            }
            Thread.sleep(PAUSA_MS)
        }
        return if (otroQr) Fin.NoEsWifi else Fin.Agotado
    }

    private fun leer(lector: QRCodeReader, pistas: Map<DecodeHintType, Any>, jpeg: ByteArray): String? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        return try {
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, px)))
            lector.decode(bitmap, pistas).text
        } catch (_: NotFoundException) {
            null
        } catch (e: Exception) {
            null
        } finally {
            lector.reset()
            bmp.recycle()
        }
    }
}
