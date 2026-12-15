package com.falconone.bodycamserver

import android.content.Context
import android.os.Environment
import com.falconone.bodycamserver.EstadoIncidente.Etapa
import com.falconone.bodycamserver.EstadoIncidente.Fichero
import com.falconone.bodycamserver.EstadoIncidente.Lectura
import com.falconone.bodycamserver.EstadoIncidente.Marca
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * El EvidenceStore y el CierreIncidente reales, con ficheros inventados. Aquí no hay
 * ni Keystore ni códecs: el cifrado y el proxy fallan, y el cierre tiene que seguir.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class CierreTest {

    private val id = "INC_000901"
    private lateinit var app: Context
    private val raiz get() = File(Environment.getExternalStorageDirectory(), "FalconOne")
    private val publica get() = File(raiz, "incidents/$id")
    private val privada get() = File(app.filesDir, "incidents/$id")

    @Before fun preparar() {
        AlmacenVacio.instalar()
        app = RuntimeEnvironment.getApplication()
        raiz.deleteRecursively()
        app.filesDir.deleteRecursively()
        app.filesDir.mkdirs()
        CierreIncidente.liberar(id)
    }

    // ── Segmentos que no se pueden mover ─────────────────────────────────────

    private fun segmento(inicio: Long) = EvidenceStore.newBufferSegment(inicio).apply { writeText("seg$inicio") }

    /** Un fichero donde iría la carpeta del incidente: no se le puede mover nada. */
    private fun impedirMover(incidente: String) {
        // El segmento va al claro privado (16-dic): ahí es donde se bloquea.
        EvidenceStore.claroSinCrear(incidente).apply { parentFile?.mkdirs() }.writeText("no es una carpeta")
    }

    @Test fun `un segmento que no se puede mover sobrevive al vaciado y al recorte`() {
        val s = segmento(1_700_000_000_000)
        impedirMover(id)
        assertTrue(EvidenceStore.drainBufferInto(id).isEmpty())
        val normal = segmento(1_700_000_015_000)

        EvidenceStore.trimRing(1_800_000_000_000)
        EvidenceStore.clearRing()

        assertEquals("seg1700000000000", s.readText())
        assertFalse("los demás sí se vacían", normal.exists())
        val marca = (EstadoIncidente.leerMarca(privada) as Lectura.Leida).marca
        assertEquals(Etapa.FALLIDO, marca.etapa)
        assertEquals(id, File(app.filesDir, "segmentos_retenidos/${s.name}").readText())
    }

    @Test fun `un segmento retenido no acaba en otro incidente`() {
        val s = segmento(1_700_000_001_000)
        impedirMover(id)
        EvidenceStore.drainBufferInto(id)

        val otro = "INC_000902"
        val suyo = segmento(1_700_000_016_000)
        EvidenceStore.promotePreRoll(otro, 1_700_000_030_000, emptySet())
        EvidenceStore.drainBufferInto(otro)

        assertTrue(s.exists())
        assertFalse(suyo.exists())
        assertEquals(1, EvidenceStore.incidentSegments(otro).size)
    }

    @Test fun `la retencion sobrevive a un reinicio`() {
        val dir = File(app.filesDir, "marcas")
        assertTrue(SegmentosRetenidos { dir }.retener("SEG_1.mp4", id))
        val trasReiniciar = SegmentosRetenidos { dir }
        assertTrue(trasReiniciar.contiene("SEG_1.mp4"))
        assertFalse(trasReiniciar.contiene("SEG_2.mp4"))
    }

    @Test fun `si la marca no se puede guardar protege en memoria`() {
        val noEsCarpeta = File(app.filesDir, "fichero").apply { writeText("x") }
        val r = SegmentosRetenidos { noEsCarpeta }
        assertFalse(r.retener("SEG_1.mp4", id))
        assertTrue(r.contiene("SEG_1.mp4"))
    }

    @Test fun `un segmento vacio que borro el grabador no es un fallo`() {
        EstadoIncidente.marcar(privada, Marca(Etapa.ABIERTO))
        val s = EvidenceStore.newBufferSegment(1_700_000_002_000)
        assertNull(EvidenceStore.adoptIntoIncident(id, s))
        assertEquals(Etapa.ABIERTO, (EstadoIncidente.leerMarca(privada) as Lectura.Leida).marca.etapa)
    }

    // ── Reanudar el cierre ───────────────────────────────────────────────────

    private fun ensamblado() {
        publica.mkdirs()
        val v = File(publica, "AG_20261129_100000.mp4").apply { writeText("video") }
        // Transcripción ya hecha: así no se lanza Whisper en el test.
        File(publica, "transcript").mkdirs()
        File(publica, "transcript/AG.transcript.json.fev").writeText("cifrada")
        EstadoIncidente.marcar(privada, Marca(Etapa.ABIERTO, armado = 10, disparo = 20))
        assertTrue(
            EstadoIncidente.marcar(
                privada, Marca(Etapa.ENSAMBLADO, Fichero(v.name, v.length()), null, 10, 20, 30)
            )
        )
    }

    @Test fun `un cierre cortado se termina con las horas guardadas`() {
        ensamblado()
        assertNotNull(EvidenceStore.retencion(id))
        assertTrue(CierreIncidente.reanudarUno(app, id))
        assertNull(EvidenceStore.retencion(id))
        val m = JSONObject(File(privada, "manifest.json").readText())
        assertEquals(
            listOf(10L, 20L, 30L),
            listOf("armed_at_epoch_ms", "trigger_epoch_ms", "stopped_epoch_ms").map { m.getLong(it) },
        )
        assertEquals("video", File(publica, "AG_20261129_100000.mp4").readText())
        assertEquals("1", File(privada, "cierre_intentos").readText())
        assertFalse("ya está cerrado", CierreIncidente.reanudarUno(app, id))
        assertEquals("1", File(privada, "cierre_intentos").readText())
    }

    @Test fun `un manifest a medias de antes del corte se reescribe`() {
        ensamblado()
        File(privada, "manifest.json").writeText("{ a medias")
        assertTrue(CierreIncidente.reanudarUno(app, id))
    }

    @Test fun `si el cierre ya esta en marcha no se hace dos veces`() {
        ensamblado()
        assertTrue(CierreIncidente.reservar(id))
        assertFalse(CierreIncidente.reanudarUno(app, id))
        assertFalse(File(privada, "manifest.json").exists())
        assertFalse(File(privada, "cierre_intentos").exists())
        CierreIncidente.liberar(id)
        assertTrue(CierreIncidente.reanudarUno(app, id))
    }

    @Test fun `sin intentos no se toca nada`() {
        ensamblado()
        File(privada, "cierre_intentos").writeText("${EstadoIncidente.MAX_INTENTOS}")
        assertFalse(CierreIncidente.reanudarUno(app, id))
        assertFalse(File(privada, "manifest.json").exists())
        assertNotNull(EvidenceStore.retencion(id))
        assertTrue(File(publica, "AG_20261129_100000.mp4").isFile)
    }

    @Test fun `uno abierto no se reanuda`() {
        publica.mkdirs()
        File(publica, "AG_20261129_100000.mp4").writeText("trozo")
        EstadoIncidente.marcar(privada, Marca(Etapa.ABIERTO))
        assertFalse(CierreIncidente.reanudarUno(app, id))
        assertFalse(File(privada, "manifest.json").exists())
    }
}
