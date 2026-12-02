package com.falconone.bodycamserver

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "VistaPreviaGl"

/**
 * La vista previa de [RecordingActivity] pasando por la GPU, para poder sacar de ella
 * los fotogramas del directo de supervisión (live-view.md §6) sin pedirle a la cámara
 * un tercer stream.
 *
 *     cámara ──> SurfaceTexture (OES) ──┬─> pantalla (la superficie del TextureView)
 *                                       └─> FBO 1280x720 ─> glReadPixels ─> [alLeer]
 *
 * El HAL de Unisoc de la W1 no admite vídeo + YUV a la CPU a la vez (medido el
 * 2026-11-21), pero sí vídeo + una superficie de GPU: la cámara sigue con sus dos
 * streams de siempre, grabador y vista previa, y la evidencia no se entera.
 *
 * Solo lee píxeles cuando [quiere] dice que sí (hay un directo publicando); el resto
 * del tiempo dibuja la vista previa y nada más, que en la GPU de la W1 cuesta poco.
 *
 * Corre en un hilo propio para no retrasar los avisos de la cámara ni del grabador.
 */
internal class VistaPreviaGl(
    private val pantalla: Surface,
    private val anchoPantalla: Int,
    private val altoPantalla: Int,
    /** 1280x720 a 12 fps, salvo en las pruebas de debug ([PruebaDirecto]). */
    private val perfil: () -> PerfilDirecto,
    private val quiere: () -> Boolean,
    private val alLeer: (ByteArray, PerfilDirecto) -> Unit,
) {
    /** Lo que la cámara tiene que tener como destino en lugar de la pantalla. */
    lateinit var entrada: Surface
        private set
    private lateinit var surfaceTexture: SurfaceTexture

    private val hilo = HandlerThread("FalconGl").also { it.start() }
    private val handler = Handler(hilo.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var contexto: EGLContext = EGL14.EGL_NO_CONTEXT
    private var superficiePantalla: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null
    private var texOes = 0
    private var fbo = 0
    private var texFbo = 0
    private var programa = 0
    private var uTex = 0
    private var aPos = 0
    private var aTexCoord = 0
    private val matriz = FloatArray(16)
    private var anchoDirecto = PruebaDirecto.NORMAL.ancho
    private var altoDirecto = PruebaDirecto.NORMAL.alto
    private var pixeles = reservar(anchoDirecto, altoDirecto)
    private var salida = ByteArray(anchoDirecto * altoDirecto * 4)
    private var ultimaLecturaNs = 0L
    private var proximaLecturaNs = 0L
    @Volatile private var liberada = false

    /** Fotogramas de cámara recibidos y leídos para el directo, para el log. */
    @Volatile var recibidos = 0L
        private set
    @Volatile var leidos = 0L
        private set

    private fun reservar(ancho: Int, alto: Int): ByteBuffer =
        ByteBuffer.allocateDirect(ancho * alto * 4).order(ByteOrder.nativeOrder())

    /** Cambia el tamaño de lectura, en el hilo de la GPU. Solo pasa en las pruebas de debug. */
    private fun ajustar(p: PerfilDirecto) {
        if (p.ancho == anchoDirecto && p.alto == altoDirecto) return
        val nuevos = reservar(p.ancho, p.alto)
        val nuevaSalida = ByteArray(p.ancho * p.alto * 4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texFbo)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, p.ancho, p.alto, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        anchoDirecto = p.ancho
        altoDirecto = p.alto
        pixeles = nuevos
        salida = nuevaSalida
        Log.i(TAG, "lectura del directo a ${p.ancho}x${p.alto}")
    }

    private fun tocaLeer(ts: Long, p: PerfilDirecto): Boolean {
        val periodo = 1_000_000_000L / p.fps
        if (p.porCalendario) {
            if (ts < proximaLecturaNs) return false
            // Tras una pausa se empieza de nuevo, sin una ráfaga para ponerse al día.
            proximaLecturaNs = if (ts - proximaLecturaNs > periodo) ts + periodo else proximaLecturaNs + periodo
        } else if (ts - ultimaLecturaNs < periodo - 5_000_000L) {
            return false
        }
        ultimaLecturaNs = ts
        return true
    }

    private fun quad(invertirY: Boolean): FloatBuffer {
        val y1 = if (invertirY) -1f else 1f
        return ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // x, y, s, t — tira de dos triángulos a pantalla completa.
            put(floatArrayOf(
                -1f, y1, 0f, 1f,
                1f, y1, 1f, 1f,
                -1f, -y1, 0f, 0f,
                1f, -y1, 1f, 0f,
            ))
            position(0)
        }
    }

    // A pantalla, como lo pintaría el propio TextureView. Al FBO, con la Y invertida:
    // glReadPixels empieza por abajo y el fotograma tiene que salir derecho.
    private val quadPantalla = quad(invertirY = false)
    private val quadLectura = quad(invertirY = true)

    /** Monta EGL y la entrada. Lanza si la GPU no responde: el llamante vuelve al camino directo. */
    fun iniciar() {
        val listo = CountDownLatch(1)
        var fallo: Throwable? = null
        handler.post {
            try {
                montarEgl()
                montarGl()
                surfaceTexture = SurfaceTexture(texOes).apply {
                    setDefaultBufferSize(anchoPantalla, altoPantalla)
                }
                entrada = Surface(surfaceTexture)
                surfaceTexture.setOnFrameAvailableListener({ alLlegar() }, handler)
            } catch (t: Throwable) {
                fallo = t
            } finally {
                listo.countDown()
            }
        }
        if (!listo.await(5, TimeUnit.SECONDS)) fallo = IllegalStateException("la GPU no contestó en 5 s")
        fallo?.let { liberar(); throw it }
        Log.i(TAG, "vista previa por GPU lista (${anchoPantalla}x$altoPantalla, directo ${anchoDirecto}x$altoDirecto)")
    }

    private fun alLlegar() {
        if (liberada) return
        try {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matriz)
            recibidos++

            EGL14.eglMakeCurrent(display, superficiePantalla, superficiePantalla, contexto)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            dibujar(anchoPantalla, altoPantalla, quadPantalla)
            EGLExt.eglPresentationTimeANDROID(display, superficiePantalla, surfaceTexture.timestamp)
            EGL14.eglSwapBuffers(display, superficiePantalla)

            if (!quiere()) return
            val ts = surfaceTexture.timestamp
            val p = perfil()
            if (!tocaLeer(ts, p)) return
            ajustar(p)
            val t0 = System.nanoTime()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            dibujar(anchoDirecto, altoDirecto, quadLectura)
            pixeles.position(0)
            GLES20.glReadPixels(0, 0, anchoDirecto, altoDirecto, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixeles)
            pixeles.position(0)
            pixeles.get(salida)
            leidos++
            if (PruebaDirecto.midiendo) PruebaDirecto.anotar(System.nanoTime() - t0)
            alLeer(salida, p)
        } catch (e: Exception) {
            // Un fotograma que falla no puede tumbar la vista previa ni la grabación.
            Log.w(TAG, "fotograma: ${e.message}")
        }
    }

    private fun dibujar(ancho: Int, alto: Int, quad: FloatBuffer) {
        GLES20.glViewport(0, 0, ancho, alto)
        GLES20.glUseProgram(programa)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes)
        GLES20.glUniformMatrix4fv(uTex, 1, false, matriz, 0)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Suelta todo. La superficie del TextureView queda libre para la próxima sesión. */
    fun liberar() {
        liberada = true
        val hecho = CountDownLatch(1)
        handler.post {
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { entrada.release() }
            runCatching { surfaceTexture.release() }
            runCatching {
                if (programa != 0) GLES20.glDeleteProgram(programa)
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES20.glDeleteTextures(2, intArrayOf(texOes, texFbo), 0)
            }
            runCatching {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (superficiePantalla != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, superficiePantalla)
                if (contexto != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, contexto)
                EGL14.eglReleaseThread()
            }
            superficiePantalla = EGL14.EGL_NO_SURFACE
            contexto = EGL14.EGL_NO_CONTEXT
            hecho.countDown()
        }
        hecho.await(3, TimeUnit.SECONDS)
        hilo.quitSafely()
        Log.d(TAG, "vista previa por GPU liberada ($recibidos recibidos, $leidos al directo)")
    }

    private fun montarEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val atributos = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, atributos, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = configs[0]
        contexto = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(contexto != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        superficiePantalla = EGL14.eglCreateWindowSurface(display, config, pantalla, intArrayOf(EGL14.EGL_NONE), 0)
        check(superficiePantalla != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface: ${EGL14.eglGetError()}" }
        check(EGL14.eglMakeCurrent(display, superficiePantalla, superficiePantalla, contexto)) { "eglMakeCurrent" }
        // Sin esperar al vsync: con la pantalla apagada no lo hay, y el hilo no puede
        // quedarse parado mientras el directo sigue pidiendo fotogramas.
        EGL14.eglSwapInterval(display, 0)
    }

    private fun montarGl() {
        val t = IntArray(2)
        GLES20.glGenTextures(2, t, 0)
        texOes = t[0]; texFbo = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texFbo)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, anchoDirecto, altoDirecto, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texFbo, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "FBO incompleto" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        programa = GLES20.glCreateProgram()
        GLES20.glAttachShader(programa, shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec2 aPos; attribute vec2 aTex; uniform mat4 uTex; varying vec2 v;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); v = (uTex * vec4(aTex, 0.0, 1.0)).xy; }
        """))
        GLES20.glAttachShader(programa, shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; varying vec2 v; uniform samplerExternalOES s;
            void main() { gl_FragColor = texture2D(s, v); }
        """))
        GLES20.glLinkProgram(programa)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(programa, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "programa: ${GLES20.glGetProgramInfoLog(programa)}" }
        uTex = GLES20.glGetUniformLocation(programa, "uTex")
        aPos = GLES20.glGetAttribLocation(programa, "aPos")
        aTexCoord = GLES20.glGetAttribLocation(programa, "aTex")
    }

    private fun shader(tipo: Int, codigo: String): Int {
        val s = GLES20.glCreateShader(tipo)
        GLES20.glShaderSource(s, codigo.trimIndent())
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "shader: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }
}
