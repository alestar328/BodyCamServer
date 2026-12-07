package com.falconone.bodycamserver

import android.content.Context
import android.content.Intent
import android.os.Environment
import com.falconone.bodycamserver.EstadoIncidente.Etapa
import com.falconone.bodycamserver.EstadoIncidente.Fichero
import com.falconone.bodycamserver.EstadoIncidente.Marca
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * El UploadService y el ChunkedUploader reales contra servidores en 127.0.0.1. Los
 * incidentes son inventados, y nada sale de este PC.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class SubidaTest {

    private data class Peticion(val metodo: String, val ruta: String, val autorizacion: String?)

    /** Servidor tus mínimo: crea una sesión, acepta los bytes y confirma el hash. */
    private class Servidor : AutoCloseable {
        private val socket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val peticiones: MutableList<Peticion> = Collections.synchronizedList(mutableListOf())
        val base = "http://127.0.0.1:${socket.localPort}/files/"
        @Volatile var location = "/files/sesion"
        @Volatile var offset = 0L
        @Volatile var alRecibir: (Peticion) -> Unit = {}
        @Volatile var rechazo: String? = null

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching { socket.accept().use { atender(it) } }
            }
        }

        private fun linea(e: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val c = e.read()
                if (c < 0 || c == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(c.toChar())
            }
        }

        private fun atender(s: Socket) {
            val e = s.getInputStream().buffered()
            val (metodoHttp, ruta) = linea(e).split(' ')
            val cabeceras = generateSequence { linea(e).ifEmpty { null } }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val cuerpo = cabeceras["content-length"]?.toLong() ?: 0L
            repeat(cuerpo.toInt()) { e.read() }
            val metodo = cabeceras["x-http-method-override"] ?: metodoHttp
            val p = Peticion(metodo, ruta, cabeceras["authorization"])
            peticiones += p
            alRecibir(p)
            val respuesta = when {
                rechazo != null -> "401 No\r\nX-Error-Code: $rechazo\r\nContent-Length: 0"
                metodo == "POST" -> { offset = 0; "201 Created\r\nLocation: $location\r\nContent-Length: 0" }
                metodo == "HEAD" -> "200 OK\r\nUpload-Offset: $offset\r\nContent-Length: 0"
                metodo == "PATCH" -> { offset += cuerpo; "204 No Content\r\nUpload-Offset: $offset" }
                else -> """{"verified":true}""".let { "200 OK\r\nContent-Length: ${it.length}\r\n\r\n$it" }
            }
            val fin = if (metodo == "GET" && rechazo == null) "" else "\r\n\r\n"
            s.getOutputStream().apply {
                write("HTTP/1.1 ${respuesta.replaceFirst("\r\n", "\r\nConnection: close\r\n")}$fin".toByteArray())
                flush()
            }
        }

        override fun close() = socket.close()
    }

    private lateinit var app: Context
    private lateinit var nexus: Servidor
    private lateinit var otro: Servidor
    private val raiz get() = File(Environment.getExternalStorageDirectory(), "FalconOne")

    @Before fun preparar() {
        AlmacenVacio.instalar()
        // Estos tests son de la subida CON transcripción; apagada se prueba aparte.
        Transcriber.activa = true
        app = RuntimeEnvironment.getApplication()
        raiz.deleteRecursively()
        raiz.mkdirs()
        File(app.filesDir, "incidents").deleteRecursively()
        nexus = Servidor()
        otro = Servidor()
        // Deja sin efecto el token y el rechazo de otros tests.
        UploadConfig.prestarToken("x", 60, null)
        UploadConfig.retirarToken()
        conf(nexus.base)
    }

    @After fun cerrar() { nexus.close(); otro.close() }

    private fun conf(base: String, extra: String = "") =
        File(raiz, "upload.conf").writeText("base_url=$base\n$extra")

    private fun fichero() = File(raiz, "pieza.fev").apply { writeText("contenido cifrado") }

    private fun subir(f: File = fichero()) = ChunkedUploader.upload(f, "huella", mapOf("kind" to "evidence"))

    // ── ChunkedUploader ──────────────────────────────────────────────────────

    @Test fun `una subida normal llega entera y con un solo token`() {
        UploadConfig.prestarToken("agente", 600, null)
        val r = subir()
        assertTrue(r.error, r.delivered)
        assertEquals(listOf("POST", "PATCH", "GET"), nexus.peticiones.map { it.metodo })
        assertEquals(setOf<String?>("Bearer agente"), nexus.peticiones.map { it.autorizacion }.toSet())
        assertNull(UploadSessions.urlFor("huella", fichero().length()))
    }

    @Test fun `contra el stub local vale la credencial de pruebas`() {
        assertTrue(subir().delivered)
        assertEquals("Bearer stub-token", nexus.peticiones.first().autorizacion)
    }

    @Test fun `una Location de otro origen no recibe nada ni se guarda`() {
        UploadConfig.prestarToken("agente", 600, null)
        nexus.location = otro.base + "robada"
        val r = subir()
        assertFalse(r.delivered)
        assertNull(r.rejection)
        assertEquals(0, otro.peticiones.size)
        assertEquals(listOf("POST"), nexus.peticiones.map { it.metodo })
        assertNull(UploadSessions.urlFor("huella", fichero().length()))
        assertEquals("agente", UploadConfig.credencialPara(nexus.base)?.token)
    }

    @Test fun `una sesion guardada de otro origen se descarta y se abre otra`() {
        UploadConfig.prestarToken("agente", 600, null)
        UploadSessions.remember("huella", otro.base + "vieja", fichero().length())
        assertTrue(subir().delivered)
        assertEquals(0, otro.peticiones.size)
        assertEquals("POST", nexus.peticiones.first().metodo)
    }

    @Test fun `una sesion guardada del mismo origen se reanuda`() {
        UploadConfig.prestarToken("agente", 600, null)
        UploadSessions.remember("huella", nexus.base + "sesion", fichero().length())
        assertTrue(subir().delivered)
        assertEquals("HEAD", nexus.peticiones.first().metodo)
    }

    @Test fun `cambiar base_url a mitad no cambia el destino`() {
        UploadConfig.prestarToken("agente", 600, null)
        nexus.alRecibir = { conf(otro.base) }
        assertTrue(subir().delivered)
        assertEquals(0, otro.peticiones.size)
    }

    @Test fun `un token nuevo a mitad no se mezcla ni se retira por el rechazo del anterior`() {
        UploadConfig.prestarToken("viejo", 600, null)
        nexus.alRecibir = { UploadConfig.prestarToken("nuevo", 600, null) }
        nexus.rechazo = "token_invalid"
        val r = subir()
        assertEquals("token_invalid", r.rejection)
        assertEquals(listOf<String?>("Bearer viejo"), nexus.peticiones.map { it.autorizacion })
        assertEquals("nuevo", UploadConfig.credencialPara(nexus.base)?.token)
        assertNull(UploadConfig.rechazadoPor)
    }

    @Test fun `todas las peticiones de un intento llevan la misma credencial`() {
        UploadConfig.prestarToken("viejo", 600, null)
        nexus.alRecibir = { if (it.metodo == "POST") UploadConfig.prestarToken("nuevo", 600, null) }
        assertTrue(subir().delivered)
        // El segundo intento (GET /status) ya coge la credencial nueva.
        assertEquals(
            listOf<String?>("Bearer viejo", "Bearer viejo", "Bearer nuevo"),
            nexus.peticiones.map { it.autorizacion },
        )
    }

    @Test fun `https sin token prestado no tiene credencial aunque haya token en upload conf`() {
        val https = "https://127.0.0.1:1/files/"
        conf(https, "token=de-pruebas\n")
        assertFalse(UploadConfig.hayCredencial())
        assertEquals("sin credencial", subir().error)
        assertNull(UploadConfig.credencialPara("https://127.0.0.1:1/api/sos/start"))
        UploadConfig.prestarToken("caducado", -1, null)
        assertFalse(UploadConfig.hayCredencial())
        UploadConfig.prestarToken("agente", 600, null)
        assertTrue(UploadConfig.hayCredencial())
    }

    // ── UploadService ────────────────────────────────────────────────────────

    private val id = "INC_000900"
    private val publica get() = File(raiz, "incidents/$id")
    private val privada get() = File(app.filesDir, "incidents/$id")

    private fun tratar(extra: String) {
        val servicio = Robolectric.buildService(UploadService::class.java).create().get()
        UploadService::class.java.getDeclaredMethod("onHandleIntent", Intent::class.java)
            .apply { isAccessible = true }
            .invoke(servicio, Intent().putExtra(extra, id))
    }

    private fun todoLoQueSePuedeSubir() = listOf(
        UploadService.EXTRA_INCIDENT_ID, UploadService.EXTRA_TRANSCRIPT_ID,
    ).forEach { tratar(it) }

    /** Los ficheros de las dos carpetas con su contenido. */
    private fun foto(): Map<String, String> = listOf(publica, privada).flatMap { d ->
        d.walkTopDown().filter { it.isFile }.map { it.path to it.readText() }.toList()
    }.toMap()

    private fun encolados(): Int {
        var n = 0
        while (shadowOf(app as android.app.Application).nextStartedService != null) n++
        return n
    }

    private fun incidente(segmentos: Int, conManifest: Boolean, conTranscripcion: Boolean = true) {
        publica.mkdirs(); privada.mkdirs()
        val videos = (1..segmentos).map { n ->
            File(publica, "AG_20261129_10000$n.mp4").apply { writeText("video$n") }
        }
        if (conTranscripcion) {
            File(publica, "transcript").mkdirs()
            File(publica, "transcript/AG.transcript.json.fev").writeText("cifrada")
        }
        if (!conManifest) return
        val fev = File(publica, videos[0].name + ".fev").apply { writeText("cifrado") }
        File(publica, "manifest.json.fev").writeText("manifest cifrado")
        val arr = JSONArray()
        videos.forEach { arr.put(JSONObject().put("filename", it.name).put("size_bytes", it.length())) }
        File(privada, "manifest.json").writeText(
            JSONObject().put("stopped_epoch_ms", 1000).put("segment_count", segmentos).put("segments", arr)
                .put("crypto", JSONObject().put("encrypted_filename", fev.name)
                    .put("encrypted_bytes", fev.length())
                    .put("sha256_cipher", EvidenceCrypto.sha256(fev)).put("sha256_plain", "00"))
                .toString()
        )
    }

    private fun comprobarRetenido() {
        UploadConfig.prestarToken("agente", 600, null)
        File(privada, "upload.json").writeText("""{"delivered":false,"error":"anterior"}""")
        val antes = foto()
        todoLoQueSePuedeSubir()
        encolados()
        UploadService.resumePending(app)
        assertEquals("encolados", 0, encolados())
        assertEquals("peticiones", 0, nexus.peticiones.size)
        assertEquals("ficheros", antes, foto())
    }

    @Test fun `doce segmentos sin manifest no envian, cifran ni cambian nada`() {
        incidente(12, conManifest = false)
        comprobarRetenido()
    }

    @Test fun `tres segmentos con manifest tampoco`() {
        incidente(3, conManifest = true)
        comprobarRetenido()
    }

    @Test fun `uno abierto o fallido tampoco, aunque el manifest cuadre`() {
        incidente(1, conManifest = true)
        EstadoIncidente.marcar(privada, Marca(Etapa.ABIERTO))
        comprobarRetenido()
        EstadoIncidente.marcar(privada, Marca(Etapa.FALLIDO, motivo = "prueba"))
        comprobarRetenido()
    }

    @Test fun `un recibo entregado no abre la puerta al proxy de un incidente parcial`() {
        incidente(3, conManifest = true, conTranscripcion = false)
        File(publica, "proxy").mkdirs()
        File(publica, "proxy/p.mp4.fev").writeText("proxy")
        File(privada, "upload.json").writeText("""{"delivered":true}""")
        UploadConfig.prestarToken("agente", 600, null)
        val antes = foto()
        tratar(UploadService.EXTRA_INCIDENT_ID)
        UploadService.resumePending(app)
        assertEquals(0, encolados())
        assertEquals(0, nexus.peticiones.size)
        assertEquals(antes, foto())
    }

    @Test fun `sin credencial para https un incidente cerrado espera sin cambiar nada`() {
        incidente(1, conManifest = true)
        conf("https://127.0.0.1:1/files/", "token=de-pruebas\n")
        val antes = foto()
        todoLoQueSePuedeSubir()
        UploadService.resumePending(app)
        assertEquals(0, encolados())
        assertEquals(antes, foto())
    }

    @Test fun `un incidente cerrado se sube y deja su recibo`() {
        incidente(1, conManifest = true)
        val v = File(publica, "AG_20261129_100001.mp4").let { Fichero(it.name, it.length()) }
        for (e in listOf(Etapa.ABIERTO, Etapa.ENSAMBLADO, Etapa.CERRADO)) {
            assertTrue(EstadoIncidente.marcar(privada, Marca(e, v)))
        }
        UploadConfig.prestarToken("agente", 600, null)
        encolados()
        UploadService.resumePending(app)
        assertEquals("transcripción e incidente", 2, encolados())
        todoLoQueSePuedeSubir()
        assertTrue(UploadService.isDelivered(id))
        assertTrue(UploadService.isTranscriptDelivered(id))
        assertEquals(3, nexus.peticiones.count { it.metodo == "POST" })   // manifest, vídeo y transcripción
        assertEquals(setOf<String?>("Bearer agente"), nexus.peticiones.map { it.autorizacion }.toSet())
    }

    @Test fun `unido sin cerrar sube solo la transcripcion`() {
        incidente(1, conManifest = false)
        val v = File(publica, "AG_20261129_100001.mp4").let { Fichero(it.name, it.length()) }
        EstadoIncidente.marcar(privada, Marca(Etapa.ABIERTO))
        EstadoIncidente.marcar(privada, Marca(Etapa.ENSAMBLADO, v))
        UploadConfig.prestarToken("agente", 600, null)
        todoLoQueSePuedeSubir()
        assertTrue(UploadService.isTranscriptDelivered(id))
        assertFalse(UploadService.isDelivered(id))
        assertEquals(1, nexus.peticiones.count { it.metodo == "POST" })
    }

    // ── La marca de «no subir» ───────────────────────────────────────────────

    private val video get() = File(publica, "AG_20261129_100001.mp4").let { Fichero(it.name, it.length()) }

    private fun etapas(vararg e: Etapa) = e.forEach { assertTrue(EstadoIncidente.marcar(privada, Marca(it, video))) }

    /** Un incidente cerrado y listo para salir entero, con la marca puesta. */
    private fun cerradoYFrenado(conTranscripcion: Boolean = true) {
        incidente(1, conManifest = true, conTranscripcion = conTranscripcion)
        assertTrue(NoSubir.frenar(id))
        etapas(Etapa.ABIERTO, Etapa.ENSAMBLADO, Etapa.CERRADO)
        UploadConfig.prestarToken("agente", 600, null)
        encolados()
    }

    private fun posts() = nexus.peticiones.count { it.metodo == "POST" }

    @Test fun `al parar la marca esta en disco antes de preguntar y de cerrar`() {
        val pasos = mutableListOf<String>()
        NoSubir.alParar(id, true,
            preguntar = { pasos += "preguntar ${NoSubir.frenado(id)}" },
            cerrar = { pasos += "cerrar ${NoSubir.frenado(id)}" },
            avisar = { pasos += "avisar" })
        assertEquals(listOf("preguntar true", "cerrar true"), pasos)
    }

    @Test fun `una parada sin pregunta no pone marca`() {
        val pasos = mutableListOf<String>()
        NoSubir.alParar(id, false, { pasos += "preguntar" }, { pasos += "cerrar" }, { pasos += "avisar" })
        assertEquals(listOf("cerrar"), pasos)
        assertFalse(NoSubir.frenado(id))
    }

    @Test fun `si la marca no se puede guardar ni pregunta ni cierra`() {
        privada.parentFile!!.mkdirs()
        privada.writeText("no es una carpeta")
        val pasos = mutableListOf<String>()
        NoSubir.alParar(id, true, { pasos += "preguntar" }, { pasos += "cerrar" }, { pasos += "avisar" })
        assertEquals(listOf("avisar"), pasos)
        privada.delete()
    }

    @Test fun `sin un Si no sale nada, tampoco al arrancar`() {
        // Lo mismo para «No», 30 s sin respuesta, otra grabación o un apagado: ninguno
        // toca la marca.
        cerradoYFrenado()
        comprobarRetenido()
        UploadService.encolar(app, id)
        UploadService.startTranscript(app, id)
        assertEquals(0, encolados())
    }

    @Test fun `con un Si sale todo, y encolarlo dos veces no lo sube dos veces`() {
        cerradoYFrenado()
        assertTrue(NoSubir.permitir(id))
        UploadService.encolar(app, id)
        assertEquals("transcripción e incidente", 2, encolados())
        todoLoQueSePuedeSubir()
        assertTrue(UploadService.isDelivered(id) && UploadService.isTranscriptDelivered(id))
        assertEquals(3, posts())
        todoLoQueSePuedeSubir()
        assertEquals(3, posts())
    }

    @Test fun `con la transcripcion apagada sale solo el video, aunque haya una de antes`() {
        Transcriber.activa = false
        cerradoYFrenado()   // con una transcripción ya cifrada en disco
        assertTrue(NoSubir.permitir(id))
        UploadService.encolar(app, id)
        assertEquals("solo el vídeo", 1, encolados())
        UploadService.startTranscript(app, id)
        assertEquals("la transcripción no se encola", 0, encolados())
        todoLoQueSePuedeSubir()
        assertTrue(UploadService.isDelivered(id))
        assertFalse(UploadService.isTranscriptDelivered(id))
    }

    @Test fun `con la transcripcion apagada no se encola ni retiene el claro`() {
        Transcriber.activa = false
        cerradoYFrenado(conTranscripcion = false)
        val mp4 = File(publica, "AG.mp4").apply { writeText("video") }
        Transcriber.enqueue(app, id, mp4)
        assertFalse(File(Transcriber.dirOf(id), "pending.json").exists())
        assertEquals(Transcriber.Estado.NONE, Transcriber.estado(id))
        // Una marca de pendiente de una build anterior no retiene el claro.
        File(Transcriber.dirOf(id).also { it.mkdirs() }, "pending.json").writeText("{}")
        assertFalse(Transcriber.necesitaElVideo(id))
    }

    @Test fun `si la transcripcion acaba antes del Si la encola el Si`() {
        cerradoYFrenado()
        UploadService.startTranscript(app, id)   // lo que hace Transcriber al terminar
        assertEquals(0, encolados())
        NoSubir.permitir(id)
        UploadService.encolar(app, id)
        assertEquals(2, encolados())
    }

    @Test fun `si la transcripcion acaba despues del Si se encola ella`() {
        cerradoYFrenado(conTranscripcion = false)
        NoSubir.permitir(id)
        UploadService.encolar(app, id)
        assertEquals("solo el vídeo", 1, encolados())
        File(publica, "transcript").mkdirs()
        File(publica, "transcript/AG.transcript.json.fev").writeText("cifrada")
        UploadService.startTranscript(app, id)
        assertEquals(1, encolados())
    }

    @Test fun `una transcripcion a medio cifrar no cuenta como lista`() {
        cerradoYFrenado(conTranscripcion = false)
        File(publica, "transcript").mkdirs()
        File(publica, "transcript/AG.transcript.json.fev.tmp").writeText("a medias")
        assertNull(Transcriber.sealed(id))
        NoSubir.permitir(id)
        UploadService.encolar(app, id)
        assertEquals(1, encolados())
    }

    @Test fun `un Si o UPLOAD_RESUME antes del cierre espera a que se cierre`() {
        incidente(1, conManifest = true, conTranscripcion = false)
        assertTrue(NoSubir.frenar(id))
        etapas(Etapa.ABIERTO, Etapa.ENSAMBLADO)
        UploadConfig.prestarToken("agente", 600, null)
        assertTrue(UploadCancel.reanudar(id))
        UploadService.encolar(app, id)
        tratar(UploadService.EXTRA_INCIDENT_ID)
        assertEquals("aún sin cerrar", 0, posts())
        encolados()
        etapas(Etapa.CERRADO)
        UploadService.startIncident(app, id)   // lo que hace el final del cierre
        assertEquals(1, encolados())
        tratar(UploadService.EXTRA_INCIDENT_ID)
        assertTrue(UploadService.isDelivered(id))
    }

    @Test fun `si la marca no se puede quitar no sale nada`() {
        cerradoYFrenado()
        val marca = File(privada, NoSubir.MARCA)
        marca.delete()
        File(marca, "dentro").apply { parentFile!!.mkdirs() }.writeText("x")   // delete() falla
        assertFalse(NoSubir.permitir(id))
        assertFalse(UploadCancel.reanudar(id))
        comprobarRetenido()
    }

    @Test fun `con las dos marcas hacen falta las dos, y UPLOAD_RESUME las quita`() {
        cerradoYFrenado()
        assertTrue(UploadCancel.cancelar(id))
        assertTrue(NoSubir.permitir(id))
        assertTrue("el Sí no quita la cancelación", UploadCancel.cancelado(id))
        tratar(UploadService.EXTRA_INCIDENT_ID)
        assertEquals(0, posts())

        assertTrue(NoSubir.frenar(id))
        assertTrue(UploadCancel.reanudar(id))
        assertFalse(UploadCancel.cancelado(id) || NoSubir.frenado(id))
        UploadService.encolar(app, id)
        assertEquals(2, encolados())
    }

    @Test fun `UPLOAD_CANCEL sigue sin frenar la transcripcion`() {
        cerradoYFrenado()
        NoSubir.permitir(id)
        UploadCancel.cancelar(id)
        todoLoQueSePuedeSubir()
        assertTrue(UploadService.isTranscriptDelivered(id))
        assertFalse(UploadService.isDelivered(id))
        assertEquals(1, posts())
    }

    @Test fun `el telefono ve cualquiera de las dos como cancelado`() {
        cerradoYFrenado()
        fun cancelado() = UploadCancel.resumen().single { it.first == id }.third
        assertTrue(cancelado())
        NoSubir.permitir(id)
        assertFalse(cancelado())
        UploadCancel.cancelar(id)
        assertTrue(cancelado())
    }

    @Test fun `una marca puesta tras abrir la sesion corta antes de enviar datos`() {
        for (pieza in listOf(UploadService.EXTRA_TRANSCRIPT_ID, UploadService.EXTRA_INCIDENT_ID)) {
            cerradoDeNuevo()
            nexus.alRecibir = { if (it.metodo == "POST") NoSubir.frenar(id) }
            tratar(pieza)
            assertEquals(pieza, listOf("POST"), nexus.peticiones.map { it.metodo })
        }
    }

    @Test fun `tampoco se envian datos del proxy`() {
        cerradoYFrenado()
        File(publica, "proxy").mkdirs()
        val proxy = File(publica, "proxy/p.mp4.fev").apply { writeText("proxy") }
        val manifest = File(privada, "manifest.json")
        manifest.writeText(
            JSONObject(manifest.readText()).put("proxy", JSONObject().put("encrypted_filename", proxy.name)
                .put("sha256_cipher", EvidenceCrypto.sha256(proxy)).put("width", 1264).put("height", 720)
                .put("fps", 15)).toString()
        )
        File(privada, "upload.json").writeText("""{"delivered":true}""")   // solo queda el proxy
        NoSubir.permitir(id)
        nexus.alRecibir = { if (it.metodo == "POST") NoSubir.frenar(id) }
        tratar(UploadService.EXTRA_INCIDENT_ID)
        assertEquals(listOf("POST"), nexus.peticiones.map { it.metodo })
        assertTrue(proxy.isFile)
    }

    private fun cerradoDeNuevo() {
        publica.deleteRecursively(); privada.deleteRecursively()
        nexus.peticiones.clear()
        nexus.alRecibir = {}
        cerradoYFrenado()
        // Otro contenido en cada vuelta: con el mismo se reanudaría la sesión anterior.
        File(publica, "manifest.json.fev").writeText("manifest ${System.nanoTime()}")
        File(publica, "transcript/AG.transcript.json.fev").writeText("cifrada ${System.nanoTime()}")
        NoSubir.permitir(id)
    }

    // ── Los comandos Bluetooth, por el processCommand real ───────────────────

    /** Un objeto sin pasar por su constructor, que necesitaría claves del Keystore. */
    private fun sinConstruir(c: Class<*>): Any {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, c)
    }

    private fun poner(en: Any, campo: String, valor: Any) =
        en.javaClass.getDeclaredField(campo).apply { isAccessible = true }.set(en, valor)

    /** Lo que contesta la unidad a [linea], con un teléfono acreditado y canal cifrado. */
    private fun comando(linea: String): String {
        val servicio = Robolectric.buildService(BtServerService::class.java).get()
        val tipo = { campo: String -> BtServerService::class.java.getDeclaredField(campo).type }
        val emparejado = sinConstruir(tipo("emparejamiento"))
        poner(emparejado, "telefonoAutenticado", "telefono-de-prueba")
        poner(servicio, "emparejamiento", emparejado)
        poner(servicio, "canal", sinConstruir(tipo("canal")))
        return BtServerService::class.java.getDeclaredMethod("processCommand", String::class.java)
            .apply { isAccessible = true }.invoke(servicio, linea) as String
    }

    @Test fun `un TOKEN nuevo no sube nada con la marca, y sin ella si`() {
        cerradoYFrenado()
        UploadConfig.retirarToken()
        val antes = foto()
        assertEquals("TOKEN_OK", comando("TOKEN:nuevo:600").trim())
        assertEquals("nuevo", UploadConfig.credencialPara(nexus.base)?.token)
        assertEquals(0, encolados())
        todoLoQueSePuedeSubir()   // intents encolados de antes
        assertEquals(0, nexus.peticiones.size)
        assertEquals(antes, foto())

        NoSubir.permitir(id)
        comando("TOKEN:otro:600")
        assertEquals("transcripción e incidente", 2, encolados())
    }

    @Test fun `UPLOAD_RESUME en cada estado encola cada pieza cuando esta lista`() {
        incidente(1, conManifest = true, conTranscripcion = false)
        UploadConfig.prestarToken("agente", 600, null)
        val transcripcion = File(publica, "transcript/AG.transcript.json.fev")
        fun resume() {
            assertTrue(NoSubir.frenar(id))
            encolados()
            assertTrue(comando("UPLOAD_RESUME:$id").startsWith("OK"))
            assertFalse(NoSubir.frenado(id))
        }
        fun subirTodo() = todoLoQueSePuedeSubir().also { encolados() }

        etapas(Etapa.ABIERTO)
        resume(); subirTodo()
        assertEquals("abierto", 0, posts())

        etapas(Etapa.ENSAMBLADO)
        resume(); subirTodo()
        assertEquals("unido, transcribiendo", 0, posts())

        transcripcion.parentFile!!.mkdirs()
        transcripcion.writeText("cifrada")
        resume()
        assertEquals("transcripción e intento del vídeo", 2, encolados())
        subirTodo()
        assertEquals("unido, con transcripción", 1, posts())
        assertTrue(UploadService.isTranscriptDelivered(id))
        assertFalse(UploadService.isDelivered(id))

        etapas(Etapa.CERRADO)
        resume()
        assertEquals("solo el vídeo", 1, encolados())
        subirTodo()
        assertTrue("cerrado", UploadService.isDelivered(id))
        assertEquals("transcripción, manifest y vídeo, una vez cada uno", 3, posts())
    }

    @Test fun `UPLOAD_RESUME da error y no encola si la marca no se puede quitar`() {
        cerradoYFrenado()
        val marca = File(privada, NoSubir.MARCA)
        marca.delete()
        File(marca, "dentro").apply { parentFile!!.mkdirs() }.writeText("x")
        assertFalse(comando("UPLOAD_RESUME:$id").startsWith("OK"))
        assertEquals(0, encolados())
    }
}
