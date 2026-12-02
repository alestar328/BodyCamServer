package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** El flujo grande del directo sale en HD si nadie elige otro perfil. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class PerfilDirectoTest {

    @Test fun `el perfil normal es 720p a 12 fps y 1500 kbps`() {
        assertEquals(PerfilDirecto("720", 1280, 720, 12, 15, 1500), PruebaDirecto.NORMAL)
    }

    @Test fun `sin elegir nada se usa el normal`() {
        assertEquals(PruebaDirecto.NORMAL, PruebaDirecto.perfil)
    }

    @Test fun `el de 360 sigue disponible para comparar`() {
        assertEquals(PerfilDirecto("360", 640, 360, 12, 15, 500), PruebaDirecto.PERFILES["360"])
    }

    @Test fun `los perfiles para mejorar el HD solo cambian bitrate y fps`() {
        assertEquals(PerfilDirecto("720_2500", 1280, 720, 12, 15, 2500), PruebaDirecto.PERFILES["720_2500"])
        assertEquals(PerfilDirecto("720_15", 1280, 720, 15, 15, 2500, true), PruebaDirecto.PERFILES["720_15"])
    }

    @Test fun `no falta ningun perfil y 720 es el normal`() {
        assertEquals(setOf("360", "540", "720", "720_10", "720_2500", "720_15"), PruebaDirecto.PERFILES.keys)
        assertEquals(PruebaDirecto.NORMAL, PruebaDirecto.PERFILES["720"])
    }
}
