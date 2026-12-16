package com.falconone.bodycamserver

import android.os.Environment
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Actualización desde el dock por MTP (16-dic-2026). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class ActualizacionDockTest {

    private val carpeta get() = File(File(Environment.getExternalStorageDirectory(), "FalconOne"), "actualizar")

    @Before fun preparar() {
        carpeta.deleteRecursively()
        carpeta.mkdirs()
    }

    @Test fun `un fichero que no es un APK se rechaza y no se queda en sdcard`() {
        val apk = File(carpeta, "app.apk").apply { writeText("no soy un apk") }
        ActualizacionApp.revisarDock(RuntimeEnvironment.getApplication())
        assertFalse("se borra siempre de /sdcard", apk.exists())
        assertEquals("RECHAZADO not_an_apk", File(carpeta, "resultado.txt").readText().trim())
    }

    @Test fun `sin APK no pasa nada`() {
        ActualizacionApp.revisarDock(RuntimeEnvironment.getApplication())
        assertFalse(File(carpeta, "resultado.txt").exists())
    }

    @Test fun `un part a medio copiar no se toca`() {
        val part = File(carpeta, "app.apk.part").apply { writeText("a medias") }
        ActualizacionApp.revisarDock(RuntimeEnvironment.getApplication())
        assertTrue(part.exists())
        assertFalse(File(carpeta, "resultado.txt").exists())
    }

    @Test fun `la version instalada va en el indice para la Pi`() {
        val v: JSONObject = ActualizacionApp.versionParaIndice(RuntimeEnvironment.getApplication())!!
        assertTrue(v.has("version_code"))
        assertTrue(v.has("version_name"))
    }

    @Test fun `no se instala con un incidente cerrandose`() {
        assertEquals("closing", ActualizacionApp.motivoParaEsperar(
            grabando = false, postGrabacion = false, sos = false, directo = false, ptt = false,
            bateria = 100, cargando = true, cerrando = true))
        assertNull(ActualizacionApp.motivoParaEsperar(
            grabando = false, postGrabacion = false, sos = false, directo = false, ptt = false,
            bateria = 100, cargando = true, cerrando = false))
    }
}
