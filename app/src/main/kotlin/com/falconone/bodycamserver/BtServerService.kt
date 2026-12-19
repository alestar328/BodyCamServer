package com.falconone.bodycamserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.net.HttpURLConnection
import java.net.URL
import android.util.Log
import android.view.KeyEvent
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private val FALCON_UUID: UUID = UUID.fromString("FA1C0000-1337-4242-CAFE-DEADBEEF0001")
private const val SERVICE_NAME = "FalconOneServer"
private const val TAG = "FalconServer"
private const val NOTIF_CHANNEL = "falcon_bt_server"
private const val NOTIF_ID = 1

/** Ventana del doble F2 en SOS, y lo que tarda la suelta en aplicarse. */
private const val DOBLE_F2_MS = 600L
/** Por debajo de esto, dos avisos de F2 son rebote del contacto, no dos pulsaciones. */
private const val REBOTE_F2_MS = 80L

/**
 * Modo transicion del workflow 31, decidido por el usuario el 2026-09-28.
 *
 * `false`: un telefono que no se empareja por v2 sigue pudiendo mandar comandos en
 * claro, como hasta ahora; lo que no puede es prestar el token. Hace falta mientras
 * las anclas de la W1 sean las de la CA de pruebas y el backend firme los telefonos
 * con las suyas: con `true`, ningun telefono dado de alta contra el backend podria
 * manejar la camara.
 *
 * `true` cuando se alineen las anclas: sin canal cifrado solo se atiende AUTH_*.
 *
 * La version piloto sin identidad (`BuildConfig.PILOTO_SIN_IDENTIDAD`, 2026-09-29)
 * no lo exige nunca: sus telefonos no tienen alta y no pueden cifrar. Asi, poner
 * esto a `true` no rompe las unidades que el manager prueba a distancia.
 */
private const val EXIGIR_CANAL_CIFRADO_FUERA_DEL_PILOTO = false
private val EXIGIR_CANAL_CIFRADO =
    EXIGIR_CANAL_CIFRADO_FUERA_DEL_PILOTO && !BuildConfig.PILOTO_SIN_IDENTIDAD

class BtServerService : Service() {

    companion object {
        // Estado observable por MainActivity (mismo patrón que
        // LivestreamService.isStreaming / RecordingActivity.isRecording).
        @Volatile var isRunning = false
            private set
        // Nombre y MAC del teléfono conectado, o null sin cliente.
        @Volatile var connectedClient: String? = null
            private set

        @Volatile private var instancia: BtServerService? = null

        /**
         * Botón de la pantalla (carrusel, 12-dic): hace EXACTAMENTE lo mismo que el
         * botón físico [keyCode] (F3 SOS, F4 grabar), por el mismo camino.
         */
        fun botonEnPantalla(keyCode: Int) {
            instancia?.let { s -> s.executor.execute { s.atenderBoton(keyCode) } }
                ?: Log.w(TAG, "botón en pantalla $keyCode sin servicio")
        }

        /**
         * PTT de la pantalla, mantener para hablar: [hablar] true al pulsar y false al
         * soltar. Conmuta con el mismo accionPtt que F2, solo si hace falta.
         */
        fun pttEnPantalla(hablar: Boolean) {
            instancia?.let { s ->
                s.executor.execute { if (LivestreamService.isMicEnabled != hablar) s.accionPtt() }
            }
        }
    }

    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: BluetoothServerSocket? = null
    private var clientSocket: BluetoothSocket? = null
    private var output: OutputStream? = null

    /** Intercambio del workflow 31 de la conexion en curso. Null si no hay cliente. */
    private var emparejamiento: EmparejamientoDeLaBodycam? = null

    /**
     * Canal cifrado de la conexion en curso (emparejamiento v2). Null mientras no
     * se haya acordado, con un telefono v1 o sin cliente. Con el puesto, todo lo que
     * entra y sale va cifrado y una linea en claro se rechaza.
     */
    @Volatile private var canal: CanalCifrado? = null

    /** A quien sirve la camara en esta conexion (workflows 33 y 34). */
    private var binding: BindingAgente? = null

    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    // Battery/storage helper (no camera — camera is in RecordingActivity)
    private val hw = HardwareHelper()

    // Connectivity cache — updated every 30s by background checker
    @Volatile private var cachedWifiOk = false
    @Volatile private var cachedApiOk  = false
    private val connectivityHandler = Handler(Looper.getMainLooper())
    private val connectivityChecker = object : Runnable {
        override fun run() {
            executor.execute {
                cachedWifiOk = isWifiConnected()
                cachedApiOk  = if (cachedWifiOk) isApiReachable() else false
                Log.d(TAG, "Connectivity: wifi=$cachedWifiOk api=$cachedApiOk")
                // §4.5: la sesión del login cumplió sus 12 h. No se corta nada:
                // el teléfono avisa al agente para que repita el login.
                if (SesionLogin.recienCaducada() && connectedClient != null) send(Ntf.LOGIN_EXPIRED)
            }
            connectivityHandler.postDelayed(this, 30_000)
        }
    }

