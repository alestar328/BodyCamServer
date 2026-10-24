package com.falconone.bodycamserver

import android.app.IntentService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

private const val TAG = "FalconUpload"
private const val UPLOAD_URL = "https://nexus.aeriaone.com/api/incidents/upload/"
private const val NOTIF_CHANNEL = "falcon_upload"
private const val NOTIF_ID = 2

class UploadService : IntentService("FalconUploadService") {

    companion object {
        const val EXTRA_FILE_PATH   = "file_path"
        const val EXTRA_INCIDENT_ID = "incident_id"
        const val EXTRA_LATITUDE    = "latitude"
        const val EXTRA_LONGITUDE   = "longitude"
        const val EXTRA_TRANSCRIPT_ID = "transcript_incident_id"

        /** Sube un fichero suelto (foto, o grabación del modelo anterior). */
        fun start(context: Context, filePath: String, lat: Double = 0.0, lon: Double = 0.0) {
            context.startService(
                Intent(context, UploadService::class.java).apply {
                    putExtra(EXTRA_FILE_PATH, filePath)
                    putExtra(EXTRA_LATITUDE, lat)
                    putExtra(EXTRA_LONGITUDE, lon)
                }
            )
        }

        /**
         * Sube un incidente. Con [UploadConfig] configurado va por bloques y
         * reanudable ([ChunkedUploader]); si no, cae al multipart de siempre para
         * no dejar de subir en unidades que aún no tengan destino nuevo.
         */
        fun startIncident(context: Context, incidentId: String, lat: Double = 0.0, lon: Double = 0.0) {
            context.startService(
                Intent(context, UploadService::class.java).apply {
                    putExtra(EXTRA_INCIDENT_ID, incidentId)
                    putExtra(EXTRA_LATITUDE, lat)
                    putExtra(EXTRA_LONGITUDE, lon)
                }
            )
        }

        /**
         * Sube la transcripción de un incidente (`kind=transcript`). No espera a la
         * decisión sobre el vídeo ni a que el vídeo llegue: es lo primero que recibe
         * el backend de un incidente (docs/TRANSCRIPT-FORMAT.md §6).
         */
        fun startTranscript(context: Context, incidentId: String) {
            context.startForegroundService(
                Intent(context, UploadService::class.java).putExtra(EXTRA_TRANSCRIPT_ID, incidentId)
            )
        }

        /** Entregada cuando su recibo lo dice, como el del vídeo. */
        fun isTranscriptDelivered(incidentId: String): Boolean = try {
            File(Transcriber.dirOf(incidentId), Transcriber.RECEIPT_NAME)
                .takeIf { it.isFile }
                ?.let { JSONObject(it.readText()).optBoolean("delivered") } ?: false
        } catch (_: Exception) { false }

        /**
         * Reencola los incidentes que quedaron a medio subir.
         *
         * Es la otra mitad de la reanudación: [UploadSessions] recuerda por dónde
         * iba cada fichero, pero alguien tiene que volver a intentarlo. Se llama al
         * arrancar la unidad, que es justo cuando se pierde una subida en vuelo.
         *
         * Va con startForegroundService porque desde un receptor de arranque la
         * unidad no permite iniciar servicios en background.
         */
        fun resumePending(context: Context) {
            if (!UploadConfig.enabled()) return
            // Con la credencial rechazada no hay con qué: espera al token nuevo, que
            // es quien vuelve a llamar aquí (BtServerService.procesarToken).
            if (UploadConfig.rechazadoPor != null) return
            // Las transcripciones primero: pesan unos KB y el IntentService atiende
            // en orden, así que salen antes que cualquier vídeo de la cola. No las
            // frena la cancelación, que es de los reintentos del vídeo.
            EvidenceStore.incidentIds()
                .filter { Transcriber.sealed(it) != null && !isTranscriptDelivered(it) }
                .forEach { startTranscript(context, it) }
            // También los entregados con el proxy aún en la unidad: el proxy va antes
            // que el original, así que si falló y el original no, se quedaría sin subir.
            val pending = EvidenceStore.incidentIds()
                .filter { !isDelivered(it) || IncidentProxy.pending(it) != null }
                // Los cancelados no vuelven a la cola: es justo lo que significa
                // cancelar aquí, porque si no la reanudación los recogería en el
                // siguiente arranque. Ver UploadCancel.
                .filterNot { UploadCancel.cancelado(it) }
            if (pending.isEmpty()) return
            Log.d(TAG, "reanudando ${pending.size} incidente(s) sin entregar")
            pending.forEach { id ->
                context.startForegroundService(
                    Intent(context, UploadService::class.java)
                        .putExtra(EXTRA_INCIDENT_ID, id)
                )
            }
        }

        /**
         * Un incidente está entregado cuando existe su recibo y dice que el
         * servidor lo aceptó. El recibo lo escribe [writeReceipt] y es lo que
         * impide volver a subir lo mismo en cada arranque.
         */
        fun isDelivered(incidentId: String): Boolean = try {
            File(EvidenceStore.incidentDir(incidentId), RECEIPT_NAME)
                .takeIf { it.isFile }
                ?.let { JSONObject(it.readText()).optBoolean("delivered") } ?: false
        } catch (_: Exception) { false }

        const val RECEIPT_NAME = "upload.json"

        /**
         * Por qué el backend rechazó la credencial en el ÚLTIMO intento de subir el
         * incidente, o null si no fue por eso (o ya está entregado). Sale del recibo,
         * que se reescribe en cada intento: un intento posterior que falle por la red
         * o que entregue lo borra.
         */
        fun rejection(incidentId: String): String? {
            if (isDelivered(incidentId)) return null
            val delRecibo = try {
                File(EvidenceStore.incidentDir(incidentId), RECEIPT_NAME)
                    .takeIf { it.isFile }
                    ?.let { JSONObject(it.readText()).optString("rejected") }
                    ?.takeIf { it.isNotBlank() }
            } catch (_: Exception) { null }
            // Sin intento propio pero con el token rechazado: no se está subiendo
            // por lo mismo, y el agente tiene que verlo en todos los pendientes.
            return delRecibo ?: UploadConfig.rechazadoPor
        }

        /**
         * Una subida acaba de ser rechazada por la credencial: (incidente, motivo).
         * Lo engancha BtServerService para decírselo al teléfono en el momento.
         */
        @Volatile var onRejected: ((String, String) -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Subiendo video…"))
    }

    override fun onHandleIntent(intent: Intent?) {
        intent ?: return
        val lat = intent.getDoubleExtra(EXTRA_LATITUDE, 0.0)
        val lon = intent.getDoubleExtra(EXTRA_LONGITUDE, 0.0)

        intent.getStringExtra(EXTRA_TRANSCRIPT_ID)?.let { id ->
            uploadTranscript(id, lat, lon)
            return
        }

        val incidentId = intent.getStringExtra(EXTRA_INCIDENT_ID)
        if (incidentId != null) {
            if (UploadConfig.enabled()) {
                uploadIncidentChunked(incidentId, lat, lon)
            } else {
                Log.w(TAG, "sin subida por bloques configurada — se usa el multipart anterior")
                uploadIncidentLegacy(incidentId, lat, lon)
            }
            return
        }

        val filePath = intent.getStringExtra(EXTRA_FILE_PATH) ?: return
        val file = File(filePath)
        if (!file.exists()) {
            Log.e(TAG, "File not found: $filePath")
            return
        }
        uploadOne(file, lat, lon, null, 0, 1)
    }

    /**
     * Sube un incidente por bloques, reanudable.
     *
     * ── Qué se sube ───────────────────────────────────────────────────────────
     *
     * El **`.fev` cifrado** si existe, y el MP4 en claro solo si el cifrado falló.
     * Esto invierte el comportamiento anterior, que mandaba siempre el claro: sin
     * la pública de Nexus el servidor no habría podido abrir un `.fev`, pero con
     * el destinatario `srv:` activo —hoy con clave de desarrollo, ver
     * [NexusKeyWrapper]— ya sí, y no hay razón para que la evidencia viaje en claro.
     *
     * Primero el `manifest.json` y después el vídeo, en ese orden a propósito: el
     * manifest es pequeño, llega en un momento y lleva dentro el `sha256_cipher`
     * que el servidor va a necesitar para verificar lo que viene detrás. Si la
     * subida del vídeo se corta y no vuelve en horas, al menos el repositorio sabe
     * qué incidente existe y qué debería estar recibiendo.
     *
     * ── Cuándo se da por entregado ────────────────────────────────────────────
     *
     * Solo cuando el servidor **no contradice** el hash. `verified == false` es un
     * incidente de integridad, no un fallo de red: se deja el recibo con la marca
     * y no se borra nada.
     */
    private fun uploadIncidentChunked(incidentId: String, lat: Double, lon: Double) {
        // Una subida cancelada puede seguir encolada de antes: el teléfono la
        // canceló mientras este intent esperaba su turno en la cola del
        // IntentService.
        if (UploadCancel.cancelado(incidentId)) {
            Log.w(TAG, "$incidentId: cancelado — no se sube")
            return
        }
        // Encolado antes de que el backend rechazara el token: no se intenta con el
        // de upload.conf, que solo cambiaría el motivo del recibo por otro peor.
        UploadConfig.rechazadoPor?.let {
            Log.w(TAG, "$incidentId: credencial rechazada ($it) — espera a un token nuevo")
            return
        }
        val cancelado = { UploadCancel.cancelado(incidentId) }
        val originalDelivered = isDelivered(incidentId)
        val proxy = IncidentProxy.pending(incidentId)
        if (originalDelivered && proxy == null) {
            Log.d(TAG, "$incidentId ya entregado — nada que hacer")
            return
        }

        val payload = payloadOf(incidentId)
        if (payload == null) {
            Log.e(TAG, "$incidentId no tiene fichero que subir")
            return
        }
        if (!payload.encrypted && !originalDelivered) {
            // Merece un aviso: significa que el cifrado falló al cerrar y que la
            // evidencia está saliendo de la unidad en claro.
            Log.w(TAG, "$incidentId se sube SIN cifrar — no hay .fev")
        }

        val base = baseMetadata(incidentId, lat, lon)

        // Solo queda el proxy: el original llegó en una pasada anterior en la que el
        // proxy falló.
        if (originalDelivered) {
            proxy?.let { uploadProxy(incidentId, it, base) }
            return
        }
        // Si una pieza se rechaza por la credencial, las siguientes no se intentan:
        // llevarían la misma, o ninguna si el rechazo retiró el token.
        var rechazo: String? = null

        // 1. Manifest. Si falla no se aborta: el vídeo es la evidencia, el manifest
        //    se puede reenviar después y el servidor ya tiene el hash en el propio
        //    Upload-Metadata del vídeo.
        EvidenceStore.manifestOf(incidentId)?.let { manifest ->
            notify("$incidentId — manifest")
            // El hash va también en la metadata, no solo como huella local: sin
            // declararlo el servidor no tiene contra qué comparar y el manifest
            // se queda sin verificar, que es medio incidente sin confirmar.
            val manifestSha = EvidenceCrypto.sha256(manifest)
            val outcome = ChunkedUploader.upload(
                file = manifest,
                fingerprint = manifestSha,
                metadata = base + mapOf(
                    "kind" to "manifest",
                    "filename" to manifest.name,
                    "sha256_cipher" to manifestSha,
                    "encrypted" to "false",
                    "crypto_format" to "none",
                ),
                cancelado = cancelado,
            )
            if (!outcome.delivered) Log.w(TAG, "$incidentId: manifest no subido (${outcome.error})")
            rechazo = outcome.rejection
        }

        // 2. Proxy, antes que el original: es lo que procesa el backend y pesa
        //    varias veces menos, así que llega aunque la red no dé para más.
        if (rechazo == null) proxy?.let { rechazo = uploadProxy(incidentId, it, base) }

        // 3. Evidencia.
        notify("$incidentId — ${payload.file.name}")
        val outcome = rechazo?.let {
            ChunkedUploader.Outcome(false, null, null, 0, "credencial rechazada", it)
        } ?: ChunkedUploader.upload(
            file = payload.file,
            fingerprint = payload.fingerprint,
            metadata = base + mapOf(
                "kind" to "evidence",
                "filename" to payload.file.name,
                "encrypted" to payload.encrypted.toString(),
                "crypto_format" to if (payload.encrypted) "FEVD1" else "none",
                "sha256_cipher" to payload.fingerprint,
                "sha256_plain" to (payload.plainSha256 ?: ""),
            ),
            cancelado = cancelado,
        ) { sent, total ->
            notify("$incidentId — ${100 * sent / total}%")
        }

        writeReceipt(incidentId, payload, outcome)

        when {
            outcome.delivered && outcome.verified == false -> {
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash — revisar")
                notify("$incidentId: hash no coincide")
            }
            outcome.delivered -> {
                Log.d(TAG, "$incidentId entregado (${outcome.bytesSent / 1024} KB enviados)")
                notify("$incidentId subido")
            }
            cancelado() -> {
                Log.w(TAG, "$incidentId: subida cancelada (${outcome.bytesSent / 1024} KB enviados)")
                notify("$incidentId cancelado")
            }
            outcome.rejection != null -> {
                // No es la red: el backend no acepta la sesión con la que se sube.
                // La evidencia se queda en la unidad; el agente tiene que saberlo.
                Log.e(TAG, "$incidentId sin entregar: credencial rechazada (${outcome.rejection})")
                notify("$incidentId — sesión rechazada")
                onRejected?.invoke(incidentId, outcome.rejection)
            }
            else -> {
                Log.e(TAG, "$incidentId sin entregar: ${outcome.error}")
                notify("$incidentId pendiente — se reanudará")
            }
        }
    }

    /** Lo que llevan todas las piezas de un incidente (manifest, proxy, vídeo, transcripción). */
    private fun baseMetadata(incidentId: String, lat: Double, lon: Double): Map<String, String> {
        val oficial = EvidenceStore.oficialDe(incidentId)
        val unidad = BodycamIdentity.bwcId(this)
        val base = mutableMapOf(
            // Con la unidad delante. El backend junta las piezas de un incidente por
            // (dispositivo de la sesion, incident_id), y el dispositivo de la sesion
            // es el TELEFONO que presta el token, no esta camara. INC_000005 es una
            // secuencia de cada unidad: un agente que use la X un dia y la Y otro
            // tendria dos INC_000005 fusionados en el mismo incidente. En disco y en
            // el telefono (UPLOADS) el id sigue siendo el corto.
            "incident_id" to "$unidad/$incidentId",
            "unit_id" to unidad,
            "officer_code" to oficial.badge,
            "officer_name" to oficial.name,
            "device_id" to (Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
                ?: "unknown-device"),
            "device_model" to android.os.Build.MODEL,
            "uploaded_at" to SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()),
        )
        // Quién GRABÓ, con su identidad de AeriaOne tal como la firmó en la atadura.
        // La sesión que sube puede ser de otro: lo pendiente sale con el token del
        // siguiente agente que empareje la unidad, y el backend atribuía por sesión
        // (iam-session.md §9.4). La placa no vale para esto: sin officer_badge en la
        // atadura es un trozo del user_id. Se omite si se grabó sin agente.
        oficial.userId?.let { base["officer_user_id"] = it }
        if (lat != 0.0 || lon != 0.0) {
            base["latitude"] = lat.toString()
            base["longitude"] = lon.toString()
        }
        return base
    }

