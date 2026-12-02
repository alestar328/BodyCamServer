package com.falconone.bodycamserver

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.BatteryManager
import android.util.Log
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcConnection
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineEx
import io.agora.rtc2.SimulcastStreamConfig
import io.agora.rtc2.audio.AudioTrackConfig
import io.agora.rtc2.video.AgoraVideoFrame
import io.agora.rtc2.video.VideoEncoderConfiguration
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val TAG = "DirectoSupervision"

/**
 * Directo de supervisión: un admin mira en el Live Map lo que ve la W1, sin SOS
 * (aeria-contracts/live-view.md §5 y §6).
 *
 * - Lo pide el teléfono por BT v2 con `LIVE_START`, y lo repite en cada latido
 *   mientras el backend mantiene la orden: aquí eso es renovar el temporizador.
 * - Sale por un canal propio, `live_<request_id>`, con una segunda conexión del
 *   mismo motor (`joinChannelEx`). La principal sigue en el canal de grupo para el
 *   PTT y el SOS, y el vídeo de una bodycam allí seguiría significando SOS.
 * - Los fotogramas salen de la vista previa de la grabación por la GPU
 *   ([VistaPreviaGl]): la cámara no se suelta, el anillo y el incidente siguen.
 *   No llevan el rótulo quemado; la evidencia sí.
 * - El audio sale del grabador de la evidencia ([MicrofonoCompartido]): Agora no
 *   abre el micro, que en Android 9 tiene un solo cliente.
 * - Se para solo: al acabar `duration_s` (tope [TOPE_S]), con la batería por encima
 *   de [BATERIA_MAX_DECIMAS], al entrar en SOS o sin red.
 * - El agente lo sabe por un destello azul del LED y un tono corto al empezar y al
 *   acabar (decisión del usuario, 2026-11-20). No tiene que confirmar nada.
 * - No toca [LivestreamService.isStreaming]: en el teléfono eso es SOS.
 *
 * Todo lo que toca el motor va por [hilo]: llamarlo desde un callback del SDK lo
 * bloquea (ver LivestreamService).
 */
object DirectoSupervision {

    /** Flujo grande: HD desde el 2026-12-01 (antes 640x360 a 500 kbps). */
    const val ANCHO = 1280
    const val ALTO = 720
    const val FPS = 12
    const val BITRATE_KBPS = 1500

    /** Flujo pequeño, para la cuadrícula del panel. */
    private const val ANCHO_PEQ = 320
    private const val ALTO_PEQ = 180
    private const val FPS_PEQ = 8
    private const val BITRATE_PEQ_KBPS = 150

    /** El tope que la W1 impone sola, pida lo que pida el teléfono. */
    const val TOPE_S = 900

    /** 50,0 °C en décimas, como lo da `BatteryManager.EXTRA_TEMPERATURE`. */
    const val BATERIA_MAX_DECIMAS = 500

    /** Sin LIVE_OK en este tiempo se da por fallido; el teléfono espera 20 s. */
    private const val ESPERA_UNION_MS = 15_000L

    /** Tanto tiempo sin conexión en el canal del directo = `no_wifi`. */
    private const val SIN_RED_MS = 30_000L

    private const val VIGIA_MS = 200L
    private val ID = Regex("[A-Za-z0-9]+")
    private val CANAL = Regex("[A-Za-z0-9_]+")
    private val TOKEN = Regex("[A-Za-z0-9+/=_-]*")

    /** Lo pone BtServerService: manda una línea al teléfono (o nada si no hay ninguno). */
    @Volatile var enviar: ((String) -> Unit)? = null

    private class Sesion(
        val id: String,
        val canal: String,
        @Volatile var token: String,
        val conexion: RtcConnection,
        val pista: Int,
        /** Pista de audio propia, o -1 sin audio. */
        val pistaAudio: Int,
        @Volatile var finMs: Long,
        val empezadaMs: Long,
        /** Fijo durante todo el directo. Distinto del normal solo en pruebas de debug. */
        val perfil: PerfilDirecto,
    ) {
        @Volatile var oyente: MicrofonoCompartido.Oyente? = null
        @Volatile var audioEmpujado = 0L
        @Volatile var audioRechazado = 0L
        @Volatile var unida = false
        @Volatile var perdidaDesde = 0L
        @Volatile var empujados = 0L
        @Volatile var rechazados = 0L
        @Volatile var volcado = false
    }

