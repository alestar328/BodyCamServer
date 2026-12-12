package com.falconone.bodycamserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import java.io.File
import java.util.Locale

private const val TAG = "FalconCamera"

/** Margen para contestar a "Send to the server?" antes de dar por hecho que no. */
private const val PROMPT_TIMEOUT_MILLIS = 30_000L

/**
 * Ventana en la que se descarta el rebote del botón que acaba de parar la
 * grabación. Ver [RecordingActivity.ignoreRecordKey].
 */
private const val PROMPT_GUARD_MILLIS = 1_500L

/** Estados de la captura. Ver [RecordingActivity]. */
enum class CaptureState { IDLE, ARMED, RECORDING }

/**
 * Superficie de captura de la bodycam: grabación continua con pre-roll.
 *
 *     IDLE ──arm()──> ARMED ──start()──> RECORDING
 *                       ^                    │
 *                       └────── stop() ──────┘
 *
 * En ARMED la cámara está abierta y el grabador rota segmentos sobre el anillo
 * de [EvidenceStore], que se va autodescartando: la unidad "recuerda" los últimos
 * [EvidenceStore.PRE_ROLL_MILLIS] sin guardar nada permanente. Al pulsar grabar, los
 * segmentos que cubren el pre-roll se promueven al incidente (un renameTo, sin
 * copiar bytes) y a partir de ahí cada segmento sellado va directo al incidente.
 *
 * Al detener se vuelve a ARMED, no a IDLE. Es deliberado: el momento más probable
 * para un segundo incidente es justo después del primero, y volver a IDLE dejaría
 * al agente sin pre-roll exactamente entonces.
 *
 * Sigue siendo una Activity porque este HAL exige una surface de app en primer
 * plano; una sesión de Camera2 desde un Service no era fiable en este dispositivo.
 * La UI que va encima del preview (contador, capa de reposo, pregunta de envío)
 * vive en [RecordingOverlay]; aquí solo se publica su estado.
 */
class RecordingActivity : ComponentActivity() {

    companion object {
        const val ACTION_STOP    = "com.falconone.STOP_RECORDING"   // cierra el incidente
        const val ACTION_DISARM  = "com.falconone.DISARM"           // apaga el servicio entero
        const val ACTION_REC     = "com.falconone.START_RECORDING"  // inicia incidente estando armado
        /** El perfil de grabación cambió (TOR 1): si está armado sin grabar, se rearma con él. */
        const val ACTION_PERFIL  = "com.falconone.RECORDING_PROFILE"

        /**
         * Post-grabación (TOR 91): al parar se sigue grabando esto. 0 desde el 8-dic-2026,
         * por decisión del usuario: parar termina ya y la pregunta sale enseguida. Se
         * deja la constante (y todo el mecanismo) porque la TOR 91 pide ≥60 s y la PNP
         * puede exigirlo: volver a 30_000 lo reactiva tal cual estaba.
         */
        const val POST_ROLL_MILLIS = 0L

        /**
         * Texto del contador. En la post-grabación (TOR 91) la parada ya se pulsó: en
         * vez del tiempo grabado, cuánto falta para cerrar, para que el agente no crea
         * que no paró.
         */
        internal fun textoContador(totalS: Long, postRollS: Int): String =
            if (postRollS > 0) String.format(Locale.US, "■ STOP IN %ds", postRollS)
            else String.format(Locale.US, "● REC  %02d:%02d:%02d", totalS / 3600, (totalS / 60) % 60, totalS % 60)

        /** Fin de la post-grabación en curso (elapsedRealtime), o 0 si no hay. */
        @Volatile private var postRollHastaMs = 0L

        /**
         * Segundos que faltan para sellar, o 0. Con más de 0, el STATUS dice
         * `recording: false` y `post_roll_s` (transport.md §4.4): la parada ya se pulsó.
         */
        fun postRollRestanteS(): Int {
            val hasta = postRollHastaMs
            if (hasta == 0L) return 0
            val ms = hasta - SystemClock.elapsedRealtime()
            return if (ms <= 0) 1 else ((ms + 999) / 1000).toInt()
        }

        /** Solo aviso de repintado para MainActivity. Separado de ACTION_STOP a
         *  propósito: si viajara en ACTION_STOP, nuestro propio receptor lo
         *  leería como una orden de detener. */
        const val ACTION_STATE_CHANGED = "com.falconone.CAPTURE_STATE"

        private const val EXTRA_RECORD_NOW = "record_now"
        private const val EXTRA_ASK_UPLOAD = "ask_upload"

        @Volatile var state: CaptureState = CaptureState.IDLE
            private set

        /** La captura puede dar fotogramas al directo (vista previa por GPU montada). */
        @Volatile var daFotogramasAlDirecto = false
            private set

        /** Para los llamantes que solo distinguen "grabando o no": botones
         *  físicos, comandos BT, livestream, visor, linterna y foto. */
        val isRecording get() = state == CaptureState.RECORDING

        /** ARMED también ocupa la cámara, aunque no haya incidente en curso. */
        val isHoldingCamera get() = state != CaptureState.IDLE

        /** El teléfono pidió el servicio continuo; al cerrar un incidente se vuelve a ARMED. */
        @Volatile var serviceRequested = false
            private set

        /** Último fallo de captura, para que la UI no muestre un estado sano cuando no lo está. */
        @Volatile var lastError: String? = null
            private set

        /**
         * La unidad está esperando respuesta a "Send to the server?".
         *
         * Es un estado propio, y no simplemente "no grabando": entre la parada y
         * la respuesta `isRecording` ya vale false, y los botones físicos leían
         * eso como "empieza otra grabación".
         */
        @Volatile var isAwaitingUploadAnswer = false
            private set

        @Volatile private var promptOpenedAt = 0L

        /**
         * ¿Hay que descartar esta pulsación del botón de grabar?
         *
         * Cierto durante los primeros [PROMPT_GUARD_MILLIS] con la pregunta
         * abierta: esa ventana es el rebote del mismo botón que acaba de parar.
         * `ButtonDebounce` no lo caza porque `grabador.parar()` bloquea el
         * hilo principal más que sus 300 ms. Pasada la ventana, una pulsación
         * deliberada sí vale y cuenta como "no enviar" (ver [onNewIntent]).
         */
        fun ignoreRecordKey(): Boolean =
            isAwaitingUploadAnswer &&
            SystemClock.elapsedRealtime() - promptOpenedAt < PROMPT_GUARD_MILLIS

        @Volatile private var monitorJpeg: ByteArray? = null

        /** Frame para el monitor remoto del teléfono. Disponible también en
         *  ARMED: se puede encuadrar antes de que haya incidente. */
        fun latestJpeg(): ByteArray? = if (isHoldingCamera) monitorJpeg else null

        // ── Visor remoto desde la GPU (8-dic-2026) ───────────────────────────
        // El monitor copiaba el TextureView, y con la pantalla de la W1 dormida (o
        // la activity tapada) el TextureView no se repinta: el teléfono veía una
        // imagen fija. Mientras alguien mira /preview/stream, los fotogramas salen
        // de VistaPreviaGl, que recibe la cámara aunque la pantalla esté apagada.

        @Volatile private var visorHastaMs = 0L
        @Volatile private var visorCodificando = false
        @Volatile private var visorUltimoMs = 0L
        private val visorHilo = java.util.concurrent.Executors.newSingleThreadExecutor()

        /** Lo llama el servidor del visor en cada vuelta: alguien está mirando. */
        fun pideVisor() { visorHastaMs = SystemClock.elapsedRealtime() + VISOR_GRACIA_MS }
        fun visorActivo(): Boolean = SystemClock.elapsedRealtime() < visorHastaMs

        /** Cada cuánto se codifica un JPEG para el visor (~10 fps). */
        const val VISOR_FRAME_MILLIS = 100L
        private const val VISOR_GRACIA_MS = 2_000L

        /**
         * Giro del JPEG del visor sobre la orientación del sensor. El directo manda
         * sensor+90 como metadato y el panel de Nexus aún le suma 90 para verlo
         * derecho (giro-directo del 1-dic); aquí se aplica ya todo en la imagen.
         * NO TOCAR (9-dic-2026): probado por el usuario, sale girado y lo corrige el
         * MÓVIL al pintarlo (90° a la derecha), como el directo en el panel (1-dic).
         * Cambiarlo aquí lo giraría dos veces.
         */
        internal const val VISOR_GIRO_EXTRA = 180

        /**
         * Giro de la vista previa en pantalla sobre el del sensor. Era 90 con las
         * activities en landscape, donde la ventana ya va girada +90° respecto al
         * panel: 180° en total. Desde el 9-dic la ventana va en la orientación del
         * sistema (nosensor), así que el mismo resultado en el panel pide 90° más.
         * SIN VERIFICAR en la W1: si la vista previa sale cabeza abajo, este número
         * pasa a 0. No afecta al vídeo grabado, al directo ni al visor (sensor).
         */
        internal const val PREVIEW_GIRO_EXTRA = 180

        internal fun giroPreview(sensorDegrees: Int): Int = (sensorDegrees + PREVIEW_GIRO_EXTRA) % 360

        internal enum class Toque { PREGUNTA, CERRAR_AVISO, DESPERTAR, CARRUSEL }

        /** A dónde va un toque en la pantalla de grabación. */
        internal fun destinoDelToque(hayPregunta: Boolean, hayAviso: Boolean, despierta: Boolean): Toque = when {
            hayPregunta -> Toque.PREGUNTA
            hayAviso -> Toque.CERRAR_AVISO
            !despierta -> Toque.DESPERTAR
            else -> Toque.CARRUSEL
        }

        /**
         * Un fotograma RGBA de la GPU al JPEG del visor. Descarta si el anterior aún se
         * está codificando o si no toca: nunca frena el hilo de la GPU.
         */
        internal fun fotogramaParaVisor(rgba: ByteArray, ancho: Int, alto: Int, sensorOrientation: Int) {
            val ahora = SystemClock.elapsedRealtime()
            if (visorCodificando || ahora - visorUltimoMs < VISOR_FRAME_MILLIS) return
            visorCodificando = true
            visorUltimoMs = ahora
            val copia = rgba.copyOf(ancho * alto * 4)   // el búfer lo reutiliza la GPU
            visorHilo.execute {
                try {
                    monitorJpeg = jpegDelVisor(copia, ancho, alto, (sensorOrientation + VISOR_GIRO_EXTRA) % 360)
                } catch (e: Exception) {
                    Log.w(TAG, "visor: fotograma no codificado: ${e.message}")
                } finally {
                    visorCodificando = false
                }
            }
        }

        /** RGBA → JPEG reducido a 640 de ancho máximo y girado [giro] grados. */
        internal fun jpegDelVisor(rgba: ByteArray, ancho: Int, alto: Int, giro: Int): ByteArray {
            val origen = Bitmap.createBitmap(ancho, alto, Bitmap.Config.ARGB_8888)
            origen.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(rgba))
            val escala = minOf(1f, MONITOR_WIDTH.toFloat() / maxOf(ancho, alto))
            val m = Matrix().apply { postScale(escala, escala); postRotate(giro.toFloat()) }
            val final = Bitmap.createBitmap(origen, 0, 0, ancho, alto, m, true)
            val out = java.io.ByteArrayOutputStream()
            final.compress(Bitmap.CompressFormat.JPEG, MONITOR_JPEG_QUALITY, out)
            if (final !== origen) final.recycle()
            origen.recycle()
            return out.toByteArray()
        }

