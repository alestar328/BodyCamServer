package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** 9-dic: la app no gira la pantalla del sistema (barra, ajustes rápidos, menú de apagado). */
class GiroPantallaTest {

    @Test fun `ninguna activity fuerza landscape ni portrait`() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File).first { it.exists() }.readText()
        assertFalse(Regex("screenOrientation=\"(landscape|portrait|sensorLandscape|reverseLandscape)\"").containsMatchIn(manifest))
    }

    @Test fun `los paneles ya no se giran`() {
        assertEquals(0f, OVERLAY_ROTATION_DEGREES)
    }

    @Test fun `vista previa - mismo resultado en el panel que con la ventana en landscape`() {
        // Antes: sensor + 90 con la ventana girada +90 → sensor + 180 respecto al panel.
        assertEquals(270, RecordingActivity.giroPreview(90))
        assertEquals(180, RecordingActivity.giroPreview(0))
    }

    @Test fun `toques - pregunta, aviso, despertar y carrusel`() {
        val d = RecordingActivity.Companion
        assertEquals(RecordingActivity.Companion.Toque.PREGUNTA, d.destinoDelToque(hayPregunta = true, hayAviso = true, despierta = false))
        assertEquals(RecordingActivity.Companion.Toque.CERRAR_AVISO, d.destinoDelToque(hayPregunta = false, hayAviso = true, despierta = true))
        assertEquals(RecordingActivity.Companion.Toque.DESPERTAR, d.destinoDelToque(hayPregunta = false, hayAviso = false, despierta = false))
        assertEquals(RecordingActivity.Companion.Toque.CARRUSEL, d.destinoDelToque(hayPregunta = false, hayAviso = false, despierta = true))
    }
}
