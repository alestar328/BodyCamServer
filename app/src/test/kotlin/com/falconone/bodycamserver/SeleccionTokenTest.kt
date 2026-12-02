package com.falconone.bodycamserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeleccionTokenTest {

    private val nexus = "https://nexus.example.com/files/"
    private val stub = "http://192.168.1.40:1080/files/"

    private fun token(url: String, prestado: String?, pruebas: String?, debug: Boolean) =
        SeleccionToken.elegir(url, prestado, pruebas, debug)?.token

    @Test fun `a https nunca va la credencial de pruebas`() {
        assertNull(token(nexus, null, "stub-token", debug = true))
        assertNull(token(nexus, null, "de-upload-conf", debug = true))
        assertNull(token("https://192.168.1.40/files/", null, "stub-token", debug = true))
    }

    @Test fun `a https va la prestada en debug y en release`() {
        assertEquals("agente", token(nexus, "agente", "stub-token", debug = true))
        assertEquals("agente", token(nexus, "agente", null, debug = false))
    }

    @Test fun `una prestada vacia no cuenta`() = assertNull(token(nexus, " ", null, debug = true))

    @Test fun `el stub local funciona en debug`() {
        assertEquals("stub-token", token(stub, null, "stub-token", debug = true))
        assertEquals("agente", token(stub, "agente", "stub-token", debug = true))
    }

    @Test fun `en release no sale nada por http`() {
        assertNull(token(stub, "agente", "stub-token", debug = false))
        assertNull(token("http://nexus.example.com/", "agente", null, debug = false))
    }

    @Test fun `http a un host que no es IP local no vale ni en debug`() {
        for (url in listOf(
            "http://nexus.example.com/", "http://8.8.8.8/", "http://localhost/", "http://172.32.0.1/",
            "http://192.168.1.300/", "http://192.168.1/",
            // Con un corte de texto, estos dos pasaban por una IP local.
            "http://192.168.1.4:x@evil.example/", "http://192.168.1.4:80@evil.example/",
        )) assertNull(url, token(url, "agente", "stub-token", debug = true))
    }

    @Test fun `mismo origen con mayusculas y puerto por defecto`() {
        assertTrue(SeleccionToken.mismoOrigen(nexus, "https://NEXUS.example.com:443/files/1"))
        assertTrue(SeleccionToken.mismoOrigen("http://10.0.0.1/", "http://10.0.0.1:80/x"))
    }

    @Test fun `otro esquema, host, puerto o usuario es otro origen`() {
        for (url in listOf(
            "http://nexus.example.com/files/1", "https://otro.example.com/files/1",
            "https://nexus.example.com.evil.example/files/1", "https://nexus.example.com:8443/files/1",
            "https://u:p@nexus.example.com/files/1", "https://nexus.example.com@evil.example/1",
            "/files/1", "", "no es una url",
        )) assertFalse(url, SeleccionToken.mismoOrigen(nexus, url))
    }

    @Test fun `la credencial no aparece en su toString`() =
        assertFalse(SeleccionToken.elegir(nexus, "secreto", null, false).toString().contains("secreto"))
}
