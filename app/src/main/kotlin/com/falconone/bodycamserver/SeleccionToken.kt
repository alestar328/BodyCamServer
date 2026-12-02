package com.falconone.bodycamserver

import java.net.URI

/**
 * Qué credencial puede salir hacia cada URL. Sin Android ni estado: lo usan
 * [UploadConfig], [ChunkedUploader] y [SosNotifier], y se prueba en el PC.
 *
 *  - La prestada por el teléfono: a `https://`, o en depuración a una IP local.
 *  - La de pruebas (`token=` de upload.conf o `stub-token`): solo en depuración y
 *    solo a `http://` de una IP local. Nunca a Nexus: hasta el 29-nov-2026 era la
 *    que se usaba, fuera cual fuera el destino, cuando no había token prestado.
 */
object SeleccionToken {

    enum class Origen { PRESTADO, PRUEBAS }

    /** Sin `data`: un toString() automático acabaría con el token en el log. */
    class Credencial(val token: String, val origen: Origen)

    fun elegir(url: String, prestado: String?, dePruebas: String?, debug: Boolean): Credencial? =
        listOfNotNull(
            prestado?.takeIf { it.isNotBlank() }?.let { Credencial(it, Origen.PRESTADO) },
            dePruebas?.takeIf { it.isNotBlank() }?.let { Credencial(it, Origen.PRUEBAS) },
        ).firstOrNull { vale(it, url, debug) }

    fun vale(credencial: Credencial, url: String, debug: Boolean): Boolean = when (credencial.origen) {
        Origen.PRESTADO -> destinoSeguro(url, debug)
        Origen.PRUEBAS -> debug && esHttpLocal(url)
    }

    /** COM-004: `https://`, o en depuración `http://` a una IP local (el stub). */
    fun destinoSeguro(url: String, debug: Boolean): Boolean {
        val u = uri(url) ?: return false
        return u.scheme.equals("https", ignoreCase = true) || (debug && esHttpLocal(url))
    }

    /**
     * `http://` a una IP privada (RFC 1918) o a la propia unidad. Un nombre de host no
     * cuenta. El host lo saca URI y no un corte de texto: en
     * `http://192.168.1.4:x@otro.com/` el host es `otro.com`.
     */
    fun esHttpLocal(url: String): Boolean {
        val u = uri(url) ?: return false
        if (!u.scheme.equals("http", ignoreCase = true) || u.userInfo != null) return false
        val partes = u.host.split('.')
        val o = partes.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        if (partes.size != 4 || o.size != 4) return false
        return o[0] == 10 || o[0] == 127 ||
            (o[0] == 192 && o[1] == 168) ||
            (o[0] == 172 && o[1] in 16..31)
    }

    /**
     * upload-protocol.md §3.1: mismo esquema, host (sin distinguir mayúsculas) y
     * puerto efectivo, y sin usuario ni contraseña en [url]. Lo que no se sabe leer
     * no es el mismo origen.
     */
    fun mismoOrigen(base: String, url: String): Boolean {
        val a = uri(base) ?: return false
        val b = uri(url) ?: return false
        if (b.userInfo != null) return false
        val puerto = puertoDe(a) ?: return false
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            puerto == puertoDe(b)
    }

    private fun puertoDe(u: URI): Int? = when {
        u.port != -1 -> u.port
        u.scheme.equals("https", ignoreCase = true) -> 443
        u.scheme.equals("http", ignoreCase = true) -> 80
        else -> null
    }

    private fun uri(url: String): URI? =
        runCatching { URI(url) }.getOrNull()?.takeIf { it.scheme != null && !it.host.isNullOrBlank() }
}