    private fun getWifiIp(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress ?: ""
        } catch (_: Exception) { "" }
    }

    private fun isWifiConnected(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun isApiReachable(): Boolean {
        return try {
            val conn = URL("https://nexus.aeriaone.com/").openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.useCaches = false
            conn.connect()
            // Tras el saludo TLS: solo cuenta el viaje de la petición y la respuesta.
            val enviado = System.currentTimeMillis()
            val code = conn.responseCode
            // De paso, la desviación del reloj contra Nexus (TOR 169): no cuesta otra petición.
            RelojUnidad.medir(enviado, System.currentTimeMillis(), conn.date)
            conn.disconnect()
            code in 200..499  // any response means server is up
        } catch (e: Exception) {
            Log.w(TAG, "API check failed: ${e.message}")
            false
        }
    }

    // ── F2 durante el SOS: suelta o doble (decidido el 2026-09-29) ─────────────
    //
    // El firmware solo avisa al SOLTAR F2, así que la pulsación larga no se puede
    // medir (y a 1 s inyecta BACK). En SOS el gesto es el doble:
    //   • doble (dos sueltas en < DOBLE_F2_MS) → calla/reabre lo que entra del canal
    //   • suelta → conmuta el micro, como siempre, pero al vencer la ventana: si se
    //     aplicara al instante, la primera del doble abriría o cerraría el micro.
    // Fuera del SOS, F2 sigue inmediato con el antirrebote común de 300 ms.

    private val esperaF2 = Executors.newSingleThreadScheduledExecutor()
    private var f2Pendiente: ScheduledFuture<*>? = null
    private var ultimaF2Ms = 0L

    @Synchronized
    private fun f2DuranteSos() {
        val ahora = System.currentTimeMillis()
        val desde = ahora - ultimaF2Ms
        // Rebote del contacto, no una segunda pulsación de verdad.
        if (desde < REBOTE_F2_MS) return
        ultimaF2Ms = ahora

        val pendiente = f2Pendiente
        if (pendiente != null && desde < DOBLE_F2_MS && pendiente.cancel(false)) {
            f2Pendiente = null
            ultimaF2Ms = 0L  // una tercera pulsación empieza gesto nuevo
            Log.d(TAG, "SideKey F2 doble en SOS ($desde ms) → silencio de lo entrante")
            executor.execute { LivestreamService.conmutarEntrante() }
            return
        }
        f2Pendiente = esperaF2.schedule({
            synchronized(this) { f2Pendiente = null }
            // El SOS pudo acabar dentro de la ventana: fuera de él la suelta abriría
            // el PTT por una pulsación que el agente dio para otra cosa.
            if (LivestreamService.sosActivo) {
                Log.d(TAG, "SideKey F2 suelta en SOS → micro")
                executor.execute(::accionPtt)
            } else {
                Log.d(TAG, "SideKey F2 descartado: el SOS acabó dentro de la ventana")
            }
        }, DOBLE_F2_MS, TimeUnit.MILLISECONDS)
    }

    /** F2 suelto: conmuta el micro (PTT fuera del SOS, micro del directo dentro). */
    private fun accionPtt() {
        // Abrir el micro sin red daría un PTT_ON que no transmite nada:
        // Agora crearía el engine y fallaría al entrar en el canal por
        // dentro. Cerrarlo sí se permite siempre, para poder callar.
        if (!cachedWifiOk && !LivestreamService.isMicEnabled) {
            Log.d(TAG, "SideKey F2 → PTT descartado: sin conexión")
            // Sin sonido el agente cree que ha abierto el micro y habla
            // solo: el zumbido es lo único que se lo dice ahí fuera.
            PttTones.denegado()
            send(Rsp.error("Sin WiFi — el PTT viaja por el canal de Agora"))
        } else {
            val on = LivestreamService.togglePtt(applicationContext)
            Log.d(TAG, "SideKey F2 → PTT mic ${if (on) "ON" else "OFF"}")
            val fallo = LivestreamService.lastPttError
            when {
                on -> send(Ntf.PTT_ON)
                // Cerrar es un OFF normal; no abrir es un error que el
                // agente tiene que ver, no un PTT que se apaga solo.
                fallo != null -> { send(Rsp.error(fallo)); send(Ntf.PTT_OFF) }
                else -> send(Ntf.PTT_OFF)
            }
        }
    }

    // Physical button mapping — VERIFIED via logcat (FalconSmoke / SIDE_KEY_INTENT)
    // on 2026-06-03 (confirmed THREE times). Each physical button emits:
    //   • 132 / KEYCODE_F2 = "PTT / audio" button → conmuta el micro en Agora     → BTN_PTT_ON/OFF
    //   • 133 / KEYCODE_F3 = "SOS" button         → toggle Agora livestream       → BTN_STREAM_*
    //   • 134 / KEYCODE_F4 = "record" button      → toggle local recording        → BTN_REC_*
    //
    // El PTT (132) vive SOLO aquí, en el broadcast del firmware. Se quitó de
    // MainActivity.onKeyDown y del servicio de accesibilidad a propósito: medido el
    // 2026-09-08 en la unidad, el broadcast llega siempre —pantalla apagada, sin
    // Activity delante— y con Activity en foco onKeyDown además AUTO-REPITE cada
    // 50 ms, así que un mantenido largo conmutaba el micro varias veces. Una sola
    // puerta y el conmutador es fiable.
    //
    // The physical SOS button (133) is wired to LIVESTREAM on purpose: the bodycam
    // joining Agora with video IS the SOS signal the phone reacts to. In Falcon One,
    // BTN_STREAM_* / bodycam video live == SOS popup. Normal recording (134) stays local
    // and must NEVER raise SOS on the phone. Do NOT swap F3/F4 — this matches the
    // hardware (we flip-flopped twice before the logcat settled it).
    private val sideKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != "android.intent.action.SIDE_KEY_INTENT") return
            val keyCode = intent.getIntExtra("key_code", 0)
            val status  = intent.getIntExtra("key_status", -1)
            Log.d(TAG, "SideKey key_code=$keyCode key_status=$status")
            if (status == 1) return  // ignore release; accept 0 (press) and -1 (W1 firmware)

            // Durante el SOS, F2 tiene dos gestos y no pasa por el antirrebote común:
            // sus 300 ms se comerían la segunda pulsación de un doble F2. F2 solo
            // entra por aquí (ver arriba), así que no hay otra puerta que filtrar.
            if (keyCode == KeyEvent.KEYCODE_F2 && LivestreamService.sosActivo) {
                f2DuranteSos()
                return
            }
            if (!ButtonDebounce.tryAcquire()) return  // onKeyDown already handled this press

            // Run on executor so RtcEngine.create/destroy don't block the main thread.
            // This keeps sideKeyReceiver fast (<5ms) so onKeyDown arrives while debounce
            // is still active (within 300ms) and gets correctly discarded.
            executor.execute { atenderBoton(keyCode) }
        }
    }

    /**
     * Lo que hace cada botón. Lo comparten el botón físico (sideKeyReceiver) y el de
     * la pantalla ([botonEnPantalla]). Corre en el executor.
     */
    private fun atenderBoton(keyCode: Int) {
        run {
            val context: Context = this
            when (keyCode) {
                KeyEvent.KEYCODE_F2 -> accionPtt()
                KeyEvent.KEYCODE_F3 -> run {
                    if (LivestreamService.sosActivo) {
                        Log.d(TAG, "SideKey F3 → STREAM STOP")
                        LivestreamService.stop()
                        send(Ntf.STREAM_STOP)
                    } else {
                        // LivestreamService cede la cámara y rearma al terminar.
                        PreviewController.stop()
                        Log.d(TAG, "SideKey F3 → STREAM START")
                        val ok = LivestreamService.start(context)
                        send(if (ok) Ntf.STREAM_START else Rsp.error("Agora no pudo iniciar"))
                        if (ok) enviarPosicionDelSos()
                    }
                }
                KeyEvent.KEYCODE_F4 -> run {
                    // Rebote del mismo botón que acaba de parar: sin esto se leía
                    // isRecording=false y arrancaba otra grabación encima de la
                    // pregunta de envío, con la pantalla apagándose acto seguido.
                    if (RecordingActivity.ignoreRecordKey()) {
                        Log.d(TAG, "SideKey F4 descartado: pregunta de envío recién abierta")
                        return@run
                    }
                    if (RecordingActivity.isRecording) {
                        Log.d(TAG, "SideKey F4 → STOP recording")
                        RecordingActivity.stop(context, askUpload = true)
                        send(Ntf.REC_STOP)
                    } else {
                        Log.d(TAG, "SideKey F4 → START recording")
                        TorchController.release()
                        PreviewController.stop()
                        RecordingActivity.start(context)
                        send(Ntf.REC_START)
                    }
                }
            }
        }
    }

    // ── SMOKE TEST (vendor com.smarteye.mcu side-key broadcasts) ───────────────
    // Confirms whether the firmware's physical-button broadcasts reach a 3rd-party
    // runtime-registered receiver. Filter logcat with tag "FalconSmoke".
    // Remove this block once the coexistence strategy is validated.
    private val smokeKeyActions = arrayOf(
        "android.intent.action.PRESS_VIDEO_KEY",  "android.intent.action.LONG_PRESS_VIDEO_KEY",
        "android.intent.action.PRESS_RECORD_KEY", "android.intent.action.LONG_PRESS_RECORD_KEY",
        "android.intent.action.PRESS_PIC_KEY",    "android.intent.action.LONG_PRESS_PIC_KEY",
        "android.intent.action.DOWN_PTT_KEY",     "android.intent.action.UP_PTT_KEY",
        "android.intent.action.PRESS_SOS_KEY",    "android.intent.action.LONG_PRESS_SOS_KEY",
        "android.intent.action.PRESS_MARK_KEY",   "android.intent.action.LONG_PRESS_MARK_KEY",
        // also the keycode-style broadcast used by the DSI variant, just in case:
        "android.intent.action.SIDE_KEY_INTENT",
    )
    private val smokeKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sb = StringBuilder()
            intent.extras?.let { ex -> for (k in ex.keySet()) sb.append("$k=${ex.get(k)} ") }
            Log.i("FalconSmoke", "BTN action=${intent.action}  extras[$sb]")
        }
    }

    /**
     * Apagar la unidad tiene que dejarla a oscuras. Se registra aquí, y no en el
     * manifest, porque ACTION_SHUTDOWN es un broadcast implícito no exceptuado en
     * Android 8: con targetSdk 28 un receiver del manifest no lo recibiría. Este
     * servicio es el que está vivo siempre, así que es el sitio.
     */
    private val apagadoReceiver = ApagadoReceiver()

    /**
     * Alimenta el nivel de batería de [LedSignals], que desde el 2026-09-22 también
     * pinta el LED por carga (verde ≥80, azul 40-79, rojo por debajo).
     *
     * Va aquí, y no en un sondeo periódico, porque el sistema ya emite el cambio y
     * este servicio es el único proceso vivo siempre. `LedSignals` no puede
     * preguntarlo por su cuenta: es un `object` sin `Context`, y lo llaman sitios
     * (receivers, `onDestroy`, el hilo de captura) que tampoco tienen uno a mano.
     *
     * `ACTION_BATTERY_CHANGED` llega mucho más a menudo de lo que cambia el
     * porcentaje —también por temperatura o voltaje—; de que eso no se convierta en
     * una escritura de sysfs por broadcast se encarga [LedSignals.actualizarBateria].
     */
    private val bateriaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val nivel = porcentajeBateria(intent)
            LedSignals.actualizarBateria(nivel)
            Bateria.actualizar(intent, nivel)
        }
    }

    /**
     * Enchufarla o ponerla en el dock cierra la sesión propia de la W1 (13-dic).
     * El dock de la W1 carga por los mismos contactos, así que POWER_CONNECTED lo
     * cubre; DOCK_EVENT por si algún dock se anuncia como tal. Se ignora el
     * DOCK_EVENT sticky que llega al registrarse: no es un gesto de ahora.
     */
    private val cargaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_POWER_DISCONNECTED) {
                // Sale del cargador o del dock: suele ir a la calle, donde hay cielo.
                HoraGnss.buscar(this@BtServerService)
                // Por si la Pi dejó redes nuevas mientras estaba en el dock.
                executor.execute { RedWifi.importarFichero(applicationContext) }
                return
            }
            val enDock = intent?.action == Intent.ACTION_DOCK_EVENT
            if (enDock && (isInitialStickyBroadcast ||
                    intent?.getIntExtra(Intent.EXTRA_DOCK_STATE, Intent.EXTRA_DOCK_STATE_UNDOCKED) == Intent.EXTRA_DOCK_STATE_UNDOCKED)) return
            Log.d(TAG, "${intent?.action}: cierre de la sesión propia si la hay")
            SesionW1.alEnchufar(this@BtServerService)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instancia = this
        Log.d(TAG, "BtServerService onCreate")
        // Arranca en modo día (IR apagado, filtro puesto) y a partir de ahí decide la luz.
        ModoNoche.arrancar()
        LedSignals.apagando = false   // se levanta al apagar la unidad; aquí ya no toca
        // `ACTION_BATTERY_CHANGED` es sticky: registrarse devuelve ya el último, así
        // que el LED arranca con el color de carga en vez de con el de "desconocido".
        registerReceiver(bateriaReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)).let {
            val nivel = porcentajeBateria(it)
            LedSignals.actualizarBateria(nivel)
            Bateria.actualizar(it, nivel)
        }
        LedSignals.refresh()  // pinta por estado real — evita pisar el azul de buffer o dejar colores pegados del firmware
        FileServerService.start()
        acquireWakeLock()
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.not_esperando)))
        // Si Agora pierde la captura, el PTT se cierra solo: hay que decírselo al
        // teléfono para que no siga mostrando el micro abierto.
        LivestreamService.onPttDropped = { motivo ->
            Log.w(TAG, "PTT caído: $motivo")
            send(Rsp.error(motivo))
            send(Ntf.PTT_OFF)
        }
        // El micro del SOS no lo abre una pulsación, así que nadie más manda el ON.
        LivestreamService.onMicDelSosAbierto = { send(Ntf.PTT_ON) }
        DirectoSupervision.enviar = { linea -> send(linea) }
        // Transcripción hecha: el teléfono la pide y la enseña (TRANSCRIPT-FORMAT §7).
        // Sin cliente conectado send() no escribe nada; la recoge al reconectar por UPLOAD_LIST.
        Transcriber.onReady = { id -> send(Ntf.transcriptReady(id)) }
        // Subida rechazada por la credencial: el agente lo ve en el teléfono, que en
        // la unidad no cabe. Sin cliente, lo recoge al reconectar por UPLOAD_LIST.
        UploadService.onRejected = { id, motivo -> send(Ntf.uploadRejected(id, motivo)) }
        // Cómo va la subida, sin que el teléfono pregunte. Sin teléfono no se pierde:
        // al conectar, UPLOAD_LIST trae el mismo estado en cada entrada.
        ProgresoSubida.alCambiar = {
            // Una línea por aviso, para cotejar con el teléfono: incidente, % y estado,
            // y si había a quién mandarlo y por qué canal. Nada de la evidencia.
            Log.i(TAG, "UPLOAD_PROGRESS ${it.id} ${it.porcentaje}% ${it.situacion.wire}" +
                (if (it.motivo.isNotEmpty()) " (${it.motivo})" else "") +
                " → ${if (output == null) "sin teléfono" else if (canal != null) "v2" else "en claro"}")
            send(Ntf.uploadProgress(it))
        }
        // Anclas, renovación del certificado y retirada (credential-lifecycle.md).
        CicloDeVida.programar(this)
        registerReceiver(apagadoReceiver, ApagadoReceiver.filtro())
        registerReceiver(cargaReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_DOCK_EVENT)
        })
        // Una unidad recién restablecida arranca en 2024: la hora, del GNSS (HoraGnss).
        HoraGnss.buscar(this)
        registerReceiver(sideKeyReceiver, IntentFilter("android.intent.action.SIDE_KEY_INTENT"))
        registerReceiver(smokeKeyReceiver, IntentFilter().apply { smokeKeyActions.forEach { addAction(it) } })
        // Al enchufar al PC se publica el índice que lee AeriaDescarga.exe (DescargaPc).
        registerReceiver(DescargaPc.receptor, DescargaPc.filtro)
        acquireWifiLock()
        connectivityHandler.post(connectivityChecker)
        // La unidad escucha el canal todo el tiempo, para que el PTT de los teléfonos
        // suene por su altavoz. En el executor: crear el RtcEngine tarda.
        executor.execute { LivestreamService.escuchar(applicationContext) }
        // Si esta versión la instaló el dock, se lo confirma a la Pi (actualizar/resultado.txt).
        executor.execute { ActualizacionApp.alArrancar(applicationContext) }
        // Redes que dejó la Raspberry al aprovisionar (wifi.conf): se guardan y se borra.
        executor.execute { RedWifi.importarFichero(applicationContext) }
        // Lo que versiones anteriores dejaron en claro en /sdcard, a privado (16-dic).
        Thread({ MudanzaClaro.mudar() }, "mudanza-claro").start()
        // Medicion de bateria de la escucha (2026-09-14). Se registra en el contexto de
        // la aplicacion para que sobreviva a un reinicio del servicio.
        if (BuildConfig.DEBUG) {
            SondaEscuchaPtt.registrar(applicationContext)
            SondaDirecto.registrar(applicationContext)
            DirectoSupervision.registrarPrueba(applicationContext)
            PruebaDirecto.registrar(applicationContext)
            CalidadGrabacion.registrarDebug(applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            isRunning = true
            executor.execute(::acceptLoop)
            // Solo al arrancar el servidor, que es cuando se enciende la unidad o se
            // abre la app: es el momento en que alguien la esta buscando.
            VisibilidadBluetooth.hacerVisible()
        }
        Log.d(TAG, "BtServerService onStartCommand")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        if (instancia === this) instancia = null
        // Mismo apagado que el del botón de encendido: para el modo noche con su
        // veto, baja el IR, el LED y la linterna, y devuelve el filtro a modo día.
        ApagadoReceiver.apagarTodasLasLuces("servicio parado")
        LivestreamService.salirDelCanal()
        PreviewController.stop()
        FileServerService.stop()
        connectivityHandler.removeCallbacks(connectivityChecker)
        try { unregisterReceiver(apagadoReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(cargaReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(bateriaReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(sideKeyReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(smokeKeyReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(DescargaPc.receptor) } catch (_: Exception) {}
        // Desarmar del todo: disarm sella el incidente en curso si lo hay.
        if (RecordingActivity.isHoldingCamera) RecordingActivity.disarm(this)
        connectedClient = null
        PosicionGnss.parar(applicationContext)
        closeConnections()
        if (wifiLock.isHeld) wifiLock.release()
        wakeLock.release()
        super.onDestroy()
    }

    // ── BT accept loop ────────────────────────────────────────────────────────

    private fun acceptLoop() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: run {
            Log.e(TAG, "BT not available"); return
        }
        Log.d(TAG, "acceptLoop started")
        while (isRunning) {
            var ss: BluetoothServerSocket? = null
            try {
                try { serverSocket?.close() } catch (_: IOException) {}
                serverSocket = null

                Log.d(TAG, "Opening RFCOMM server socket…")
                ss = adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, FALCON_UUID)
                serverSocket = ss
                Log.d(TAG, "Waiting for client connection…")
                updateNotification(getString(R.string.not_esperando))

                val socket = ss.accept()

                // Close server socket right after accept — frees SDP slot for next session
                try { ss.close() } catch (_: IOException) {}
                serverSocket = null

                clientSocket = socket
                output = socket.outputStream
                val device = socket.remoteDevice
                connectedClient = device.name?.let { "$it (${device.address})" } ?: device.address
                // GNSS solo con teléfono: el STATUS que lleva la posición solo sale entonces.
                android.os.Handler(android.os.Looper.getMainLooper()).post { PosicionGnss.arrancar(applicationContext) }
                Log.d(TAG, "Client connected: ${device.address}")
                updateNotification(getString(R.string.not_telefono, connectedClient))
                LedSignals.refresh()
                handleClient(socket)
            } catch (e: IOException) {
                Log.e(TAG, "acceptLoop error: ${e.message}")
                try { ss?.close() } catch (_: IOException) {}
                serverSocket = null
                if (isRunning) Thread.sleep(1000)
            }
        }
        Log.d(TAG, "acceptLoop stopped")
    }

    // ── Command processing ────────────────────────────────────────────────────

    private fun handleClient(socket: BluetoothSocket) {
        val reader = BufferedReader(InputStreamReader(socket.inputStream))
        // Un intercambio por conexion: el nonce vale para esta y solo esta, que es
        // lo que impide reutilizar una respuesta capturada de otra sesion.
        emparejamiento = EmparejamientoDeLaBodycam(this)
        binding = BindingAgente(this)
        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val recibida = line!!.trim()
                if (recibida.isEmpty()) continue
                val comando = abrir(recibida) ?: break   // null: manipulacion, se corta
                if (comando.isEmpty()) continue           // rechazada, ya contestada
                val response = processCommand(comando)
                // AUTH_OK sale en claro y el canal se activa justo detras: el
                // telefono no tiene las claves hasta haber comprobado esa linea.
                val acordado = emparejamiento?.canalAcordado
                if (acordado != null && canal == null) enviarYCifrar(response, acordado)
                else send(response)
            }
        } catch (_: IOException) {
            // Client disconnected. Do NOT stop an active recording: BT drops are
            // routine (2.4 GHz coexistence with the livestream, body attenuation)
            // and the phone auto-reconnects. Recording is local evidence — it only
            // stops by physical button or explicit REC_STOP command.
            if (RecordingActivity.isRecording) {
                Log.d(TAG, "Client disconnected while recording — recording continues")
            }
        } finally {
            connectedClient = null
            android.os.Handler(android.os.Looper.getMainLooper()).post { PosicionGnss.parar(applicationContext) }
            canal = null
            emparejamiento = null
            // La atadura no sobrevive al enlace: mientras no hay telefono, la
            // camara no esta al servicio de nadie.
            binding = null
            AgenteDeServicio.soltar()
            // Sin su teléfono, su PTT vuelve a ser el de un agente más (TOR 186/93).
            LivestreamService.silenciarTelefonoPropio(null)
            // El token SÍ sobrevive (decisión del 9-oct): una subida larga no se para
            // por un micro-corte. Se retira cuando se acredita otro teléfono (ver
            // procesarEmparejamiento), que es cuando la unidad cambia de manos.
            closeClient()
            // Sin teléfono nadie mira el visor: se libera la cámara para no
            // drenar batería. Si el enlace vuelve, el teléfono lo reabre.
            PreviewController.stop()
            updateNotification(getString(R.string.not_esperando))
            LedSignals.refresh()
        }
    }

    /**
     * La linea tal y como la entiende [processCommand].
     *
     * @return el comando en claro; "" si se rechaza (ya se ha contestado); null si
     *   hay que cortar la conexion: una trama que no descifra es manipulacion o un
     *   contador desincronizado, y en los dos casos el canal ya no es de fiar.
     */
    private fun abrir(linea: String): String? {
        val activo = canal
        if (activo != null) {
            if (!linea.startsWith(CanalCifrado.PREFIJO)) {
                Log.w(TAG, "linea en claro con el canal cifrado: rechazada")
                send(Rsp.error("Canal cifrado: linea en claro rechazada"))
                return ""
            }
            val claro = activo.descifrar(linea)
            if (claro == null) Log.e(TAG, "trama que no descifra: se corta la conexion")
            return claro
        }
        if (linea.startsWith(CanalCifrado.PREFIJO)) {
            send(Rsp.error("Trama cifrada sin canal acordado"))
            return ""
        }
        if (EXIGIR_CANAL_CIFRADO && !linea.startsWith("AUTH_")) {
            Log.w(TAG, "comando en claro de un telefono sin canal cifrado: rechazado")
            send(Rsp.error("Telefono no acreditado: empareja antes de mandar comandos"))
            return ""
        }
        return linea
    }

    private fun processCommand(raw: String): String {
        // El emparejamiento se atiende antes de registrar nada: la linea lleva
        // certificados en base64 y llenaria el log de ruido en cada conexion.
        if (raw.startsWith("AUTH_")) return procesarEmparejamiento(raw)
        // Login de la W1 (TOR 124/150, transport.md §4.5). Antes del login solo pasan
        // AUTH_*, LOGIN_*, BIND, STATUS y PING; con la exigencia apagada, todo.
        val telefono = emparejamiento?.telefonoAutenticado
        if (!SesionLogin.permitida(raw, telefono)) return Rsp.error("login_required")
        // Antes del log: LOGIN_CODE lleva el código.
        if (raw == Cmd.LOGIN_START) return SesionLogin.empezar(telefono, canal != null)
        if (raw.startsWith("${Cmd.LOGIN_CODE}:")) {
            return SesionLogin.comprobar(telefono, canal != null, raw.substringAfter(':'))
        }
        if (raw.uppercase() == Cmd.LOGOUT) return SesionLogin.cerrar(telefono)
        if (raw.startsWith("BIND") || raw.startsWith("UNBIND")) return procesarAtadura(raw)
        // Antes del log: la línea lleva una credencial.
        if (raw.startsWith("TOKEN")) return procesarToken(raw)
        // Antes del log también: llevan el token y la clave del canal.
        if (raw.startsWith("AGTOKEN:") || raw.startsWith("AGKEY:")) return procesarAgora(raw)
        if (raw == Cmd.PREVIEW_TOKEN) return procesarTokenDeVisor()
        // Antes del log: LIVE_START lleva el token del canal del directo.
        if (raw.startsWith("${Cmd.LIVE_START}:") || raw.startsWith("${Cmd.LIVE_STOP}:")) return procesarDirecto(raw)
        if (raw.startsWith("${Cmd.REC_PROFILE}:")) return procesarPerfil(raw)
        if (raw.startsWith("${Cmd.PHONE_UID}:")) return procesarUidTelefono(raw)

        Log.d(TAG, "CMD: $raw")
        val parts = raw.split(":")
        return when (parts[0].uppercase()) {

            Cmd.PING -> Rsp.pong()

            Cmd.REC_START -> {
                if (RecordingActivity.isRecording) {
                    Rsp.error("Ya grabando")
                } else {
                    TorchController.release()  // free Camera1 before Camera2 opens
                    PreviewController.stop()   // el visor también usa Camera1
                    RecordingActivity.start(applicationContext)
                    Log.d(TAG, "REC_START — RecordingActivity launched")
                    Rsp.ok(Cmd.REC_START)
                }
            }

            Cmd.REC_STOP -> {
                if (!RecordingActivity.isRecording) {
                    Rsp.error("No estaba grabando")
                } else {
                    RecordingActivity.stop(applicationContext)
                    Log.d(TAG, "REC_STOP — broadcast sent")
                    Rsp.ok(Cmd.REC_STOP)
                }
            }

            Cmd.PHOTO -> {
                // Con el visor abierto la foto usa esa misma sesión de cámara:
                // lo que el teléfono ve es exactamente lo que se captura.
                val ok = if (PreviewController.isActive) {
                    PreviewController.takePhoto(applicationContext)
                } else {
                    PhotoController.takePhoto(applicationContext)
                }
                if (ok) Rsp.ok(Cmd.PHOTO) else Rsp.error("Photo failed: recording active or camera error")
            }

            Cmd.SERVICE_START -> {
                if (RecordingActivity.isHoldingCamera) {
                    Rsp.error("El servicio ya está activo")
                } else {
                    TorchController.release()
                    PreviewController.stop()
                    RecordingActivity.arm(applicationContext)
                    Rsp.ok(Cmd.SERVICE_START)
                }
            }

            Cmd.SERVICE_STOP -> {
                RecordingActivity.disarm(applicationContext)
                Rsp.ok(Cmd.SERVICE_STOP)
            }

            Cmd.PREVIEW_START -> {
                if (RecordingActivity.isHoldingCamera) {
                    // El monitor de la sesión de captura ya sirve /preview/stream.
                    Rsp.error("Captura activa — usa el monitor de la grabación")
                } else if (LivestreamService.isStreaming) {
                    Rsp.error("Livestream activo — el visor no está disponible")
                } else if (!cachedWifiOk) {
                    Rsp.error("Sin WiFi — el visor viaja por WiFi")
                } else {
                    val ok = PreviewController.start()
                    if (ok) Rsp.ok(Cmd.PREVIEW_START) else Rsp.error("No se pudo abrir la cámara")
                }
            }

            Cmd.PREVIEW_STOP -> {
                PreviewController.stop()
                Rsp.ok(Cmd.PREVIEW_STOP)
            }

            Cmd.STATUS -> Rsp.status(
                // En la post-grabación la parada ya se pulsó: recording=false + post_roll_s.
                RecordingActivity.isRecording && RecordingActivity.postRollRestanteS() == 0,
                hw.batteryLevel(this),
                hw.storageMb(),
                cachedWifiOk,
                cachedApiOk,
                getWifiIp(),
                LivestreamService.isStreaming,
                PreviewController.isActive,
                RecordingActivity.serviceRequested,
                RecordingActivity.state.name,
                LivestreamService.isMicEnabled,
                BodycamIdentity.uidAgora(this),
                BodycamIdentity.bwcId(this),
                // La posición nunca viaja en claro: sin canal v2 no va.
                gps = if (canal != null) PosicionGnss.paraStatus() else null,
                // Tampoco la cola: en claro, cualquiera podría decir que no queda nada por subir.
                health = if (canal != null) SaludUnidad.paraStatus() else null,
                postRollS = RecordingActivity.postRollRestanteS(),
                // §4.5: solo por v2, como gps y health.
                login = if (canal != null) SesionLogin.estado(emparejamiento?.telefonoAutenticado) else null,
                loginS = if (canal != null) SesionLogin.restanteS(emparejamiento?.telefonoAutenticado) else null,
            )

            Cmd.STREAM_START -> {
                if (!cachedWifiOk) {
                    Rsp.error("Sin WiFi — livestream requiere conexión a internet")
                } else {
                    // LivestreamService cede la cámara y rearma al terminar.
                    PreviewController.stop() // Agora necesita la cámara para sí
                    val ok = LivestreamService.start(applicationContext)
                    if (ok) Rsp.ok(Cmd.STREAM_START) else Rsp.error("Agora no pudo iniciar")
                }
            }

            Cmd.STREAM_STOP -> {
                LivestreamService.stop()
                Rsp.ok(Cmd.STREAM_STOP)
            }

            Cmd.SOS_TONE -> {
                val nivel = TonoSos.fijar(this, parts.getOrNull(1).orEmpty())
                if (nivel != null) Rsp.ok("${Cmd.SOS_TONE}:${nivel.name}")
                else Rsp.error("Valor de tono no válido: SOS_TONE:OFF|LOW|HIGH")
            }

            Cmd.IR_ON  -> { HardwareController.irOn();  Rsp.ok(Cmd.IR_ON)  }
            Cmd.IR_OFF -> { HardwareController.irOff(); Rsp.ok(Cmd.IR_OFF) }

            Cmd.LED -> {
                val v = parts.getOrNull(1)?.toIntOrNull() ?: 0
                HardwareController.setLed(v)
                Rsp.ok("${Cmd.LED}:$v")
            }

            // ── Subida de evidencia ───────────────────────────────────────────
            // El teléfono es el único sitio con pantalla para enseñar la lista y
            // decidir: en la unidad no cabe. Cancelar NO borra el vídeo, solo lo
            // saca de la cola de reintentos (ver UploadCancel).

            Cmd.UPLOAD_LIST -> Rsp.uploads(UploadCancel.resumen())

            Cmd.LEGACY_LIST -> Rsp.legacy(LegacyEvidence.listJson())

            Cmd.TRANSCRIPT -> {
                val id = parts.getOrNull(1)
                val json = id?.takeIf { it.isNotBlank() }?.let { Transcriber.plainJson(it) }
                when {
                    id.isNullOrBlank() -> Rsp.transcriptError("", "falta el incidente")
                    json != null -> Rsp.transcript(id, json.readText())
                    else -> Rsp.transcriptError(id, Transcriber.estado(id).wire)
                }
            }

            Cmd.UPLOAD_CANCEL -> {
                val id = parts.getOrNull(1)
                when {
                    id.isNullOrBlank() -> Rsp.error("Falta el incidente: UPLOAD_CANCEL:INC_000032")
                    UploadCancel.cancelar(id) -> Rsp.ok("${Cmd.UPLOAD_CANCEL}:$id")
                    else -> Rsp.error("No se pudo cancelar $id")
                }
            }

            Cmd.UPLOAD_RESUME -> {
                val id = parts.getOrNull(1)
                when {
                    id.isNullOrBlank() -> Rsp.error("Falta el incidente: UPLOAD_RESUME:INC_000032")
                    !UploadCancel.reanudar(id) -> Rsp.error("No se pudo reanudar $id")
                    else -> {
                        // Vuelve a la cola en el momento, sin esperar al siguiente
                        // arranque: quien lo pide está mirando el teléfono ahora.
                        UploadService.encolar(applicationContext, id)
                        Rsp.ok("${Cmd.UPLOAD_RESUME}:$id")
                    }
                }
            }

            Cmd.GPS_ON  -> { HardwareController.gpsOn();  Rsp.ok(Cmd.GPS_ON)  }
            Cmd.GPS_OFF -> { HardwareController.gpsOff(); Rsp.ok(Cmd.GPS_OFF) }

            Cmd.TORCH_ON  -> {
                val ok = TorchController.turnOn()
                if (ok) Rsp.ok(Cmd.TORCH_ON) else Rsp.error("Torch no disponible")
            }
            Cmd.TORCH_OFF -> { TorchController.turnOff(); Rsp.ok(Cmd.TORCH_OFF) }

            else -> Rsp.error("Comando desconocido: $raw")
        }
    }

    /**
     * Emparejamiento autenticado con el telefono (workflow 31).
     *
     * QUE PASA SI NO SE AUTENTICA, dicho aqui para que se vea al leerlo: hoy
     * **no se cierra la conexion**. Hay telefonos en campo con la version anterior
     * de Aeria Nexus que no conocen el intercambio, y cortarles el enlace los
     * dejaria sin camara sin haber ganado nada. Se registra y se sigue.
     *
     * En cuanto todos los terminales lleven la version nueva y las anclas esten
     * alineadas, esto se invierte con [EXIGIR_CANAL_CIFRADO]: sin canal cifrado,
     * un cliente no puede mandar ni REC_STOP ni STATUS (ver [abrir]).
     */
    private fun procesarEmparejamiento(raw: String): String {
        val enCurso = emparejamiento ?: return Rsp.error("Emparejamiento fuera de conexion")
        // Un segundo intercambio dentro de un canal ya acordado no aporta nada y
        // reutilizaria el nonce de esta conexion: se empareja al reconectar.
        if (canal != null) return Rsp.error("Ya emparejado en esta conexion")
        return when {
            raw.startsWith("AUTH_HELLO") -> enCurso.responderASaludo(raw)
            raw.startsWith("AUTH_PROOF") ->
                enCurso.responderAPrueba(raw, BodycamIdentity.anclasDeConfianza(this)).also {
                    // Otro teléfono: el token que quedara es de la sesión del anterior.
                    enCurso.telefonoAutenticado?.let { tel ->
                        UploadConfig.retirarSiNoEsDe(tel)
                        // Con un teléfono al lado suele haber red: anclas al día.
                        CicloDeVida.trasEmparejar(this)
                    }
                }
            else -> Rsp.error("Paso de emparejamiento desconocido")
        }
    }

    /**
     * Atadura agente-camara (workflows 33 y 34).
     *
     * Solo se atiende con el telefono ya acreditado: aceptar una atadura de alguien
     * que no ha demostrado quien es seria dejar que cualquiera ponga la camara al
     * servicio de un agente inventado.
     */
    private fun procesarAtadura(raw: String): String {
        val enCurso = emparejamiento
        val actual = binding
        if (enCurso == null || actual == null) return Rsp.error("Atadura fuera de conexion")
        if (enCurso.telefonoAutenticado == null) {
            return "BIND_FAIL:el telefono no se ha acreditado\n"
        }

        val ancla = BodycamIdentity.anclasDeUsuario(this)
        return if (raw.startsWith("UNBIND")) {
            actual.deshacer(raw, ancla, enCurso.certificadoDelTelefono).also {
                if (it.startsWith("UNBIND_OK")) {
                    LivestreamService.silenciarTelefonoPropio(null)
                    SesionLogin.cerrar(enCurso.telefonoAutenticado)   // §4.5: UNBIND también cierra la sesión
                }
            }
        } else {
            val telefono = enCurso.telefonoAutenticado
            val declarado = BindingAgente.agenteDeclarado(raw)
            SesionLogin.antesDeAtar(telefono, declarado)?.let { return it }
            // §4.6: el BIND de otro agente cierra antes la sesión propia de la W1.
            SesionW1.antesDeBind(declarado)
            actual.atender(raw, enCurso.nonce, ancla).also {
                if (it.startsWith("BIND_OK")) actual.enVigor?.let { d -> SesionLogin.atado(telefono, d.userId) }
            }
        }
    }

    /**
     * Token de la sesión del agente que presta el teléfono, para subir la evidencia:
     * `TOKEN:<jwt>:<segundos de vida>` o `TOKEN_CLEAR` al cerrarse la sesión.
     *
     * Solo de un teléfono acreditado, por lo mismo que la atadura: si no, cualquiera
     * que conozca el UUID podría hacer que la unidad suba con una credencial suya.
     * Sobrevive a la caída del enlace a propósito: una subida de un vídeo largo no
     * debe pararse por un micro-corte del Bluetooth.
     */
    private fun procesarToken(raw: String): String {
        if (emparejamiento?.telefonoAutenticado == null) {
            return "TOKEN_FAIL:el telefono no se ha acreditado\n"
        }
        // La credencial no viaja en claro: un telefono v1 se acredita pero no
        // cifra, y el token es lo unico de este protocolo que vale fuera de el.
        if (canal == null) {
            return "TOKEN_FAIL:hace falta el canal cifrado (emparejamiento v2)\n"
        }
        if (raw == "TOKEN_CLEAR") {
            UploadConfig.retirarToken()
            Log.i(TAG, "token de la sesión retirado")
            return "TOKEN_OK\n"
        }
        val partes = raw.removePrefix("TOKEN:").split(":")
        val token = partes.getOrNull(0)
        val segundos = partes.getOrNull(1)?.toLongOrNull()
        if (token.isNullOrBlank() || segundos == null) return "TOKEN_FAIL:formato\n"
        if (segundos <= 0) return "TOKEN_FAIL:caducado\n"

        UploadConfig.prestarToken(token, segundos, emparejamiento?.telefonoAutenticado)
        Log.i(TAG, "token de la sesión recibido, vale ${segundos / 60} min")
        // Lo que esperaba credencial sale ahora, sin esperar al siguiente arranque.
        UploadService.resumePending(applicationContext)
        return "TOKEN_OK\n"
    }

    /**
     * `AGTOKEN:` y `AGKEY:` (sos-and-proxy.md §2.7): token y clave del canal de
     * Agora. Solo de un teléfono acreditado y por el canal cifrado v2, nunca en
     * modo transición: la clave en claro dejaría oír el canal a cualquiera.
     * Contesta `AGTOKEN_OK` / `AGKEY_OK` o `..._FAIL:<motivo>`.
     */
    private fun procesarAgora(raw: String): String {
        val tipo = raw.substringBefore(':')
        if (emparejamiento?.telefonoAutenticado == null) return "${tipo}_FAIL:el telefono no se ha acreditado\n"
        if (canal == null) return "${tipo}_FAIL:hace falta el canal cifrado (emparejamiento v2)\n"
        return if (tipo == "AGTOKEN") {
            AgoraCredenciales.recibirToken(raw)?.let { "AGTOKEN_FAIL:$it\n" }
                ?: "AGTOKEN_OK\n".also { LivestreamService.renovarToken() }
        } else {
            AgoraCredenciales.recibirClave(raw)?.let { "AGKEY_FAIL:$it\n" }
                ?: "AGKEY_OK\n".also { LivestreamService.revisarClave() }
        }
    }

    /**
     * `REC_PROFILE:<1080p|720p>` (TOR 1, transport.md): el perfil que Nexus eligió para
     * esta unidad. Solo de un teléfono acreditado y por el canal cifrado. Se guarda y
     * se aplica desde la siguiente grabación, nunca en mitad de una.
     */
    private fun procesarPerfil(raw: String): String {
        val perfil = raw.substringAfter(':').trim()
        if (emparejamiento?.telefonoAutenticado == null) return Rsp.perfilFallo("not_authenticated")
        if (canal == null) return Rsp.perfilFallo("not_encrypted")
        Log.i(TAG, "CMD: REC_PROFILE:$perfil")
        return CalidadGrabacion.ordenDelTelefono(applicationContext, perfil)?.let { Rsp.perfilFallo(it) }
            ?: Rsp.perfilOk(perfil)
    }

    /**
     * `PHONE_UID:<uid sin signo>` (TOR 186/93, transport.md §4.3): el uid de Agora del
     * teléfono conectado. La W1 no suena su PTT. Solo con teléfono acreditado y v2.
     * Se olvida al caer el enlace o con UNBIND.
     */
    private fun procesarUidTelefono(raw: String): String {
        val texto = raw.substringAfter(':').trim()
        if (emparejamiento?.telefonoAutenticado == null) return Rsp.uidTelefonoFallo("not_authenticated")
        if (canal == null) return Rsp.uidTelefonoFallo("not_encrypted")
        val uid = Rsp.uidSinSigno(texto) ?: return Rsp.uidTelefonoFallo("bad_uid")
        Log.i(TAG, "CMD: PHONE_UID:$texto")
        LivestreamService.silenciarTelefonoPropio(uid)
        return Rsp.uidTelefonoOk(texto)
    }

    /**
     * TOR 92: el SOS de la W1 lleva su posición GNSS. Va detrás de BTN_STREAM_START,
     * solo por v2 y solo con un fijo de menos de 10 min; si no, el teléfono pone la suya.
     */
    private fun enviarPosicionDelSos() {
        if (canal == null) return
        PosicionGnss.paraStatus()?.let { send(Ntf.sosPos(it)) }
    }

    /**
     * Directo de supervisión (live-view.md §5). Solo de un teléfono acreditado y por
     * el canal cifrado: abre la cámara de la unidad a un admin sin que el agente
     * confirme nada. Las respuestas asíncronas salen por [DirectoSupervision.enviar].
     */
    private fun procesarDirecto(raw: String): String {
        val id = raw.split(":").getOrNull(1).orEmpty()
        if (emparejamiento?.telefonoAutenticado == null || canal == null) {
            Log.w(TAG, "${raw.substringBefore(':')} sin canal cifrado: rechazado")
            return "LIVE_FAIL:$id:error\n"
        }
        return if (raw.startsWith("${Cmd.LIVE_STOP}:")) {
            Log.d(TAG, "CMD: $raw")
            DirectoSupervision.parar(raw)
        } else {
            Log.d(TAG, "CMD: LIVE_START:$id:… (token fuera del log)")
            DirectoSupervision.iniciar(applicationContext, raw)
        }
    }

    /**
     * `PREVIEW_TOKEN` → `PREVIEW_TOKEN:<token>:<segundos>`, la llave de un solo uso
     * de `GET /preview/stream?token=` (AUTH-002, ver [PreviewToken]). Solo por el
     * canal cifrado: en claro, cualquiera que escuche el Bluetooth abriría el visor.
     */
    private fun procesarTokenDeVisor(): String {
        if (canal == null) return "PREVIEW_TOKEN_FAIL:hace falta el canal cifrado (emparejamiento v2)\n"
        return "PREVIEW_TOKEN:${PreviewToken.emitir()}:${PreviewToken.VIGENCIA_MS / 1000}\n"
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    // Synchronized: command responses (handleClient thread) and BTN_* notifications
    // (side-key executor threads) write to the same stream; without this their
    // bytes can interleave inside a single line and corrupt the protocol.
    //
    // Con el canal cifrado puesto, cada linea sale como una trama `S:` propia; el
    // contador del canal avanza aqui dentro, bajo el mismo cerrojo.
    @Synchronized
    private fun send(data: String) {
        val activo = canal
        val salida = if (activo == null) data
                     else data.split('\n').filter { it.isNotEmpty() }.joinToString("") { activo.cifrar(it) + "\n" }
        try { output?.write(salida.toByteArray(Charsets.UTF_8)) } catch (_: IOException) {}
    }

    /**
     * `AUTH_OK` en claro y el canal activo a partir del byte siguiente, sin que
     * quepa en medio un BTN_* de otro hilo: el mismo cerrojo que [send].
     */
    @Synchronized
    private fun enviarYCifrar(data: String, nuevo: CanalCifrado) {
        send(data)
        canal = nuevo
        Log.i(TAG, "canal cifrado activo con ${emparejamiento?.telefonoAutenticado}")
    }

    private fun closeClient() {
        try { output?.close() }       catch (_: IOException) {}
        try { clientSocket?.close() } catch (_: IOException) {}
        output = null
        clientSocket = null
    }

    private fun closeConnections() {
        closeClient()
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
    }

    private fun acquireWifiLock() {
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FalconOne::WiFi")
        wifiLock.acquire()
        Log.d(TAG, "WifiLock acquired (HIGH_PERF)")
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FalconOne::BtServer")
        wakeLock.acquire()
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(NOTIF_CHANNEL, "FalconOne BT Server", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("FalconOne Server")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

    private fun updateNotification(text: String) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification(text))
    }
}

/**
 * Porcentaje 0-100 de un `ACTION_BATTERY_CHANGED`, o -1 si no se puede sacar.
 *
 * El nivel viene en la escala que diga el propio intent, que no tiene por qué ser
 * 100. Lo comparten el LED y el STATUS del teléfono para que no puedan discrepar.
 */
private fun porcentajeBateria(intent: Intent?): Int {
    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    return if (level >= 0 && scale > 0) level * 100 / scale else -1
}

// Lightweight helper for status queries (battery, storage) without holding camera
class HardwareHelper {
    fun batteryLevel(context: Context): Int = porcentajeBateria(
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))

    fun storageMb(): Long {
        val dir = java.io.File(android.os.Environment.getExternalStorageDirectory(), "FalconOne")
        if (!dir.exists()) dir.mkdirs()
        val stat = android.os.StatFs(dir.absolutePath)
        return stat.availableBlocksLong * stat.blockSizeLong / (1024 * 1024)
    }
}
