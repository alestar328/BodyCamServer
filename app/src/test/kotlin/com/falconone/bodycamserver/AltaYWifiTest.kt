package com.falconone.bodycamserver

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.falconone.bodycamserver.RedWifi.Seguridad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = FalconApp::class)
class AltaYWifiTest {

    // ── Alta por cable (16-dic) ───────────────────────────────────────────────

    @Test fun `en release el alta solo vale sin identidad y con adb`() {
        assertTrue(AltaPorCable.permitida(debug = false, dadaDeAlta = false, adbActivo = true))
        assertFalse("nadie cambia la identidad de una unidad dada de alta",
            AltaPorCable.permitida(debug = false, dadaDeAlta = true, adbActivo = true))
        assertFalse("sin adb no es el aprovisionamiento",
            AltaPorCable.permitida(debug = false, dadaDeAlta = false, adbActivo = false))
        assertTrue(AltaPorCable.permitida(debug = true, dadaDeAlta = true, adbActivo = false))
    }

    @Test fun `la release deja adb abierto hasta tener alta`() {
        assertTrue(DeviceOwner.adbAbierto(debug = false, dadaDeAlta = false))
        assertFalse(DeviceOwner.adbAbierto(debug = false, dadaDeAlta = true))
        assertTrue(DeviceOwner.adbAbierto(debug = true, dadaDeAlta = true))
    }

    // ── QR de red wifi ────────────────────────────────────────────────────────

    @Test fun `QR de Android con WPA`() {
        val r = RedWifi.leerQr("WIFI:T:WPA;S:Comisaria Norte;P:clave-larga-1;H:false;;")!!
        assertEquals("Comisaria Norte", r.ssid)
        assertEquals("clave-larga-1", r.clave)
        assertEquals(Seguridad.WPA, r.seguridad)
        assertFalse(r.oculta)
    }

    @Test fun `campos en otro orden, escapes y red oculta`() {
        val r = RedWifi.leerQr("""WIFI:S:Base\;1;P:a\:b\\c\,d12;T:WPA2;H:true;;""")!!
        assertEquals("Base;1", r.ssid)
        assertEquals("""a:b\c,d12""", r.clave)
        assertEquals(Seguridad.WPA, r.seguridad)
        assertTrue(r.oculta)
    }

    @Test fun `red abierta y WEP`() {
        assertEquals(Seguridad.ABIERTA, RedWifi.leerQr("WIFI:T:nopass;S:Libre;;")!!.seguridad)
        assertEquals(Seguridad.ABIERTA, RedWifi.leerQr("WIFI:S:Libre;;")!!.seguridad)
        assertEquals(Seguridad.WEP, RedWifi.leerQr("WIFI:T:WEP;S:Vieja;P:abcde;;")!!.seguridad)
    }

    @Test fun `lo que no es una red valida se rechaza`() {
        assertNull(RedWifi.leerQr("https://aeriaone.com"))
        assertNull("sin nombre", RedWifi.leerQr("WIFI:T:WPA;P:clave-larga-1;;"))
        assertNull("WPA sin clave", RedWifi.leerQr("WIFI:T:WPA;S:X;;"))
        assertNull("WPA con clave corta", RedWifi.leerQr("WIFI:T:WPA;S:X;P:1234567;;"))
        assertNull("tipo desconocido", RedWifi.leerQr("WIFI:T:RARO;S:X;P:clave-larga-1;;"))
    }

    @Test fun `la clave no sale en el texto de la red`() {
        assertFalse(RedWifi.leerQr("WIFI:T:WPA;S:X;P:secreto-123;;").toString().contains("secreto"))
    }

    @Test fun `wifi conf - una red por linea, se ignora lo demas`() {
        val redes = RedWifi.leerFichero(
            "# redes de la comisaria\nWIFI:T:WPA;S:Comisaria;P:clave-larga-1;;\n\nbasura\nWIFI:T:nopass;S:Patio;;\n"
        )
        assertEquals(listOf("Comisaria", "Patio"), redes.map { it.ssid })
    }

    @Test fun `franja de la pagina wifi`() {
        assertEquals("Show Wi-Fi QR  ✕", textoFranjaWifi(EstadoCarrusel(wifi = true, escaneandoQr = true)))
        assertEquals("Add by QR  ›", textoFranjaWifi(EstadoCarrusel(wifi = true)))
        assertEquals("Base  ›", textoFranjaWifi(EstadoCarrusel(wifi = true, red = "Base")))
        assertEquals("Off", textoFranjaWifi(EstadoCarrusel(wifi = false)))
        assertEquals("Saved: Base", textoQr(EscanerQrWifi.Fin.Guardada("Base")))
    }

    @Test fun `el estado del alta dice a la Pi si puede cortar la app`() {
        assertEquals("SIN_ALTA\n", AltaPorCable.textoEstado(false, null, null))
        assertEquals("SIN_ALTA OCUPADA recording\n", AltaPorCable.textoEstado(false, null, "recording"))
        assertEquals("DADA_DE_ALTA BWC-7D6F\n", AltaPorCable.textoEstado(true, "BWC-7D6F", null))
    }
}
