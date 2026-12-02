package com.falconone.bodycamserver

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "SelloEvidencia"

/**
 * Sello firmado de cada `.fev` que se sube (aeria-contracts/evidence-seal.md,
 * aprobado el 2-nov-2026; workflow 37, EVD-004).
 *
 * Lo firma la propia cámara con su clave de dispositivo del Keystore, nunca con
 * la del agente (la cámara no la tiene). Dentro van el agente y la atadura con
 * que se grabó, sacados de officer.json, que se fija al empezar a grabar. Se ata
 * al fichero por su `sha256_cipher`, así que el formato FEVD v1 no cambia.
 *
 * Viaja en la metadata tus como `seal` (el JSON en base64), `seal_sig` (DER en
 * base64) y `seal_cert` (el certificado en PEM). La firma va sobre los bytes
 * exactos del JSON enviado: el servidor no lo vuelve a canonizar.
 *
 * Un sello que no se puede hacer (cámara sin alta, clave perdida) no impide
 * subir: el servidor anota `absent` y la evidencia llega igual.
 */
object SelloEvidencia {

    const val ESQUEMA = "evidence-seal/1"

    /**
     * Los campos `seal`, `seal_sig` y `seal_cert` para añadir a [metadata], o un
     * mapa vacío si no se puede sellar. [metadata] tiene que traer ya
     * `sha256_cipher`, `sha256_plain`, `kind` e `incident_id`.
     * [capturadoEnMillis] es cuándo se capturó lo que se sube, con el reloj de la
     * unidad; null si no se sabe.
     */
    fun campos(metadata: Map<String, String>, capturadoEnMillis: Long?): Map<String, String> {
        val cert = BodycamIdentity.certificado()
        if (cert == null || !BodycamIdentity.existe()) {
            Log.w(TAG, "${metadata["incident_id"]}: sin clave o certificado de la cámara, se sube sin sello")
            return emptyMap()
        }
        val cipher = metadata["sha256_cipher"].orEmpty()
        if (cipher.isBlank()) {
            Log.w(TAG, "${metadata["incident_id"]}: sin sha256_cipher, no hay qué sellar")
            return emptyMap()
        }
        return try {
            val sello = JSONObject().apply {
                put("schema", ESQUEMA)
                put("sha256_cipher", cipher)
                put("sha256_plain", metadata["sha256_plain"].orEmpty())
                // El CN del certificado, que es el BWC con que se dio de alta: si
                // el id derivado del serial cambiara, manda el del certificado.
                put("device_id", cnDe(cert.subjectX500Principal.name) ?: metadata["unit_id"].orEmpty())
                put("cert_serial", cert.serialNumber.toString(16))
                put("principal", metadata["officer_user_id"].orEmpty())
                put("binding_id", metadata["binding_id"].orEmpty())
                put("device_incident_id", metadata["incident_id"].orEmpty())
                put("captured_at", capturadoEnMillis?.let { iso(it) } ?: "")
                put("sealed_at", iso(System.currentTimeMillis()))
                put("kind", metadata["kind"].orEmpty())
                put("media_type", metadata["media_type"].orEmpty())
            }
            // Estos bytes son los que se firman y los que viajan: no se vuelven a
            // serializar después de firmar.
            val bytes = sello.toString().toByteArray(Charsets.UTF_8)
            val firma = BodycamIdentity.firmar(bytes)
            mapOf(
                "seal" to Base64.encodeToString(bytes, Base64.NO_WRAP),
                "seal_sig" to Base64.encodeToString(firma, Base64.NO_WRAP),
                // Opcional en el contrato. Se manda siempre: pesa poco y cubre la
                // unidad dada de alta fuera de devices/enroll (por adb). Si el
                // servidor tiene el suyo registrado, usa el suyo.
                "seal_cert" to pem(cert.encoded),
            )
        } catch (e: Exception) {
            Log.e(TAG, "${metadata["incident_id"]}: no se pudo sellar, se sube sin sello", e)
            emptyMap()
        }
    }

    /** Fecha ISO 8601 en UTC con `Z`. La W1 está en UTC+8: la Z va de verdad en UTC. */
    fun iso(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))

    private fun cnDe(dn: String): String? =
        dn.split(',').map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
            ?.substring(3)?.takeIf { it.isNotBlank() }

    private fun pem(der: ByteArray): String =
        "-----BEGIN CERTIFICATE-----\n" +
            Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).joinToString("\n") +
            "\n-----END CERTIFICATE-----\n"
}