    @Volatile private var sesion: Sesion? = null
    private val hilo = Executors.newSingleThreadScheduledExecutor()
    private var vigia: ScheduledFuture<*>? = null
    private var appContext: Context? = null
    private var ticks = 0

    /** Hay un directo pedido (uniéndose o publicando). */
    val enCurso get() = sesion != null

    /** La vista previa solo lee píxeles con un directo ya dentro del canal. */
    val quiereFotogramas get() = sesion?.unida == true

    /** El tamaño al que lee la vista previa: el del directo en curso, si lo hay. */
    internal val perfilActual: PerfilDirecto get() = sesion?.perfil ?: PruebaDirecto.perfil

    /** Fase del destello del LED, que lee [LedSignals]. */
    @Volatile var ledEncendido = false
        private set

    // ── Órdenes del teléfono ─────────────────────────────────────────────────

    /**
     * `LIVE_START:<id>:<duration_s>:<audio 0/1>:<canal>:<token>`. Devuelve la línea
     * que hay que contestar ya, o "" si la respuesta llegará luego (LIVE_OK al
     * entrar en el canal) o si es una renovación.
     */
    fun iniciar(context: Context, raw: String): String {
        val p = raw.split(":", limit = 6)
        val id = p.getOrNull(1).orEmpty()
        if (p.size < 6 || !ID.matches(id)) return fallo(id.ifEmpty { "?" }, "error")
        val segundos = p[2].toIntOrNull()?.takeIf { it > 0 } ?: return fallo(id, "error")
        val audioPedido = p[3] == "1"
        val canal = p[4]
        val token = p[5]
        if (!CANAL.matches(canal) || !TOKEN.matches(token)) return fallo(id, "error")
        if (canal == AGORA_CHANNEL) return fallo(id, "error")   // nunca en el canal de grupo
        val duracionMs = segundos.coerceAtMost(TOPE_S) * 1000L
        appContext = context.applicationContext

        val activa = sesion
        if (activa != null) {
            if (activa.id != id) {
                Log.w(TAG, "LIVE_START $id con ${activa.id} en curso: se rechaza el nuevo")
                return fallo(id, "error")
            }
            // Renovación: el tope cuenta desde el principio, no desde cada latido.
            val tope = activa.empezadaMs + TOPE_S * 1000L
            activa.finMs = minOf(System.currentTimeMillis() + duracionMs, tope)
            if (token != activa.token) {
                activa.token = token
                hilo.execute { renovarToken(activa) }
            }
            return ""
        }

        if (LivestreamService.sosActivo) return fallo(id, "sos")
        if (PreviewController.isActive) return fallo(id, "camera_busy")
        if (temperaturaBateria(context) >= BATERIA_MAX_DECIMAS) return fallo(id, "battery")
        if (RecordingActivity.isHoldingCamera && !RecordingActivity.daFotogramasAlDirecto) {
            // Cámara abierta pero sin vista previa por GPU: no hay de dónde sacar imagen.
            Log.w(TAG, "la captura no tiene la vista previa por GPU: sin directo")
            return fallo(id, "camera_busy")
        }
        val eng = LivestreamService.motor() as? RtcEngineEx ?: return fallo(id, "error")
        if (!LivestreamService.enCanal) return fallo(id, "no_wifi")

        val uid = BodycamIdentity.uidAgora(context)
        hilo.execute { unirse(eng, context.applicationContext, id, canal, token, uid, duracionMs, audioPedido) }
        return ""
    }

