package com.falconone.bodycamserver

import android.os.SystemClock

/**
 * Cómo va la subida en curso, para la pantalla de la unidad y para el teléfono.
 * Pedido por el usuario el 2026-12-02: ver «subiendo» y el porcentaje, enterarse si
 * algo falla, y que la subida no estorbe al SOS, al PTT ni al directo.
 *
 * Vive en memoria: tras reiniciar la app no hay subida en curso, y lo que queda
 * pendiente se ve en `UPLOAD_LIST` como siempre.
 *
 * El porcentaje es el del **vídeo de evidencia**, que es casi todo el peso. El
 * manifest y el proxy van antes y se ven como fase, con el 0 %.
 */
object ProgresoSubida {

    enum class Situacion(val wire: String) {
        /** El incidente se está cerrando (unir, cifrar, manifest): aún no hay nada que subir. Siempre 0 %. */
        CERRANDO("closing"),
        SUBIENDO("uploading"),
        REINTENTANDO("retrying"),
        EN_PAUSA("paused"),
        /** Parada por batería escasa ([Bateria]); sigue sola al cargar. Motivo `low_battery`. */
        ESPERANDO_CARGA("waiting_charge"),
        ENTREGADO("delivered"),
        CANCELADO("cancelled"),
        RECHAZADO("rejected"),
        FALLIDO("failed"),
    }

    data class Estado(
        val id: String,
        val situacion: Situacion,
        /** 0..100, del vídeo de evidencia. */
        val porcentaje: Int,
        /** Motivo corto `[a-z0-9_]` para reintento, pausa, rechazo o fallo; "" si no hay. */
        val motivo: String = "",
        val desdeMs: Long = SystemClock.elapsedRealtime(),
    ) {
        val enCurso get() = situacion in setOf(
            Situacion.CERRANDO, Situacion.SUBIENDO, Situacion.REINTENTANDO,
            Situacion.EN_PAUSA, Situacion.ESPERANDO_CARGA,
        )
    }

    /** Lo que se le avisa al teléfono (BtServerService lo manda si hay enlace). */
    @Volatile var alCambiar: ((Estado) -> Unit)? = null

    @Volatile var actual: Estado? = null
        private set

    /** Último porcentaje avisado: el teléfono recibe un aviso cada [PASO] puntos, no por bloque. */
    private var avisado = -1

    private const val PASO = 5

    /** Cuánto se queda en la pantalla de la unidad un final bueno (entregado, cancelado). */
    private const val FINAL_VISIBLE_MS = 60_000L

    @Synchronized
    fun cambiar(id: String, situacion: Situacion, porcentaje: Int? = null, motivo: String = "") {
        val previo = actual?.takeIf { it.id == id }
        val pct = (porcentaje ?: previo?.porcentaje ?: 0).coerceIn(0, 100)
        val nuevo = Estado(id, situacion, pct, limpiar(motivo))
        val mismo = previo != null && previo.situacion == situacion && previo.motivo == nuevo.motivo
        actual = if (mismo) nuevo.copy(desdeMs = previo!!.desdeMs) else nuevo
        // Avisar en cada cambio de situación, y en SUBIENDO solo al cruzar un paso.
        val avisar = !mismo || (situacion == Situacion.SUBIENDO && pct / PASO != avisado / PASO)
        if (avisar) {
            avisado = pct
            alCambiar?.invoke(actual!!)
        }
    }

    /**
     * Como [cambiar], pero sin quitarle la pantalla a otra subida en curso: si la hay,
     * solo se avisa al teléfono. Para lo que pasa al lado de una subida, como el cierre
     * de un incidente nuevo mientras sube el anterior.
     */
    @Synchronized
    fun cambiarSinPisar(id: String, situacion: Situacion, porcentaje: Int = 0, motivo: String = "") {
        val otra = actual?.takeIf { it.id != id && it.enCurso }
        if (otra == null) cambiar(id, situacion, porcentaje, motivo)
        else alCambiar?.invoke(Estado(id, situacion, porcentaje.coerceIn(0, 100), limpiar(motivo)))
    }

