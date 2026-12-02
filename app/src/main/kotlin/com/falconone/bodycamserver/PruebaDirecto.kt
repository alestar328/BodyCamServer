package com.falconone.bodycamserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val TAG = "PruebaDirecto"

/** Tamaño, ritmo y bitrate del flujo alto del directo. El flujo bajo no cambia. */
internal data class PerfilDirecto(
    val nombre: String,
    val ancho: Int,
    val alto: Int,
    val fps: Int,
    val fpsCodificador: Int,
    val kbps: Int,
    /**
     * Reparte los fotogramas por calendario. El límite de siempre mira el tiempo desde
     * el último leído: con la cámara a 25 fps, 12 sale a 12,5, pero 10 saldría a 8,3.
     */
    val porCalendario: Boolean = false,
)

/**
 * Debug: medir el directo a otros tamaños (encargo del 2026-11-29). En release siempre
 * es [NORMAL] y no se registra ningún receptor. Nada se guarda: al reiniciar la app, o
 * a los [CADUCA_MS], vuelve a [NORMAL] (1280x720).
 *
 * Elegir el perfil del próximo directo (no abre nada ni conecta con Agora):
 *
 *     adb -s <serial> shell am broadcast -a com.falconone.bodycamserver.DIRECTO_PERFIL --es perfil 360
 *
 * Medir en local la lectura de la GPU, sin Agora (tope [LOCAL_MAX_S]; necesita el anillo
 * armado y ningún incidente; `base` no lee nada y sirve de referencia):
 *
 *     adb -s <serial> shell am broadcast -a com.falconone.bodycamserver.DIRECTO_LOCAL \
 *         --es perfil base|360|540|720|720_10|720_2500|720_15 --ei segundos 45
 *     adb -s <serial> shell am broadcast -a com.falconone.bodycamserver.DIRECTO_LOCAL --es perfil parar
 *
 * La prueba local no arma, graba ni mueve nada: solo lee las marcas de tiempo de los
 * segmentos del anillo que se van cerrando. No mide el codificador de Agora.
 */
internal object PruebaDirecto {

    val NORMAL = PerfilDirecto("720", DirectoSupervision.ANCHO, DirectoSupervision.ALTO,
        DirectoSupervision.FPS, 15, DirectoSupervision.BITRATE_KBPS)

    internal val PERFILES = listOf(
        NORMAL,
        // El de antes del 2026-12-01, para comparar.
        PerfilDirecto("360", 640, 360, 12, 15, 500),
        PerfilDirecto("540", 960, 540, 12, 15, 900),
        PerfilDirecto("720_10", 1280, 720, 10, 10, 1300, porCalendario = true),
        // Por si 720 se puede mejorar: primero más bitrate, luego más fps (sin medir).
        PerfilDirecto("720_2500", 1280, 720, 12, 15, 2500),
        PerfilDirecto("720_15", 1280, 720, 15, 15, 2500, porCalendario = true),
    ).associateBy { it.nombre }

    private const val BASE = "base"
    private const val CADUCA_MS = 15 * 60_000L
    private const val LOCAL_MAX_S = 60

    private const val ACCION_PERFIL = "com.falconone.bodycamserver.DIRECTO_PERFIL"
    private const val ACCION_LOCAL = "com.falconone.bodycamserver.DIRECTO_LOCAL"

    private val hilo = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var elegido = NORMAL
    @Volatile private var caducaEn = 0L

    private class Local(
        val perfil: PerfilDirecto,
        /** false = referencia: todo igual pero sin leer píxeles. */
        val lee: Boolean,
        val empezadaMs: Long,
        val empezadaEpochMs: Long,
        val segundos: Int,
    ) {
        val tiemposNs = ArrayList<Long>()   // bajo su propio cerrojo
        val vistos = HashSet<String>()
        var tarea: ScheduledFuture<*>? = null
    }

    @Volatile private var local: Local? = null

    /** El perfil para el próximo directo, o el de la prueba local en curso. */
    val perfil: PerfilDirecto
        get() {
            if (!BuildConfig.DEBUG) return NORMAL
            local?.let { return it.perfil }
            return if (SystemClock.elapsedRealtime() < caducaEn) elegido else NORMAL
        }

    /** Hay una prueba local que quiere que la vista previa lea píxeles. */
    val midiendo get() = BuildConfig.DEBUG && local?.lee == true

    /** Lo que ha tardado en dibujar, leer y copiar un fotograma, en el hilo de la GPU. */
    fun anotar(ns: Long) {
        val l = local ?: return
        synchronized(l.tiemposNs) { l.tiemposNs.add(ns) }
    }

