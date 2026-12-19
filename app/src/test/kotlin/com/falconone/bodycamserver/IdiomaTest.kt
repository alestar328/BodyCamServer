package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Los textos siguen el idioma del aparato (19-dic-2026); sin traducción, inglés. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class IdiomaTest {

    @Test fun `en ingles por defecto`() {
        assertEquals("Send to the server?", tx(R.string.rec_enviar))
        assertEquals("No session initialized", SIN_SESION)
    }

    @Test @Config(qualifiers = "es")
    fun `en espanol con el aparato en espanol`() {
        assertEquals("¿Enviar al servidor?", tx(R.string.rec_enviar))
        assertEquals("Sin sesión iniciada", SIN_SESION)
        assertEquals("Placa o PIN incorrectos (quedan 2)", tx(R.string.ses_credenciales_quedan, 2))
        assertEquals("Añadir por QR  ›", tx(R.string.car_franja_anadir))
        // Las etiquetas cortas no se traducen: salen las del inglés.
        assertEquals("REC", tx(R.string.et_rec))
    }

    @Test @Config(qualifiers = "fr")
    fun `un idioma sin traduccion sale en ingles`() {
        assertEquals("Send to the server?", tx(R.string.rec_enviar))
    }
}