        private const val MONITOR_FRAME_MILLIS = 250L
        private const val MONITOR_WIDTH = 640
        private const val MONITOR_HEIGHT = 360
        private const val MONITOR_JPEG_QUALITY = 60

        /** Arranca el servicio de grabación continua (anillo pre-evento). */
        fun arm(context: Context) {
            serviceRequested = true
            // Sonda de debug con la cámara: el anillo se arma al terminar ella.
            if (SondaDirecto.ocupaLaCamara) {
                Log.d(TAG, "arm aplazado: SondaDirecto tiene la cámara")
                return
            }
            launch(context, recordNow = false)
        }

        /** Avisa de un perfil nuevo. Nunca cambia una grabación en curso. */
        fun perfilCambiado(context: Context) {
            context.sendBroadcast(Intent(ACTION_PERFIL).setPackage(context.packageName))
        }

        /** Apaga el servicio: cierra la cámara y descarta el anillo. */
        fun disarm(context: Context) {
            serviceRequested = false
            context.sendBroadcast(Intent(ACTION_DISARM).setPackage(context.packageName))
        }

        /**
         * Inicia un incidente. Si el servicio no estaba armado se arma primero:
         * nunca se rechaza una petición de grabar, solo se graba sin pre-roll.
         */
        fun start(context: Context) {
            // Grabar manda sobre la sonda de debug: se le quita la cámara ya.
            SondaDirecto.cederCamara()
            if (state == CaptureState.ARMED) {
                context.sendBroadcast(Intent(ACTION_REC).setPackage(context.packageName))
            } else {
                launch(context, recordNow = true)
            }
        }

        /**
         * Cierra el incidente en curso. Vuelve a ARMED si el servicio sigue pedido.
         *
         * @param askUpload pregunta en la pantalla de la unidad si el incidente
         *   se envía a Nexus. Solo para las paradas que nacen del botón de la
         *   unidad: las que ordena el teléfono suben solas, que ahí no hay nadie
         *   mirando esta pantalla.
         */
        fun stop(context: Context, askUpload: Boolean = false) {
            context.sendBroadcast(
                Intent(ACTION_STOP)
                    .setPackage(context.packageName)
                    .putExtra(EXTRA_ASK_UPLOAD, askUpload)
            )
        }