    /**
     * Sube el `.fev` de la transcripción. Siempre cifrado: si no hay `.fev` no hay
     * nada que subir (Transcriber reintenta el cifrado, nunca manda el claro). Se
     * conserva tras entregarse —pesa unos KB y es lo que el teléfono sigue
     * pidiendo— y el recibo propio en transcript/ evita volver a subirla.
     */
    private fun uploadTranscript(incidentId: String, lat: Double, lon: Double) {
        if (!UploadConfig.enabled()) {
            Log.w(TAG, "$incidentId: sin subida por bloques configurada — la transcripción espera")
            return
        }
        if (UploadConfig.rechazadoPor != null) return
        if (isTranscriptDelivered(incidentId)) return
        val fev = Transcriber.sealed(incidentId) ?: run {
            Log.w(TAG, "$incidentId: transcripción sin cifrar todavía — no se sube")
            return
        }
        val json = Transcriber.plainJson(incidentId)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
        val plainSha = Transcriber.plainJson(incidentId)?.let { EvidenceCrypto.sha256(it) } ?: ""
        val sha = EvidenceCrypto.sha256(fev)

        notify("$incidentId — transcripción")
        val outcome = ChunkedUploader.upload(
            file = fev,
            fingerprint = sha,
            metadata = baseMetadata(incidentId, lat, lon) + mapOf(
                "kind" to "transcript",
                "filename" to fev.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to sha,
                "sha256_plain" to plainSha,
                "transcript_of" to (json?.optJSONObject("source")?.optString("sha256_plain") ?: ""),
                "transcript_language" to (json?.optString("language")?.takeIf { it != "null" } ?: ""),
                "transcript_status" to (json?.optString("status") ?: ""),
            ),
            cancelado = { false },
        )
        try {
            File(Transcriber.dirOf(incidentId), Transcriber.RECEIPT_NAME).writeText(
                JSONObject().apply {
                    put("delivered", outcome.delivered)
                    put("verified_by_server", outcome.verified ?: JSONObject.NULL)
                    put("filename", fev.name)
                    put("sha256_uploaded", sha)
                    put("session_url", outcome.sessionUrl ?: JSONObject.NULL)
                    put("endpoint", UploadConfig.baseUrl())
                    put("at_epoch_ms", System.currentTimeMillis())
                    outcome.error?.let { put("error", it) }
                }.toString(2)
            )
        } catch (e: Exception) {
            Log.e(TAG, "$incidentId: no se pudo escribir el recibo de la transcripción: ${e.message}")
        }
        when {
            outcome.delivered && outcome.verified == false ->
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash de la transcripción")
            outcome.delivered -> Log.d(TAG, "$incidentId: transcripción entregada")
            else -> Log.e(TAG, "$incidentId: transcripción sin entregar (${outcome.error}) — se reintentará")
        }
    }

