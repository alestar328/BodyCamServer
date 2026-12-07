package com.falconone.bodycamserver

// Comandos que recibe la bodycam desde el teléfono
object Cmd {
    const val REC_START    = "REC_START"
    const val REC_STOP     = "REC_STOP"
    const val PHOTO        = "PHOTO"
    const val STATUS       = "STATUS"
    const val IR_ON        = "IR_ON"
    const val IR_OFF       = "IR_OFF"
    const val LED          = "LED"          // LED:7  (valor 0-10 según W1-4G doc)
    const val GPS_ON       = "GPS_ON"
    const val GPS_OFF      = "GPS_OFF"
    const val TORCH_ON     = "TORCH_ON"
    const val TORCH_OFF    = "TORCH_OFF"
    const val PING         = "PING"
    const val STREAM_START = "STREAM_START" // inicia livestream Agora (requiere WiFi)
    const val STREAM_STOP  = "STREAM_STOP"  // detiene livestream Agora
    const val PREVIEW_START = "PREVIEW_START" // visor remoto: frames JPEG en GET /preview (WiFi)
    const val PREVIEW_STOP  = "PREVIEW_STOP"
    // Llave de un solo uso de GET /preview/stream?token=. Solo con canal cifrado.
    const val PREVIEW_TOKEN = "PREVIEW_TOKEN"
    // Fotos y vídeos del modelo anterior en claro: LEGACY:[{name,bytes,type,sealed}]
    const val LEGACY_LIST   = "LEGACY_LIST"
    const val SERVICE_START = "SERVICE_START" // arma la grabación continua (anillo pre-evento)
    const val SERVICE_STOP  = "SERVICE_STOP"  // desarma y descarta el anillo
    const val PHONE_UID     = "PHONE_UID"     // PHONE_UID:<uid sin signo> — no sonar el PTT del propio teléfono (TOR 186/93), solo v2
    const val REC_PROFILE   = "REC_PROFILE"   // REC_PROFILE:1080p|720p — perfil elegido en Nexus (TOR 1), solo v2
    // Login de la W1 (TOR 124/150, transport.md §4.5). Solo v2.
    const val LOGIN_START   = "LOGIN_START"   // → LOGIN_SHOWN:<s> | LOGIN_NOT_NEEDED:<s> | LOGIN_FAIL:<motivo>
    const val LOGIN_CODE    = "LOGIN_CODE"    // LOGIN_CODE:<6 dígitos> → LOGIN_OK:<s> | LOGIN_FAIL:<motivo>
    const val LOGOUT        = "LOGOUT"        // → LOGOUT_OK
    const val SOS_TONE      = "SOS_TONE"      // SOS_TONE:OFF|LOW|HIGH — volumen del pitido al entrar en SOS

    // ── Subida de evidencia ───────────────────────────────────────────────────
    // La reanudación no se rinde nunca (ver UploadCancel): estos tres son la
    // puerta de salida de ese bucle desde el teléfono.
    const val UPLOAD_LIST   = "UPLOAD_LIST"   // qué hay pendiente, entregado o cancelado
    const val UPLOAD_CANCEL = "UPLOAD_CANCEL" // UPLOAD_CANCEL:INC_000032 — corta y no reintenta
    const val UPLOAD_RESUME = "UPLOAD_RESUME" // UPLOAD_RESUME:INC_000032 — lo devuelve a la cola

    // ── Transcripción (docs/TRANSCRIPT-FORMAT.md §7) ──────────────────────────
    // El agente la lee en el teléfono: la pantalla de la unidad no da para texto.
    const val TRANSCRIPT    = "TRANSCRIPT"    // TRANSCRIPT:INC_000032 — el JSON en una línea

    // ── Directo de supervisión (aeria-contracts/live-view.md §5) ──────────────
    // Respuestas: LIVE_OK:<id>, LIVE_FAIL:<id>:<motivo>, LIVE_ENDED:<id>:<motivo>.
    const val LIVE_START    = "LIVE_START"    // LIVE_START:<id>:<s>:<audio 0/1>:<canal>:<token>
    const val LIVE_STOP     = "LIVE_STOP"     // LIVE_STOP:<id>
}

const val FILE_SERVER_PORT = 8080