    /** El incidente [id] empieza a cerrarse. */
    fun cerrando(id: String) = cambiarSinPisar(id, Situacion.CERRANDO, 0)

    /** El cierre de [id] no terminó y no se va a reintentar: se queda en la unidad. */
    fun cierreFallido(id: String) = cambiarSinPisar(id, Situacion.FALLIDO, 0, MOTIVO_CIERRE)

    const val MOTIVO_CIERRE = "close_failed"

    /** Qué situación corresponde a un motivo de pausa de [motivoDePausa]. */
    fun situacionDePausa(motivo: String): Situacion =
        if (motivo == Bateria.MOTIVO) Situacion.ESPERANDO_CARGA else Situacion.EN_PAUSA

    fun progreso(id: String, enviados: Long, total: Long) {
        val pct = if (total > 0) (enviados * 100 / total).toInt() else 0
        cambiar(id, Situacion.SUBIENDO, pct)
    }

    /**
     * Por qué conviene esperar antes del siguiente bloque, o null para seguir. El
     * SOS, el PTT y el directo del panel van por Agora y comparten la salida a red
     * con la subida: se les deja la red entera y la subida sigue sola al acabar.
     * Grabar no está aquí: es local y no compite por la red.
     */
    fun motivoDePausa(): String? = when {
        LivestreamService.isStreaming -> "sos"
        LivestreamService.isMicEnabled -> "ptt"
        DirectoSupervision.enCurso -> "live"
        // La última: si además hay SOS, el agente debe ver el SOS como causa.
        Bateria.escasa() -> Bateria.MOTIVO
        else -> null
    }

    /** Texto para la pantalla de 3 cm, o null para no enseñar nada. */
    fun textoPantalla(ahoraMs: Long = SystemClock.elapsedRealtime()): String? =
        textoPantalla(actual, ahoraMs)

    /** La situación de lo que se ve (para el color: el texto va en el idioma del aparato). */
    fun situacionVisible(): Situacion? = actual?.situacion

    internal fun textoPantalla(e: Estado?, ahoraMs: Long): String? = when (e?.situacion) {
        null -> null
        Situacion.CERRANDO -> tx(R.string.sub_guardando)
        Situacion.SUBIENDO -> tx(R.string.sub_subiendo, e.porcentaje)
        Situacion.REINTENTANDO -> tx(R.string.sub_sin_red, e.porcentaje)
        Situacion.EN_PAUSA -> tx(R.string.sub_pausa, e.porcentaje)
        Situacion.ESPERANDO_CARGA -> tx(R.string.sub_bateria, e.porcentaje)
        Situacion.ENTREGADO -> tx(R.string.sub_subido).takeIf { ahoraMs - e.desdeMs < FINAL_VISIBLE_MS }
        Situacion.CANCELADO -> tx(R.string.sub_cancelado).takeIf { ahoraMs - e.desdeMs < FINAL_VISIBLE_MS }
        // Estos se quedan: el vídeo sigue en la unidad sin entregar y el agente tiene que saberlo.
        Situacion.RECHAZADO -> tx(R.string.sub_rechazado)
        Situacion.FALLIDO -> tx(R.string.sub_pendiente)
    }

    /** Motivo de un fallo de red o del servidor, en el formato corto del contrato. */
    fun motivoDeError(error: String?): String {
        val e = error.orEmpty().lowercase()
        return when {
            e.isBlank() -> "error"
            listOf("unable to resolve", "unknownhost", "failed to connect", "connect timed out", "network is unreachable",
                "timeout", "timed out", "connection reset", "broken pipe", "software caused connection abort",
                "no route", "econn").any { it in e } -> "network"
            Regex("""\b5\d\d\b""").containsMatchIn(e) -> "server_error"
            else -> "error"
        }
    }

    private fun limpiar(m: String) = m.lowercase().replace(Regex("[^a-z0-9_]"), "_").take(40)

    /** Solo para los tests. */
    @Synchronized
    internal fun reiniciarParaPrueba() { actual = null; avisado = -1; alCambiar = null }
}