    /**
     * Sube el proxy y, si el servidor no contradice su hash, lo borra: no es
     * evidencia, y desde ese momento la copia que vale es la del backend. Lo que lo
     * enlaza con su original sale del bloque `proxy` del manifest.
     *
     * @return el motivo si el backend rechazó la credencial; null en cualquier otro caso.
     */
    private fun uploadProxy(incidentId: String, fev: File, base: Map<String, String>): String? {
        val info = EvidenceStore.manifestOf(incidentId)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            ?.optJSONObject("proxy")
        if (info == null) {
            Log.w(TAG, "$incidentId: el proxy no está en el manifest — no se puede enlazar, se deja")
            return null
        }
        notify("$incidentId — proxy")
        val sha = info.optString("sha256_cipher").ifBlank { EvidenceCrypto.sha256(fev) }
        val outcome = ChunkedUploader.upload(
            file = fev,
            fingerprint = sha,
            metadata = base + mapOf(
                "kind" to "proxy",
                "filename" to fev.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to sha,
                "sha256_plain" to info.optString("sha256_plain"),
                "proxy_of" to info.optString("proxy_of"),
                "proxy_short_side" to minOf(info.optInt("width"), info.optInt("height")).toString(),
                "proxy_fps" to info.optInt("fps").toString(),
            ),
            cancelado = { UploadCancel.cancelado(incidentId) },
        )
        when {
            outcome.delivered && outcome.verified == false ->
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash del proxy — se conserva")
            outcome.delivered -> {
                if (!fev.delete()) Log.w(TAG, "$incidentId: no se pudo borrar el proxy entregado")
                Log.d(TAG, "$incidentId: proxy entregado y borrado de la unidad")
            }
            else -> Log.e(TAG, "$incidentId: proxy sin entregar (${outcome.error}) — se reintentará")
        }
        return outcome.rejection
    }

