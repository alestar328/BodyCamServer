package com.falconone.bodycamserver

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.TimeZone

/** TOR 169: la hora de los nombres de evidencia no depende de la zona del sistema (2026-12-02). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class HoraEvidenciaTest {

    private val original = TimeZone.getDefault()
    @After fun despues() = TimeZone.setDefault(original)

    // 2026-12-02 12:34:56 UTC = 20:34:56 en Filipinas.
    private val instante = 1796214896000L

    @Test fun `nombre en hora de Filipinas aunque el sistema este en Dubai`() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Dubai"))
        val nombre = EvidenceStore.selloDeNombre().format(java.util.Date(instante))
        assertEquals("20261202_203456", nombre)
    }

    @Test fun `escrito en una zona y leido en otra da el mismo instante`() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
        val nombre = "123455_" + EvidenceStore.selloDeNombre().format(java.util.Date(instante)) + ".mp4"
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Dubai"))
        assertEquals(instante, EvidenceStore.startMillisOf(File(nombre)))
    }

    @Test fun `los nombres antiguos escritos a +08 se leen igual`() {
        // La W1 escribió hasta el 2-dic en +08: 20:34:56 local = 12:34:56 UTC.
        assertEquals(instante, EvidenceStore.startMillisOf(File("123455_20261202_203456.mp4")))
    }
}
