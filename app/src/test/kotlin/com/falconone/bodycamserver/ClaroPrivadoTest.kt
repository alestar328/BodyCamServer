package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Nada en claro en /sdcard (16-dic-2026): lo que ve MTP es solo lo cifrado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class ClaroPrivadoTest {

    private val id = "INC_000950"
    private lateinit var app: android.app.Application

    @Before fun preparar() {
        AlmacenVacio.instalar()
        app = RuntimeEnvironment.getApplication()
        EvidenceStore.incidentsDir.parentFile?.deleteRecursively()
        app.filesDir.deleteRecursively()
        app.filesDir.mkdirs()
        CierreIncidente.liberar(id)
    }

    private fun dentroDe(f: File, dir: File) = f.canonicalPath.startsWith(dir.canonicalPath)

    @Test fun `el anillo y el video adoptado nacen en privado`() {
        val seg = EvidenceStore.newBufferSegment(1_700_000_000_000).apply { writeText("x") }
        assertTrue(dentroDe(seg, app.filesDir))
        val adoptado = EvidenceStore.adoptIntoIncident(id, seg)!!
        assertTrue(dentroDe(adoptado, EvidenceStore.claroSinCrear(id)))
        assertTrue("la carpeta publica existe para el .fev", File(EvidenceStore.incidentsDir, id).isDirectory)
        assertEquals(listOf(adoptado), EvidenceStore.incidentSegments(id))
    }

    @Test fun `el fev de un claro va a la carpeta publica`() {
        val plano = File(EvidenceStore.claroDir(id), "B1_20261216_010000.mp4")
        val fev = EvidenceStore.cifradoDe(id, plano)
        assertEquals(File(EvidenceStore.incidentsDir, id), fev.parentFile)
        assertEquals("B1_20261216_010000.mp4.fev", fev.name)
    }

    @Test fun `un claro viejo en sdcard se sigue leyendo y la mudanza lo saca`() {
        val publica = File(EvidenceStore.incidentsDir, id).apply { mkdirs() }
        val viejo = File(publica, "B1_20261216_010000.mp4").apply { writeText("video viejo") }
        File(publica, "B1_20261216_010000.mp4.fev").writeText("cifrado")
        assertEquals(listOf("B1_20261216_010000.mp4"), EvidenceStore.incidentSegments(id).map { it.name })
        assertEquals(1, EvidenceStore.hechosDe(id).videos.size)

        MudanzaClaro.mudar()

        assertFalse("ya no queda en claro en sdcard", viejo.exists())
        assertTrue("el cifrado no se toca", File(publica, "B1_20261216_010000.mp4.fev").isFile)
        val movido = File(EvidenceStore.claroSinCrear(id), "B1_20261216_010000.mp4")
        assertEquals("video viejo", movido.readText())
        assertEquals(listOf(movido), EvidenceStore.incidentSegments(id))
        assertEquals(1, EvidenceStore.hechosDe(id).videos.size)
    }

    @Test fun `la mudanza vacia el anillo viejo pero conserva los retenidos`() {
        val viejo = EvidenceStore.bufferViejo.apply { mkdirs() }
        File(viejo, "SEG_1700000000000.mp4").writeText("efimero")
        File(viejo, ".nomedia").writeText("")
        MudanzaClaro.mudar()
        assertFalse(viejo.exists())
    }

    @Test fun `mover no pierde el original si el destino ya estaba copiado`() {
        val origen = File(app.cacheDir, "a.mp4").apply { parentFile?.mkdirs(); writeText("12345") }
        val destino = File(app.filesDir, "claro/x/a.mp4").apply { parentFile?.mkdirs(); writeText("12345") }
        assertTrue(MudanzaClaro.mover(origen, destino))
        assertFalse(origen.exists())
        assertEquals("12345", destino.readText())
    }

    @Test fun `una foto nace en privado y su fev en sdcard`() {
        val fid = PhotoEvidence.save(byteArrayOf(1, 2, 3))!!
        val plano = PhotoEvidence.plainOf(fid)!!
        assertTrue(dentroDe(plano, app.filesDir))
        assertFalse(File(PhotoEvidence.dir, plano.name).exists())
    }
}