    /**
     * Qué fichero representa al incidente y con qué huella se identifica.
     *
     * La huella es el SHA-256 del contenido que se va a subir, y viene ya calculado
     * del cifrado (`sha256_cipher` en el manifest) — no se vuelve a leer el fichero.
     * En el camino degradado sin `.fev` hay que calcularlo aquí; cuesta una pasada
     * de lectura, y es aceptable porque es la excepción.
     */
    private data class Payload(
        val file: File,
        val fingerprint: String,
        val encrypted: Boolean,
        val plainSha256: String?,
    )

    private fun payloadOf(incidentId: String): Payload? {
        val dir = EvidenceStore.incidentDir(incidentId)
        val crypto = EvidenceStore.manifestOf(incidentId)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            ?.optJSONObject("crypto")

        if (crypto != null) {
            val fev = File(dir, crypto.optString("encrypted_filename"))
            val sha = crypto.optString("sha256_cipher")
            if (fev.isFile && sha.isNotBlank()) {
                return Payload(fev, sha, true, crypto.optString("sha256_plain").takeIf { it.isNotBlank() })
            }
            Log.w(TAG, "$incidentId: el manifest declara cifrado pero falta el .fev")
        }

        val plain = EvidenceStore.incidentSegments(incidentId).firstOrNull() ?: return null
        val sha = EvidenceCrypto.sha256(plain)
        return Payload(plain, sha, false, sha)
    }

