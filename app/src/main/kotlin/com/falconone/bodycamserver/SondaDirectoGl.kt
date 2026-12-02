package com.falconone.bodycamserver

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Solo para [SondaDirecto] (debug, 2026-11-21): la vista previa de la cámara como
 * SurfaceTexture en un contexto GL propio, reducida a [ancho]x[alto] en un FBO y
 * leída con glReadPixels. Es el camino que el HAL de Unisoc permite junto al vídeo
 * (no admite vídeo + YUV a la CPU). Todo corre en el hilo de [Handler].
 */
internal class LectorGl(private val ancho: Int, private val alto: Int, private val fps: Int = 12) {

    lateinit var surface: Surface
        private set
    private lateinit var surfaceTexture: SurfaceTexture

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var contexto: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texOes = 0
    private var fbo = 0
    private var texFbo = 0
    private var programa = 0
    private val matriz = FloatArray(16)
    private val pixeles = ByteBuffer.allocateDirect(ancho * alto * 4).order(ByteOrder.nativeOrder())
    private var ultimaLecturaNs = 0L

    // Cuadro a pantalla completa; la Y de la posición va invertida para que la
    // lectura (origen abajo a la izquierda) salga derecha.
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, 1f, 0f, 0f,
                1f, 1f, 1f, 0f,
                -1f, -1f, 0f, 1f,
                1f, -1f, 1f, 1f,
            ))
            position(0)
        }

    fun iniciar(handler: Handler, alRecibir: () -> Unit, alLeer: (ByteArray, Long) -> Unit) {
        val listo = CountDownLatch(1)
        var fallo: Throwable? = null
        handler.post {
            try {
                montarEgl()
                montarGl()
                surfaceTexture = SurfaceTexture(texOes).apply { setDefaultBufferSize(1280, 720) }
                surface = Surface(surfaceTexture)
                surfaceTexture.setOnFrameAvailableListener({ st ->
                    st.updateTexImage()
                    alRecibir()
                    val ts = st.timestamp
                    if (ts - ultimaLecturaNs >= 1_000_000_000L / fps - 5_000_000L) {
                        ultimaLecturaNs = ts
                        st.getTransformMatrix(matriz)
                        alLeer(leer(), ts)
                    }
                }, handler)
            } catch (t: Throwable) {
                fallo = t
            } finally {
                listo.countDown()
            }
        }
        listo.await(5, TimeUnit.SECONDS)
        fallo?.let { throw it }
    }

    fun liberar(handler: Handler) {
        val hecho = CountDownLatch(1)
        handler.post {
            runCatching { surfaceTexture.release(); surface.release() }
            runCatching {
                GLES20.glDeleteProgram(programa)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES20.glDeleteTextures(2, intArrayOf(texOes, texFbo), 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, pbuffer)
                EGL14.eglDestroyContext(display, contexto)
                EGL14.eglTerminate(display)
            }
            hecho.countDown()
        }
        hecho.await(3, TimeUnit.SECONDS)
    }

    private fun montarEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val atributos = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, atributos, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        contexto = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0],
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, contexto)) { "eglMakeCurrent" }
    }

    private fun montarGl() {
        val t = IntArray(2)
        GLES20.glGenTextures(2, t, 0)
        texOes = t[0]; texFbo = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texFbo)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, ancho, alto, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texFbo, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "FBO incompleto" }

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

    private fun leer(): ByteArray {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, ancho, alto)
        GLES20.glUseProgram(programa)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texOes)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(programa, "uTex"), 1, false, matriz, 0)
        val aPos = GLES20.glGetAttribLocation(programa, "aPos")
        val aTex = GLES20.glGetAttribLocation(programa, "aTex")
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        pixeles.position(0)
        GLES20.glReadPixels(0, 0, ancho, alto, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixeles)
        val salida = ByteArray(ancho * alto * 4)
        pixeles.position(0)
        pixeles.get(salida)
        return salida
    }
}
