package com.falconone.bodycamserver

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

private const val TAG = "FalconRecorrido"

/**
 * Por dónde pasó la unidad mientras grababa un incidente (TOR línea 172, 2026-12-02):
 * la posición queda asociada a cada grabación, en el bloque `location` del manifest.
 * Contrato: `aeria-contracts/manifest-schema.md`, «location».
 *
 * - Solo GNSS propio ([PosicionGnss]); mientras se graba, el receptor va encendido
 *   aunque no haya teléfono.
 * - Un punto cada [INTERVALO_MS] como mucho, más el último al parar. Vale también una
 *   posición de antes del disparo si no tiene más de 10 min: es dónde estaba el agente.
 * - Los instantes van en el reloj monótono y se guardan relativos al disparo. En el
 *   manifest pasan a `offset_ms`, la misma línea de tiempo que los segmentos: no
 *   dependen del reloj de pared de la W1, que se ha visto desviado.
 * - Se guarda en la carpeta privada del incidente en cada punto, para que un apagado
 *   a mitad no se lleve el recorrido (el cierre se reanuda después).
 * - Las coordenadas no se escriben en el log.
 */
object RecorridoIncidente {

    const val FICHERO = "recorrido.json"
    const val INTERVALO_MS = 30_000L
    /** Unas 4 h a un punto cada 30 s: de sobra para un incidente. */
    const val MAX_PUNTOS = 480
    private const val EDAD_MAXIMA_PREVIA_MS = 600_000L

    /** [tMs] es el instante del fix menos el del disparo (negativo si es de antes). */
    data class Punto(val lat: Double, val lon: Double, val precisionM: Float?, val tMs: Long)

    private class Activo(val id: String, val disparoNanos: Long, val fichero: File) {
        val puntos = mutableListOf<Punto>()
    }

    @Volatile private var activo: Activo? = null

    /** Empieza el recorrido de [id]. [previo] es la última posición conocida, si la hay. */
    @Synchronized
    fun empezar(id: String, dir: File, disparoNanos: Long, previo: PosicionGnss.Fijo?) {
        activo = Activo(id, disparoNanos, File(dir, FICHERO))
        previo?.let { anotarEn(activo!!, it, forzar = false) }
    }

    /** Una posición nueva del receptor. Sin incidente en curso no hace nada. */
    @Synchronized
    fun anotar(f: PosicionGnss.Fijo) {
        activo?.let { anotarEn(it, f, forzar = false) }
    }

    /** Cierra el recorrido de [id], con la última posición como punto final. */
    @Synchronized
    fun terminar(id: String, ultimo: PosicionGnss.Fijo?) {
        val a = activo?.takeIf { it.id == id } ?: return
        ultimo?.let { anotarEn(a, it, forzar = true) }
        activo = null
        Log.d(TAG, "$id: recorrido cerrado con ${a.puntos.size} puntos")
    }

    private fun anotarEn(a: Activo, f: PosicionGnss.Fijo, forzar: Boolean) {
        if (!PosicionGnss.valido(f)) return
        val t = (f.instanteNanos - a.disparoNanos) / 1_000_000L
        if (t < -EDAD_MAXIMA_PREVIA_MS) return
        val previo = a.puntos.lastOrNull()
        if (previo != null) {
            if (t <= previo.tMs) return                       // el mismo fix, o uno más viejo
            if (!forzar && t - previo.tMs < INTERVALO_MS) return
        }
        if (a.puntos.size >= MAX_PUNTOS) {
            // Lleno: el final se conserva sustituyendo al último, no al primero.
            if (!forzar) return
            a.puntos.removeAt(a.puntos.lastIndex)
        }
        a.puntos += Punto(f.lat, f.lon, f.precisionM, t)
        guardar(a)
    }

    private fun guardar(a: Activo) {
        runCatching {
            val arr = JSONArray()
            a.puntos.forEach { p ->
                arr.put(JSONObject().apply {
                    put("lat", p.lat); put("lon", p.lon)
                    p.precisionM?.let { put("acc_m", it.toDouble()) }
                    put("t_ms", p.tMs)
                })
            }
            val tmp = File(a.fichero.parentFile, a.fichero.name + ".tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(a.fichero)) { a.fichero.delete(); tmp.renameTo(a.fichero) }
        }.onFailure { Log.w(TAG, "${a.id}: no se pudo guardar el recorrido: ${it.message}") }
    }

    /** Lo guardado para un incidente; vacío si no hay. */
    fun leer(dir: File): List<Punto> {
        val f = File(dir, FICHERO)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Punto(
                    o.getDouble("lat"), o.getDouble("lon"),
                    if (o.has("acc_m")) o.getDouble("acc_m").toFloat() else null,
                    o.getLong("t_ms"),
                )
            }
        }.getOrElse {
            Log.w(TAG, "recorrido ilegible en ${dir.name}: ${it.message}")
            emptyList()
        }
    }

    /**
     * El bloque `location` del manifest, o null si no hubo ninguna posición válida.
     * [disparoOffsetMs] es `trigger_offset_ms`: pasa los instantes a la línea de
     * tiempo del incidente.
     */
    fun bloque(puntos: List<Punto>, disparoOffsetMs: Long): JSONObject? {
        val validos = puntos.filter {
            PosicionGnss.valido(PosicionGnss.Fijo(it.lat, it.lon, it.precisionM, 0L))
        }
        if (validos.isEmpty()) return null
        val arr = JSONArray()
        validos.forEach { p ->
            arr.put(JSONObject().apply {
                put("lat", redondear(p.lat)); put("lon", redondear(p.lon))
                p.precisionM?.takeIf { it >= 0f && !it.isNaN() }
                    ?.let { put("acc_m", String.format(Locale.US, "%.1f", it).toDouble()) }
                put("offset_ms", p.tMs + disparoOffsetMs)
            })
        }
        return JSONObject().apply {
            put("source", "gnss")
            put("points", arr)
        }
    }

    /** 6 decimales, como el STATUS: unos 10 cm. */
    private fun redondear(v: Double) = String.format(Locale.US, "%.6f", v).toDouble()

    /** Solo para los tests. */
    @Synchronized
    internal fun reiniciarParaPrueba() { activo = null }
}