    /**
     * Recibo de entrega, junto a la evidencia. Es lo que consulta [resumePending]
     * para no volver a subir lo mismo, y lo que deja constancia en la propia unidad
     * de qué se mandó, cuándo y si el servidor confirmó el hash.
     */
    private fun writeReceipt(incidentId: String, payload: Payload, outcome: ChunkedUploader.Outcome) {
        val receipt = JSONObject().apply {
            put("delivered", outcome.delivered)
            put("verified_by_server", outcome.verified ?: JSONObject.NULL)
            put("filename", payload.file.name)
            put("encrypted", payload.encrypted)
            put("sha256_uploaded", payload.fingerprint)
            put("bytes", payload.file.length())
            put("session_url", outcome.sessionUrl ?: JSONObject.NULL)
            put("endpoint", UploadConfig.baseUrl())
            put("at_epoch_ms", System.currentTimeMillis())
            outcome.error?.let { put("error", it) }
            outcome.rejection?.let { put("rejected", it) }
        }
        try {
            File(EvidenceStore.incidentDir(incidentId), RECEIPT_NAME).writeText(receipt.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo escribir el recibo de $incidentId: ${e.message}")
        }
    }

    /**
     * Camino anterior: cada segmento en un POST multipart propio, sin sesión ni
     * reanudación. Se conserva para las unidades que todavía no tengan destino de
     * subida por bloques configurado, para no dejarlas sin subir nada.
     */
    private fun uploadIncidentLegacy(incidentId: String, lat: Double, lon: Double) {
        val segments = EvidenceStore.incidentSegments(incidentId)
        if (segments.isEmpty()) {
            Log.e(TAG, "Incidente sin segmentos: $incidentId")
            return
        }
        Log.d(TAG, "Subiendo $incidentId — ${segments.size} segmentos")

        var ok = 0
        segments.forEachIndexed { index, seg ->
            notify("$incidentId — segmento ${index + 1}/${segments.size}")
            if (uploadOne(seg, lat, lon, incidentId, index, segments.size)) ok++
        }

        if (ok == segments.size) {
            Log.d(TAG, "Incidente $incidentId subido completo ($ok/${segments.size})")
            notify("$incidentId subido ($ok/${segments.size})")
        } else {
            Log.e(TAG, "Incidente $incidentId incompleto ($ok/${segments.size})")
            notify("$incidentId incompleto: $ok de ${segments.size}")
        }
    }

    private fun uploadOne(
        file: File,
        lat: Double,
        lon: Double,
        incidentId: String?,
        index: Int,
        total: Int,
    ): Boolean {
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: "unknown-device"
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date())
        val metadata = buildMetadata(deviceId, lat, lon, timestamp, incidentId, index, total)

        Log.d(TAG, "Uploading ${file.name} (${file.length() / 1024}KB) device=$deviceId")
        val success = uploadMultipart(file, metadata)

        if (success) Log.d(TAG, "Upload OK — ${file.name}")
        else Log.e(TAG, "Upload FAILED — ${file.name}")
        return success
    }

