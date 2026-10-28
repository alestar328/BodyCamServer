package com.falconone.bodycamserver

import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Token de un solo uso para abrir `GET /preview/stream` (AUTH-002).
 *
 * El teléfono lo pide por Bluetooth con `PREVIEW_TOKEN`, que solo se atiende con
 * el canal cifrado puesto: así el token no viaja nunca en claro, ni por el aire
 * del Bluetooth ni por la WiFi antes de usarse. Abre una sola conexión, y caduca
 * a los [VIGENCIA_MS] aunque no se use.
 *
 * Contrato: aeria-contracts, iam-session.md (protocolo Bluetooth, `PREVIEW_TOKEN`).
 */
object PreviewToken {

    const val VIGENCIA_MS = 60_000L
    private const val BYTES = 16

    private var vigente: String? = null
    private var caducaEn = 0L

    /** Uno nuevo. Invalida el anterior: solo hay un visor a la vez. */
    @Synchronized
    fun emitir(): String {
        val t = ByteArray(BYTES).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        vigente = t
        caducaEn = SystemClock.elapsedRealtime() + VIGENCIA_MS
        return t
    }

    /** True si [token] es el vigente; en ese caso queda gastado. */
    @Synchronized
    fun consumir(token: String?): Boolean {
        val esperado = vigente ?: return false
        if (token == null) return false
        if (SystemClock.elapsedRealtime() > caducaEn) {
            vigente = null
            return false
        }
        // Comparación en tiempo constante: el servidor está en la LAN.
        if (!MessageDigest.isEqual(esperado.toByteArray(), token.toByteArray())) return false
        vigente = null
        return true
    }
}