    fun registrar(context: Context) {
        if (!BuildConfig.DEBUG) return
        val receptor = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val nombre = i.getStringExtra("perfil") ?: return
                val segundos = i.getIntExtra("segundos", 45)
                hilo.execute {
                    when (i.action) {
                        ACCION_PERFIL -> elegir(nombre)
                        ACCION_LOCAL -> if (nombre == "parar") terminar("parada a mano") else
                            empezar(c.applicationContext, nombre, segundos)
                    }
                }
            }
        }
        context.registerReceiver(receptor, IntentFilter(ACCION_PERFIL).apply { addAction(ACCION_LOCAL) })
    }

    private fun elegir(nombre: String) {
        val p = PERFILES[nombre]
        if (p == null || DirectoSupervision.enCurso || local != null) {
            Log.w(TAG, "perfil $nombre rechazado (no existe, o hay un directo o una prueba en curso)")
            return
        }
        elegido = p
        caducaEn = SystemClock.elapsedRealtime() + CADUCA_MS
        Log.i(TAG, "próximo directo con $p; caduca en ${CADUCA_MS / 60_000} min")
    }

    // ── Prueba local, sin Agora ──────────────────────────────────────────────

    /** Por qué no se puede medir ahora, o null si se puede. */
    private fun impedimento(ctx: Context): String? = when {
        RecordingActivity.state != CaptureState.ARMED -> "el anillo no está armado (${RecordingActivity.state})"
        !RecordingActivity.daFotogramasAlDirecto -> "no hay vista previa por GPU"
        DirectoSupervision.enCurso -> "hay un directo en curso"
        LivestreamService.sosActivo -> "hay un SOS"
        LivestreamService.isMicEnabled -> "hay un PTT"
        temperatura(ctx) !in 0 until DirectoSupervision.BATERIA_MAX_DECIMAS ->
            "batería a ${temperatura(ctx)} décimas de grado"
        else -> null
    }

    private fun empezar(ctx: Context, nombre: String, segundos: Int) {
        val p = if (nombre == BASE) NORMAL else PERFILES[nombre]
        val motivo = when {
            p == null -> "no existe ese perfil"
            local != null -> "ya hay una prueba en curso"
            else -> impedimento(ctx)
        }
        if (p == null || motivo != null) {
            Log.w(TAG, "prueba local $nombre rechazada: $motivo")
            return
        }
        val l = Local(p, nombre != BASE, SystemClock.elapsedRealtime(), System.currentTimeMillis(),
            segundos.coerceIn(5, LOCAL_MAX_S))
        // Los segmentos de antes de empezar no cuentan.
        EvidenceStore.bufferSegments().forEach { l.vistos.add(it.name) }
        local = l
        Log.i(TAG, "prueba local $nombre, ${l.segundos} s, batería ${temperatura(ctx)} décimas")
        l.tarea = hilo.scheduleWithFixedDelay({ vigilar(ctx, l) }, 1, 1, TimeUnit.SECONDS)
    }

    private fun vigilar(ctx: Context, l: Local) {
        if (local !== l) return
        try {
            revisarSegmentos(l)
            val motivo = impedimento(ctx)
            when {
                motivo != null -> terminar("PARADA: $motivo")
                SystemClock.elapsedRealtime() - l.empezadaMs >= l.segundos * 1000L ->
                    terminar("completa, batería ${temperatura(ctx)} décimas")
            }
        } catch (e: Exception) {
            terminar("PARADA por error: ${e.message}")
        }
    }

    private fun terminar(motivo: String) {
        val l = local ?: return
        local = null
        l.tarea?.cancel(false)
        val segundos = (SystemClock.elapsedRealtime() - l.empezadaMs) / 1000.0
        val t = synchronized(l.tiemposNs) { l.tiemposNs.sorted() }
        val nombre = if (l.lee) l.perfil.nombre else BASE
        if (t.isEmpty()) {
            Log.i(TAG, "prueba local $nombre: $motivo; ${f(segundos)} s, sin lecturas")
            return
        }
        val fps = t.size / segundos
        val mbS = fps * l.perfil.ancho * l.perfil.alto * 4 / 1e6
        Log.i(TAG, "prueba local $nombre: $motivo; ${f(segundos)} s, ${t.size} lecturas = ${f(fps)} fps, " +
            "${f(mbS)} MB/s; por lectura: media ${f(t.average() / 1e6)} ms, " +
            "p95 ${f(t[(t.size - 1) * 95 / 100] / 1e6)} ms, máx ${f(t.last() / 1e6)} ms")
    }

    /** Analiza los segmentos cerrados durante la prueba. El último de la lista se está escribiendo. */
    private fun revisarSegmentos(l: Local) {
        EvidenceStore.bufferSegments().dropLast(1).forEach { seg ->
            if (!l.vistos.add(seg.name)) return@forEach
            // El anillo puede borrarlo mientras se lee: entonces se queda sin analizar.
            runCatching { Log.i(TAG, "${seg.name}: ${fotogramas(seg)}") }
                .onFailure { Log.w(TAG, "${seg.name} sin analizar: ${it.message}") }
        }
    }

    private fun fotogramas(mp4: File): String {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(mp4.absolutePath)
            val pista = (0 until ex.trackCount).first {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            ex.selectTrack(pista)
            val t = ArrayList<Long>()
            while (ex.sampleTime >= 0) { t.add(ex.sampleTime); ex.advance() }
            t.sort()
            if (t.size < 2) return "${t.size} fotogramas"
            val deltas = t.zipWithNext { a, b -> b - a }
            val mediana = deltas.sorted()[deltas.size / 2]
            val huecos = deltas.count { it > mediana * 3 / 2 }
            val durS = (t.last() - t.first()) / 1e6
            return "${t.size} fotogramas, ${f(durS)} s, ${f((t.size - 1) / durS)} fps, " +
                "$huecos huecos, mayor intervalo ${f((deltas.maxOrNull() ?: 0L) / 1000.0)} ms"
        } finally {
            ex.release()
        }
    }

    private fun f(v: Double) = String.format(Locale.ROOT, "%.2f", v)

    private fun temperatura(ctx: Context): Int =
        ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
}
