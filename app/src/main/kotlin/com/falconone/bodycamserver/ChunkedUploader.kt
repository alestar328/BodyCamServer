package com.falconone.bodycamserver

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URL

private const val TAG = "FalconChunk"

/**
 * Subida de evidencia por bloques, reanudable.
 *
 * Implementa el cliente del contrato de `docs/UPLOAD-PROTOCOL.md` —tus 1.0.0 core
 * más Creation, más una extensión propia de verificación—. El servidor contra el
 * que se desarrolla hoy es el stub de `tools/tus_stub_server.py`; el día que Nexus
 * exponga el endpoint real solo cambia `base_url` en [UploadConfig].
 *
 * ── Qué resuelve ──────────────────────────────────────────────────────────────
 *
 * [UploadService] sube el fichero entero en un `POST multipart`. Con incidentes de
 * 2 GB sobre red móvil eso significa que un corte a los 2 GB obliga a repetirlo
 * todo. Aquí la subida está partida en peticiones `PATCH` independientes: cada una
 * que responde 204 es un punto de reanudación que sobrevive al corte, al reinicio
 * de la unidad y a reinstalar la app (ver [UploadSessions]).
 *
 * ── Cuatro operaciones ────────────────────────────────────────────────────────
 *
 *   crear      POST base/          → 201 + Location: URL de la sesión
 *   preguntar  HEAD sesión         → 200 + Upload-Offset: por dónde va el servidor
 *   mandar     PATCH sesión        → 204 + Upload-Offset: nuevo punto de reanudación
 *   verificar  GET sesión/status   → 200 + JSON con complete/verified
 *
 * La verificación no es decorativa: el `.fev` viaja cifrado, así que el hash es lo
 * **único** que el servidor puede comprobar sin tener ninguna clave. Hasta que
 * confirma `sha256_cipher`, la evidencia no está entregada — y sin eso no se puede
 * ni plantear borrar el original de la unidad (EVD-007).
 *
 * ── Dos decisiones de transporte, y por qué ───────────────────────────────────
 *
 * 1. Cada PATCH lleva **`Content-Length` real** (`setFixedLengthStreamingMode`), no
 *    `Transfer-Encoding: chunked`. `tus-java-client` usa `setChunkedStreamingMode(0)`,
 *    que además dispara `Expect: 100-continue`; es justo la combinación que rompen
 *    proxies y WAF en redes corporativas. Como el tamaño del bloque se conoce de
 *    antemano, no hay ninguna razón para no declararlo.
 * 2. El cuerpo se lee del fichero con un buffer pequeño y `RandomAccessFile.seek`,
 *    nunca cargando el bloque en memoria. La unidad ya va justa de RAM grabando.
 *
 * No se usa `tus-android-client`: son dos clases, la útil solo persiste
 * `fingerprint → URL` en SharedPreferences (aquí lo hace [UploadSessions], en la
 * sdcard, que sobrevive a más cosas) y la otra envuelve un `content://` Uri, que no
 * aplica — nuestra evidencia son `File`.
 */
object ChunkedUploader {

    /** Lectura de fichero a socket. Nada que ver con el tamaño del bloque. */
    private const val IO_BUFFER = 64 * 1024

    /** Fallos consecutivos tolerados. El contador se reinicia con cada avance. */
    private const val MAX_CONSECUTIVE_FAILURES = 6

