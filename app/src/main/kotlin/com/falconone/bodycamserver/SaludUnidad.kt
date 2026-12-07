package com.falconone.bodycamserver

import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File

private const val TAG = "FalconSalud"

/**
 * El objeto `health` del `STATUS` (TOR línea 110, 2026-12-02): si carga, el disco y
 * la cola de subida, para que el panel de Nexus vea cada unidad. Contrato:
 * `aeria-contracts/presence.md`, «Bodycam health». Solo por el canal cifrado v2.
 *
 * Lo que no se sabe no va: nunca un 0 que diga algo falso.
 *
 * Contar la cola lee el estado de cada incidente en disco, y el teléfono pide
 * `STATUS` cada 5 s: el recuento se guarda [VIGENCIA_MS]. Lo que cambia deprisa
 * (la subida en curso, la carga) se lee siempre en el momento.
 */
object SaludUnidad {

    private const val VIGENCIA_MS = 30_000L
    private const val MB = 1024L * 1024L

    enum class Clase { NADA, PENDIENTE, CLOSE_FAILED, DECLINED, CANCELLED }

    data class Cola(val pendientes: Int, val closeFailed: Int, val declined: Int, val cancelled: Int) {
        val retenidos get() = closeFailed + declined + cancelled
    }

    @Volatile private var cola: Cola? = null
    @Volatile private var colaEnMs = 0L

    /**
     * Qué es un incidente para la cola. Un fallo pesa más que una decisión del agente:
     * el panel lo enseña como alerta. Lo que se graba o se cierra ahora no cuenta.
     */
    internal fun clasificar(
        entregado: Boolean,
        etapa: EstadoIncidente.Etapa?,
        retenido: Boolean,
        intentosAgotados: Boolean,
        cancelado: Boolean,
        declinado: Boolean,
    ): Clase = when {
        entregado -> Clase.NADA
        etapa == EstadoIncidente.Etapa.ABIERTO -> Clase.NADA
        etapa == EstadoIncidente.Etapa.ENSAMBLADO && !intentosAgotados -> Clase.NADA
        retenido -> Clase.CLOSE_FAILED
        cancelado -> Clase.CANCELLED
        declinado -> Clase.DECLINED
        else -> Clase.PENDIENTE
    }

    private fun clasificar(id: String): Clase {
        val h = EvidenceStore.hechosDe(id)
        return clasificar(
            entregado = UploadService.isDelivered(id),
            etapa = (h.lectura as? EstadoIncidente.Lectura.Leida)?.marca?.etapa,
            retenido = EstadoIncidente.retencion(h, EstadoIncidente.Salida.EVIDENCIA) != null,
            intentosAgotados = CierreIncidente.intentosAgotados(id),
            cancelado = UploadCancel.cancelado(id),
            declinado = NoSubir.frenado(id),
        )
    }

    private fun contarCola(): Cola? = runCatching {
        val clases = EvidenceStore.incidentIds().map { clasificar(it) }
        Cola(
            clases.count { it == Clase.PENDIENTE },
            clases.count { it == Clase.CLOSE_FAILED },
            clases.count { it == Clase.DECLINED },
            clases.count { it == Clase.CANCELLED },
        )
    }.onFailure { Log.w(TAG, "no se pudo contar la cola: ${it.message}") }.getOrNull()

    @Synchronized
    private fun colaVigente(): Cola? {
        val ahora = SystemClock.elapsedRealtime()
        if (cola == null || ahora - colaEnMs > VIGENCIA_MS) {
            cola = contarCola()
            colaEnMs = ahora
        }
        return cola
    }

    /** El objeto `health` en una línea, o null si no se sabe nada. */
    fun paraStatus(): String? {
        val disco = runCatching {
            val dir = File(Environment.getExternalStorageDirectory(), "FalconOne").also { it.mkdirs() }
            val st = StatFs(dir.absolutePath)
            (st.availableBytes / MB) to (st.totalBytes / MB)
        }.getOrNull()
        return componer(
            cargando = Bateria.enchufada.takeIf { Bateria.nivel >= 0 },
            libreMb = disco?.first,
            totalMb = disco?.second,
            cola = colaVigente(),
            subida = ProgresoSubida.actual,
            perfil = runCatching { CalidadGrabacion.wire(CalidadGrabacion.actual(FalconApp.context)) }.getOrNull(),
        ).toString()
    }

    internal fun componer(
        cargando: Boolean?,
        libreMb: Long?,
        totalMb: Long?,
        cola: Cola?,
        subida: ProgresoSubida.Estado?,
        perfil: String? = null,
    ): JSONObject {
        val o = JSONObject()
        // El que usará la próxima grabación (TOR 1, presence.md § Recording settings).
        perfil?.let { o.put("recording_profile", it) }
        cargando?.let { o.put("charging", it) }
        if (libreMb != null && totalMb != null && totalMb > 0 && libreMb in 0..totalMb) {
            o.put("storage_free_mb", libreMb)
            o.put("storage_total_mb", totalMb)
        }
        cola?.let {
            o.put("pending_uploads", it.pendientes)
            o.put("held_uploads", it.retenidos)
            o.put("held", JSONObject().apply {
                put("close_failed", it.closeFailed)
                put("declined", it.declined)
                put("cancelled", it.cancelled)
            })
        }
        o.put("upload", JSONObject().apply {
            if (subida == null) {
                put("state", "idle")
            } else {
                put("state", subida.situacion.wire)
                put("incident_id", subida.id)
                put("progress", subida.porcentaje)
                if (subida.motivo.isNotEmpty()) put("reason", subida.motivo)
            }
        })
        return o
    }

    /** Solo para los tests. */
    internal fun reiniciarParaPrueba() { cola = null; colaEnMs = 0L }
}
