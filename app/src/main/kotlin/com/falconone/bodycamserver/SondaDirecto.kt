package com.falconone.bodycamserver

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import io.agora.base.NV21Buffer
import io.agora.base.VideoFrame
import io.agora.rtc2.ChannelMediaOptions
import io.agora.rtc2.Constants
import io.agora.rtc2.IRtcEngineEventHandler
import io.agora.rtc2.RtcEngine
import io.agora.rtc2.RtcEngineConfig
import io.agora.rtc2.audio.AudioTrackConfig
import io.agora.rtc2.video.VideoEncoderConfiguration
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "SondaDirecto"

/**
 * Sonda de medición, SOLO en debug (2026-11-20): ¿puede la W1 grabar y emitir a la vez?
 *
 * Reproduce la carga del diseño propuesto para el directo de supervisión
 * (aeria-contracts/live-view.md), sin tocar el comportamiento normal de la unidad:
 *  - UNA sesión de cámara con MediaRecorder (solo vídeo, el perfil de siempre), una
 *    superficie que hace de vista previa (ImageReader PRIVATE 1280x720, que se vacía)
 *    y una tercera YUV pequeña cuyos fotogramas se empujan a Agora como fuente externa.
 *    Si el HAL rechaza las 3, se repite con 2 (sin la vista previa) y se apunta.
 *  - UN solo dueño del micro (AudioRecord) que reparte el PCM: a un AAC (MediaCodec)
 *    que va a fichero, y a Agora como pista de audio propia. En Android 9 dos clientes
 *    no pueden compartir el micro (medido el 2026-09-08, warning 1033).
 *
 * Mide cada 10 s: temperatura, batería, fps y bitrate que Agora dice enviar, fotogramas
 * empujados y audio leído. Al acabar cuenta los huecos del .mp4 con MediaExtractor.
 *
 *   adb shell am broadcast -a com.falconone.bodycamserver.SONDA_DIRECTO \
 *       --es orden iniciar [--ei segundos 600] [--es canal falcon_probe_live] [--ei superficies 3|2]
 *   adb shell am broadcast -a com.falconone.bodycamserver.SONDA_DIRECTO --es orden parar
 *
 * Resultados en getExternalFilesDir()/sonda_directo/ (csv, resumen.txt, mp4, aac).
 * Se niega con SOS, PTT o un incidente en curso. Al terminar devuelve la unidad al
 * canal de siempre y rearma el anillo si estaba armado.
 */
object SondaDirecto {

    private const val ACCION = "com.falconone.bodycamserver.SONDA_DIRECTO"
    private const val MUESTRA_MS = 10_000L

    private const val LIVE_W = 640
    private const val LIVE_H = 360
    private const val LIVE_FPS = 12
    private const val LIVE_KBPS = 450

    private const val AUDIO_HZ = 48_000
    private const val AUDIO_CHUNK = AUDIO_HZ / 100 * 2   // 10 ms mono 16 bit

    @Volatile private var enMarcha = false
    @Volatile private var pedirParada = false

    /** Mientras es true, RecordingActivity.arm no abre la cámara (la sonda rearma al terminar). */
    @Volatile var ocupaLaCamara = false
        private set

    /** Un incidente pide la cámara: la sonda la suelta en el acto. */
    fun cederCamara() {
        if (!ocupaLaCamara) return
        Log.w(TAG, "Se pide grabar: la sonda suelta la cámara")
        pedirParada = true
        ocupaLaCamara = false
    }

    // Contadores
    private val fotogramasYuv = AtomicInteger()
    private val fotogramasEmpujados = AtomicInteger()
    private val empujesFallidos = AtomicInteger()
    private val audioLecturas = AtomicInteger()
    private val audioCortas = AtomicInteger()
    private val audioEmpujesFallidos = AtomicInteger()
    private val aacBytes = AtomicLong()
    @Volatile private var ultimoEmpujeNs = 0L
    @Volatile private var stats: IRtcEngineEventHandler.LocalVideoStats? = null
    @Volatile private var statsAudio: IRtcEngineEventHandler.LocalAudioStats? = null
    @Volatile private var errorAgora: String? = null
    private var lectorGl: LectorGl? = null