    /** Espera entre reintentos; el último valor se repite. */
    private val BACKOFF_MILLIS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)

    private const val CONNECT_TIMEOUT = 15_000
    private const val READ_TIMEOUT = 120_000

    private const val TUS_VERSION = "1.0.0"
    private const val OFFSET_CONTENT_TYPE = "application/offset+octet-stream"

    private const val SIN_CREDENCIAL = "sin credencial"

    /** 401/403 sin `code`: credencial rechazada, motivo desconocido. */
    const val REJECTION_UNKNOWN = "unauthorized"

    /** 403 de una sesión válida a la que le falta el alcance `video.upload`. */
    private const val REJECTION_SCOPE = "insufficient_scope"

    /** `peripheral_revoked` / `peripheral_not_enrolled`: el 403 es de la unidad. */
    private const val REJECTION_PERIPHERAL = "peripheral_"

    /** `device_decommissioned` / `device_quarantined`: también de la unidad (credential-lifecycle.md §1.5). */
    private const val REJECTION_DEVICE = "device_"

    const val REJECTION_DECOMMISSIONED = "device_decommissioned"

    /**
     * Recibo `status: key_rejected`: subido entero pero no guardado, por ir cifrado
     * para una clave `srv:dev-*`. Va en [Outcome.rejection] como los rechazos de
     * credencial, para que llegue al teléfono (UPLOAD_REJECTED) y quede en el recibo,
     * pero NO invalida el token. Lo que se rechazó así no vuelve a la cola:
     * reintentarlo daría el mismo resultado (ver [rechazadoPorClave]).
     */
    const val REJECTION_KEY = "key_rejected"

    /** Si un rechazo guardado es de clave y no hay que reintentar esa pieza tal cual. */
    fun rechazadoPorClave(rechazo: String?): Boolean = rechazo == REJECTION_KEY

    /**
     * Resultado de un intento completo de subida.
     *
     * [verified] es deliberadamente tri-estado: `true` el servidor confirmó el
     * hash, `false` lo contradijo —eso es un incidente de integridad, no un fallo
     * de red— y `null` no se pronunció, que es lo que hará un backend que aún no
     * implemente la extensión de verificación.
     */
    data class Outcome(
        val delivered: Boolean,
        val verified: Boolean?,
        val sessionUrl: String?,
        val bytesSent: Long,
        val error: String? = null,
        /**
         * Por qué el backend rechazó la credencial, si el último fallo fue un 401/403:
         * el `code` de `iam-session.md` §5.7 (`profile_suspended`, `session_expired`…).
         * null si falló por otra cosa. Es lo que se le cuenta al teléfono.
         */
        val rejection: String? = null,
        /**
         * El recibo firmado por el servidor (`receipt-schema.md`), tal cual llegó en
         * `GET /status`. Null si el servidor no lo manda (el stub, un backend
         * antiguo) o si la subida no terminó.
         */
        val receipt: JSONObject? = null,
    )

    /**
     * Si el recibo autoriza a borrar la copia local de lo subido
     * (`receipt-schema.md` §5): `status == accepted` y el hash que recibió el
     * servidor es el que la unidad calculó sobre lo que mandó. `verified` a secas
     * ya no basta, y sin recibo nunca se borra.
     */
    fun permiteBorrar(receipt: JSONObject?, sha256Cipher: String): Boolean =
        receipt != null &&
            receipt.optString("status") == "accepted" &&
            receipt.optString("sha256_received").equals(sha256Cipher, ignoreCase = true)

    /**
     * El recibo viene firmado por el servidor (`kid` y `signature`, receipt-schema.md §4).
     * La firma no se verifica aquí: el contrato lo deja opcional al aparato (llega por
     * TLS en la misma respuesta) y el recibo entero se guarda para el auditor. Lo que
     * se exige para borrar el claro (EVD-007) es que sea un recibo firmado, no uno de
     * un servidor antiguo sin firma.
     */
    fun reciboFirmado(receipt: JSONObject?): Boolean =
        receipt != null &&
            receipt.optString("kid").startsWith("rcpt-") &&
            receipt.optString("signature").isNotBlank()

    /** El recibo contradice el hash propio: incidente de integridad, como `verified=false`. */
    fun falloDeIntegridad(outcome: Outcome, sha256Cipher: String): Boolean {
        if (outcome.verified == false) return true
        val r = outcome.receipt ?: return false
        if (r.optString("status") == "integrity_failed") return true
        val recibido = r.optString("sha256_received")
        return recibido.isNotBlank() && !recibido.equals(sha256Cipher, ignoreCase = true)
    }

    /**
     * Sube [file] y no vuelve hasta entregarlo o agotar los reintentos.
     *
     * [fingerprint] identifica el **contenido** (SHA-256 del ciphertext), no la
     * ruta: ver la nota de [UploadSessions] sobre por qué eso importa.
     * [metadata] viaja en `Upload-Metadata` y es lo que permite al servidor saber
     * de qué incidente es el fichero antes de recibirlo entero.
     */
    fun upload(
        file: File,
        fingerprint: String,
        metadata: Map<String, String>,
        cancelado: () -> Boolean = { false },
        /** Motivo para esperar antes del siguiente bloque (SOS, PTT, directo), o null. */
        enPausa: () -> String? = { null },
        /** La pausa empieza (con su motivo) o se acaba (null). */
        onPausa: (String?) -> Unit = {},
        /** Un intento ha fallado y se va a reintentar; el texto del error. */
        onFallo: (String?) -> Unit = {},
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): Outcome {
        if (!file.isFile) return Outcome(false, null, null, 0, "no existe ${file.name}")
        // Retirada: ni claves ni permiso. La evidencia se queda para un técnico.
        if (CicloDeVida.retirada()) {
            return Outcome(false, null, null, 0, "cámara retirada", REJECTION_DECOMMISSIONED)
        }
        if (!UploadConfig.enabled()) return Outcome(false, null, null, 0, "subida no configurada")
        // Se fija para toda la subida: upload.conf se relee en cada acceso, y el
        // origen que se comprueba tiene que ser el mismo de principio a fin.
        val base = UploadConfig.baseUrl()
        if (UploadConfig.credencialPara(base) == null) return Outcome(false, null, null, 0, SIN_CREDENCIAL)

        val total = file.length()
        val chunk = UploadConfig.chunkBytes()
        var url = UploadSessions.urlFor(fingerprint, total)
        // upload-protocol.md §3.1: una sesión sin terminar de otro origen se descarta
        // y se abre otra en base_url. Al terminar la subida se olvida, así que aquí no
        // queda la de algo ya entregado.
        if (url != null && !SeleccionToken.mismoOrigen(base, url)) {
            Log.w(TAG, "${file.name}: la sesión guardada es de otro origen — se abre otra")
            UploadSessions.forget(fingerprint)
            url = null
        }
        // null = no sabemos por dónde va el servidor y hay que preguntárselo.
        // Se invalida ante cualquier fallo, que es cuando deja de ser fiable.
        var offset: Long? = null
        var sent = 0L
        var failures = 0

        Log.d(TAG, "subiendo ${file.name} (${total / 1024} KB) — ${UploadConfig.describe()}" +
            if (url != null) " — reanudando sesión existente" else "")

        while (failures < MAX_CONSECUTIVE_FAILURES) {
            // Se mira entre bloques y no dentro de uno: partir un PATCH a medias
            // dejaría al servidor con un offset que no responde a nada. Lo que ya
            // está subido se queda subido y la sesión sigue viva, así que reanudar
            // después no repite ni un byte.
            if (cancelado()) {
                Log.w(TAG, "${file.name}: cancelado — se corta con $sent de $total bytes enviados")
                return Outcome(false, null, url, sent, "cancelado")
            }
            // Pausa entre bloques, como la cancelación: lo subido se queda y la sesión
            // sigue viva. No cuenta como fallo ni caduca: se espera lo que haga falta.
            val motivoPausa = enPausa()
            if (motivoPausa != null) {
                Log.i(TAG, "${file.name}: en pausa ($motivoPausa) con $sent de $total bytes enviados")
                onPausa(motivoPausa)
                esperarPausa(enPausa, cancelado)
                if (cancelado()) continue
                Log.i(TAG, "${file.name}: sigue tras la pausa")
                onPausa(null)
            }
            // Una sola credencial para todas las peticiones del intento, que es también
            // la que se retira si el servidor la rechaza. Si ha caducado, se para aquí.
            val credencial = UploadConfig.credencialPara(base)
                ?: return Outcome(false, null, url, sent, SIN_CREDENCIAL)
            val destino = Destino(base, credencial)
            try {
                if (url == null) {
                    url = create(destino, total, metadata)
                    UploadSessions.remember(fingerprint, url, total)
                    offset = 0L
                    Log.d(TAG, "sesión abierta: $url")
                }

                // Se pregunta al empezar y después de cada fallo, no antes de cada
                // bloque: tras un corte a mitad de PATCH el servidor pudo quedarse
                // con una parte que nunca llegó a responderse, y ahí su offset es la
                // única verdad. Mientras los PATCH van respondiendo, el offset que
                // devuelven ya es esa verdad y preguntar otra vez sobra —serían
                // cientos de viajes de más en un incidente de 2 GB.
                val at = offset ?: head(destino, url).also { offset = it }
                if (at < 0) {
                    Log.w(TAG, "la sesión ya no existe en el servidor — se abre otra")
                    UploadSessions.forget(fingerprint)
                    url = null
                    offset = null
                    failures++
                    sleep(failures, cancelado)
                    continue
                }

                if (at >= total) {
                    val (verified, receipt) = verify(destino, url)
                    UploadSessions.forget(fingerprint)
                    Log.d(TAG, "${file.name} entregado — verificación: ${describe(verified)}" +
                        (receipt?.let { ", recibo ${it.optString("status")}" } ?: ", sin recibo"))
                    // Un sello verificado prueba que la clave renovada ya sirve: la
                    // anterior sobra (credential-lifecycle.md §1.3).
                    // key_rejected: el servidor recibió el fichero entero, pero NO lo
                    // guarda porque va cifrado para una clave de pruebas (srv:dev-*,
                    // receipt-schema.md §5). No es una entrega. Tampoco es la credencial,
                    // así que el token no se toca. Lo que hay que hacer es volver a cifrar
                    // con la clave real, no reintentar lo mismo.
                    if (receipt?.optString("status") == REJECTION_KEY) {
                        Log.e(TAG, "${file.name}: el servidor no lo guarda — cifrado para una clave de pruebas (key_rejected)")
                        return Outcome(false, verified, url, sent, "clave de pruebas rechazada", REJECTION_KEY, receipt)
                    }
                    if (receipt?.optString("seal") == "verified") BodycamIdentity.soltarAnterior(soloSiVencida = false)
                    return Outcome(true, verified, url, sent, receipt = receipt)
                }

                // Otra vez, justo antes de mandar datos: abrir la sesión o preguntar el
                // offset puede haber tardado.
                if (cancelado()) {
                    Log.w(TAG, "${file.name}: cancelado antes de enviar el bloque")
                    return Outcome(false, null, url, sent, "cancelado")
                }
                val end = minOf(at + chunk, total)
                offset = patch(destino, url, file, at, end - at)
                sent += end - at
                failures = 0
                UploadSessions.touch(fingerprint)
                onProgress(offset ?: end, total)
            } catch (e: OffsetConflict) {
                // 409: el servidor está en otro sitio. No hay que esperar —basta con
                // adoptar su offset—, pero sí cuenta como fallo: si ese offset no
                // avanza, esto sería un bucle infinito.
                offset = e.serverOffset.takeIf { it >= 0 }
                failures++
                Log.w(TAG, "conflicto de offset, el servidor va por ${e.serverOffset}")
            } catch (e: OtroOrigen) {
                // Ni se guarda la URL, ni cuenta como entrega, ni se suelta el token.
                Log.e(TAG, "${file.name}: ${e.message} — no se le envía nada")
                return Outcome(false, null, null, sent, e.message)
            } catch (e: Exception) {
                val rechazo = (e as? UploadException)?.rejection
                if (rechazo != null) {
                    // No es la red: el backend no acepta la credencial, y repetir la
                    // petición no lo va a cambiar. Se corta ya. La sesión tus se
                    // conserva: con otro token se reanuda donde iba.
                    Log.w(TAG, "${file.name}: credencial rechazada ($rechazo) — no se reintenta")
                    // El token se suelta solo si el backend dice que es él el que no
                    // vale. insufficient_scope es una sesión buena sin permiso de
                    // subida, y un 401/403 sin motivo puede venir de un proxy.
                    // Tampoco con el 403 de la unidad (peripheral_*): es la cámara la
                    // que no está dada de alta o está revocada, no la sesión
                    // (contrato del 2026-10-16).
                    if (rechazo != REJECTION_UNKNOWN && rechazo != REJECTION_SCOPE &&
                        !rechazo.startsWith(REJECTION_PERIPHERAL) && !rechazo.startsWith(REJECTION_DEVICE)) {
                        UploadConfig.rechazar(credencial.token, rechazo)
                    }
                    // Retirada de verdad (no un peripheral_revoked, que se levanta):
                    // se destruyen las claves y se conservan los .fev (§4).
                    if (rechazo == REJECTION_DECOMMISSIONED) CicloDeVida.retirar(FalconApp.context)
                    return Outcome(false, null, url, sent, e.message, rechazo)
                }
                offset = null
                failures++
                Log.w(TAG, "fallo ${failures}/$MAX_CONSECUTIVE_FAILURES en ${file.name}: ${e.message}")
                if (failures >= MAX_CONSECUTIVE_FAILURES) {
                    return Outcome(false, null, url, sent, e.message)
                }
                onFallo(e.message ?: e.javaClass.simpleName)
                sleep(failures, cancelado)
            }
        }
        return Outcome(false, null, url, sent, "reintentos agotados")
    }

    // ── Las cuatro operaciones ────────────────────────────────────────────────

    /** POST base/ → 201 con la URL de la sesión en `Location`. */
    private fun create(destino: Destino, length: Long, metadata: Map<String, String>): String {
        val conn = open(destino, destino.base, "POST").apply {
            setRequestProperty("Upload-Length", length.toString())
            setRequestProperty("Upload-Metadata", encodeMetadata(metadata))
            setFixedLengthStreamingMode(0)
            doOutput = true
        }
        return try {
            conn.outputStream.close()
            val code = conn.responseCode
            if (code != 201) {
                val body = errorBody(conn)
                throw UploadException("create devolvió $code $body", rejection(conn, code, body))
            }
            val location = conn.getHeaderField("Location")
                ?: throw UploadException("create sin cabecera Location")
            // Location puede ser relativa —el spec lo permite y el stub la manda
            // así—, y resolverla a mano contra la base es donde se cuelan los bugs.
            val sesion = URL(URL(destino.base), location).toString()
            if (!SeleccionToken.mismoOrigen(destino.base, sesion)) throw OtroOrigen("Location de otro origen")
            sesion
        } finally {
            conn.disconnect()
        }
    }

    /** HEAD sesión → offset del servidor, o -1 si la sesión ya no existe. */
    private fun head(destino: Destino, url: String): Long {
        val conn = open(destino, url, "HEAD")
        return try {
            when (val code = conn.responseCode) {
                200, 204 -> conn.getHeaderField("Upload-Offset")?.toLongOrNull()
                    ?: throw UploadException("HEAD sin Upload-Offset")
                404, 410 -> -1L
                // Sin cuerpo: una respuesta a HEAD no lo lleva, y por eso el motivo
                // viene también en la cabecera X-Error-Code.
                else -> throw UploadException("HEAD devolvió $code", rejection(conn, code, ""))
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * PATCH sesión → manda [length] bytes de [file] desde [offset].
     *
     * `HttpURLConnection` de Android admite PATCH (va sobre OkHttp); el JDK de
     * escritorio no. El fallback a `POST` con `X-HTTP-Method-Override` cubre eso y,
     * de paso, los proxies que filtran verbos poco comunes — el stub lo acepta
     * igual, así que el camino alternativo también se puede probar.
     */
    private fun patch(destino: Destino, url: String, file: File, offset: Long, length: Long): Long {
        val conn = try {
            open(destino, url, "PATCH")
        } catch (_: ProtocolException) {
            open(destino, url, "POST").apply {
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
            }
        }.apply {
            setRequestProperty("Upload-Offset", offset.toString())
            setRequestProperty("Content-Type", OFFSET_CONTENT_TYPE)
            // Content-Length real, ni chunked ni Expect: 100-continue. Ver la nota
            // de cabecera de esta clase: es lo que rompe en proxies corporativos.
            setFixedLengthStreamingMode(length)
            doOutput = true
        }

        return try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                conn.outputStream.use { out ->
                    val buf = ByteArray(IO_BUFFER)
                    var remaining = length
                    while (remaining > 0) {
                        val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (read <= 0) throw UploadException("el fichero se acabó antes de tiempo")
                        out.write(buf, 0, read)
                        remaining -= read
                    }
                }
            }

            when (val code = conn.responseCode) {
                // El Upload-Offset de la respuesta es el nuevo punto de reanudación.
                // Si el servidor no lo manda —el spec lo exige, pero no cuesta nada
                // ser tolerante— se asume que aceptó el bloque entero.
                204, 200 -> conn.getHeaderField("Upload-Offset")?.toLongOrNull()
                    ?: (offset + length)
                409 -> throw OffsetConflict(
                    conn.getHeaderField("Upload-Offset")?.toLongOrNull() ?: -1L
                )
                else -> {
                    val body = errorBody(conn)
                    throw UploadException("PATCH devolvió $code $body", rejection(conn, code, body))
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * GET sesión/status → ¿el servidor confirma el hash?
     *
     * Extensión propia, no forma parte de tus. Devuelve null si el servidor no la
     * implementa: un backend que solo hable tus estándar sigue funcionando, solo
     * que sin confirmación de integridad.
     */
    private fun verify(destino: Destino, url: String): Pair<Boolean?, JSONObject?> {
        // Fuera del try: no contestar a /status sí cuenta como entregado, pero que
        // sea de otro origen no. Tiene que cortar la subida.
        val conn = open(destino, "$url/status", "GET")
        return try {
            if (conn.responseCode != 200) {
                Log.w(TAG, "el servidor no implementa /status (${conn.responseCode})")
                return null to null
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val verified = if (json.isNull("verified")) null else json.getBoolean("verified")
            verified to json.optJSONObject("receipt")
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo leer el estado de la subida: ${e.message}")
            null to null
        } finally {
            conn.disconnect()
        }
    }

    // ── Internos ──────────────────────────────────────────────────────────────

    /** A dónde y con qué se habla en un intento. */
    private class Destino(val base: String, val credencial: SeleccionToken.Credencial)

    /** La URL no es del origen de `base_url` (upload-protocol.md §3.1). */
    private class OtroOrigen(message: String) : Exception(message)

    /** El único sitio que pone el token: comprueba el destino antes de conectar. */
    private fun open(destino: Destino, url: String, method: String): HttpURLConnection {
        if (!SeleccionToken.mismoOrigen(destino.base, url) ||
            !SeleccionToken.vale(destino.credencial, url, BuildConfig.DEBUG)
        ) throw OtroOrigen("$method a otro origen")
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            useCaches = false
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT
            readTimeout = READ_TIMEOUT
            setRequestProperty("Tus-Resumable", TUS_VERSION)
            setRequestProperty("Authorization", "Bearer ${destino.credencial.token}")
        }
    }

    /** `Upload-Metadata: clave <valor en base64>, clave <valor en base64>` */
    private fun encodeMetadata(metadata: Map<String, String>): String =
        metadata.entries.joinToString(",") { (key, value) ->
            "$key ${Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)}"
        }

    private fun errorBody(conn: HttpURLConnection): String = try {
        conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200).orEmpty()
    } catch (_: Exception) { "" }

    /**
     * El motivo de un 401/403, o null si [code] es otra cosa.
     *
     * De la cabecera `X-Error-Code` y, si no viene, del `code` del cuerpo JSON
     * (`iam-session.md` §5.7). Un servidor que no mande ninguno de los dos —el
     * stub— da [REJECTION_UNKNOWN]: se sabe que rechazó la credencial, no por qué.
     * Se filtra a `[a-z0-9_]` porque acaba en una línea del protocolo Bluetooth.
     */
    private fun rejection(conn: HttpURLConnection, code: Int, body: String): String? {
        if (code != 401 && code != 403) return null
        val declarado = conn.getHeaderField("X-Error-Code")?.takeIf { it.isNotBlank() }
            ?: runCatching { JSONObject(body).optString("code") }.getOrNull()
        return declarado.orEmpty().trim().lowercase()
            .filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }
            .take(40)
            .ifBlank { REJECTION_UNKNOWN }
    }

    /**
     * Espera entre reintentos, en rodajas y mirando la cancelación.
     *
     * De una tacada, una cancelación pedida durante la espera larga tardaba hasta
     * 30 s en surtir efecto, y desde el teléfono eso se ve como que el botón no
     * hace nada.
     */
    /** Espera mientras dure la pausa, mirando la cancelación cada medio segundo. */
    private fun esperarPausa(enPausa: () -> String?, cancelado: () -> Boolean) {
        try {
            while (enPausa() != null && !cancelado()) Thread.sleep(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun sleep(failures: Int, cancelado: () -> Boolean = { false }) {
        val wait = BACKOFF_MILLIS[minOf(failures - 1, BACKOFF_MILLIS.lastIndex).coerceAtLeast(0)]
        val rodaja = 500L
        var restante = wait
        try {
            while (restante > 0 && !cancelado()) {
                val ahora = minOf(rodaja, restante)
                Thread.sleep(ahora)
                restante -= ahora
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun describe(verified: Boolean?): String = when (verified) {
        true -> "hash confirmado"
        false -> "HASH NO COINCIDE"
        null -> "el servidor no verifica"
    }

    private class UploadException(message: String, val rejection: String? = null) : Exception(message)

    private class OffsetConflict(val serverOffset: Long) :
        Exception("el servidor va por $serverOffset")
}