        private fun launch(context: Context, recordNow: Boolean) {
            context.startActivity(
                Intent(context, RecordingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_RECORD_NOW, recordNow)
            )
        }
    }

    // ── Cámara y grabador ─────────────────────────────────────────────────────

    private var grabador: GrabadorEvidencia? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    /**
     * La petición repetida, guardada para poder relanzarla cambiando solo el efecto
     * cuando [ModoNoche] pasa de día a noche o al revés. Rehacer la sesión cortaría
     * el segmento en curso del anillo; cambiar la petición no.
     */
    @Volatile private var peticion: CaptureRequest.Builder? = null

    /** La vista previa por la GPU; null si no se pudo montar (ver [openCamera]). */
    private var vistaGl: VistaPreviaGl? = null
    private var admiteMonocromo = false

    private val cameraThread = HandlerThread("FalconCamThread").also { it.start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var textureView: TextureView
    private var sensorOrientation = 0

    // ── Estado del anillo y del incidente ─────────────────────────────────────

    /** Segmento que el grabador tiene abierto ahora mismo. Nunca se borra ni se mueve. */
    @Volatile private var inFlight: File? = null

    /**
     * Segmento siguiente, anunciado antes de crearse. El grabador puede haberlo
     * abierto ya: el aviso de rotación llega DESPUÉS del cambio real, así que
     * durante esa ventana este es el fichero que se está escribiendo. Por eso
     * los intocables son dos y no uno — verificado en dispositivo: promover con
     * un solo exclusor movía el fichero recién abierto.
     */
    @Volatile private var pendingNext: File? = null

    /** Ficheros que el grabador puede tener abiertos. Intocables para anillo y promoción. */
    private fun activeSegments(): Set<File> = setOfNotNull(inFlight, pendingNext)

    private var incidentId: String? = null
    private var armedAtMillis = 0L
    private var triggerMillis = 0L

    /** El perfil con el que está armada la cámara ahora (lo que graba el anillo). */
    private var perfilArmado: RecordingProfile? = null

    /** Post-grabación en curso: la parada ya se pulsó y se sella al vencer. */
    private var postRoll: Runnable? = null

    /** Petición de grabar llegada antes de que la cámara estuviera lista. La
     *  cámara abre de forma asíncrona: en arranque en frío el incidente no
     *  puede empezar hasta alcanzar ARMED. */
    @Volatile private var recordWhenReady = false

    // ── Estado de la UI (RecordingOverlay) ────────────────────────────────────

    private var overlayState by mutableStateOf(OverlayState())

    /**
     * Estado del panel de control que se dibuja sobre el preview en ARMED.
     *
     * Al armar al abrir la app, esta activity tapa a MainActivity durante todo el
     * servicio: si no pintáramos el panel aquí, el SOS y el estado del enlace
     * quedarían inaccesibles justo cuando más tiempo se pasa en la unidad.
     * Compose no observa el companion (state es un @Volatile), así que el ticker
     * vuelca los flags en este estado observable una vez por segundo, igual que
     * hace MainActivity.
     */
    private var panelState by mutableStateOf(PanelState())

    // ── Carrusel de botones en pantalla (12-dic) ──────────────────────────────
    private var carrusel by mutableStateOf(EstadoCarrusel())
    private var mensajeCarrusel: String? = null
    private var mensajeHasta = 0L
    private var ultimoToque = 0L
    private val accionesCarrusel by lazy {
        AccionesCarrusel(this) { texto ->
            runOnUiThread {
                mensajeCarrusel = texto
                mensajeHasta = SystemClock.elapsedRealtime() + 3_000
                refrescarCarrusel()
            }
        }
    }

    private fun refrescarCarrusel() {
        val mensaje = mensajeCarrusel?.takeIf { SystemClock.elapsedRealtime() < mensajeHasta }
        carrusel = EstadoCarrusel.leer(this, overlayState.elapsed, mensaje)
    }

    private val panelTick = object : Runnable {
        override fun run() {
            val client = BtServerService.connectedClient
            panelState = PanelState(
                link = when {
                    !BtServerService.isRunning -> Link.OFFLINE
                    client != null -> Link.CONNECTED
                    else -> Link.WAITING
                },
                clientName = client,
                armed = state == CaptureState.ARMED,
                recording = isRecording,
                streaming = LivestreamService.isStreaming,
                subida = ProgresoSubida.textoPantalla(),
                codigoLogin = SesionLogin.codigoEnPantalla(),
            )
            // El agente tiene que leer el código: fuera la capa de reposo.
            if (panelState.codigoLogin != null && !screenAwake) setScreenAwake(true)
            refrescarCarrusel()
            // Grabando, la pantalla vuelve a reposo tras un rato sin tocarla.
            if (panelState.codigoLogin == null && !promptHoldsScreen &&
                hayQueDormir(isRecording, screenAwake, ultimoToque)) setScreenAwake(false)
            mainHandler.postDelayed(this, 1000L)
        }
    }
    private lateinit var rootLayout: FrameLayout
    private var screenAwake = true

    /** Con la pregunta en pantalla nada puede dormirla ni bajarle el brillo. */
    private var promptHoldsScreen = false

    /** Incidente sobre el que pregunta el prompt. Puede ser distinto del incidente
     *  en curso: al responder, la unidad ya puede estar rearmada o grabando otro. */
    private var promptIncidentId: String? = null

    // ── Finalización de incidentes ────────────────────────────────────────────
    // Al cerrar, los segmentos se ensamblan en un único MP4 en un hilo propio
    // (IncidentAssembler). Si se sube o no lo decide solo la marca de NoSubir, en
    // disco: se mira al terminar el cierre y al contestar «Sí», en cualquier orden.
    // Las paradas que no preguntan no tienen marca y se suben solas.

    /**
     * Ensambla el incidente en un hilo propio y, al terminar, cifra el vídeo, hace
     * su proxy, escribe el manifest (ya sobre el vídeo único, con los hashes
     * dentro) y desbloquea la subida. Va fuera del hilo
     * principal: coser un incidente largo son segundos de I/O, el proxy tarda
     * aproximadamente lo que dura el vídeo, y el anillo ya está rearmándose por
     * debajo.
     *
     * El cifrado va aquí y no durante la grabación por dos razones: la unidad ya
     * se calienta grabando, y hasta el ensamblado no existe el fichero definitivo
     * sobre el que tiene sentido calcular el hash de custodia. Si falla, el
     * incidente sigue su curso sin cifrar —perder la evidencia sería peor— y el
     * manifest sale sin bloque `crypto`, que es justo la señal a revisar.
     *
     * Los pasos, y lo que pasa si uno falla o se corta, están en [CierreIncidente].
     */
    private fun finalizeIncidentAsync(id: String, armedAt: Long, trigger: Long, stopped: Long) {
        CierreIncidente.reservar(id)   // antes del hilo: abrir la app no debe reanudarlo
        ProgresoSubida.cerrando(id)    // el teléfono ve «preparando» en vez de nada
        Thread {
            val file = CierreIncidente.unir(id, armedAt, trigger, stopped)
            // La transcripción arranca ya, en su propio hilo, sobre el MP4 en claro:
            // no espera al cifrado ni al proxy, ni los retrasa (TRANSCRIPT-FORMAT §6).
            file?.let { Transcriber.enqueue(applicationContext, id, it) }
            if (file == null) Log.w(TAG, "$id sin vídeo ensamblado: no habrá transcripción")
            try {
                CierreIncidente.completar(id, armedAt, trigger, stopped, file)
            } finally {
                CierreIncidente.liberar(id)
            }
            // Sin MediaScanner: la evidencia no aparece en la galería (25-oct-2026).
            mainHandler.post { UploadService.startIncident(applicationContext, id) }
        }.start()
    }

    private var promptDeadline = 0L

    /**
     * Origen del contador, en reloj monótono. elapsedRealtime() y no
     * currentTimeMillis() porque el segundo salta si la unidad sincroniza la
     * hora por red a mitad de grabación.
     */
    private var recordingStartElapsed = 0L

    // ── Receptores y ticks ────────────────────────────────────────────────────

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_STOP   -> stopIncident(intent.getBooleanExtra(EXTRA_ASK_UPLOAD, false))
                ACTION_REC    -> startIncident()
                ACTION_DISARM -> disarmAndFinish()
                ACTION_PERFIL -> rearmarSiCambioElPerfil()
            }
        }
    }

    // Bucle del monitor remoto: copia el preview del TextureView a un bitmap
    // reutilizable (getBitmap exige el hilo de UI) y lo comprime a JPEG. Es una
    // copia del preview y no un stream propio porque este HAL solo garantiza dos
    // streams, y ya los ocupan el preview y el grabador.
    private var monitorBitmap: Bitmap? = null
    private val monitorTick = object : Runnable {
        override fun run() {
            if (!isHoldingCamera) return
            // Con la GPU dando fotogramas al visor, la copia del TextureView sobra (y
            // con la pantalla dormida daría una imagen fija). Queda como respaldo.
            if (textureView.isAvailable && !(vistaGl != null && visorActivo())) {
                try {
                    val bmp = monitorBitmap ?: Bitmap.createBitmap(
                        MONITOR_WIDTH, MONITOR_HEIGHT, Bitmap.Config.ARGB_8888
                    ).also { monitorBitmap = it }
                    textureView.getBitmap(bmp)
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, MONITOR_JPEG_QUALITY, out)
                    monitorJpeg = out.toByteArray()
                } catch (e: Exception) {
                    Log.w(TAG, "monitor frame failed: ${e.message}")
                }
            }
            mainHandler.postDelayed(this, MONITOR_FRAME_MILLIS)
        }
    }

    // Contador del incidente. Solo corre con la pantalla despierta: con la capa
    // puesta nadie lo lee, y como el origen es un instante fijo, al volver
    // muestra el valor correcto sin haber ido contando.
    private val elapsedTick = object : Runnable {
        override fun run() {
            if (!isRecording) return
            updateElapsedLabel()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private fun updateElapsedLabel() {
        val total = ((SystemClock.elapsedRealtime() - recordingStartElapsed) / 1000).coerceAtLeast(0)
        // La batería se relee cada 30 s y al empezar: es el broadcast fijo del
        // sistema, sin receptor, pero no hace falta cada segundo.
        val bateria = if (total % 30 == 0L || overlayState.bateria == null)
            HardwareHelper().batteryLevel(this).takeIf { it >= 0 } else overlayState.bateria
        overlayState = overlayState.copy(
            elapsed = textoContador(total, postRollRestanteS()),
            bateria = bateria,
        )
    }

    private val promptCountdown = object : Runnable {
        override fun run() {
            val left = ((promptDeadline - SystemClock.elapsedRealtime()) / 1000).toInt()
            if (left <= 0) {
                Log.d(TAG, "Prompt sin respuesta → no se envía")
                resolveUploadPrompt(send = false)
                return
            }
            overlayState = overlayState.copy(prompt = overlayState.prompt?.copy(secondsLeft = left))
            mainHandler.postDelayed(this, 1000L)
        }
    }

    // ── Pantalla en reposo ────────────────────────────────────────────────────
    // Durante RECORDING la pantalla "se apaga" bajando el brillo a cero y tapando
    // la vista con una capa opaca, no durmiendo el panel: Android no lo permite
    // sin permisos de administrador, y por esa vía el despertar pasaría por la
    // pantalla de bloqueo. Un toque alterna reposo ↔ preview.
    //
    // En ARMED, en cambio, el panel puede dormirse de verdad: el anillo sigue
    // grabando porque BtServerService mantiene un wake lock parcial y la
    // SurfaceTexture no se suelta al destruirse la vista.

    private fun setScreenAwake(awake: Boolean) {
        if (promptHoldsScreen && !awake) {
            Log.d(TAG, "Reposo ignorado: la pregunta de envío está en pantalla")
            return
        }
        screenAwake = awake
        overlayState = overlayState.copy(
            covered = !awake,
            elapsed = if (awake && isRecording) overlayState.elapsed else null,
        )

        window.attributes = window.attributes.apply {
            // Para la pregunta se fuerza el brillo al máximo: con auto-brillo en
            // un entorno oscuro, BRIGHTNESS_OVERRIDE_NONE deja el panel casi
            // negro y el prompt se da por invisible.
            screenBrightness = when {
                !awake -> 0f
                promptHoldsScreen -> 1f
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }

        mainHandler.removeCallbacks(elapsedTick)
        if (awake && isRecording) {
            updateElapsedLabel()
            mainHandler.post(elapsedTick)
        }
        Log.d(TAG, "Pantalla ${if (awake) "activa" else "en reposo"}")
    }

    // Desde el 12-dic los toques van al carrusel de botones (ver destinoDelToque):
    // con la pantalla en reposo, el primer toque solo la despierta, para que un roce
    // no active nada a ciegas. Grabando, vuelve a reposo sola tras un rato sin tocarla.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val abajo = ev.actionMasked == MotionEvent.ACTION_DOWN
        when (destinoDelToque(overlayState.prompt != null, overlayState.aviso != null, screenAwake)) {
            Toque.PREGUNTA -> return super.dispatchTouchEvent(ev)
            Toque.CERRAR_AVISO -> { if (abajo) cerrarAviso(); return true }
            Toque.DESPERTAR -> {
                if (abajo) { setScreenAwake(true); ultimoToque = SystemClock.elapsedRealtime() }
                return true
            }
            Toque.CARRUSEL -> {
                ultimoToque = SystemClock.elapsedRealtime()
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    // El estado de lo que se acaba de tocar, sin esperar al segundo.
                    mainHandler.postDelayed(::refrescarCarrusel, 300)
                    mainHandler.postDelayed(::refrescarCarrusel, 1_200)
                }
                return super.dispatchTouchEvent(ev)
            }
        }
    }

    // ── Ciclo de vida ─────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        goImmersive()
        // Esta es la pantalla que el agente tiene delante casi todo el tiempo: el
        // anclaje tiene que estar aquí, no solo en MainActivity.
        DeviceOwner.sujetarPantalla(this)

        recordWhenReady = intent?.getBooleanExtra(EXTRA_RECORD_NOW, false) == true

        // TextureView real — el HAL de cámara necesita una surface de app en
        // primer plano. Encima, un ComposeView con el overlay (RecordingOverlay).
        textureView = TextureView(this)
        val root = FrameLayout(this).also { rootLayout = it }
        root.addView(textureView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        val overlayView = ComposeView(this)
        overlayView.setContent {
            RecordingOverlay(
                state = overlayState,
                // El panel solo se enseña en buffer: grabando mandan el contador
                // y la capa de reposo, y con la pregunta abierta, la pregunta.
                panel = panelState.takeIf { it.armed },
                // En ARMED ya lo pinta el panel; grabando, la capa bajo el contador.
                codigoLogin = panelState.codigoLogin.takeIf { !panelState.armed },
                onAnswer = { send -> resolveUploadPrompt(send) },
                // El SOS táctil va en el carrusel, manteniendo 2 s. Este panel solo se ve
                // con el código de login en pantalla.
                onSos = {},
                onCuenta = { LoginActivity.abrir(this@RecordingActivity) },
                carrusel = { CarruselBotones(carrusel, accionesCarrusel) },
            )
        }
        root.addView(overlayView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)

        mainHandler.post(panelTick)
        registerReceiver(commandReceiver, IntentFilter().apply {
            addAction(ACTION_STOP)
            addAction(ACTION_REC)
            addAction(ACTION_DISARM)
            addAction(ACTION_PERFIL)
        })

        if (textureView.isAvailable) {
            openCamera()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCamera()
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                // false = conservamos la SurfaceTexture. Si la soltáramos, apagar
                // la pantalla destruiría la sesión y el anillo dejaría de grabar.
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = false
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    /** Nueva orden de grabar con la activity ya viva (es SINGLE_TOP). */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_RECORD_NOW, false) != true) return
        if (state == CaptureState.ARMED) startIncident() else recordWhenReady = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            goImmersive()
            DeviceOwner.sujetarPantalla(this)
        }
    }

    override fun onDestroy() {
        // Red de seguridad: si la activity muere sin pasar por disarm, que no
        // queden ni la cámara abierta ni los flags de la pregunta puestos.
        isAwaitingUploadAnswer = false
        state = CaptureState.IDLE
        mainHandler.removeCallbacks(monitorTick)
        mainHandler.removeCallbacks(elapsedTick)
        mainHandler.removeCallbacks(promptCountdown)
        mainHandler.removeCallbacks(avisoCaduca)
        mainHandler.removeCallbacks(panelTick)
        monitorJpeg = null
        try {
            window.attributes = window.attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        } catch (_: Exception) {}
        try { unregisterReceiver(commandReceiver) } catch (_: Exception) {}
        teardownCapture()
        cameraThread.quitSafely()
        LedSignals.refresh()
        super.onDestroy()
    }

    // ── Cámara ────────────────────────────────────────────────────────────────

    private fun openCamera() {
        Log.d(TAG, "openCamera")
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull() ?: run {
                fail("No hay cámaras"); return
            }

            val characteristics = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            applyPreviewTransform(sensorOrientation)
            val profile = RecordingProfile.choose(characteristics, CalidadGrabacion.actual(this))
            perfilArmado = profile
            admiteMonocromo = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
                ?.contains(CaptureRequest.CONTROL_EFFECT_MODE_MONO) == true
            if (!admiteMonocromo) Log.w(TAG, "la cámara no ofrece efecto monocromo: el modo noche grabará en color")

            // Restos de una sesión anterior no tienen continuidad temporal con
            // esta: presentarlos como pre-roll juntaría dos momentos distintos.
            EvidenceStore.clearRing()
            armedAtMillis = System.currentTimeMillis()

            // El reloj de las marcas de la cámara: el audio del grabador se pone en el mismo.
            val relojRealtime = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val recorder = buildRecorder(profile, relojRealtime) ?: return

            val st = textureView.surfaceTexture ?: run {
                fail("SurfaceTexture nula"); recorder.parar(); return
            }
            st.setDefaultBufferSize(1280, 720)
            // La vista previa pasa por la GPU para que el directo de supervisión
            // pueda sacar fotogramas de ella (ver VistaPreviaGl). Si la GPU falla,
            // la cámara pinta directa en la pantalla como siempre y el directo
            // contestará camera_busy: la evidencia nunca depende de esto.
            val pantalla = Surface(st)
            vistaGl = try {
                VistaPreviaGl(
                    pantalla, 1280, 720,
                    perfil = { DirectoSupervision.perfilActual },
                    quiere = { DirectoSupervision.quiereFotogramas || PruebaDirecto.midiendo || visorActivo() },
                    alLeer = { rgba, p ->
                        if (DirectoSupervision.quiereFotogramas || PruebaDirecto.midiendo) {
                            DirectoSupervision.fotograma(rgba, p, sensorOrientation)
                        }
                        if (visorActivo()) fotogramaParaVisor(rgba, p.ancho, p.alto, sensorOrientation)
                    },
                ).also { it.iniciar() }
            } catch (e: Throwable) {
                Log.e(TAG, "vista previa por GPU no disponible, sin directo: ${e.message}")
                null
            }
            val previewSurface = vistaGl?.entrada ?: pantalla
            val recorderSurface = recorder.surface

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    try {
                        camera.createCaptureSession(
                            listOf(previewSurface, recorderSurface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    try {
                                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                            addTarget(previewSurface)
                                            addTarget(recorderSurface)
                                        }
                                        // La cámara puede abrirse ya de noche: la primera
                                        // petición sale con el efecto que toca.
                                        ponerEfecto(req, ModoNoche.esDeNoche)
                                        peticion = req
                                        session.setRepeatingRequest(req.build(), null, cameraHandler)
                                        ModoNoche.alCambiar = { deNoche -> cameraHandler.post { cambiarEfecto(deNoche) } }
                                        recorder.empezar()
                                        grabador = recorder
                                        enterArmed()
                                    } catch (e: Exception) {
                                        fail("No se pudo arrancar la captura: ${e.message}")
                                        recorder.parar(); camera.close(); finish()
                                    }
                                }
                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    fail("Configuración de sesión fallida")
                                    recorder.parar(); camera.close(); finish()
                                }
                            },
                            cameraHandler
                        )
                    } catch (e: Exception) {
                        fail("createCaptureSession: ${e.message}")
                        recorder.parar(); camera.close(); finish()
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "Camera disconnected"); camera.close(); disarmAndFinish()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    fail("Error de cámara $error"); camera.close(); disarmAndFinish()
                }
            }, cameraHandler)

        } catch (e: Exception) {
            fail("openCamera: ${e.message}")
        }
    }

    /**
     * Blanco y negro en modo noche. Con el filtro IR-CUT fuera el sensor recibe
     * infrarrojo y, en color, todo sale magenta (medido el 2026-09-18 sobre el vídeo
     * de la prueba); en monocromo es la imagen nocturna normal de una cámara con IR.
     */
    private fun ponerEfecto(req: CaptureRequest.Builder, deNoche: Boolean) {
        if (!admiteMonocromo) return
        val efecto = if (deNoche) CaptureRequest.CONTROL_EFFECT_MODE_MONO else CaptureRequest.CONTROL_EFFECT_MODE_OFF
        req.set(CaptureRequest.CONTROL_EFFECT_MODE, efecto)
    }

    /** Corre en el hilo de la cámara. Sin sesión abierta no hay nada que cambiar. */
    private fun cambiarEfecto(deNoche: Boolean) {
        val req = peticion ?: return
        val sesion = captureSession ?: return
        ponerEfecto(req, deNoche)
        try {
            sesion.setRepeatingRequest(req.build(), null, cameraHandler)
            Log.i(TAG, "efecto de cámara: ${if (deNoche) "monocromo (noche)" else "color (día)"}")
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo cambiar el efecto de la cámara: ${e.message}")
        }
    }

    /**
     * El grabador de la evidencia ([GrabadorEvidencia]): H.264 + AAC con un solo
     * AudioRecord, que reparte el audio también al directo ([MicrofonoCompartido]).
     * Rota solo, cada ~15 s en un fotograma clave. Tamaño y bitrate salen de
     * [RecordingProfile]: 1080p si la cámara lo ofrece.
     *
     * Los avisos de rotación llegan en el hilo del codificador; se llevan al hilo
     * principal como llegaban los de MediaRecorder, salvo [pendingNext], que tiene
     * que estar puesto ANTES de que el fichero nuevo exista (ver [activeSegments]).
     */
    private fun buildRecorder(profile: RecordingProfile, relojRealtime: Boolean): GrabadorEvidencia? {
        val first = EvidenceStore.newBufferSegment()
        falloDelGrabador = null
        return try {
            GrabadorEvidencia(
                perfil = profile,
                orientacion = (sensorOrientation + 270) % 360,  // 90°→0° ajuste bodycam
                relojRealtime = relojRealtime,
                primerFichero = first,
                nuevoFichero = { EvidenceStore.newBufferSegment() },
                alAbrir = { next -> pendingNext = next },
                alSellar = { _ -> mainHandler.post { onNextFileStarted() } },
                alFallar = { motivo ->
                    falloDelGrabador = "grabador: $motivo"
                    mainHandler.post { fail("Grabador: $motivo") }
                },
            ).also {
                it.preparar()
                inFlight = first
                Log.d(TAG, "grabador listo a ${profile.label}, primer segmento ${first.name}")
            }
        } catch (e: Exception) {
            fail("No se pudo preparar el grabador: ${e.message}")
            null
        }
    }

    /** Único instante en que el segmento anterior está cerrado y sellado. */
    private fun onNextFileStarted() {
        val sealed = inFlight
        inFlight = pendingNext
        pendingNext = null
        if (sealed != null) onSegmentSealed(sealed)
    }

    /**
     * Un segmento acaba de cerrarse. Es el único punto donde se toca el disco:
     * en ARMED recorta el anillo, en RECORDING adopta el segmento al incidente.
     */
    private fun onSegmentSealed(sealed: File) {
        when (state) {
            CaptureState.RECORDING -> {
                incidentId?.let { EvidenceStore.adoptIntoIncident(it, sealed) }
            }
            CaptureState.ARMED -> {
                EvidenceStore.trimRing(System.currentTimeMillis(), activeSegments())
            }
            CaptureState.IDLE -> { /* cerrando; el anillo se descarta entero */ }
        }
    }

    // ── Transiciones ──────────────────────────────────────────────────────────

    private fun enterArmed() {
        daFotogramasAlDirecto = vistaGl != null
        state = CaptureState.ARMED
        lastError = null
        incidentId = null
        mainHandler.post {
            // En ARMED la pantalla puede dormirse de verdad (ver nota de arriba).
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Y se deshace el reposo fingido de la grabación anterior: si el
            // teléfono paró el incidente con la capa puesta, sin esto la unidad
            // quedaría rearmada pero negra y con el brillo a cero — y en ARMED
            // el toque no despierta, solo despierta durante RECORDING.
            setScreenAwake(true)
        }
        mainHandler.post(monitorTick)
        // El LED lo decide LedSignals: en ARMED ya no hay color propio —desde que el
        // LED indica también la carga, reposo y buffer se ven igual—, pero hay que
        // repintar igual porque el nivel de batería manda por debajo del 40 %.
        LedSignals.refresh()
        notifyStateChanged()
        Log.d(TAG, "ARMED — anillo activo")

        // Petición de grabar que llegó con la cámara aún abriéndose. El pre-roll
        // será el que haya dado tiempo a acumular, normalmente ninguno.
        if (recordWhenReady) {
            recordWhenReady = false
            mainHandler.post { startIncident() }
        }
    }

    private fun startIncident() {
        // Grabar durante la post-grabación: es el mismo incidente, que sigue.
        postRoll?.let {
            mainHandler.removeCallbacks(it)
            postRoll = null
            postRollHastaMs = 0L
            incidentId?.let { id -> EvidenceStore.anotarParada(id, null) }
            Log.i(TAG, "REC durante la post-grabación de $incidentId: se sigue grabando")
            notifyStateChanged()
            return
        }
        if (state != CaptureState.ARMED) {
            Log.w(TAG, "startIncident ignorado, estado=$state")
            return
        }
        // Empezar a grabar con la pregunta del incidente anterior abierta cuenta
        // como no enviarlo: el vídeo sigue en la unidad de todas formas.
        if (overlayState.prompt != null) resolveUploadPrompt(send = false)
        quitarAviso()

        val now = System.currentTimeMillis()
        val id = EvidenceStore.newIncidentId()
        // Antes de promover: los segmentos del pre-roll toman ya la placa del agente.
        EvidenceStore.guardarOficial(id, AgenteDeServicio.oficial())
        // También antes de promover. Si no se puede anotar se graba igual, pero el
        // incidente se queda en la unidad (ver CierreIncidente.unir).
        EvidenceStore.marcarCierre(
            id, EstadoIncidente.Marca(EstadoIncidente.Etapa.ABIERTO, armado = armedAtMillis, disparo = now),
        )
        // Con qué perfil se graba (manifest `recording`, TOR 1).
        perfilArmado?.let { EvidenceStore.anotarPerfil(id, CalidadGrabacion.deAlto(it.visibleHeight), it.width, it.visibleHeight) }

        // Congelar el anillo antes de promover: desde este cambio de estado
        // onSegmentSealed deja de recortar y empieza a adoptar.
        state = CaptureState.RECORDING
        incidentId = id
        FallosGrabacion.empezo(this, id)   // TOR 114: si la app muere, se verá al arrancar
        triggerMillis = now
        recordingStartElapsed = SystemClock.elapsedRealtime()
        // Posición asociada a la grabación (TOR 172): el receptor va encendido
        // mientras se graba, haya teléfono o no.
        RecorridoIncidente.empezar(
            id, EvidenceStore.privateDir(id), SystemClock.elapsedRealtimeNanos(), PosicionGnss.ultimoFijo(),
        )
        PosicionGnss.arrancar(applicationContext, PosicionGnss.USO_GRABACION)

        val promoted = EvidenceStore.promotePreRoll(id, now, activeSegments())

        mainHandler.post {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Al empezar a grabar la pantalla pasa a reposo; un toque la despierta.
            setScreenAwake(false)
        }
        LedSignals.refresh()   // estado ya es RECORDING → rojo parpadeando
        notifyStateChanged()
        Log.d(TAG, "RECORDING $id — pre-roll de ${promoted.size} segmentos")
    }

    /**
     * Parar: la grabación sigue [POST_ROLL_MILLIS] y luego se sella (TOR 91). Otra
     * parada durante ese rato no hace nada; grabar otra vez sigue el mismo incidente;
     * un apagado ([disarmAndFinish]) sella en el momento.
     */
    private fun stopIncident(askUpload: Boolean) {
        if (state == CaptureState.RECORDING) {
            val id = incidentId ?: return
            if (postRoll != null) {
                Log.d(TAG, "$id: parada durante la post-grabación → ignorada")
                return
            }
            EvidenceStore.anotarParada(id, System.currentTimeMillis())
            // Sin post-grabación (decisión del usuario del 8-dic): se sella ya y la
            // pregunta sale enseguida. post_record_s queda en 0.
            if (POST_ROLL_MILLIS <= 0L) {
                Log.i(TAG, "$id: parada pulsada — sin post-grabación")
                sellarIncidente(askUpload)
                return
            }
            val sellar = Runnable { postRoll = null; sellarIncidente(askUpload); postRollHastaMs = 0L }
            postRoll = sellar
            postRollHastaMs = SystemClock.elapsedRealtime() + POST_ROLL_MILLIS
            mainHandler.postDelayed(sellar, POST_ROLL_MILLIS)
            Log.i(TAG, "$id: parada pulsada — post-grabación de ${POST_ROLL_MILLIS / 1000} s")
            // Que el agente vea la cuenta atrás: la parada se ha atendido.
            mainHandler.post { setScreenAwake(true); updateElapsedLabel() }
            notifyStateChanged()
            return
        }
        sellarIncidente(askUpload)
    }

    private fun sellarIncidente(askUpload: Boolean) {
        if (state != CaptureState.RECORDING) {
            // No había incidente. Con la pregunta abierta esto es el rebote del
            // botón que acaba de parar: se ignora. Sin servicio pedido, es un
            // "detener" a secas y hay que cerrar del todo.
            if (overlayState.prompt != null || overlayState.aviso != null) {
                Log.d(TAG, "Parada redundante con la pregunta o un aviso → ignorada")
                return
            }
            if (!serviceRequested) disarmAndFinish()
            return
        }
        val id = incidentId ?: return
        val stopped = System.currentTimeMillis()
        terminarRecorrido(id)

        // Cerrar el grabador sella la cola del incidente: lo que quede en el
        // anillo es, por definición, parte de este incidente.
        teardownCapture()?.let { EvidenceStore.cierreFallido(id, it) }
        EvidenceStore.drainBufferInto(id)

        FallosGrabacion.termino(this)
        incidentId = null
        state = CaptureState.IDLE
        notifyStateChanged()

        // La respuesta decide la subida, nunca si se guarda. Se pregunta nada más
        // parar: mientras se contesta, los segmentos se cosen en un único MP4, se
        // transcribe y el servicio se rearma por debajo (30-nov-2026). La marca de
        // «no subir» va antes que nada: ver NoSubir.alParar.
        NoSubir.alParar(
            id, askUpload,
            preguntar = { showUploadPrompt(id) },
            cerrar = { finalizeIncidentAsync(id, armedAtMillis, triggerMillis, stopped) },
            avisar = {
                Log.e(TAG, "$id: sin marca de «no subir» — no se cierra, se conserva todo")
                mostrarAviso("$id not closed.\nIt is kept on this unit. Report it.")
            },
        )

        if (serviceRequested) {
            mainHandler.post { openCamera() }   // volver a ARMED con anillo limpio
        } else if (!askUpload) {
            finish()   // el ensamblado y la subida siguen en sus hilos
        }
        // Con askUpload y sin servicio: la activity vive hasta que se responda.
    }

    private fun terminarRecorrido(id: String) {
        RecorridoIncidente.terminar(id, PosicionGnss.ultimoFijo())
        PosicionGnss.parar(applicationContext, PosicionGnss.USO_GRABACION)
    }

    /** TOR 1: con la cámara armada y sin grabar, el perfil nuevo entra ya; grabando, al acabar. */
    private fun rearmarSiCambioElPerfil() {
        val armado = perfilArmado ?: return
        if (CalidadGrabacion.deAlto(armado.visibleHeight) == CalidadGrabacion.actual(this)) return
        if (state != CaptureState.ARMED) {
            Log.i(TAG, "perfil nuevo: se aplicará al terminar la grabación en curso")
            return
        }
        Log.i(TAG, "perfil nuevo con la cámara armada: se rearma (el anillo empieza de cero)")
        teardownCapture()
        state = CaptureState.IDLE
        mainHandler.post { openCamera() }
    }

    private fun disarmAndFinish() {
        serviceRequested = false
        // Un apagado no espera a la post-grabación: se sella ya, con lo que haya.
        postRoll?.let { mainHandler.removeCallbacks(it); postRoll = null }
        postRollHastaMs = 0L
        val id = incidentId
        if (state == CaptureState.RECORDING && id != null) {
            terminarRecorrido(id)
            // Nunca perder un incidente en curso por un apagado: se ensambla y
            // sube igual, en sus hilos, aunque esta activity muera ya.
            teardownCapture()?.let { EvidenceStore.cierreFallido(id, it) }
            EvidenceStore.drainBufferInto(id)
            finalizeIncidentAsync(id, armedAtMillis, triggerMillis, System.currentTimeMillis())
        } else {
            teardownCapture()
        }
        EvidenceStore.clearRing()
        FallosGrabacion.termino(this)
        incidentId = null
        state = CaptureState.IDLE
        LedSignals.refresh()
        notifyStateChanged()
        finish()
    }

    /**
     * Por qué falló el grabador en curso, o null. Lo escribe su hilo en el momento: el
     * aviso por el hilo principal puede llegar con el incidente ya parado.
     */
    @Volatile private var falloDelGrabador: String? = null

    /**
     * Cierra grabador y sesión. Deja el último fichero sellado en disco. Devuelve por
     * qué falló el grabador, o null si no avisó de ningún fallo.
     */
    private fun teardownCapture(): String? {
        daFotogramasAlDirecto = false
        mainHandler.removeCallbacks(monitorTick)
        mainHandler.removeCallbacks(elapsedTick)
        monitorJpeg = null
        ModoNoche.alCambiar = null
        peticion = null
        val t0 = SystemClock.elapsedRealtime()
        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        val t1 = SystemClock.elapsedRealtime()
        // Bloquea hasta que el último segmento está cerrado y completo en disco.
        try { grabador?.parar() } catch (e: Exception) {
            Log.w(TAG, "grabador.parar: ${e.message}")
            if (falloDelGrabador == null) falloDelGrabador = "al parar el grabador: ${e.message}"
        }
        grabador = null
        val t2 = SystemClock.elapsedRealtime()
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        val t3 = SystemClock.elapsedRealtime()
        // Después de cerrar la cámara: hasta entonces aún puede mandarle fotogramas.
        vistaGl?.liberar()
        vistaGl = null
        Log.d(TAG, "captura cerrada en ${SystemClock.elapsedRealtime() - t0} ms (sesión ${t1 - t0}, " +
            "grabador ${t2 - t1}, cámara ${t3 - t2}, GPU ${SystemClock.elapsedRealtime() - t3})")
        pendingNext = null
        inFlight = null
        return falloDelGrabador
    }

    private fun fail(reason: String) {
        Log.e(TAG, reason)
        // TOR 114: una grabación que se corta sola deja rastro para las alertas de Nexus.
        if (state == CaptureState.RECORDING) FallosGrabacion.anotar(this, FallosGrabacion.motivoDe(reason))
        lastError = reason
        notifyStateChanged()
    }

    /** MainActivity repinta a partir de esto. */
    private fun notifyStateChanged() {
        // Por aquí pasan todos los cambios de estado de captura, así que es el sitio
        // donde los LEDs infrarrojos se enteran de que se ha parado de grabar. Sin
        // esto tardaban hasta 20 s en apagarse, lo que dura el ciclo del modo noche.
        ModoNoche.sincronizarIr()
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    // ── Pregunta de envío ─────────────────────────────────────────────────────

    private fun showUploadPrompt(incidentId: String) {
        promptIncidentId = incidentId
        promptHoldsScreen = true
        isAwaitingUploadAnswer = true
        promptOpenedAt = SystemClock.elapsedRealtime()
        setScreenAwake(true)  // la pregunta no sirve de nada con la capa puesta

        overlayState = overlayState.copy(
            prompt = PromptState(
                label = incidentId,
                secondsLeft = (PROMPT_TIMEOUT_MILLIS / 1000).toInt(),
            )
        )
        promptDeadline = SystemClock.elapsedRealtime() + PROMPT_TIMEOUT_MILLIS
        mainHandler.post(promptCountdown)
        Log.d(TAG, "Preguntando envío de $incidentId")
    }

    /** Cierra la pregunta. Idempotente: la segunda llamada ya no encuentra incidente. */
    private fun resolveUploadPrompt(send: Boolean) {
        val id = promptIncidentId ?: return
        promptIncidentId = null
        promptHoldsScreen = false
        isAwaitingUploadAnswer = false
        mainHandler.removeCallbacks(promptCountdown)
        overlayState = overlayState.copy(prompt = null)
        // Con «No» no se escribe nada: la marca ya estaba (ver NoSubir).
        Log.d(TAG, if (send) "Prompt → SÍ, $id se subirá al terminar el ensamblado"
                   else "Prompt → NO, $id no se sube hasta reactivarlo")
        if (send) {
            if (NoSubir.permitir(id)) UploadService.encolar(applicationContext, id)
            else mostrarAviso("$id will not be sent.\nIt is kept on this unit. Report it.")
        }
        // Si el servicio sigue armado la activity continúa (es el anillo); si no,
        // ya no queda nada que hacer aquí.
        if (overlayState.aviso == null && !isHoldingCamera && !serviceRequested) finish()
    }

    // ── Aviso de que algo no se pudo guardar ──────────────────────────────────

    private val avisoCaduca = Runnable { cerrarAviso() }

    /** Se quita con un toque, al grabar otra vez o a los [PROMPT_TIMEOUT_MILLIS]. */
    private fun mostrarAviso(texto: String) {
        promptHoldsScreen = true
        overlayState = overlayState.copy(aviso = texto)
        setScreenAwake(true)
        mainHandler.removeCallbacks(avisoCaduca)
        mainHandler.postDelayed(avisoCaduca, PROMPT_TIMEOUT_MILLIS)
    }

    private fun quitarAviso() {
        mainHandler.removeCallbacks(avisoCaduca)
        if (overlayState.aviso == null) return
        overlayState = overlayState.copy(aviso = null)
        promptHoldsScreen = overlayState.prompt != null
    }

    private fun cerrarAviso() {
        quitarAviso()
        // Como al contestar la pregunta: sin servicio ya no queda nada que hacer aquí.
        if (overlayState.prompt == null && !isHoldingCamera && !serviceRequested) finish()
    }

    /**
     * SOS desde el panel en buffer. En hilo propio: LivestreamService.start()
     * desarma y espera hasta 3 s a que el HAL suelte la cámara — en el hilo
     * principal eso congelaría la UI justo en el momento más crítico.
     */
    private fun toggleSos() {
        Thread {
            if (LivestreamService.sosActivo) {
                LivestreamService.stop()
            } else {
                PreviewController.stop()
                LivestreamService.start(applicationContext)
            }
        }.start()
    }

    // ── Botones físicos ───────────────────────────────────────────────────────

    // F4 grabando → detener con pregunta. El resto pasa de largo.
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_F4 && isRecording) {
            Log.d(TAG, "F4 → stop recording")
            stopIncident(askUpload = true)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ── Preview ───────────────────────────────────────────────────────────────

    private fun applyPreviewTransform(sensorDegrees: Int) {
        textureView.post {
            val w = textureView.width.takeIf { it > 0 } ?: return@post
            val h = textureView.height.takeIf { it > 0 } ?: return@post
            val giro = giroPreview(sensorDegrees)
            val matrix = Matrix()
            matrix.postRotate(giro.toFloat(), w / 2f, h / 2f)
            // Con un cuarto de vuelta la imagen girada mide alto × ancho: se reescala
            // para que cubra la vista. Con la pantalla cuadrada de la W1 no cambia nada.
            if (giro % 180 == 90) matrix.postScale(w.toFloat() / h, h.toFloat() / w, w / 2f, h / 2f)
            textureView.setTransform(matrix)
        }
    }
}
