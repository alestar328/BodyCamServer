package com.falconone.bodycamserver

import android.os.SystemClock
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Login de la W1: PIN en el teléfono más código en la pantalla de la W1 (TOR 124/150,
 * aeria-contracts transport.md §4.5, aprobado por el usuario el 7-dic-2026).
 *
 * - El PIN no llega aquí: lo comprueba el teléfono antes de abrir el Bluetooth.
 * - El código lo enseña la W1 en su pantalla y NUNCA sale por Bluetooth. Tiene
 *   6 dígitos, es de un solo uso, dura [CODIGO_MS] y admite [INTENTOS] intentos.
 *   Quien lo teclea en el teléfono demuestra que tiene la W1 delante.
 * - La sesión dura [SESION_MS] desde el `LOGIN_OK` (reloj monótono: cambiar la hora
 *   no la alarga). Es del teléfono acreditado y del agente del primer BIND que la
 *   sigue. Vive en memoria, así que reiniciar la W1 o la app la pierde.
 * - Si otro teléfono pide login, se enseña un código nuevo, y su `LOGIN_OK` sustituye
 *   la sesión: así un teléfono perdido no bloquea la unidad 12 h.
 *
 * Grabar y el SOS con los botones físicos no dependen de nada de esto.
 *
 * Con [EXIGIDO] = false (primera versión), la W1 contesta a todo y da `login` en el
 * STATUS, pero no bloquea ninguna orden ni el puerto 8080. Se pone a true cuando
 * el usuario lo apruebe, tras probarlo en los aparatos.
 */
object SesionLogin {

    @Volatile var EXIGIDO: Boolean = false

    const val CODIGO_MS = 60_000L
    const val INTENTOS = 3
    const val SESION_MS = 12L * 60 * 60 * 1000

    /** Reloj monótono; los tests lo sustituyen. */
    @Volatile internal var reloj: () -> Long = { SystemClock.elapsedRealtime() }

    private class Codigo(val valor: String, val telefono: String, val caducaEn: Long, var intentos: Int)
    private class Sesion(val telefono: String, var agente: String?, val caducaEn: Long)

    private var codigo: Codigo? = null
    private var sesion: Sesion? = null
    /** Para avisar con LOGIN_EXPIRED una sola vez. */
    private var avisadaCaducidad = true
    private val azar = SecureRandom()

    @Synchronized internal fun reiniciarParaPrueba() {
        codigo = null; sesion = null; avisadaCaducidad = true
        reloj = { SystemClock.elapsedRealtime() }
    }

    // ── Órdenes del teléfono ──────────────────────────────────────────────────

    /**
     * `LOGIN_START`. [telefono] es el acreditado por AUTH (null si no lo está); [cifrado],
     * si hay canal v2.
     */
    @Synchronized
    fun empezar(telefono: String?, cifrado: Boolean): String {
        if (!cifrado) return fallo("not_encrypted")
        if (telefono == null) return fallo("not_authenticated")
        val ahora = reloj()
        sesionViva(ahora)?.takeIf { it.telefono == telefono }?.let {
            return "LOGIN_NOT_NEEDED:${segundos(it.caducaEn - ahora)}\n"
        }
        val valor = (0 until 6).joinToString("") { azar.nextInt(10).toString() }
        codigo = Codigo(valor, telefono, ahora + CODIGO_MS, INTENTOS)
        return "LOGIN_SHOWN:${segundos(CODIGO_MS)}\n"
    }

    /** `LOGIN_CODE:<6 dígitos>`. */
    @Synchronized
    fun comprobar(telefono: String?, cifrado: Boolean, texto: String): String {
        if (!cifrado) return fallo("not_encrypted")
        if (telefono == null) return fallo("not_authenticated")
        val ahora = reloj()
        val c = codigo?.takeIf { it.telefono == telefono } ?: return fallo("no_code")
        if (ahora > c.caducaEn) { codigo = null; return fallo("expired") }
        if (!igualEnTiempoConstante(c.valor, texto.trim())) {
            c.intentos--
            if (c.intentos <= 0) { codigo = null; return fallo("too_many") }
            return fallo("bad_code")
        }
        codigo = null
        sesion = Sesion(telefono, agente = null, caducaEn = ahora + SESION_MS)
        avisadaCaducidad = false
        return "LOGIN_OK:${segundos(SESION_MS)}\n"
    }