    /** Un fotograma RGBA leído de la GPU (ya limitado a LIVE_FPS por LectorGl), a Agora. */
    private fun empujarRgba(rgba: ByteArray, engine: RtcEngine?) {
        val frame = io.agora.rtc2.video.AgoraVideoFrame().apply {
            format = io.agora.rtc2.video.AgoraVideoFrame.FORMAT_RGBA
            stride = LIVE_W
            height = LIVE_H
            buf = rgba
            timeStamp = System.currentTimeMillis()
        }
        val ok = engine?.pushExternalVideoFrame(frame) ?: false
        if (ok) fotogramasEmpujados.incrementAndGet() else empujesFallidos.incrementAndGet()
    }

    fun registrar(context: Context) {
        val receptor = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.getStringExtra("orden")) {
                    "iniciar" -> {
                        val segundos = intent.getIntExtra("segundos", 600)
                        val canal = intent.getStringExtra("canal") ?: "falcon_probe_live"
                        val superficies = intent.getIntExtra("superficies", 1)
                        Thread({ medir(ctx.applicationContext, segundos, canal, superficies) }, "SondaDirecto").start()
                    }
                    "parar" -> pedirParada = true
                    else -> Log.w(TAG, "Orden desconocida")
                }
            }
        }
        context.registerReceiver(receptor, IntentFilter(ACCION))
        Log.i(TAG, "Sonda lista")
    }

    @SuppressLint("MissingPermission")
    private fun medir(ctx: Context, segundos: Int, canal: String, superficiesPedidas: Int = 3) {
        if (enMarcha) { Log.w(TAG, "Ya hay una medición en marcha"); return }
        if (canal == AGORA_CHANNEL) { Log.e(TAG, "No se prueba en $AGORA_CHANNEL: los teléfonos lo verían como SOS"); return }
        if (LivestreamService.isStreaming || LivestreamService.isMicEnabled || LivestreamService.sosActivo) {
            Log.w(TAG, "SOS o PTT abiertos: no se mide"); return
        }
        if (RecordingActivity.isRecording) { Log.w(TAG, "Incidente en curso: no se mide"); return }
        enMarcha = true
        pedirParada = false
        listOf(fotogramasYuv, fotogramasEmpujados, empujesFallidos, audioLecturas, audioCortas, audioEmpujesFallidos)
            .forEach { it.set(0) }
        aacBytes.set(0); stats = null; statsAudio = null; errorAgora = null

        val dir = File(ctx.getExternalFilesDir(null), "sonda_directo").apply { mkdirs() }
        val csv = File(dir, "muestras.csv")
        val resumen = StringBuilder()
        fun anota(s: String) { Log.i(TAG, s); resumen.append(s).append('\n') }

        // 1. Liberar cámara, micro y motor de Agora (uno por proceso). Antes de
        // desarmar se bloquea el rearme: al cerrarse RecordingActivity vuelve la
        // pantalla de inicio, que arma el anillo al aparecer (MainActivity.startService).
        val anilloArmado = RecordingActivity.serviceRequested
        ocupaLaCamara = true
        if (RecordingActivity.isHoldingCamera) {
            RecordingActivity.disarm(ctx)
            val limite = SystemClock.elapsedRealtime() + 5_000
            while (RecordingActivity.isHoldingCamera && SystemClock.elapsedRealtime() < limite) Thread.sleep(50)
        }
        if (RecordingActivity.isHoldingCamera) {
            Log.e(TAG, "El anillo no soltó la cámara: no se mide")
            ocupaLaCamara = false
            if (anilloArmado) RecordingActivity.arm(ctx)
            enMarcha = false
            return
        }
        LivestreamService.salirDelCanal()

        val hilo = HandlerThread("SondaDirectoCam").apply { start() }
        val handler = Handler(hilo.looper)
        var engine: RtcEngine? = null
        var camara: CameraDevice? = null
        var sesion: CameraCaptureSession? = null
        var recorder: MediaRecorder? = null
        var vistaPrevia: ImageReader? = null
        var lectorYuv: ImageReader? = null
        var audio: AudioRecord? = null
        var hiloAudio: Thread? = null
        val mp4 = File(dir, "grabacion.mp4")
        val aac = File(dir, "audio.aac")

        try {
            val manager = ctx.getSystemService(CameraManager::class.java)
            val camId = manager.cameraIdList.first { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val car = manager.getCameraCharacteristics(camId)
            val nivel = car.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val perfil = RecordingProfile.choose(car, CalidadGrabacion.Calidad.P1080)
            val mapa = car.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val yuvSize = elegirYuv(mapa.getOutputSizes(ImageFormat.YUV_420_888))
            anota("Cámara $camId, nivel HAL $nivel (0=LIMITED 1=FULL 2=LEGACY 3=LEVEL_3)")
            anota("Grabación ${perfil.label} a ${perfil.bitRate / 1_000_000} Mbps; YUV para Agora ${yuvSize.width}x${yuvSize.height}")
            anota("Directo ${LIVE_W}x$LIVE_H $LIVE_FPS fps $LIVE_KBPS kbps, canal $canal")

            // 2. Agora con fuentes externas, sin tocar el micro ni la cámara.
            engine = crearMotor(ctx)
            engine.setChannelProfile(Constants.CHANNEL_PROFILE_LIVE_BROADCASTING)
            engine.enableAudio()
            engine.enableLocalAudio(false)   // que Agora no abra el micro: es del AudioRecord
            engine.enableVideo()
            engine.setExternalVideoSource(true, false, Constants.ExternalVideoSourceType.VIDEO_FRAME)
            engine.setVideoEncoderConfiguration(
                VideoEncoderConfiguration(
                    VideoEncoderConfiguration.VideoDimensions(LIVE_W, LIVE_H),
                    VideoEncoderConfiguration.FRAME_RATE.FRAME_RATE_FPS_15,
                    LIVE_KBPS,
                    VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_ADAPTIVE
                )
            )
            val pistaAudio = engine.createCustomAudioTrack(
                Constants.AudioTrackType.AUDIO_TRACK_MIXABLE,
                AudioTrackConfig().apply { enableLocalPlayback = false }
            )
            anota("Pista de audio propia: $pistaAudio")
            val opciones = ChannelMediaOptions().apply {
                channelProfile = Constants.CHANNEL_PROFILE_LIVE_BROADCASTING
                clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                publishCameraTrack = false
                publishMicrophoneTrack = false
                publishCustomVideoTrack = true
                publishCustomAudioTrack = true
                publishCustomAudioTrackId = pistaAudio
                autoSubscribeAudio = false
                autoSubscribeVideo = false
            }
            val join = engine.joinChannel(null, canal, BodycamIdentity.uidAgora(ctx), opciones)
            anota("joinChannel: $join")

            // 3. Cámara: grabador + vista previa + YUV para Agora.
            recorder = MediaRecorder().apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoSize(perfil.width, perfil.height)
                setVideoFrameRate(30)
                setVideoEncodingBitRate(perfil.bitRate)
                setOutputFile(mp4.absolutePath)
                prepare()
            }
            vistaPrevia = ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 3).apply {
                setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, handler)
            }
            lectorYuv = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3).apply {
                setOnImageAvailableListener({ r -> empujarFotograma(r, engine) }, handler)
            }

            val abierta = CountDownLatch(1)
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) { camara = c; abierta.countDown() }
                override fun onDisconnected(c: CameraDevice) {
                    Log.e(TAG, "La cámara se desconectó (otro cliente o error del HAL)")
                    c.close(); abierta.countDown()
                }
                override fun onError(c: CameraDevice, e: Int) { anota("openCamera error $e"); c.close(); abierta.countDown() }
            }, handler)
            abierta.await(5, TimeUnit.SECONDS)
            val cam = camara ?: throw IllegalStateException("No se abrió la cámara")

            // superficies=1: modo GL. El HAL de Unisoc no admite vídeo + YUV a la
            // vez (medido el 2026-11-21: "HAL not support video stream and callback
            // stream simultaneously"), así que el directo sale de la vista previa,
            // que es una superficie GPU como la del TextureView del anillo.
            val objetivos: List<Surface>
            if (superficiesPedidas == 1) {
                val gl = LectorGl(LIVE_W, LIVE_H)
                lectorGl = gl
                gl.iniciar(handler, alRecibir = { fotogramasYuv.incrementAndGet() }) { rgba, _ -> empujarRgba(rgba, engine) }
                objetivos = listOf(recorder.surface, gl.surface)
                sesion = crearSesion(cam, objetivos, handler)
                    ?: throw IllegalStateException("El HAL no acepta grabador + vista previa GL")
                anota("Modo GL: grabador + vista previa 1280x720 (SurfaceTexture) → ${LIVE_W}x$LIVE_H RGBA → Agora")
            } else {
                val superficies3 = listOf(recorder.surface, vistaPrevia.surface, lectorYuv.surface)
                sesion = if (superficiesPedidas >= 3) crearSesion(cam, superficies3, handler) else null
                if (sesion != null) {
                    anota("HAL: acepta 3 superficies (grabador + vista previa + YUV)")
                    objetivos = superficies3
                } else {
                    anota(if (superficiesPedidas >= 3) "HAL: RECHAZA 3 superficies; se prueba con 2 (grabador + YUV)"
                          else "Pedidas 2 superficies (grabador + YUV), sin vista previa")
                    objetivos = listOf(recorder.surface, lectorYuv.surface)
                    sesion = crearSesion(cam, objetivos, handler)
                        ?: throw IllegalStateException("El HAL tampoco acepta 2 superficies")
                    anota("HAL: acepta 2 superficies")
                }
            }
            val peticion = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                objetivos.forEach { addTarget(it) }
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            }.build()
            sesion!!.setRepeatingRequest(peticion, null, handler)
            recorder.start()
            val inicio = SystemClock.elapsedRealtime()
            anota("Grabando y emitiendo desde ${java.util.Date()}")

            // 4. Audio: un solo dueño del micro, repartido a AAC y a Agora.
            val minBuf = AudioRecord.getMinBufferSize(AUDIO_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            audio = AudioRecord(MediaRecorder.AudioSource.MIC, AUDIO_HZ, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, AUDIO_CHUNK * 8))
            audio.startRecording()
            anota("AudioRecord: estado ${audio.recordingState} (3 = grabando)")
            val eng = engine
            val rec = audio
            hiloAudio = Thread({ bucleAudio(rec, eng, pistaAudio, aac) }, "SondaDirectoAudio").apply { start() }

            // 5. Muestras.
            csv.writeText("seg,temp_bat_c,temp_max_zona_c,bateria_pct,corriente_ua,yuv_rx,empujados,empuje_fallido," +
                "agora_captura_fps,agora_enc_fps,agora_env_fps,agora_kbps,agora_hw,agora_ancho,audio_lect,audio_cortas,audio_push_fail,aac_kb,agora_audio_kbps\n")
            val bateria = ctx.getSystemService(BatteryManager::class.java)
            while (!pedirParada && SystemClock.elapsedRealtime() - inicio < segundos * 1000L) {
                Thread.sleep(MUESTRA_MS)
                val s = stats
                val linea = listOf(
                    (SystemClock.elapsedRealtime() - inicio) / 1000,
                    tempBateria(ctx), tempMaxZona(),
                    bateria.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                    leerSys("/sys/class/power_supply/battery/current_now"),
                    fotogramasYuv.get(), fotogramasEmpujados.get(), empujesFallidos.get(),
                    s?.captureFrameRate ?: -1, s?.encoderOutputFrameRate ?: -1, s?.sentFrameRate ?: -1,
                    s?.sentBitrate ?: -1, s?.hwEncoderAccelerating ?: -1, s?.encodedFrameWidth ?: -1,
                    audioLecturas.get(), audioCortas.get(), audioEmpujesFallidos.get(), aacBytes.get() / 1024,
                    statsAudio?.sentBitrate ?: -1,
                ).joinToString(",")
                csv.appendText(linea + "\n")
                Log.i(TAG, "muestra $linea")
            }
            val duracion = (SystemClock.elapsedRealtime() - inicio) / 1000.0
            anota("Duración real: ${"%.0f".format(duracion)} s${if (pedirParada) " (parada a mano)" else ""}")
            errorAgora?.let { anota("Agora avisó: $it") }
        } catch (e: Exception) {
            anota("FALLO: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Fallo en la medición", e)
        } finally {
            pedirParada = true
            runCatching { hiloAudio?.join(3_000) }
            runCatching { audio?.stop(); audio?.release() }
            runCatching { sesion?.stopRepeating(); sesion?.close() }
            runCatching { recorder?.stop() }.onFailure { anota("recorder.stop falló: ${it.message}") }
            runCatching { recorder?.release() }
            runCatching { camara?.close() }
            runCatching { vistaPrevia?.close(); lectorYuv?.close() }
            lectorGl?.let { gl -> runCatching { gl.liberar(handler) } }
            lectorGl = null
            runCatching { engine?.leaveChannel(); RtcEngine.destroy() }
            hilo.quitSafely()

            runCatching { analizarMp4(mp4, ::anota) }.onFailure { anota("Análisis del mp4 falló: ${it.message}") }
            anota("Vídeo a Agora: ${fotogramasYuv.get()} YUV recibidos, ${fotogramasEmpujados.get()} empujados, ${empujesFallidos.get()} rechazados")
            anota("Audio: ${audioLecturas.get()} lecturas de 10 ms, ${audioCortas.get()} cortas/erróneas, ${audioEmpujesFallidos.get()} empujes rechazados, AAC ${aacBytes.get() / 1024} KB")
            File(dir, "resumen.txt").writeText(resumen.toString())
            Log.i(TAG, "Resultados en ${dir.absolutePath}")

            // 6. Devolver la unidad a como estaba. serviceRequested también cuenta:
            // un arm() aplazado durante la medición.
            ocupaLaCamara = false
            LivestreamService.escuchar(ctx)
            if ((anilloArmado || RecordingActivity.serviceRequested) && !RecordingActivity.isHoldingCamera) {
                RecordingActivity.arm(ctx)
            }
            enMarcha = false
            Log.i(TAG, "Medición terminada; unidad devuelta al canal${if (anilloArmado) " y anillo rearmado" else ""}")
        }
    }

    private fun crearMotor(ctx: Context): RtcEngine {
        val config = RtcEngineConfig().apply {
            mContext = ctx
            mAppId = AGORA_APP_ID
            mEventHandler = object : IRtcEngineEventHandler() {
                override fun onJoinChannelSuccess(channel: String, uid: Int, elapsed: Int) {
                    Log.i(TAG, "Dentro de $channel como $uid en $elapsed ms")
                }
                override fun onLocalVideoStats(source: Constants.VideoSourceType, s: LocalVideoStats) { stats = s }
                override fun onLocalAudioStats(s: LocalAudioStats) { statsAudio = s }
                override fun onError(err: Int) { errorAgora = "error $err"; Log.e(TAG, "Agora error $err") }
            }
        }
        return RtcEngine.create(config)
    }

    private fun crearSesion(cam: CameraDevice, superficies: List<Surface>, handler: Handler): CameraCaptureSession? {
        val hecho = CountDownLatch(1)
        var resultado: CameraCaptureSession? = null
        cam.createCaptureSession(superficies, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { resultado = s; hecho.countDown() }
            override fun onConfigureFailed(s: CameraCaptureSession) { hecho.countDown() }
        }, handler)
        hecho.await(5, TimeUnit.SECONDS)
        return resultado
    }

    private fun elegirYuv(tamanos: Array<Size>): Size =
        tamanos.firstOrNull { it.width == LIVE_W && it.height == LIVE_H }
            ?: tamanos.firstOrNull { it.width == 640 && it.height == 480 }
            ?: tamanos.filter { it.width >= LIVE_W }.minByOrNull { it.width * it.height }
            ?: tamanos.first()

    /** Copia el YUV a NV21 y lo empuja a Agora, limitado a LIVE_FPS. */
    private fun empujarFotograma(lector: ImageReader, engine: RtcEngine?) {
        val img = lector.acquireLatestImage() ?: return
        try {
            fotogramasYuv.incrementAndGet()
            val ahora = img.timestamp
            if (ahora - ultimoEmpujeNs < 1_000_000_000L / LIVE_FPS - 5_000_000L) return
            ultimoEmpujeNs = ahora
            val w = img.width; val h = img.height
            val nv21 = ByteArray(w * h * 3 / 2)
            val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
            // Luma, fila a fila por si hay relleno.
            val yb = y.buffer
            for (fila in 0 until h) {
                yb.position(fila * y.rowStride)
                yb.get(nv21, fila * w, w)
            }
            // Croma intercalada V,U.
            val ub = u.buffer; val vb = v.buffer
            var o = w * h
            for (fila in 0 until h / 2) {
                for (col in 0 until w / 2) {
                    val i = fila * u.rowStride + col * u.pixelStride
                    nv21[o++] = vb.get(fila * v.rowStride + col * v.pixelStride)
                    nv21[o++] = ub.get(i)
                }
            }
            val frame = VideoFrame(NV21Buffer(nv21, w, h, null), 0, SystemClock.elapsedRealtimeNanos())
            val ok = engine?.pushExternalVideoFrame(frame) ?: false
            if (ok) fotogramasEmpujados.incrementAndGet() else empujesFallidos.incrementAndGet()
        } finally {
            img.close()
        }
    }

    private fun bucleAudio(rec: AudioRecord, engine: RtcEngine?, pista: Int, salida: File) {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val formato = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_HZ, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_CHUNK * 4)
        }
        codec.configure(formato, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(AUDIO_CHUNK)
        var muestras = 0L
        FileOutputStream(salida).use { out ->
            while (!pedirParada) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n != pcm.size) { audioCortas.incrementAndGet(); if (n <= 0) continue }
                audioLecturas.incrementAndGet()
                val tsUs = muestras * 1_000_000L / AUDIO_HZ
                muestras += n / 2
                // (a) a Agora
                val r = engine?.pushExternalAudioFrame(pcm.copyOf(n), System.currentTimeMillis(), AUDIO_HZ, 1,
                    Constants.BytesPerSample.TWO_BYTES_PER_SAMPLE, pista) ?: -1
                if (r != 0) audioEmpujesFallidos.incrementAndGet()
                // (b) al AAC
                val entrada = codec.dequeueInputBuffer(10_000)
                if (entrada >= 0) {
                    codec.getInputBuffer(entrada)!!.apply { clear(); put(pcm, 0, n) }
                    codec.queueInputBuffer(entrada, 0, n, tsUs, 0)
                }
                var salidaIdx = codec.dequeueOutputBuffer(info, 0)
                while (salidaIdx >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val datos = ByteArray(info.size)
                        codec.getOutputBuffer(salidaIdx)!!.apply { position(info.offset); get(datos) }
                        out.write(cabeceraAdts(info.size + 7))
                        out.write(datos)
                        aacBytes.addAndGet(info.size.toLong())
                    }
                    codec.releaseOutputBuffer(salidaIdx, false)
                    salidaIdx = codec.dequeueOutputBuffer(info, 0)
                }
            }
        }
        runCatching { codec.stop(); codec.release() }
    }

    /** ADTS para AAC-LC, 48 kHz, mono: para que el .aac se pueda escuchar tal cual. */
    private fun cabeceraAdts(longitud: Int): ByteArray {
        val perfil = 2; val freqIdx = 3; val canales = 1
        return byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            (((perfil - 1) shl 6) + (freqIdx shl 2) + (canales shr 2)).toByte(),
            (((canales and 3) shl 6) + (longitud shr 11)).toByte(),
            ((longitud and 0x7FF) shr 3).toByte(),
            (((longitud and 7) shl 5) + 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    /** Cuenta fotogramas y huecos del .mp4: un hueco es un salto de más de 1,5 periodos. */
    private fun analizarMp4(mp4: File, anota: (String) -> Unit) {
        val ex = MediaExtractor()
        ex.setDataSource(mp4.absolutePath)
        val pista = (0 until ex.trackCount).first {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
        }
        ex.selectTrack(pista)
        val tiempos = ArrayList<Long>()
        while (ex.sampleTime >= 0) { tiempos.add(ex.sampleTime); ex.advance() }
        ex.release()
        tiempos.sort()
        if (tiempos.size < 2) { anota("mp4: ${tiempos.size} fotogramas"); return }
        val deltas = tiempos.zipWithNext { a, b -> b - a }
        val mediana = deltas.sorted()[deltas.size / 2]
        val huecos = deltas.filter { it > mediana * 3 / 2 }
        val perdidos = huecos.sumOf { (it / mediana) - 1 }
        val durS = (tiempos.last() - tiempos.first()) / 1e6
        anota("mp4: ${tiempos.size} fotogramas en ${"%.1f".format(durS)} s = ${"%.2f".format(tiempos.size / durS)} fps " +
            "(periodo mediano ${mediana / 1000.0} ms); ${huecos.size} huecos, ~$perdidos fotogramas perdidos, " +
            "mayor hueco ${(huecos.maxOrNull() ?: 0) / 1000} ms; ${mp4.length() / 1_048_576} MB")
    }

    private fun tempBateria(ctx: Context): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val t = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (t == Int.MIN_VALUE) "" else "%.1f".format(t / 10.0)
    }

    private fun tempMaxZona(): String {
        val zonas = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }.orEmpty()
        val max = zonas.mapNotNull { leerSys("${it.path}/temp").toLongOrNull() }.maxOrNull() ?: return ""
        return "%.1f".format(if (max > 1000) max / 1000.0 else max.toDouble())
    }

    private fun leerSys(ruta: String): String =
        runCatching { File(ruta).readText().trim() }.getOrDefault("")
}