    /** `LIVE_STOP:<id>`. Un id que no es el activo no hace nada (ya acabó). */
    fun parar(raw: String): String {
        val id = raw.substringAfter(':', "")
        val activa = sesion
        if (activa == null || activa.id != id) {
            Log.d(TAG, "LIVE_STOP de $id sin directo con ese id: nada que parar")
            return ""
        }
        hilo.execute { terminar(activa, motivo = null) }
        return ""
    }

    /** El SOS manda: lo llama LivestreamService antes de quitarle la cámara al anillo. */
    fun cortarPorSos() {
        val activa = sesion ?: return
        val hecho = java.util.concurrent.CountDownLatch(1)
        hilo.execute {
            try { terminar(activa, "sos") } finally { hecho.countDown() }
        }
        hecho.await(3, TimeUnit.SECONDS)
    }

    // ── Fotogramas ───────────────────────────────────────────────────────────

    /** Lo llama la vista previa por GPU, en su hilo, con el RGBA del tamaño de [p]. */
    internal fun fotograma(rgba: ByteArray, p: PerfilDirecto, sensorOrientation: Int) {
        val activa = sesion ?: return
        if (!activa.unida || p != activa.perfil) return
        val eng = LivestreamService.motor() as? RtcEngineEx ?: return
        // La misma vuelta que le da RecordingActivity a la vista previa (sensor + 90).
        val giro = (sensorOrientation + 90) % 360
        val frame = AgoraVideoFrame().apply {
            format = AgoraVideoFrame.FORMAT_RGBA
            stride = p.ancho
            height = p.alto
            buf = rgba
            rotation = giro
            timeStamp = System.currentTimeMillis()
        }
        val ok = try { eng.pushExternalVideoFrameById(frame, activa.pista) == 0 } catch (_: Exception) { false }
        if (ok) activa.empujados++ else activa.rechazados++
        if (BuildConfig.DEBUG && !activa.volcado) {
            activa.volcado = true
            volcarFotograma(rgba, p, giro)
        }
    }

    // ── Motor (todo en [hilo]) ───────────────────────────────────────────────

