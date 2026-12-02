package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Cada fallo y cada corte posible al dar su nombre definitivo al vídeo unido. */
class PublicarUnidoTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var temporal: File
    private lateinit var final: File
    private lateinit var piezas: List<File>

    private class Corte : RuntimeException()

    @Before fun preparar() {
        dir = tmp.newFolder("INC_000001")
        piezas = (1..3).map { n -> File(dir, "AG_20261129_10000$n.mp4").apply { writeText("pieza$n") } }
        temporal = File(dir, EstadoIncidente.TEMPORAL).apply { writeText("pieza1pieza2pieza3") }
        final = File(dir, piezas[0].name)   // como en la unidad: se llama igual que la primera
    }

    private val aparte get() = File(dir, EstadoIncidente.PIEZAS)
    private val mover = { de: File, a: File -> !a.exists() && de.renameTo(a) }

    /** Las tres piezas, enteras, estén donde estén. */
    private fun estanLasPiezas() = (1..3).all { n ->
        listOf(dir, aparte).any { d ->
            File(d, piezas[n - 1].name).let { it.isFile && it.readText() == "pieza$n" }
        }
    }

    @Test fun `si todo va bien queda solo el video final`() {
        val r = PublicarUnido({ true }).publicar(temporal, final, piezas)
        assertEquals(PublicarUnido.Resultado.Hecho(final, 0), r)
        assertEquals(listOf(final.name), dir.list()!!.toList())
        assertEquals("pieza1pieza2pieza3", final.readText())
    }

    @Test fun `no borra ninguna pieza antes de comprobar el nombre definitivo`() {
        val pasos = mutableListOf<String>()
        PublicarUnido(
            comprobar = { f -> pasos += "comprobar ${f.name}"; assertTrue(estanLasPiezas()); true },
            borrar = { f -> pasos += "borrar"; f.delete() },
        ).publicar(temporal, final, piezas)
        assertEquals(
            listOf("comprobar ${temporal.name}", "comprobar ${final.name}", "borrar"), pasos.take(3)
        )
    }

    @Test fun `si el temporal no esta completo no se toca nada`() {
        val r = PublicarUnido({ false }).publicar(temporal, final, piezas)
        assertTrue(r is PublicarUnido.Resultado.Fallo)
        assertTrue(piezas.all { it.isFile } && temporal.isFile && !aparte.exists())
    }

    @Test fun `si no se puede sincronizar no se toca nada`() {
        val r = PublicarUnido({ true }, sincronizar = { throw java.io.IOException("disco") })
            .publicar(temporal, final, piezas)
        assertTrue(r is PublicarUnido.Resultado.Fallo)
        assertTrue(piezas.all { it.isFile } && temporal.isFile)
    }

    @Test fun `si falla cualquier renombrado las piezas vuelven a su sitio`() {
        for (fallo in 1..4) {   // tres piezas y el vídeo final
            var n = 0
            val r = PublicarUnido({ true }, renombrar = { de, a -> if (++n == fallo) false else mover(de, a) })
                .publicar(temporal, final, piezas)
            assertTrue("fallo $fallo", r is PublicarUnido.Resultado.Fallo)
            assertTrue("fallo $fallo", piezas.withIndex().all { (i, p) -> p.readText() == "pieza${i + 1}" })
            assertTrue("fallo $fallo", temporal.isFile && !aparte.exists())
        }
    }

    @Test fun `si el final no se lee se le quita el nombre y vuelven las piezas`() {
        val r = PublicarUnido({ it.name == temporal.name }).publicar(temporal, final, piezas)
        assertTrue(r is PublicarUnido.Resultado.Fallo)
        assertEquals("pieza1", final.readText())
        assertTrue(estanLasPiezas() && temporal.isFile)
    }

    @Test fun `no mezcla piezas con las de un intento anterior`() {
        aparte.mkdirs()
        File(aparte, "vieja.mp4").writeText("vieja")
        val r = PublicarUnido({ true }).publicar(temporal, final, piezas)
        assertTrue(r is PublicarUnido.Resultado.Fallo)
        assertTrue(piezas.all { it.isFile } && File(aparte, "vieja.mp4").readText() == "vieja")
    }

    @Test fun `que no se pueda borrar una pieza no invalida el video`() {
        val r = PublicarUnido({ true }, borrar = { false }).publicar(temporal, final, piezas)
        assertEquals(PublicarUnido.Resultado.Hecho(final, 3), r)
        assertTrue(estanLasPiezas())
    }

    @Test fun `un corte en cualquier renombrado conserva las piezas`() {
        for (corte in 1..4) for (despues in listOf(false, true)) {
            dir.deleteRecursively(); dir.mkdirs()
            piezas.forEachIndexed { i, p -> p.writeText("pieza${i + 1}") }
            temporal.writeText("pieza1pieza2pieza3")
            var n = 0
            runCatching {
                PublicarUnido({ true }, renombrar = { de, a ->
                    n++
                    if (n == corte && !despues) throw Corte()
                    mover(de, a).also { if (n == corte) throw Corte() }
                }).publicar(temporal, final, piezas)
            }.also { assertTrue(it.exceptionOrNull() is Corte) }
            assertTrue("corte $corte, después=$despues", estanLasPiezas())
        }
    }

    @Test fun `un corte al borrar deja el final ya comprobado`() {
        for (corte in 1..3) {
            dir.deleteRecursively(); dir.mkdirs()
            piezas.forEachIndexed { i, p -> p.writeText("pieza${i + 1}") }
            temporal.writeText("pieza1pieza2pieza3")
            var n = 0
            runCatching {
                PublicarUnido({ true }, borrar = { f -> if (++n == corte) throw Corte() else f.delete() })
                    .publicar(temporal, final, piezas)
            }
            assertEquals("pieza1pieza2pieza3", final.readText())
            assertFalse(temporal.exists())
        }
    }
}
