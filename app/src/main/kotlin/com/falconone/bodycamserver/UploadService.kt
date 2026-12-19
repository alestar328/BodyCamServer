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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "FalconUpload"
private const val NOTIF_CHANNEL = "falcon_upload"
private const val NOTIF_ID = 2

/**
 * Sube la evidencia de la unidad por tus ([ChunkedUploader]).
 *
 * Todo sale cifrado (CRY-001/COM-003): vídeo, proxy, manifest, transcripción y
 * fotos van como `.fev`. Si algo no está cifrado todavía, se cifra aquí antes de
 * subirlo; si el cifrado vuelve a fallar, se queda en la unidad y se reintenta en
 * el siguiente [resumePending]. Ya no existe el multipart anterior a tus, que
 * mandaba el MP4 y el JPG en claro a /api/incidents/upload/.
 */
class UploadService : IntentService("FalconUploadService") {

    companion object {
        const val EXTRA_INCIDENT_ID = "incident_id"
        const val EXTRA_LATITUDE    = "latitude"
        const val EXTRA_LONGITUDE   = "longitude"
        const val EXTRA_TRANSCRIPT_ID = "transcript_incident_id"
        const val EXTRA_PHOTO_ID    = "photo_id"

        /**
         * Lo que se puede subir de un incidente al que se le acaba de dar permiso: la
         * transcripción, si está lista, y el vídeo. Lo que aún no esté listo se encola
         * solo al terminar, que es cuando se mira la marca ([NoSubir]). Encolarlo dos
         * veces no lo sube dos veces: las subidas van de una en una y miran el recibo.
         */
        fun encolar(context: Context, incidentId: String) {
            if (Transcriber.sealed(incidentId) != null && !isTranscriptDelivered(incidentId) &&
                !transcriptRechazadaPorClave(incidentId)) startTranscript(context, incidentId)
            startIncident(context, incidentId)
        }

        /** Sube un incidente por bloques, reanudable. */
        fun startIncident(context: Context, incidentId: String, lat: Double = 0.0, lon: Double = 0.0) {
            if (frenado(incidentId)) return
            context.startService(
                Intent(context, UploadService::class.java).apply {
                    putExtra(EXTRA_INCIDENT_ID, incidentId)
                    putExtra(EXTRA_LATITUDE, lat)
                    putExtra(EXTRA_LONGITUDE, lon)
                }
            )
        }

        /** Sube una foto ([PhotoEvidence]). */
        fun startPhoto(context: Context, photoId: String) {
            context.startForegroundService(
                Intent(context, UploadService::class.java).putExtra(EXTRA_PHOTO_ID, photoId)
            )
        }

        /**
         * Sube la transcripción de un incidente (`kind=transcript`), sin esperar a que
         * el vídeo llegue. Si la parada pregunta, espera al «Sí», como todo lo demás
         * (docs/TRANSCRIPT-FORMAT.md §6).
         */
        fun startTranscript(context: Context, incidentId: String) {
            // Apagada en esta build: ni las que hubiera de antes salen (el servidor no las espera).
            if (!Transcriber.activa) return
            if (frenado(incidentId)) return
            context.startForegroundService(
                Intent(context, UploadService::class.java).putExtra(EXTRA_TRANSCRIPT_ID, incidentId)
            )
        }

        /** Entregada cuando su recibo lo dice, como el del vídeo. */
        fun isTranscriptDelivered(incidentId: String): Boolean =
            readJson(transcriptReceiptFile(incidentId))?.optBoolean("delivered") ?: false

        /** La transcripción se subió y el servidor la descartó por la clave (key_rejected). */
        fun transcriptRechazadaPorClave(incidentId: String): Boolean =
            ChunkedUploader.rechazadoPorClave(readJson(transcriptReceiptFile(incidentId))?.optString("rejected"))

        /**
         * Reencola lo que quedó a medio subir.
         *
         * Es la otra mitad de la reanudación: [UploadSessions] recuerda por dónde
         * iba cada fichero, pero alguien tiene que volver a intentarlo. Se llama al
         * arrancar la unidad, que es justo cuando se pierde una subida en vuelo.
         *
         * Va con startForegroundService porque desde un receptor de arranque la
         * unidad no permite iniciar servicios en background.
         */
        fun resumePending(context: Context) {
            // Lo ya entregado con recibo: el borrado del claro que quedó pendiente.
            EvidenceRetention.purgeDelivered()
            if (!UploadConfig.enabled()) return
            // Con la credencial rechazada no hay con qué: espera al token nuevo, que
            // es quien vuelve a llamar aquí (BtServerService.procesarToken).
            if (UploadConfig.rechazadoPor != null) return
            if (!UploadConfig.hayCredencial()) {
                Log.d(TAG, "sin credencial para el destino — lo pendiente espera")
                return
            }
            // Las transcripciones primero: pesan unos KB y el IntentService atiende
            // en orden, así que salen antes que cualquier vídeo de la cola. No las
            // frena la cancelación, que es de los reintentos del vídeo.
            EvidenceStore.incidentIds()
                .filter { Transcriber.sealed(it) != null && !isTranscriptDelivered(it) }
                .filterNot { transcriptRechazadaPorClave(it) }
                .filter { puedeSalir(it, EstadoIncidente.Salida.TRANSCRIPCION) }
                .forEach { startTranscript(context, it) }
            // Las fotos detrás: pesan poco y cada una es su propio incidente.
            PhotoEvidence.ids()
                .filterNot { PhotoEvidence.isDelivered(it) }
                .filterNot { ChunkedUploader.rechazadoPorClave(PhotoEvidence.meta(it)?.optString("rejected")) }
                .forEach { startPhoto(context, it) }
            // También los entregados con el proxy aún en la unidad: el proxy va antes
            // que el original, así que si falló y el original no, se quedaría sin subir.
            val pending = EvidenceStore.incidentIds()
                .filter { !isDelivered(it) || IncidentProxy.pending(it) != null }
                // Los cancelados no vuelven a la cola: es justo lo que significa
                // cancelar aquí, porque si no la reanudación los recogería en el
                // siguiente arranque. Ver UploadCancel.
                .filterNot { UploadCancel.cancelado(it) }
                // key_rejected: el servidor ya dijo que no lo guarda tal como va
                // cifrado. Reintentarlo es subir lo mismo para el mismo no; espera a
                // que se vuelva a cifrar con la clave real (receipt-schema.md §5).
                .filterNot { ChunkedUploader.rechazadoPorClave(savedReceipt(it)?.optString("rejected")) }
                .filter { puedeSalir(it, EstadoIncidente.Salida.EVIDENCIA) }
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
        fun isDelivered(incidentId: String): Boolean =
            savedReceipt(incidentId)?.optBoolean("delivered") ?: false

        /**
         * Si el incidente está cerrado ([EstadoIncidente]) y hay credencial para el
         * destino. Se mira al encolar y otra vez al subir, ANTES de cifrar, conectar o
         * escribir el recibo: UPLOAD_RESUME, el final de la grabación o un intent ya
         * encolado no pasan por [resumePending].
         */
        private fun puedeSalir(incidentId: String, salida: EstadoIncidente.Salida): Boolean {
            if (frenado(incidentId)) return false
            EvidenceStore.retencion(incidentId, salida)?.let {
                Log.w(TAG, "$incidentId retenido ($salida): $it")
                return false
            }
            if (!UploadConfig.hayCredencial()) {
                Log.w(TAG, "$incidentId: sin credencial para el destino — espera")
                return false
            }
            return true
        }

        private fun frenado(incidentId: String): Boolean = NoSubir.frenado(incidentId).also {
            if (it) Log.i(TAG, "$incidentId: sin un «Sí» — no se sube")
        }

        const val RECEIPT_NAME = "upload.json"

        /**
         * El recibo de entrega del vídeo, en almacenamiento privado: guarda el del
         * servidor entero, que lleva la identidad de quien subió y de quien grabó.
         * Los de antes de este cambio estaban en la sdcard y se mudan al leerlos.
         */
        fun savedReceipt(incidentId: String): JSONObject? = readJson(receiptFile(incidentId))

        private fun receiptFile(incidentId: String): File {
            val privado = File(EvidenceStore.privateDir(incidentId), RECEIPT_NAME)
            val publico = File(File(EvidenceStore.incidentsDir, incidentId), RECEIPT_NAME)
            if (publico.isFile) {
                runCatching { if (!privado.isFile) publico.copyTo(privado); publico.delete() }
            }
            return privado
        }

        private fun transcriptReceiptFile(incidentId: String): File {
            val privado = File(EvidenceStore.privateDir(incidentId), "transcript_$RECEIPT_NAME")
            val publico = File(Transcriber.dirOf(incidentId), Transcriber.RECEIPT_NAME)
            if (publico.isFile) {
                runCatching { if (!privado.isFile) publico.copyTo(privado); publico.delete() }
            }
            return privado
        }

        private fun readJson(f: File): JSONObject? =
            f.takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

        /**
         * Por qué el backend rechazó la credencial en el ÚLTIMO intento de subir el
         * incidente, o null si no fue por eso (o ya está entregado). Sale del recibo,
         * que se reescribe en cada intento: un intento posterior que falle por la red
         * o que entregue lo borra.
         */
        fun rejection(incidentId: String): String? {
            if (isDelivered(incidentId)) return null
            val delRecibo = savedReceipt(incidentId)?.optString("rejected")?.takeIf { it.isNotBlank() }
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
        startForeground(NOTIF_ID, buildNotification(getString(R.string.not_subiendo)))
    }

    override fun onHandleIntent(intent: Intent?) {
        intent ?: return
        val lat = intent.getDoubleExtra(EXTRA_LATITUDE, 0.0)
        val lon = intent.getDoubleExtra(EXTRA_LONGITUDE, 0.0)

        intent.getStringExtra(EXTRA_TRANSCRIPT_ID)?.let { id ->
            uploadTranscript(id, lat, lon)
            return
        }
        intent.getStringExtra(EXTRA_PHOTO_ID)?.let { id ->
            uploadPhoto(id)
            return
        }
        intent.getStringExtra(EXTRA_INCIDENT_ID)?.let { id ->
            if (UploadConfig.enabled()) uploadIncidentChunked(id, lat, lon)
            else Log.w(TAG, "$id: sin subida por bloques configurada — se queda en la unidad")
        }
    }

    /**
     * Sube un incidente por bloques, reanudable.
     *
     * ── Qué se sube ───────────────────────────────────────────────────────────
     *
     * Siempre el **`.fev` cifrado**. Si el cifrado falló al cerrar el incidente,
     * se reintenta aquí; si vuelve a fallar, el incidente no se sube y queda
     * pendiente para el siguiente arranque. Nunca sale el MP4 en claro.
     *
     * Primero el manifest (cifrado, `manifest-schema.md` §3.1) y después el vídeo,
     * en ese orden a propósito: el manifest es pequeño, llega en un momento y lleva
     * dentro el `sha256_cipher` que el servidor va a necesitar para verificar lo
     * que viene detrás. Si la subida del vídeo se corta y no vuelve en horas, al
     * menos el repositorio sabe qué incidente existe y qué debería estar recibiendo.
     *
     * ── Cuándo se da por entregado ────────────────────────────────────────────
     *
     * Solo cuando el servidor **no contradice** el hash. `verified == false` o un
     * recibo `integrity_failed` es un incidente de integridad, no un fallo de red:
     * se deja el recibo con la marca y no se borra nada. El claro solo se borra
     * con el recibo `accepted` ([EvidenceRetention]).
     */
    private fun uploadIncidentChunked(incidentId: String, lat: Double, lon: Double) {
        // Una subida cancelada puede seguir encolada de antes: el teléfono la
        // canceló mientras este intent esperaba su turno en la cola del
        // IntentService.
        if (UploadCancel.cancelado(incidentId)) {
            Log.w(TAG, "$incidentId: cancelado — no se sube")
            return
        }
        // Encolado antes de que el backend rechazara el token: no se intenta con
        // otro, que solo cambiaría el motivo del recibo por otro peor.
        UploadConfig.rechazadoPor?.let {
            Log.w(TAG, "$incidentId: credencial rechazada ($it) — espera a un token nuevo")
            return
        }
        if (!puedeSalir(incidentId, EstadoIncidente.Salida.EVIDENCIA)) return
        val cancelado = { UploadCancel.cancelado(incidentId) || NoSubir.frenado(incidentId) }
        val originalDelivered = isDelivered(incidentId)
        val proxy = IncidentProxy.pending(incidentId)
        if (originalDelivered && proxy == null) {
            Log.d(TAG, "$incidentId ya entregado — nada que hacer")
            return
        }

        val base = baseMetadata(incidentId, EvidenceStore.oficialDe(incidentId), lat, lon)
        val captura = capturaDe(incidentId)

        // Solo queda el proxy: el original llegó en una pasada anterior en la que el
        // proxy falló.
        if (originalDelivered) {
            proxy?.let { uploadProxy(incidentId, it, base) }
            return
        }

        val payload = payloadOf(incidentId)
        if (payload == null) {
            Log.e(TAG, "$incidentId: sin .fev que subir — se reintentará el cifrado en el próximo arranque")
            notify(getString(R.string.not_sin_cifrar, incidentId))
            return
        }

        // Desde aquí la unidad y el teléfono ven «subiendo»: manifest y proxy van al 0 %.
        ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.SUBIENDO, 0)

        // Si una pieza se rechaza por la credencial, las siguientes no se intentan:
        // llevarían la misma, o ninguna si el rechazo retiró el token.
        var rechazo: String? = null

        // 1. Manifest, cifrado. Si falla no se aborta: el vídeo es la evidencia, el
        //    manifest se puede reenviar después y el servidor ya tiene el hash en
        //    el propio Upload-Metadata del vídeo.
        val manifest = EvidenceStore.manifestOf(incidentId)
        val manifestFev = manifest?.let { EvidenceStore.sealedManifest(incidentId) }
        if (manifest != null && manifestFev == null) {
            Log.e(TAG, "$incidentId: manifest sin cifrar — no se sube (se reintentará)")
        }
        if (manifest != null && manifestFev != null) {
            notify("$incidentId — manifest")
            // El hash va también en la metadata, no solo como huella local: sin
            // declararlo el servidor no tiene contra qué comparar y el manifest
            // se queda sin verificar, que es medio incidente sin confirmar.
            val cipherSha = EvidenceCrypto.sha256(manifestFev)
            val outcome = ChunkedUploader.upload(
                file = manifestFev,
                fingerprint = cipherSha,
                metadata = sellada(base + mapOf(
                    "kind" to "manifest",
                    "filename" to manifestFev.name,
                    "sha256_cipher" to cipherSha,
                    "sha256_plain" to EvidenceCrypto.sha256(manifest),
                    "encrypted" to "true",
                    "crypto_format" to "FEVD1",
                ), captura),
                cancelado = cancelado,
                enPausa = ProgresoSubida::motivoDePausa,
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
            ChunkedUploader.Outcome(false, null, null, 0, "rechazada ($it)", it)
        } ?: ChunkedUploader.upload(
            file = payload.file,
            fingerprint = payload.fingerprint,
            metadata = sellada(base + mapOf(
                "kind" to "evidence",
                "filename" to payload.file.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to payload.fingerprint,
                "sha256_plain" to payload.plainSha256,
            ), captura),
            cancelado = cancelado,
            enPausa = ProgresoSubida::motivoDePausa,
            onPausa = { motivo ->
                if (motivo != null) ProgresoSubida.cambiar(incidentId, ProgresoSubida.situacionDePausa(motivo), motivo = motivo)
                else ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.SUBIENDO)
            },
            onFallo = { error ->
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.REINTENTANDO,
                    motivo = ProgresoSubida.motivoDeError(error))
            },
        ) { sent, total ->
            notify("$incidentId — ${100 * sent / total}%")
            ProgresoSubida.progreso(incidentId, sent, total)
        }

        writeReceipt(incidentId, payload, outcome)

        when {
            outcome.delivered && ChunkedUploader.falloDeIntegridad(outcome, payload.fingerprint) -> {
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash — revisar")
                notify(getString(R.string.not_hash, incidentId))
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.FALLIDO, motivo = "integrity_failed")
            }
            outcome.delivered -> {
                Log.d(TAG, "$incidentId entregado (${outcome.bytesSent / 1024} KB enviados)")
                notify(getString(R.string.not_subido, incidentId))
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.ENTREGADO, 100)
                EvidenceRetention.purgeIncident(incidentId, outcome.receipt, payload.fingerprint)
            }
            cancelado() -> {
                Log.w(TAG, "$incidentId: subida cancelada (${outcome.bytesSent / 1024} KB enviados)")
                notify(getString(R.string.not_cancelado, incidentId))
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.CANCELADO)
            }
            outcome.rejection != null -> {
                // No es la red: el backend no acepta la sesión con la que se sube.
                // La evidencia se queda en la unidad; el agente tiene que saberlo.
                if (ChunkedUploader.rechazadoPorClave(outcome.rejection)) {
                    Log.e(TAG, "$incidentId sin entregar: el servidor no admite la clave de pruebas (key_rejected) — no se reintenta")
                    notify(getString(R.string.not_rechazado_clave, incidentId))
                } else {
                    Log.e(TAG, "$incidentId sin entregar: credencial rechazada (${outcome.rejection})")
                    notify(getString(R.string.not_sesion_rechazada, incidentId))
                }
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.RECHAZADO, motivo = outcome.rejection)
                onRejected?.invoke(incidentId, outcome.rejection)
            }
            else -> {
                Log.e(TAG, "$incidentId sin entregar: ${outcome.error}")
                notify(getString(R.string.not_se_reanudara, incidentId))
                // Agotó los reintentos: sigue en la unidad y se reanuda en el próximo
                // arranque, token o apertura de la app. El teléfono lo ve como pendiente.
                ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.FALLIDO,
                    motivo = ProgresoSubida.motivoDeError(outcome.error).let { if (it == "error") "retries_exhausted" else it })
            }
        }
    }

    /**
     * [metadata] con el sello firmado de la cámara (evidence-seal.md). Se calcula
     * sobre la metadata ya completa: el sello lleva sus hashes, el agente y la
     * atadura. Sin sello posible, la metadata sale igual y la subida sigue.
     */
    private fun sellada(metadata: Map<String, String>, capturadoEnMillis: Long?): Map<String, String> =
        metadata + SelloEvidencia.campos(metadata, capturadoEnMillis)

    /**
     * Cuándo empieza lo grabado en un incidente: el primer segmento, pre-roll
     * incluido (disparo menos el pre-roll entregado, del manifest). Null si el
     * manifest ya no está o no lo dice.
     */
    private fun capturaDe(incidentId: String): Long? {
        val m = EvidenceStore.manifestOf(incidentId)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } ?: return null
        val disparo = m.optLong("trigger_epoch_ms", 0L).takeIf { it > 0 } ?: return null
        return disparo - m.optLong("pre_roll_actual_ms", 0L).coerceAtLeast(0L)
    }

    /**
     * Lo que llevan todas las piezas de un incidente (manifest, proxy, vídeo,
     * transcripción) y las fotos. [incidentId] es el corto de la unidad
     * (`INC_000005`, `IMG_…`); aquí se le pone delante la unidad.
     */
    private fun baseMetadata(incidentId: String, oficial: Officer, lat: Double, lon: Double): Map<String, String> {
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
            // Hora del reloj de la unidad al crear la sesión tus, con su desfase real
            // (+08:00 en la W1). Antes iba la hora local con una Z literal, que el
            // backend leía 8 h adelantada (receipt-schema.md §6).
            "uploaded_at" to SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date()),
        )
        // Quién GRABÓ, con su identidad de AeriaOne tal como la firmó en la atadura.
        // La sesión que sube puede ser de otro: lo pendiente sale con el token del
        // siguiente agente que empareje la unidad, y el backend atribuía por sesión
        // (iam-session.md §9.4). La placa no vale para esto: sin officer_badge en la
        // atadura es un trozo del user_id. Se omite si se grabó sin agente.
        oficial.userId?.let { base["officer_user_id"] = it }
        // La atadura con la que se grabó (upload-protocol.md §5.1): es con lo que
        // el backend atribuye de forma verificada. Omitida, nunca vacía, si no hay.
        oficial.bindingId?.let { base["binding_id"] = it }
        if (lat != 0.0 || lon != 0.0) {
            base["latitude"] = lat.toString()
            base["longitude"] = lon.toString()
        }
        return base
    }

    /**
     * Sube una foto: un incidente propio `<BWC>/IMG_<fecha>_<hora>`, `kind=evidence`,
     * `media_type=photo`, sin manifest (upload-protocol.md §6). Como el vídeo, si
     * no está cifrada se cifra ahora, y si no se puede se queda para más tarde.
     */
    private fun uploadPhoto(photoId: String) {
        if (!UploadConfig.enabled()) {
            Log.w(TAG, "$photoId: sin subida por bloques configurada — se queda en la unidad")
            return
        }
        if (UploadConfig.rechazadoPor != null) return
        if (PhotoEvidence.isDelivered(photoId)) return
        if (!UploadConfig.hayCredencial()) {
            Log.w(TAG, "$photoId: sin credencial para el destino — espera")
            return
        }
        val sealed = PhotoEvidence.ensureSealed(photoId) ?: return

        notify(getString(R.string.not_foto, photoId))
        val oficial = PhotoEvidence.oficialDe(photoId)
        val outcome = ChunkedUploader.upload(
            file = sealed.fev,
            fingerprint = sealed.sha256Cipher,
            metadata = sellada(baseMetadata(photoId, oficial, 0.0, 0.0) + mapOf(
                "kind" to "evidence",
                "media_type" to "photo",
                "filename" to sealed.fev.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to sealed.sha256Cipher,
                "sha256_plain" to sealed.sha256Plain,
            ), PhotoEvidence.meta(photoId)?.optLong("captured_at_epoch_ms")?.takeIf { it > 0 }),
        )
        PhotoEvidence.saveUpload(photoId, outcome, sealed.sha256Cipher)
        when {
            outcome.delivered && ChunkedUploader.falloDeIntegridad(outcome, sealed.sha256Cipher) ->
                Log.e(TAG, "$photoId: el servidor NO confirma el hash de la foto")
            outcome.delivered -> {
                Log.d(TAG, "$photoId: foto entregada")
                EvidenceRetention.purgePhoto(photoId, PhotoEvidence.plainOf(photoId), outcome.receipt, sealed.sha256Cipher)
            }
            outcome.rejection != null -> Log.e(TAG, "$photoId: rechazada (${outcome.rejection})")
            else -> Log.e(TAG, "$photoId: foto sin entregar (${outcome.error}) — se reintentará")
        }
    }

    /**
     * Sube el `.fev` de la transcripción. Siempre cifrado: si no hay `.fev` no hay
     * nada que subir (Transcriber reintenta el cifrado, nunca manda el claro). Se
     * conserva tras entregarse —pesa unos KB y es lo que el teléfono sigue
     * pidiendo— y su recibo propio evita volver a subirla.
     */
    private fun uploadTranscript(incidentId: String, lat: Double, lon: Double) {
        if (!UploadConfig.enabled()) {
            Log.w(TAG, "$incidentId: sin subida por bloques configurada — la transcripción espera")
            return
        }
        if (UploadConfig.rechazadoPor != null) return
        if (isTranscriptDelivered(incidentId)) return
        // Apagada: tampoco sale un aviso que ya estuviera en cola.
        if (!Transcriber.activa) return
        if (!puedeSalir(incidentId, EstadoIncidente.Salida.TRANSCRIPCION)) return
        val fev = Transcriber.sealed(incidentId) ?: run {
            Log.w(TAG, "$incidentId: transcripción sin cifrar todavía — no se sube")
            return
        }
        val json = Transcriber.plainJson(incidentId)
            ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
        val plainSha = Transcriber.plainJson(incidentId)?.let { EvidenceCrypto.sha256(it) } ?: ""
        val sha = EvidenceCrypto.sha256(fev)

        notify(getString(R.string.not_transcripcion, incidentId))
        val outcome = ChunkedUploader.upload(
            file = fev,
            fingerprint = sha,
            metadata = sellada(baseMetadata(incidentId, EvidenceStore.oficialDe(incidentId), lat, lon) + mapOf(
                "kind" to "transcript",
                "filename" to fev.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to sha,
                "sha256_plain" to plainSha,
                "transcript_of" to (json?.optJSONObject("source")?.optString("sha256_plain") ?: ""),
                "transcript_language" to (json?.optString("language")?.takeIf { it != "null" } ?: ""),
                "transcript_status" to (json?.optString("status") ?: ""),
            ), capturaDe(incidentId)),
            // UPLOAD_CANCEL no frena la transcripción; la marca del «No», sí.
            cancelado = { NoSubir.frenado(incidentId) },
        )
        try {
            transcriptReceiptFile(incidentId).writeText(
                JSONObject().apply {
                    put("delivered", outcome.delivered)
                    put("verified_by_server", outcome.verified ?: JSONObject.NULL)
                    put("filename", fev.name)
                    put("sha256_uploaded", sha)
                    put("session_url", outcome.sessionUrl ?: JSONObject.NULL)
                    put("endpoint", UploadConfig.baseUrl())
                    put("at_epoch_ms", System.currentTimeMillis())
                    put("receipt", outcome.receipt ?: JSONObject.NULL)
                    outcome.error?.let { put("error", it) }
                    outcome.rejection?.let { put("rejected", it) }
                }.toString(2)
            )
        } catch (e: Exception) {
            Log.e(TAG, "$incidentId: no se pudo escribir el recibo de la transcripción: ${e.message}")
        }
        when {
            outcome.delivered && ChunkedUploader.falloDeIntegridad(outcome, sha) ->
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash de la transcripción")
            outcome.delivered -> Log.d(TAG, "$incidentId: transcripción entregada")
            ChunkedUploader.rechazadoPorClave(outcome.rejection) -> {
                Log.e(TAG, "$incidentId: transcripción rechazada por la clave de pruebas (key_rejected) — no se reintenta")
                onRejected?.invoke(incidentId, outcome.rejection!!)
            }
            else -> Log.e(TAG, "$incidentId: transcripción sin entregar (${outcome.error}) — se reintentará")
        }
    }

    /**
     * Sube el proxy. Lo borra solo si el recibo del servidor lo autoriza
     * (`receipt-schema.md` §5): `verified` a secas ya no basta. Entregado sin ese
     * recibo, se marca para no volver a subirlo y se conserva. Lo que lo enlaza con
     * su original sale del bloque `proxy` del manifest.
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
            metadata = sellada(base + mapOf(
                "kind" to "proxy",
                "filename" to fev.name,
                "encrypted" to "true",
                "crypto_format" to "FEVD1",
                "sha256_cipher" to sha,
                "sha256_plain" to info.optString("sha256_plain"),
                "proxy_of" to info.optString("proxy_of"),
                "proxy_short_side" to minOf(info.optInt("width"), info.optInt("height")).toString(),
                "proxy_fps" to info.optInt("fps").toString(),
            ), capturaDe(incidentId)),
            cancelado = { UploadCancel.cancelado(incidentId) || NoSubir.frenado(incidentId) },
            enPausa = ProgresoSubida::motivoDePausa,
            onPausa = { motivo ->
                if (motivo != null) ProgresoSubida.cambiar(incidentId, ProgresoSubida.situacionDePausa(motivo), motivo = motivo)
                else ProgresoSubida.cambiar(incidentId, ProgresoSubida.Situacion.SUBIENDO)
            },
        )
        when {
            outcome.delivered && ChunkedUploader.falloDeIntegridad(outcome, sha) ->
                Log.e(TAG, "$incidentId: el servidor NO confirma el hash del proxy — se conserva")
            outcome.delivered && ChunkedUploader.permiteBorrar(outcome.receipt, sha) -> {
                if (!fev.delete()) Log.w(TAG, "$incidentId: no se pudo borrar el proxy entregado")
                Log.d(TAG, "$incidentId: proxy entregado y borrado de la unidad")
            }
            outcome.delivered -> {
                IncidentProxy.markDelivered(incidentId, fev, outcome.receipt)
                Log.d(TAG, "$incidentId: proxy entregado sin recibo aceptado — se conserva")
            }
            else -> Log.e(TAG, "$incidentId: proxy sin entregar (${outcome.error}) — se reintentará")
        }
        return outcome.rejection
    }

    /**
     * El `.fev` que representa al incidente y con qué huella se identifica.
     *
     * La huella es el SHA-256 del contenido que se va a subir, y viene ya calculado
     * del cifrado (`sha256_cipher` en el manifest) — no se vuelve a leer el fichero.
     * Si el incidente se cerró sin cifrar, se cifra aquí y se anota en el manifest.
     * Null si no hay `.fev` ni se ha podido hacer: el incidente espera.
     */
    private data class Payload(
        val file: File,
        val fingerprint: String,
        val plainSha256: String,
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
                return Payload(fev, sha, crypto.optString("sha256_plain"))
            }
            Log.w(TAG, "$incidentId: el manifest declara cifrado pero falta el .fev — se cifra de nuevo")
        }

        // Nunca «el primero» de varios: sería un trozo. Con el incidente cerrado solo
        // hay uno (ver puedeSalir); esto es la segunda barrera.
        val plain = EvidenceStore.incidentSegments(incidentId).singleOrNull() ?: return null
        Log.w(TAG, "$incidentId: sin cifrar al cerrar — se reintenta el cifrado antes de subir")
        val sealed = EvidenceCrypto.seal(plain, EvidenceStore.cifradoDe(incidentId, plain)) ?: return null
        if (!EvidenceStore.addCrypto(incidentId, sealed)) {
            Log.w(TAG, "$incidentId: cifrado, pero el manifest no lo recoge")
        }
        return Payload(sealed.file, sealed.cipherSha256, sealed.plainSha256)
    }

    /**
     * Recibo de entrega, en almacenamiento privado. Es lo que consulta
     * [resumePending] para no volver a subir lo mismo, y lo que deja constancia en
     * la propia unidad de qué se mandó, cuándo y qué firmó el servidor: el recibo
     * del servidor va entero (`receipt-schema.md` §5).
     */
    private fun writeReceipt(incidentId: String, payload: Payload, outcome: ChunkedUploader.Outcome) {
        val receipt = JSONObject().apply {
            put("delivered", outcome.delivered)
            put("verified_by_server", outcome.verified ?: JSONObject.NULL)
            put("filename", payload.file.name)
            put("encrypted", true)
            put("sha256_uploaded", payload.fingerprint)
            put("bytes", payload.file.length())
            put("session_url", outcome.sessionUrl ?: JSONObject.NULL)
            put("endpoint", UploadConfig.baseUrl())
            put("at_epoch_ms", System.currentTimeMillis())
            put("receipt", outcome.receipt ?: JSONObject.NULL)
            outcome.error?.let { put("error", it) }
            outcome.rejection?.let { put("rejected", it) }
        }
        try {
            receiptFile(incidentId).writeText(receipt.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo escribir el recibo de $incidentId: ${e.message}")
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
            .setContentTitle(getString(R.string.not_subida_titulo))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .build()
}