    private fun unirse(eng: RtcEngineEx, ctx: Context, id: String, canal: String, token: String, uid: Int,
                       duracionMs: Long, audioPedido: Boolean) {
        if (sesion != null) return
        try {
            // El vídeo del motor tiene que estar encendido para publicar una pista
            // propia, pero la cámara de Agora no: es del anillo (el SOS la enciende).
            eng.enableVideo()
            eng.enableLocalVideo(false)
            val pista = eng.createCustomVideoTrack()
            if (pista < 0) {
                Log.e(TAG, "createCustomVideoTrack: $pista")
                enviar?.invoke(fallo(id, "error"))
                return
            }
            // El audio no lo captura Agora: el micro es del grabador de la evidencia, que
            // lo reparte por MicrofonoCompartido (Android 9 no admite dos clientes).
            val pistaAudio = if (audioPedido) eng.createCustomAudioTrack(
                Constants.AudioTrackType.AUDIO_TRACK_MIXABLE,
                AudioTrackConfig().apply { enableLocalPlayback = false },
            ) else -1
            if (audioPedido && pistaAudio < 0) Log.w(TAG, "createCustomAudioTrack: $pistaAudio, sale sin audio")
            val conexion = RtcConnection(canal, uid)
            val ahora = System.currentTimeMillis()
            val nueva = Sesion(id, canal, token, conexion, pista, pistaAudio, ahora + duracionMs, ahora,
                PruebaDirecto.perfil)
            sesion = nueva

            val opciones = ChannelMediaOptions().apply {
                channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
                clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                publishCameraTrack = false
                publishMicrophoneTrack = false
                publishCustomAudioTrack = pistaAudio >= 0
                if (pistaAudio >= 0) publishCustomAudioTrackId = pistaAudio
                publishCustomVideoTrack = true
                customVideoTrackId = pista
                autoSubscribeAudio = false
                autoSubscribeVideo = false
            }
            // El cifrado: el SDK 4.3.0 no tiene enableEncryptionEx. La clave semanal
            // se puso en el motor al entrar al canal de grupo (LivestreamService.entrar)
            // y vale también para las conexiones Ex que se unen después.
            val r = eng.joinChannelEx(token.ifEmpty { null }, conexion, opciones, manejador(nueva))
            Log.i(TAG, "directo $id → $canal como uid $uid, ${duracionMs / 1000} s, audio: ${pistaAudio >= 0}, " +
                "cifrado: ${AgoraCredenciales.claveVigente()?.keyId ?: "no"}, token: ${token.isNotEmpty()} (join=$r)")
            if (r < 0) {
                terminar(nueva, "error", yaFallo = true)
                return
            }
            eng.setVideoEncoderConfigurationEx(
                VideoEncoderConfiguration(
                    VideoEncoderConfiguration.VideoDimensions(nueva.perfil.ancho, nueva.perfil.alto),
                    if (nueva.perfil.fpsCodificador == 10) VideoEncoderConfiguration.FRAME_RATE.FRAME_RATE_FPS_10
                    else VideoEncoderConfiguration.FRAME_RATE.FRAME_RATE_FPS_15,
                    nueva.perfil.kbps,
                    VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_ADAPTIVE,
                ),
                conexion,
            )
            val peq = SimulcastStreamConfig(
                VideoEncoderConfiguration.VideoDimensions(ANCHO_PEQ, ALTO_PEQ), BITRATE_PEQ_KBPS, FPS_PEQ)
            val rd = eng.setDualStreamModeEx(Constants.SimulcastStreamMode.ENABLE_SIMULCAST_STREAM, peq, conexion)
            if (rd < 0) Log.w(TAG, "flujo pequeño no disponible: $rd")

            // El anillo es de donde salen los fotogramas. Normalmente ya está armado
            // (la unidad lo arma al abrir); si no lo está y nada le quita la cámara, se arma.
            if (!RecordingActivity.isHoldingCamera && !LivestreamService.isMicEnabled) {
                Log.i(TAG, "el anillo no estaba armado: se arma para tener imagen")
                RecordingActivity.arm(ctx)
            }
            arrancarVigia()
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo entrar al directo: ${e.message}")
            sesion?.let { terminar(it, "error", yaFallo = true) } ?: enviar?.invoke(fallo(id, "error"))
        }
    }

