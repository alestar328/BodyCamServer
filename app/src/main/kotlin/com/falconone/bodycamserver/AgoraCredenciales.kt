package com.falconone.bodycamserver

import android.os.SystemClock
import android.util.Base64

/**
 * Token y claves de cifrado del canal de Agora que el teléfono le pasa a la
 * unidad (aeria-contracts/sos-and-proxy.md §2.7, aprobado el 2-nov-2026):
 *
 * - `AGTOKEN:<token>:<expires_in_s>`: token vacío = proyecto sin certificado,
 *   se entra sin token como hasta ahora.
 * - `AGKEY:<key_id>:<key_hex>:<salt_b64>:<starts_in_s>:<ends_in_s>`: una línea
 *   por clave (la actual con `starts_in_s` = 0 y la siguiente con un valor
 *   positivo). Sin ninguna, el canal va en claro.
 *
 * Los tiempos llegan en segundos desde que el teléfono envía la línea y se
 * cuentan con el reloj monótono de la unidad, nunca con su hora: la W1 se ha
 * llegado a desfasar 6 h.
 *
 * Solo en memoria. Tras un reinicio, el teléfono las vuelve a mandar al emparejar.
 * Llegan solo por el canal BT cifrado (v2), nunca en modo transición.
 */
object AgoraCredenciales {

    class Clave(
        val keyId: String,
        /** 64 cifras hex que se pasan TAL CUAL como `encryptionKey` del SDK. */
        val keyHex: String,
        /** 32 bytes ya descodificados, para `encryptionKdfSalt`. */
        val salt: ByteArray,
        val empiezaEn: Long,
        val acabaEn: Long,
    )

    @Volatile private var token: String? = null
    @Volatile private var tokenCaducaEn = 0L
    private val claves = mutableMapOf<String, Clave>()

    private fun ahora() = SystemClock.elapsedRealtime()

    /** El token vigente, o null para entrar sin token. */
    fun token(): String? = token?.takeIf { ahora() < tokenCaducaEn }

    /** @return null si se aceptó; si no, el motivo. */
    fun recibirToken(linea: String): String? {
        val partes = linea.removePrefix("AGTOKEN:").split(":")
        if (partes.size != 2) return "formato"
        val segundos = partes[1].toLongOrNull() ?: return "formato"
        if (segundos <= 0) return "caducado"
        token = partes[0].ifBlank { null }
        tokenCaducaEn = ahora() + segundos * 1_000
        return null
    }

    /** @return null si se aceptó; si no, el motivo. */
    @Synchronized
    fun recibirClave(linea: String): String? {
        val partes = linea.removePrefix("AGKEY:").split(":")
        if (partes.size != 5) return "formato"
        val (keyId, keyHex, saltB64) = partes
        val empieza = partes[3].toLongOrNull() ?: return "formato"
        val acaba = partes[4].toLongOrNull() ?: return "formato"
        if (keyId.isBlank()) return "sin key_id"
        if (keyHex.length != 64 || keyHex.any { it !in "0123456789abcdefABCDEF" }) return "clave no es hex de 64"
        val salt = runCatching { Base64.decode(saltB64, Base64.DEFAULT) }.getOrNull()
        if (salt == null || salt.size != 32) return "sal no es base64 de 32 bytes"
        if (acaba <= empieza || acaba <= 0) return "ya caducada"
        val t = ahora()
        claves[keyId] = Clave(keyId, keyHex, salt, t + empieza * 1_000, t + acaba * 1_000)
        // Las ya vencidas no sirven para nada.
        claves.values.removeAll { it.acabaEn <= t }
        return null
    }

    /** La clave que toca ahora, o null para ir en claro. */
    @Synchronized
    fun claveVigente(): Clave? {
        val t = ahora()
        return claves.values.filter { it.empiezaEn <= t && t < it.acabaEn }.maxByOrNull { it.empiezaEn }
    }

    /**
     * Milisegundos hasta el próximo cambio (acaba la actual o empieza otra), o
     * null si no hay ninguno previsto.
     */
    @Synchronized
    fun msHastaElProximoCambio(): Long? {
        val t = ahora()
        return claves.values.flatMap { listOf(it.empiezaEn, it.acabaEn) }
            .filter { it > t }.minOrNull()?.let { it - t }
    }
}
