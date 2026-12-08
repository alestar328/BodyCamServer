package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 8-dic: visor remoto desde la GPU y post-grabación a 0. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class VisorYPostrollTest {

    @Test fun `el visor se activa mientras alguien mira`() {
        RecordingActivity.pideVisor()
        assertTrue(RecordingActivity.visorActivo())
    }

    @Test fun `un fotograma RGBA de la GPU sale como JPEG`() {
        val ancho = 64
        val alto = 36
        val rgba = ByteArray(ancho * alto * 4) { if (it % 4 == 3) -1 else 80 }
        val jpeg = RecordingActivity.jpegDelVisor(rgba, ancho, alto, giro = 90)
        assertTrue(jpeg.isNotEmpty())
    }

    @Test fun `sin post-grabacion la pantalla nunca enseña STOP IN`() {
        assertEquals(0L, RecordingActivity.POST_ROLL_MILLIS)
        assertEquals(0, RecordingActivity.postRollRestanteS())
        assertFalse(RecordingActivity.textoContador(65, RecordingActivity.postRollRestanteS()).contains("STOP"))
    }
}