// Debounce compartido entre sideKeyReceiver y onKeyDown para evitar doble disparo
object ButtonDebounce {
    @Volatile private var lastMs = 0L
    fun tryAcquire(): Boolean {
        val now = System.currentTimeMillis()
        return if (now - lastMs > 300) { lastMs = now; true } else false
    }
}

// Notificaciones no solicitadas que envía la bodycam al pulsar botones físicos
object Ntf {
    const val REC_START    = "BTN_REC_START\n"
    const val REC_STOP     = "BTN_REC_STOP\n"
    const val STREAM_START = "BTN_STREAM_START\n"
    const val STREAM_STOP  = "BTN_STREAM_STOP\n"
    // El PTT es un conmutador, no un mantener-para-hablar: el firmware solo avisa
    // al soltar el botón. Por eso lleva estado, como REC y STREAM, en vez del
    // antiguo BTN_PTT suelto que no decía si el micro quedaba abierto o cerrado.
    const val PTT_ON       = "BTN_PTT_ON\n"
    const val PTT_OFF      = "BTN_PTT_OFF\n"

    /** Hay transcripción nueva: el teléfono la pide con TRANSCRIPT:<id>. */
    fun transcriptReady(incidentId: String) = "TRANSCRIPT_READY:$incidentId\n"

    /** Posición de la W1 para su SOS (TOR 92), detrás de BTN_STREAM_START; solo v2. */
    fun sosPos(gpsJson: String) = "SOS_POS:$gpsJson\n"

    /** La sesión del login cumplió sus 12 h (transport.md §4.5). La grabación sigue. */
    const val LOGIN_EXPIRED = "LOGIN_EXPIRED\n"

    /**
     * El backend ha rechazado la credencial con la que se subía un incidente.
     * [motivo] es el `code` de iam-session.md §5.7, o `unauthorized` si no vino.
     */
    fun uploadRejected(incidentId: String, motivo: String) = "UPLOAD_REJECTED:$incidentId:$motivo\n"

    /**
     * Cómo va una subida, sin que el teléfono pregunte (2026-12-02):
     * `UPLOAD_PROGRESS:INC_000032:45:uploading` o `…:retrying:network`. El motivo
     * solo va cuando lo hay. Se manda en cada cambio de estado y cada 5 % al subir.
     */
    fun uploadProgress(e: ProgresoSubida.Estado) =
        "UPLOAD_PROGRESS:${e.id}:${e.porcentaje}:${e.situacion.wire}${if (e.motivo.isNotEmpty()) ":${e.motivo}" else ""}\n"
}

// Respuestas que envía la bodycam al teléfono
object Rsp {
    fun ok(cmd: String) = "OK:$cmd\n"
    /** Respuestas a REC_PROFILE (TOR 1, transport.md). */
    fun perfilOk(perfil: String) = "REC_PROFILE_OK:$perfil\n"
    fun perfilFallo(motivo: String) = "REC_PROFILE_FAIL:$motivo\n"
    /** Respuestas a PHONE_UID (TOR 186/93, transport.md §4.3). */
    fun uidTelefonoOk(uid: String) = "PHONE_UID_OK:$uid\n"
    fun uidTelefonoFallo(motivo: String) = "PHONE_UID_FAIL:$motivo\n"

    /**
     * uid de Agora escrito sin signo (como lo manda el teléfono) al Int de Agora, o
     * null si no es un número de 1 a 4294967295.
     */
    fun uidSinSigno(texto: String): Int? =
        texto.toLongOrNull()?.takeIf { it in 1L..0xFFFF_FFFFL }?.toInt()
    fun error(msg: String) = "ERROR:$msg\n"

    /**
     * El JSON de la transcripción en una sola línea. Va en claro dentro de la línea:
     * el teléfono no puede abrir FEVD, así que aquí protege el canal cifrado (§7).
     */
    fun transcript(incidentId: String, json: String) =
        "TRANSCRIPT:$incidentId:${json.replace("\n", "")}\n"

