package com.falconone.bodycamserver

import com.falconone.bodycamserver.EstadoIncidente.Etapa
import com.falconone.bodycamserver.EstadoIncidente.Fichero
import com.falconone.bodycamserver.EstadoIncidente.Lectura
import com.falconone.bodycamserver.EstadoIncidente.Marca
import com.falconone.bodycamserver.EstadoIncidente.Salida
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Con Robolectric solo por el org.json de Android; los ficheros son temporales. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class EstadoIncidenteTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var publica: File
    private lateinit var privada: File
    private val video = Fichero("AG_20261129_100000.mp4", 5)

    @Before fun preparar() {
        publica = tmp.newFolder("publica")
        privada = tmp.newFolder("privada")
    }

    private fun mp4(nombre: String = video.nombre, texto: String = "video") =
        File(publica, nombre).writeText(texto)

    private fun manifest(
        parada: Long = 1000, cuenta: Int = 1, segmentos: List<Fichero> = listOf(video), cifrado: Fichero? = null,
    ) {
        val arr = JSONArray()
        segmentos.forEach { arr.put(JSONObject().put("filename", it.nombre).put("size_bytes", it.bytes)) }
        val j = JSONObject().put("stopped_epoch_ms", parada).put("segment_count", cuenta).put("segments", arr)
            .put("proxy", JSONObject().put("encrypted_filename", "p.mp4.fev"))
        cifrado?.let {
            j.put("crypto", JSONObject().put("encrypted_filename", it.nombre).put("encrypted_bytes", it.bytes))
        }
        File(privada, "manifest.json").writeText(j.toString())
    }

    private fun hechos() = EstadoIncidente.leer(publica, privada)
    private fun retenido(s: Salida = Salida.EVIDENCIA) = EstadoIncidente.retencion(hechos(), s)
    private fun marcar(e: Etapa, v: Fichero? = null) = EstadoIncidente.marcar(privada, Marca(e, v))

    private fun cerrar() {
        assertTrue(marcar(Etapa.ABIERTO) && marcar(Etapa.ENSAMBLADO, video) && marcar(Etapa.CERRADO, video))
    }

    // ── Incidentes antiguos, sin marca ───────────────────────────────────────

    @Test fun `INC_000049 doce segmentos sin manifest`() {
        (10..21).forEach { mp4("AG_20261124_1546$it.mp4") }
        assertNotNull(retenido())
        assertNotNull(retenido(Salida.TRANSCRIPCION))
    }

    @Test fun `un solo mp4 sin manifest`() { mp4(); assertNotNull(retenido()) }

    @Test fun `INC_000036 tres segmentos con manifest y uno vacio`() {
        val tres = listOf(Fichero("a.mp4", 5), Fichero("b.mp4", 5), Fichero("c.mp4", 0))
        mp4("a.mp4"); mp4("b.mp4"); mp4("c.mp4", "")
        manifest(cuenta = 3, segmentos = tres)
        assertNotNull(retenido())
    }

    @Test fun `antiguo correcto con y sin crypto`() {
        mp4()
        manifest()
        assertNull(retenido())
        manifest(cifrado = Fichero("x.fev", 9))
        assertNull(retenido())
    }

    @Test fun `antiguo que no cuadra`() {
        mp4()
        manifest(segmentos = listOf(video.copy(bytes = 6))); assertNotNull("tamaño", retenido())
        manifest(segmentos = listOf(video.copy(nombre = "otro.mp4"))); assertNotNull("nombre", retenido())
        manifest(parada = 0); assertNotNull("sin parada", retenido())
        manifest(cuenta = 2); assertNotNull("cuenta", retenido())
        manifest(); mp4("extra.mp4"); assertNotNull("sobra un mp4", retenido())
    }

    @Test fun `antiguo con el mp4 vacio`() {
        mp4(texto = "")
        manifest(segmentos = listOf(video.copy(bytes = 0)))
        assertNotNull(retenido())
    }

    @Test fun `manifest danado`() {
        mp4()
        File(privada, "manifest.json").writeText("{ a medias")
        assertNotNull(retenido())
    }

    @Test fun `restos de una union cortada`() {
        mp4()
        manifest()
        File(publica, EstadoIncidente.TEMPORAL).writeText("x")
        assertNotNull(retenido())
        File(publica, EstadoIncidente.TEMPORAL).delete()
        File(publica, EstadoIncidente.PIEZAS).mkdirs()
        File(publica, "${EstadoIncidente.PIEZAS}/a.mp4").writeText("x")
        assertNotNull(retenido())
    }

    @Test fun `sin el claro hace falta el fev entero del manifest`() {
        manifest(cifrado = Fichero("v.fev", 4))
        assertNotNull("sin .fev", retenido())
        File(publica, "v.fev").writeText("cif")
        assertNotNull(".fev a medias", retenido())
        File(publica, "v.fev").writeText("cifr")
        assertNull(retenido())
        manifest(cifrado = Fichero("../v.fev", 4))
        assertNotNull("ruta fuera de la carpeta", retenido())
    }

    // ── Con marca ────────────────────────────────────────────────────────────

    @Test fun `uno nuevo sin marca no pasa por antiguo`() {
        mp4()
        manifest()
        File(privada, "officer.json").writeText("""{"${EstadoIncidente.CONTROL}":1}""")
        assertNotNull(retenido())
    }

    @Test fun `cada etapa deja salir lo suyo`() {
        mp4()
        assertTrue(marcar(Etapa.ABIERTO))
        assertNotNull(retenido()); assertNotNull(retenido(Salida.TRANSCRIPCION))

        assertTrue(marcar(Etapa.ENSAMBLADO, video))
        assertNotNull(retenido()); assertNull(retenido(Salida.TRANSCRIPCION))

        manifest()
        assertNotNull("manifest escrito pero sin cerrar", retenido())

        assertTrue(marcar(Etapa.CERRADO, video))
        assertNull(retenido()); assertNull(retenido(Salida.TRANSCRIPCION))

        assertTrue(marcar(Etapa.FALLIDO))
        assertNotNull(retenido()); assertNotNull(retenido(Salida.TRANSCRIPCION))
    }

    @Test fun `una marca no sirve para otro video`() {
        mp4()
        manifest()
        marcar(Etapa.ABIERTO)
        marcar(Etapa.ENSAMBLADO, video.copy(bytes = 99))
        assertNotNull(retenido(Salida.TRANSCRIPCION))
        marcar(Etapa.CERRADO, video.copy(bytes = 99))
        assertNotNull(retenido())
    }

    @Test fun `cerrado con piezas sin borrar puede salir`() {
        mp4()
        manifest()
        cerrar()
        File(publica, EstadoIncidente.PIEZAS).mkdirs()
        File(publica, "${EstadoIncidente.PIEZAS}/a.mp4").writeText("x")
        assertNull(retenido())
    }

    @Test fun `marca danada o desconocida`() {
        mp4()
        manifest()
        for (texto in listOf("", "{", "{}", """{"etapa":"otra"}""")) {
            File(privada, EstadoIncidente.MARCA).writeText(texto)
            assertEquals(Lectura.Ilegible, EstadoIncidente.leerMarca(privada))
            assertNotNull(retenido())
            assertFalse(marcar(Etapa.ABIERTO))
        }
    }

    @Test fun `no se saltan etapas ni se sale de fallido`() {
        assertFalse(marcar(Etapa.ENSAMBLADO, video))
        assertFalse(marcar(Etapa.CERRADO, video))
        assertTrue(marcar(Etapa.ABIERTO))
        assertFalse(marcar(Etapa.ABIERTO))
        assertFalse(marcar(Etapa.CERRADO, video))
        assertTrue(marcar(Etapa.FALLIDO))
        Etapa.values().forEach { assertFalse("$it", marcar(it, video)) }
    }

    @Test fun `un corte al escribir la marca deja la anterior`() {
        marcar(Etapa.ABIERTO)
        File(privada, "${EstadoIncidente.MARCA}.tmp").writeText("{ a medias")
        assertEquals(Etapa.ABIERTO, (EstadoIncidente.leerMarca(privada) as Lectura.Leida).marca.etapa)
        assertTrue(marcar(Etapa.ENSAMBLADO, video))
    }

    @Test fun `si no se puede escribir la marca lo dice`() {
        val fichero = tmp.newFile("no-es-carpeta")
        assertFalse(EstadoIncidente.marcar(fichero, Marca(Etapa.ABIERTO)))
    }

    @Test fun `leer no crea nada`() {
        val a = File(tmp.root, "no1")
        val b = File(tmp.root, "no2")
        EstadoIncidente.leer(a, b)
        assertFalse(a.exists() || b.exists())
    }

    // ── Reanudación del cierre ───────────────────────────────────────────────

    private fun plan(intentos: Int) = EstadoIncidente.planDeReanudacion(hechos(), intentos)

    private fun ensamblar(parada: Long = 3) {
        marcar(Etapa.ABIERTO)
        assertTrue(EstadoIncidente.marcar(privada, Marca(Etapa.ENSAMBLADO, video, null, 1, 2, parada)))
    }

    @Test fun `el proxy solo se intenta una vez y los intentos se acaban`() {
        mp4()
        ensamblar()
        assertEquals(
            listOf("CON_PROXY", "SIN_PROXY", "SIN_PROXY", "SIN_PROXY", "NO", "NO"),
            (0..5).map { plan(it).name },
        )
    }

    @Test fun `solo se reanuda lo ensamblado`() {
        mp4()
        manifest()
        assertEquals("antiguo", EstadoIncidente.Reanudacion.NO, plan(0))
        marcar(Etapa.ABIERTO)
        assertEquals("abierto", EstadoIncidente.Reanudacion.NO, plan(0))
        marcar(Etapa.ENSAMBLADO, video)
        marcar(Etapa.CERRADO, video)
        assertEquals("cerrado", EstadoIncidente.Reanudacion.NO, plan(0))
        marcar(Etapa.FALLIDO)
        assertEquals("fallido", EstadoIncidente.Reanudacion.NO, plan(0))
    }

    @Test fun `no se reanuda si el disco no es el de la marca`() {
        ensamblar()
        assertEquals("sin vídeo", EstadoIncidente.Reanudacion.NO, plan(0))
        mp4(texto = "otro tamaño")
        assertEquals("otro tamaño", EstadoIncidente.Reanudacion.NO, plan(0))
        mp4()
        assertEquals(EstadoIncidente.Reanudacion.CON_PROXY, plan(0))
        mp4("extra.mp4")
        assertEquals("sobra un mp4", EstadoIncidente.Reanudacion.NO, plan(0))
        File(publica, "extra.mp4").delete()
        File(publica, EstadoIncidente.TEMPORAL).writeText("x")
        assertEquals("con temporal", EstadoIncidente.Reanudacion.NO, plan(0))
    }

    @Test fun `sin hora de parada no se reanuda`() {
        mp4()
        ensamblar(parada = 0)
        assertEquals(EstadoIncidente.Reanudacion.NO, plan(0))
    }

    // ── Índice para el PC ────────────────────────────────────────────────────

    private fun publicable(ruta: String) = EstadoIncidente.publicable(ruta) { hechos() }

    @Test fun `de un incidente retenido no se publica nada`() {
        mp4()
        manifest(cifrado = Fichero("v.fev", 4))
        marcar(Etapa.ABIERTO)
        for (r in listOf("v.fev", "manifest.json.fev", "proxy/p.mp4.fev", "transcript/v.transcript.json.fev")) {
            assertFalse(r, publicable("incidents/INC_000049/$r"))
        }
    }

    @Test fun `de uno cerrado se publica solo lo declarado`() {
        mp4()
        manifest(cifrado = Fichero("v.fev", 4))
        cerrar()
        for (r in listOf("v.fev", "manifest.json.fev", "proxy/p.mp4.fev", "transcript/v.transcript.json.fev")) {
            assertTrue(r, publicable("incidents/INC_000050/$r"))
        }
        for (r in listOf("trozo.mp4.fev", "proxy/otro.fev", "segmentos/a.mp4.fev", "x/y/z.fev")) {
            assertFalse(r, publicable("incidents/INC_000050/$r"))
        }
    }

    @Test fun `fotos y grabaciones antiguas se publican, lo desconocido no`() {
        assertTrue(publicable("IMG_20260929_234023.jpg.fev"))
        assertTrue(publicable("photos/AG_1.jpg.fev"))
        assertFalse(publicable("buffer/SEG_1.mp4.fev"))
        assertFalse(publicable("otra/cosa.fev"))
    }
}
