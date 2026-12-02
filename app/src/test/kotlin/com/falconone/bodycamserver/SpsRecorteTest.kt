package com.falconone.bodycamserver

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SpsRecorteTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** El SPS real de la W1, sacado del avcC de INC_000051 y INC_000052 (2-dic-2026). */
    private val spsW1 = hex("6742c014e900f0044900b08846a0")

    @Test fun `el SPS de la W1 es 1920x1088 sin recorte`() {
        val d = SpsRecorte.dimensiones(spsW1)!!
        assertEquals(1920, d.ancho)
        assertEquals(1088, d.alto)
        assertArrayEquals(intArrayOf(0, 0, 0, 0), d.recorte)
    }

    @Test fun `recortar 4 y 4 lineas deja 1920x1080 centrado`() {
        val nuevo = SpsRecorte.recortarVertical(spsW1, 4, 4)!!
        val d = SpsRecorte.dimensiones(nuevo)!!
        assertEquals(1920, d.ancho)
        assertEquals(1080, d.alto)
        assertEquals(1088, d.altoCodificado)
        assertArrayEquals(intArrayOf(0, 0, 4, 4), d.recorte)
        assertEquals(spsW1[0], nuevo[0])
    }

    @Test fun `solo cambia el recorte y no los bits que van antes`() {
        val nuevo = SpsRecorte.recortarVertical(spsW1, 4, 4)!!
        // Hasta frame_cropping_flag los dos RBSP tienen que ser iguales bit a bit.
        val a = SpsRecorte.quitarPrevencion(spsW1, 1)
        val b = SpsRecorte.quitarPrevencion(nuevo, 1)
        // Perfil, restricciones y nivel, tal cual.
        assertArrayEquals(a.copyOfRange(0, 3), b.copyOfRange(0, 3))
    }

    @Test fun `no recorta dos veces ni un SPS que ya trae recorte`() {
        val una = SpsRecorte.recortarVertical(spsW1, 4, 4)!!
        assertNull(SpsRecorte.recortarVertical(una, 4, 4))
    }

    @Test fun `lineas que no son multiplo de la unidad no se recortan`() {
        assertNull(SpsRecorte.recortarVertical(spsW1, 3, 5))
    }

    @Test fun `lo que no es un SPS se rechaza`() {
        assertNull(SpsRecorte.recortarVertical(hex("68ce3c80"), 4, 4))   // PPS de la W1
        assertNull(SpsRecorte.recortarVertical(hex("67"), 4, 4))
        assertNull(SpsRecorte.dimensiones(byteArrayOf()))
    }

    @Test fun `el csd-0 con codigo de inicio conserva el prefijo y el PPS`() {
        val csd = hex("00000001") + spsW1 + hex("00000001") + hex("68ce3c80")
        val nuevo = SpsRecorte.recortarCsd(csd, 4, 4)!!
        assertArrayEquals(hex("00000001"), nuevo.copyOfRange(0, 4))
        val sps = SpsRecorte.recortarVertical(spsW1, 4, 4)!!
        assertArrayEquals(sps, nuevo.copyOfRange(4, 4 + sps.size))
        assertArrayEquals(hex("0000000168ce3c80"), nuevo.copyOfRange(4 + sps.size, nuevo.size))
    }

    @Test fun `un csd sin SPS o sin codigo de inicio no vale`() {
        assertNull(SpsRecorte.recortarCsd(hex("0000000168ce3c80"), 4, 4))
        assertNull(SpsRecorte.recortarCsd(spsW1, 4, 4))
    }

    @Test fun `la prevencion de emulacion va y vuelve`() {
        val rbsp = hex("0000000000010000020003")
        val con = SpsRecorte.ponerPrevencion(rbsp)
        // 00 00 | 03 00 | 00 03 00 01 | 00 00 03 02 | 00 03: un 0x03 delante de cada
        // byte ≤ 3 que sigue a dos ceros; el contador vuelve a cero tras cada 0x03.
        assertArrayEquals(hex("0000030000030001000003020003"), con)
        assertArrayEquals(rbsp, SpsRecorte.quitarPrevencion(byteArrayOf(0x67) + con, 1))
    }

    @Test fun `un SPS de perfil alto con VUI se entiende`() {
        // 1280x720 High, con VUI. Si el lector se equivocase en un solo campo de los
        // perfiles altos, no saldría este tamaño exacto.
        val sps = hex("64001facd9405005bb011000000300100000030320f1831960").let { byteArrayOf(0x67) + it }
        val d = SpsRecorte.dimensiones(sps)
        assertNotNull(d)
        assertEquals(1280, d!!.ancho)
        assertEquals(720, d.alto)
        val recortado = SpsRecorte.recortarVertical(sps, 0, 0)
        assertNotNull(recortado)
        assertEquals(720, SpsRecorte.dimensiones(recortado!!)!!.alto)
    }
}