    /**
     * `LOGOUT`, y también tras `UNBIND_OK`. Solo cierra la sesión (y el código) de
     * [telefono]: otro teléfono no puede echar al que la tiene, pero recibe LOGOUT_OK.
     */
    @Synchronized
    fun cerrar(telefono: String?): String {
        if (telefono != null && sesion?.telefono == telefono) {
            sesion = null
            avisadaCaducidad = true
        }
        if (telefono != null && codigo?.telefono == telefono) codigo = null
        return "LOGOUT_OK\n"
    }

    /**
     * Antes de aceptar un BIND de [agente] desde [telefono]: null si vale, o la línea
     * `BIND_FAIL:login_required`. No cambia nada (el BIND aún puede fallar la firma);
     * el agente se fija con [atado] tras el `BIND_OK`. Sin [EXIGIDO], nunca rechaza.
     */
    @Synchronized
    fun antesDeAtar(telefono: String?, agente: String?): String? {
        val s = sesionViva(reloj())?.takeIf { it.telefono == telefono }
        val vale = s != null && (s.agente == null || s.agente == agente)
        return if (vale || !EXIGIDO) null else "BIND_FAIL:login_required\n"
    }

    /** Tras un `BIND_OK`: el primer agente atado tras el login es el de la sesión. */
    @Synchronized
    fun atado(telefono: String?, agente: String) {
        val s = sesionViva(reloj())?.takeIf { it.telefono == telefono } ?: return
        if (s.agente == null) s.agente = agente
    }

    // ── Lo que preguntan los demás ────────────────────────────────────────────

    /** Si [telefono] tiene sesión viva (lo que abre las órdenes y el 8080). */
    @Synchronized
    fun tieneSesion(telefono: String?): Boolean =
        telefono != null && sesionViva(reloj())?.telefono == telefono

    /** Si hay alguna sesión viva: el puerto 8080 no sabe qué teléfono llama. */
    @Synchronized
    fun haySesion(): Boolean = sesionViva(reloj()) != null

    /** `"none"`, `"pending"` (código en pantalla) u `"ok"`, para el STATUS. */
    @Synchronized
    fun estado(telefono: String?): String {
        val ahora = reloj()
        return when {
            telefono != null && sesionViva(ahora)?.telefono == telefono -> "ok"
            codigoVivo(ahora) != null -> "pending"
            else -> "none"
        }
    }

    /** Segundos de sesión que le quedan a [telefono], o null sin sesión. */
    @Synchronized
    fun restanteS(telefono: String?): Long? {
        val ahora = reloj()
        val s = sesionViva(ahora)?.takeIf { it.telefono == telefono } ?: return null
        return segundos(s.caducaEn - ahora)
    }

    /** El código a pintar en la pantalla, o null. */
    @Synchronized
    fun codigoEnPantalla(): String? = codigoVivo(reloj())?.valor

    /** True una sola vez cuando una sesión abierta llega a sus 12 h: toca mandar LOGIN_EXPIRED. */
    @Synchronized
    fun recienCaducada(): Boolean {
        if (avisadaCaducidad) return false
        val s = sesion ?: return false
        if (reloj() <= s.caducaEn) return false
        sesion = null
        avisadaCaducidad = true
        return true
    }

    /**
     * Si la orden [comando] se atiende antes del login (transport.md §4.5): AUTH_*,
     * LOGIN_*, LOGOUT, BIND/UNBIND, STATUS y PING. Con [EXIGIDO] apagado, todas.
     */
    fun permitida(comando: String, telefono: String?): Boolean {
        if (!EXIGIDO || tieneSesion(telefono)) return true
        // En mayúsculas, como el despacho de BtServerService: si no, "rec_stop" pasaría.
        val nombre = comando.substringBefore(':').uppercase()
        return nombre.startsWith("AUTH_") || nombre.startsWith("LOGIN_") || nombre == "LOGOUT" ||
            nombre.startsWith("BIND") || nombre.startsWith("UNBIND") ||
            nombre == Cmd.STATUS || nombre == Cmd.PING
    }

    // ── Interno ───────────────────────────────────────────────────────────────

    private fun sesionViva(ahora: Long): Sesion? = sesion?.takeIf { ahora <= it.caducaEn }
    private fun codigoVivo(ahora: Long): Codigo? = codigo?.takeIf { ahora <= it.caducaEn }
    private fun fallo(motivo: String) = "LOGIN_FAIL:$motivo\n"
    private fun segundos(ms: Long) = (ms.coerceAtLeast(0) + 999) / 1000

    private fun igualEnTiempoConstante(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