    private fun buildMetadata(
        deviceId: String,
        lat: Double,
        lon: Double,
        ts: String,
        incidentId: String?,
        index: Int,
        total: Int,
    ): String {
        val loc = if (lat != 0.0 || lon != 0.0) ""","location":{"lat":$lat,"lon":$lon}""" else ""
        // incident_id e índice permiten al repositorio reagrupar los segmentos de
        // una misma sesión; sin ellos llegarían como grabaciones independientes.
        val session = if (incidentId != null)
            ""","incident_id":"$incidentId","segment_index":$index,"segment_count":$total"""
        else ""
        return """{"device_id":"$deviceId","device_model":"${android.os.Build.MODEL}"$loc,"timestamp":"$ts"$session}"""
    }

    private fun uploadMultipart(file: File, metadata: String): Boolean {
        val boundary = UUID.randomUUID().toString()
        val crlf = "\r\n"
        val twoHyphens = "--"

        return try {
            val url = URL(UPLOAD_URL)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                doOutput = true
                doInput = true
                useCaches = false
                requestMethod = "POST"
                setRequestProperty("Connection", "Keep-Alive")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                connectTimeout = 15_000
                readTimeout = 120_000
            }

            conn.outputStream.buffered().use { out ->
                val writer = OutputStreamWriter(out, Charsets.UTF_8)

                // Field: officer_code (required by Nexus API)
                writer.write("$twoHyphens$boundary$crlf")
                writer.write("Content-Disposition: form-data; name=\"officer_code\"$crlf$crlf")
                writer.write("off-001")
                writer.write(crlf)

                // Field: raw_metadata
                writer.write("$twoHyphens$boundary$crlf")
                writer.write("Content-Disposition: form-data; name=\"raw_metadata\"$crlf$crlf")
                writer.write(metadata)
                writer.write(crlf)

                // File: video or photo
                val isPhoto = file.name.lowercase().endsWith(".jpg") || file.name.lowercase().endsWith(".jpeg")
                val fieldName = if (isPhoto) "photo_file" else "video_file"
                val mimeType  = if (isPhoto) "image/jpeg" else "video/mp4"
                writer.write("$twoHyphens$boundary$crlf")
                writer.write("Content-Disposition: form-data; name=\"$fieldName\"; filename=\"${file.name}\"$crlf")
                writer.write("Content-Type: $mimeType$crlf$crlf")
                writer.flush()

                FileInputStream(file).use { fis ->
                    val buf = ByteArray(4096)
                    var read: Int
                    while (fis.read(buf).also { read = it } != -1) {
                        out.write(buf, 0, read)
                    }
                }

                writer.write(crlf)
                writer.write("$twoHyphens$boundary$twoHyphens$crlf")
                writer.flush()
            }

            val code = conn.responseCode
            val body = try {
                BufferedReader(InputStreamReader(
                    if (code in 200..299) conn.inputStream else conn.errorStream
                )).readText()
            } catch (_: Exception) { "" }

            Log.d(TAG, "Response $code: $body")
            conn.disconnect()
            code in 200..299
        } catch (e: Exception) {
            Log.e(TAG, "Upload exception: ${e.message}")
            false
        }
    }

    private fun notify(text: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification(text))
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(NOTIF_CHANNEL, "FalconOne Upload", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("FalconOne — Subida")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .build()
}