    private fun manejador(s: Sesion) = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            if (sesion !== s) return
            s.unida = true
            s.perdidaDesde = 0L
            Log.i(TAG, "directo ${s.id} publicando en $channel ($elapsed ms)")
            Log.i(TAG, "→ LIVE_OK:${s.id}")
            enviar?.invoke("LIVE_OK:${s.id}\n")
            if (s.pistaAudio >= 0) escucharMicro(s)
            PttTones.directoEmpieza()
            LedSignals.refresh()
        }

        override fun onConnectionStateChanged(state: Int, reason: Int) {
            if (sesion !== s) return
            when (state) {
                Constants.CONNECTION_STATE_CONNECTED -> s.perdidaDesde = 0L
                Constants.CONNECTION_STATE_RECONNECTING, Constants.CONNECTION_STATE_DISCONNECTED ->
                    if (s.perdidaDesde == 0L) s.perdidaDesde = System.currentTimeMillis()
                Constants.CONNECTION_STATE_FAILED -> {
                    Log.e(TAG, "directo ${s.id}: conexión fallida (motivo $reason)")
                    hilo.execute { terminar(s, if (reason == Constants.CONNECTION_CHANGED_INVALID_TOKEN ||
                        reason == Constants.CONNECTION_CHANGED_TOKEN_EXPIRED) "error" else "no_wifi") }
                }
            }
        }

        override fun onEncryptionError(errorType: Int) {
            Log.e(TAG, "directo ${s.id}: error de cifrado $errorType")
        }

        override fun onError(err: Int) {
            Log.e(TAG, "directo ${s.id}: error de Agora $err")
        }

        override fun onLocalVideoStats(source: Constants.VideoSourceType?, stats: LocalVideoStats?) {
            stats ?: return
            // Todas las muestras, para las pruebas de calidad. La línea de abajo solo
            // sale si el aviso coincide con su tick.
            if (BuildConfig.DEBUG) Log.i(TAG, "stats ${s.id} perfil=${s.perfil.nombre} " +
                "captura=${stats.captureFrameWidth}x${stats.captureFrameHeight}@${stats.captureFrameRate} " +
                "regulada=${stats.regulatedCaptureFrameWidth}x${stats.regulatedCaptureFrameHeight}@${stats.regulatedCaptureFrameRate} " +
                "codificada=${stats.encodedFrameWidth}x${stats.encodedFrameHeight}@${stats.encoderOutputFrameRate} " +
                "envio_fps=${stats.sentFrameRate} envio_kbps=${stats.sentBitrate} codif_kbps=${stats.encodedBitrate} " +
                "objetivo=${stats.targetBitrate}kbps@${stats.targetFrameRate} adaptacion=${stats.qualityAdaptIndication} " +
                "perdida=${stats.txPacketLossRate}% hw=${stats.hwEncoderAccelerating} codec=${stats.codecType} " +
                "dual=${stats.dualStreamEnabled} bateria=${appContext?.let { temperaturaBateria(it) }} " +
                "empujados=${s.empujados} rechazados=${s.rechazados}")
            if (ticks % 50 == 0) Log.d(TAG, "directo ${s.id}: ${stats.encoderOutputFrameRate} fps, " +
                "${stats.sentBitrate} kbps, ${stats.encodedFrameWidth}x${stats.encodedFrameHeight}, " +
                "empujados ${s.empujados}, rechazados ${s.rechazados}")
        }
    }

    /**
     * El audio del directo: lo que ya lee el grabador de la evidencia. Si el anillo
     * no está armado (un PTT se ha llevado el micro), el directo sigue y el audio
     * vuelve solo cuando el grabador vuelve a leer.
     */
    private fun escucharMicro(s: Sesion) {
        val o = MicrofonoCompartido.Oyente { bytes, n, _ ->
            if (sesion !== s || !s.unida) return@Oyente
            val eng = LivestreamService.motor() ?: return@Oyente
            val r = eng.pushExternalAudioFrame(bytes.copyOf(n), System.currentTimeMillis(),
                MicrofonoCompartido.HZ, MicrofonoCompartido.CANALES,
                Constants.BytesPerSample.TWO_BYTES_PER_SAMPLE, s.pistaAudio)
            if (r == 0) s.audioEmpujado++ else s.audioRechazado++
        }
        s.oyente = o
        MicrofonoCompartido.escuchar(o)
        Log.i(TAG, "directo ${s.id}: audio del micro compartido (grabador leyendo: ${MicrofonoCompartido.activo})")
    }

    private fun renovarToken(s: Sesion) {
        if (sesion !== s) return
        val eng = LivestreamService.motor() as? RtcEngineEx ?: return
        val r = eng.updateChannelMediaOptionsEx(ChannelMediaOptions().apply { token = s.token }, s.conexion)
        Log.i(TAG, "directo ${s.id}: token renovado ($r)")
    }

    private fun arrancarVigia() {
        vigia?.cancel(false)
        ticks = 0
        vigia = hilo.scheduleWithFixedDelay(::vigilar, VIGIA_MS, VIGIA_MS, TimeUnit.MILLISECONDS)
    }

    private fun vigilar() {
        val s = sesion ?: return
        ticks++
        // Destello azul: 200 ms de cada 2 s. Solo con el directo ya en el aire.
        val encender = s.unida && ticks % 10 == 0
        if (encender != ledEncendido) {
            ledEncendido = encender
            LedSignals.refresh()
        }
        val ahora = System.currentTimeMillis()
        val motivo = when {
            LivestreamService.sosActivo -> "sos"
            ahora >= s.finMs -> "timeout"
            !s.unida && ahora - s.empezadaMs > ESPERA_UNION_MS -> "no_wifi"
            s.perdidaDesde != 0L && ahora - s.perdidaDesde > SIN_RED_MS -> "no_wifi"
            ticks % 25 == 0 && appContext?.let { temperaturaBateria(it) >= BATERIA_MAX_DECIMAS } == true -> "battery"
            else -> null
        } ?: return
        terminar(s, motivo, yaFallo = !s.unida)
    }

    /**
     * Sale del canal del directo y lo deja todo como estaba. [motivo] null = lo ha
     * parado el teléfono (no se le contesta nada). [yaFallo]: no llegó a publicar,
     * así que es LIVE_FAIL y no LIVE_ENDED.
     */
    private fun terminar(s: Sesion, motivo: String?, yaFallo: Boolean = false) {
        if (sesion !== s) return
        sesion = null
        vigia?.cancel(false)
        vigia = null
        ledEncendido = false
        val estuvoEnElAire = s.unida
        s.unida = false
        s.oyente?.let { MicrofonoCompartido.dejar(it) }
        s.oyente = null
        val eng = LivestreamService.motor() as? RtcEngineEx
        try {
            eng?.leaveChannelEx(s.conexion)
            eng?.destroyCustomVideoTrack(s.pista)
            if (s.pistaAudio >= 0) eng?.destroyCustomAudioTrack(s.pistaAudio)
            // Sin SOS nadie más usa el vídeo del motor: se apaga como lo deja el SOS.
            if (!LivestreamService.sosActivo) eng?.disableVideo()
        } catch (e: Exception) {
            Log.w(TAG, "al salir del directo: ${e.message}")
        }
        val segundos = (System.currentTimeMillis() - s.empezadaMs) / 1000
        Log.i(TAG, "directo ${s.id} terminado (${motivo ?: "stopped"}) tras $segundos s, " +
            "${s.empujados} fotogramas, ${s.rechazados} rechazados, " +
            "audio ${s.audioEmpujado} bloques, ${s.audioRechazado} rechazados")
        if (motivo != null) {
            Log.i(TAG, "→ ${if (yaFallo) "LIVE_FAIL" else "LIVE_ENDED"}:${s.id}:$motivo")
            enviar?.invoke(if (yaFallo) fallo(s.id, motivo) else "LIVE_ENDED:${s.id}:$motivo\n")
        }
        if (estuvoEnElAire) PttTones.directoTermina()
        LedSignals.refresh()
    }

    /**
     * Debug: inyecta una línea LIVE_* como si llegara del teléfono, para probar sin él.
     * `adb shell am broadcast -a com.falconone.bodycamserver.DIRECTO_PRUEBA --es linea "LIVE_START:p1:60:1:live_p1:"`
     * Las respuestas solo van al log (y al teléfono, si hay uno conectado).
     */
    fun registrarPrueba(context: Context) {
        val receptor = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val linea = i.getStringExtra("linea") ?: return
                val r = if (linea.startsWith("LIVE_STOP:")) parar(linea) else iniciar(c, linea)
                if (r.isNotEmpty()) Log.i(TAG, "prueba → ${r.trim()}")
            }
        }
        context.registerReceiver(receptor, IntentFilter("com.falconone.bodycamserver.DIRECTO_PRUEBA"))
    }

    private fun fallo(id: String, motivo: String): String {
        Log.w(TAG, "LIVE_FAIL $id: $motivo")
        return "LIVE_FAIL:$id:$motivo\n"
    }

    private fun temperaturaBateria(context: Context): Int =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1

    /** Debug: el primer fotograma de cada directo, girado como sale, para comprobar la orientación. */
    private fun volcarFotograma(rgba: ByteArray, p: PerfilDirecto, giro: Int) {
        val ctx = appContext ?: return
        try {
            val bmp = Bitmap.createBitmap(p.ancho, p.alto, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
            val girado = Bitmap.createBitmap(bmp, 0, 0, p.ancho, p.alto, Matrix().apply { postRotate(giro.toFloat()) }, false)
            val dir = File(ctx.getExternalFilesDir(null), "directo").apply { mkdirs() }
            File(dir, "primer_fotograma.png").outputStream().use { girado.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (e: Exception) {
            Log.w(TAG, "volcado del fotograma: ${e.message}")
        }
    }
}