    /** Con el id, para que el teléfono sepa cuál de las que pidió seguidas falló. */
    fun transcriptError(incidentId: String, motivo: String) =
        "TRANSCRIPT_ERROR:$incidentId:$motivo\n"
    fun pong() = "PONG\n"
    /** Respuesta a LEGACY_LIST: [json] es el array de LegacyEvidence.listJson. */
    fun legacy(json: String) = "LEGACY:$json\n"
    // stream_uid es el numero de ESTA unidad en Agora: el telefono lo usa para
    // distinguir su propia bodycam de la de otros agentes.
    /**
     * Estado de subida de cada incidente de la unidad.
     *
     * Un array y no un objeto por id: el teléfono lo pinta como lista y así
     * conserva el orden en el que la unidad los tiene. `pending` es lo que
     * queda por entregar y no está cancelado — es decir, lo único sobre lo que
     * tiene sentido ofrecer un botón de cancelar. `rejected` es el motivo si el
     * último intento lo rechazó el backend por la credencial, y "" si no.
     */
    fun uploads(items: List<Triple<String, Boolean, Boolean>>): String {
        val cuerpo = items.joinToString(",") { (id, entregado, cancelado) ->
            """{"id":"$id","delivered":$entregado,"cancelled":$cancelado,""" +
                """"pending":${!entregado && !cancelado},""" +
                """"rejected":"${UploadService.rejection(id).orEmpty()}",""" +
                // Para que el teléfono sepa qué transcripciones pedir al reconectar.
                """"transcript":"${Transcriber.estado(id).wire}",""" +
                // La subida en curso o el último resultado de esta sesión (2026-12-02).
                progresoDe(id)
        }
        return "UPLOADS:[$cuerpo]\n"
    }

    /**
     * Cierre de cada entrada de `UPLOADS`: `"upload_state"` es "" si esta sesión de la
     * app no ha intentado subirlo, o el último estado (`closing`, `uploading`, `retrying`,
     * `paused`, `waiting_charge`, `delivered`, `cancelled`, `rejected`, `failed`); `"progress"`, el %
     * del vídeo (0 sin dato), y `"upload_error"`, el motivo corto o "". Aditivo.
     */
    internal fun progresoDe(id: String, e: ProgresoSubida.Estado? = ProgresoSubida.actual): String {
        val mio = e?.takeIf { it.id == id }
        return """"upload_state":"${mio?.situacion?.wire.orEmpty()}",""" +
            """"progress":${mio?.porcentaje ?: 0},""" +
            """"upload_error":"${mio?.motivo.orEmpty()}"}"""
    }

    // unit_id: las líneas de incidente (UPLOAD_LIST, TRANSCRIPT*) solo llevan INC_xxx,
    // que se repite en cada unidad. Con esto el teléfono sabe de qué W1 son sin
    // depender del emparejamiento autenticado, que la W1 del piloto no hace.
    // gps: el objeto ya formado (PosicionGnss.paraStatus) o null para no mandarlo.
    // Solo por el canal cifrado v2: lo decide quien llama (aeria-contracts/presence.md).
    // health: igual, ya formado (SaludUnidad.paraStatus) y solo por v2 (presence.md,
    // «Bodycam health», TOR 110).
    fun status(recording: Boolean, battery: Int, storage: Long, wifi: Boolean, api: Boolean, ip: String, streaming: Boolean, preview: Boolean, armed: Boolean, captureState: String, ptt: Boolean, streamUid: Int, unitId: String, gps: String? = null, health: String? = null, postRollS: Int = 0, login: String? = null, loginS: Long? = null) =
        "STATUS:{\"recording\":$recording,\"battery\":$battery,\"storage_mb\":$storage,\"wifi\":$wifi,\"api\":$api,\"file_server_ip\":\"$ip\",\"file_server_port\":$FILE_SERVER_PORT,\"streaming\":$streaming,\"stream_uid\":$streamUid,\"stream_channel\":\"$AGORA_CHANNEL\",\"preview\":$preview,\"armed\":$armed,\"capture_state\":\"$captureState\",\"ptt\":$ptt,\"unit_id\":\"$unitId\"${gps?.let { ",\"gps\":$it" }.orEmpty()}${health?.let { ",\"health\":$it" }.orEmpty()}${if (postRollS > 0) ",\"post_roll_s\":$postRollS" else ""}${login?.let { ",\"login\":\"$it\"" }.orEmpty()}${if (login == "ok" && loginS != null) ",\"login_s\":$loginS" else ""}}\n"
}
