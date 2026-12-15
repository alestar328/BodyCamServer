package com.falconone.bodycamserver

import com.falconone.bodycamserver.HoraGnss.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HoraGnssTest {

    private val real = 1_797_000_000_000L          // diciembre de 2026
    private val w1Reseteada = 1_704_067_200_000L    // 2024-01-01, como la W1 tras el reset

    @Test fun `la hora GNSS se lleva al instante actual con el reloj monotono`() {
        val fijo = 5_000_000_000L
        assertEquals(real + 2_000, HoraGnss.horaGnss(real, fijo, fijo + 2_000_000_000L))
    }

    @Test fun `un fijo viejo, del futuro o sin hora no da la hora`() {
        val fijo = 5_000_000_000L
        assertNull(HoraGnss.horaGnss(real, fijo, fijo + 31_000_000_000L))
        assertNull(HoraGnss.horaGnss(real, fijo, fijo - 1))
        assertNull(HoraGnss.horaGnss(0L, fijo, fijo))
    }

    @Test fun `la W1 de 2024 se pone en hora si no graba`() {
        assertEquals(Decision.AJUSTAR, HoraGnss.decidir(w1Reseteada, real, grabando = false))
        assertEquals(Decision.ESPERAR, HoraGnss.decidir(w1Reseteada, real, grabando = true))
    }

    @Test fun `un reloj adelantado tambien se corrige`() {
        assertEquals(Decision.AJUSTAR, HoraGnss.decidir(real + 3_600_000L, real, grabando = false))
    }

    @Test fun `dos minutos o menos de diferencia no se tocan`() {
        assertEquals(Decision.EN_HORA, HoraGnss.decidir(real + 120_000L, real, grabando = false))
        assertEquals(Decision.EN_HORA, HoraGnss.decidir(real - 119_000L, real, grabando = true))
        assertEquals(Decision.AJUSTAR, HoraGnss.decidir(real + 121_000L, real, grabando = false))
    }

    @Test fun `una hora GNSS imposible se descarta (semana GPS)`() {
        // 19,6 años atrás: el fallo de vuelta de la semana GPS.
        assertEquals(Decision.INVALIDA, HoraGnss.decidir(w1Reseteada, real - 619_315_200_000L, grabando = false))
        assertEquals(Decision.INVALIDA, HoraGnss.decidir(w1Reseteada, null, grabando = false))
    }
}
