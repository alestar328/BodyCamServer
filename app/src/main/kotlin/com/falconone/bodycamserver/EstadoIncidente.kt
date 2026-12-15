package com.falconone.bodycamserver

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Si un incidente está cerrado y qué puede salir de él. Sin Android: recibe las
 * carpetas, y se prueba en el PC.
 *
 * Nace de INC_000049 (29-nov-2026): 12 segmentos sin unir y sin manifest, y la
 * subida cogía el primero como si fuera el vídeo entero.
 *
 * La marca `cierre.json`, en la carpeta privada del incidente, avanza así:
 *
 *     abierto → ensamblado → cerrado        y desde cualquiera → fallido
 *
 * De `fallido` no se sale solo. Lo dudoso se queda en la unidad, sin borrar nada.
 * Leer el estado no crea, mueve ni cifra ficheros.
 */
object EstadoIncidente {

    const val MARCA = "cierre.json"
    private const val MANIFEST = "manifest.json"
    private const val OFICIAL = "officer.json"

    /**
     * Va también en officer.json: si `cierre.json` no se pudo escribir o se pierde,
     * el incidente no pasa por uno antiguo.
     */
    const val CONTROL = "control_cierre"

    /** El vídeo unido mientras se construye. */
    const val TEMPORAL = "assembling.tmp"

    /** Donde esperan las piezas hasta que el vídeo unido está comprobado. */
    const val PIEZAS = "segmentos"

    enum class Etapa { ABIERTO, ENSAMBLADO, CERRADO, FALLIDO }

    enum class Salida {
        /** Vídeo, manifest, proxy, copia al PC y borrado del claro. */
        EVIDENCIA,

        /** Solo necesita el vídeo unido: no espera al cifrado ni al proxy. */
        TRANSCRIPCION,
    }

    data class Fichero(val nombre: String, val bytes: Long)

    data class Marca(
        val etapa: Etapa,
        val video: Fichero? = null,
        val motivo: String? = null,
        val armado: Long = 0L,
        val disparo: Long = 0L,
        val parada: Long = 0L,
    )

    sealed class Lectura {
        object Ausente : Lectura()
        object Ilegible : Lectura()
        data class Leida(val marca: Marca) : Lectura()
    }

    data class Manifest(
        val parada: Long,
        val cuenta: Int,
        val segmentos: List<Fichero>,
        /** El `.fev` que declara el bloque `crypto`, si lo hay. */
        val cifrado: Fichero?,
        val proxy: String?,
    )

    data class Hechos(
        val lectura: Lectura,
        /** Grabado con una versión que escribe `cierre.json`. */
        val controlado: Boolean,
        val manifest: Manifest?,
        val videos: List<Fichero>,
        /** El `.fev` que declara el manifest, tal como está en disco. */
        val cifradoEnDisco: Fichero?,
        val hayTemporal: Boolean,
        val hayPiezas: Boolean,
    )

    // ── Decisión ─────────────────────────────────────────────────────────────

    /** Por qué [salida] tiene que esperar, o null si puede salir. */
    fun retencion(h: Hechos, salida: Salida): String? {
        if (h.hayTemporal) return "hay un $TEMPORAL"
        return when (val l = h.lectura) {
            Lectura.Ilegible -> "$MARCA ilegible"
            Lectura.Ausente -> when {
                h.controlado -> "falta $MARCA"
                h.hayPiezas -> "hay piezas en $PIEZAS/"
                else -> incoherencia(h, null)
            }
            is Lectura.Leida -> retencionMarcada(h, l.marca, salida)
        }
    }

    private fun retencionMarcada(h: Hechos, marca: Marca, salida: Salida): String? = when (marca.etapa) {
        Etapa.ABIERTO -> "sin cerrar"
        Etapa.FALLIDO -> "cierre fallido: ${marca.motivo ?: "sin motivo"}"
        Etapa.ENSAMBLADO -> when {
            salida != Salida.TRANSCRIPCION -> "unido, pero sin cerrar"
            marca.video == null || h.videos != listOf(marca.video) -> "el vídeo no es el que se unió"
            else -> null
        }
        Etapa.CERRADO ->
            if (marca.video == null) "$MARCA sin vídeo" else incoherencia(h, marca.video)
    }

    /**
     * Qué no cuadra entre el manifest y el disco, o null. No exige `crypto`: un
     * incidente bien cerrado cuyo cifrado falló se cifra antes de subirlo.
     */
    fun incoherencia(h: Hechos, esperado: Fichero?): String? {
        val m = h.manifest ?: return "sin manifest legible"
        if (m.parada <= 0) return "el manifest no tiene hora de parada"
        if (m.cuenta != 1 || m.segmentos.size != 1) return "el manifest no es de un solo vídeo"
        val video = m.segmentos.single()
        if (video.nombre.isBlank() || video.bytes <= 0) return "el manifest describe un vídeo vacío"
        if (esperado != null && esperado != video) return "el manifest no es del vídeo unido"
        if (h.videos.isEmpty()) {
            // El claro ya se borró con su recibo: tiene que estar su .fev, entero.
            return if (m.cifrado != null && m.cifrado.bytes > 0 && m.cifrado == h.cifradoEnDisco) null
            else "no están ni el vídeo ni su .fev"
        }
        return if (h.videos == listOf(video)) null else "los .mp4 no son los del manifest"
    }

    fun puedePasar(de: Lectura, a: Etapa): Boolean = when (de) {
        Lectura.Ausente -> a == Etapa.ABIERTO || a == Etapa.FALLIDO
        Lectura.Ilegible -> a == Etapa.FALLIDO
        is Lectura.Leida -> when (de.marca.etapa) {
            Etapa.ABIERTO -> a == Etapa.ENSAMBLADO || a == Etapa.FALLIDO
            Etapa.ENSAMBLADO -> a == Etapa.CERRADO || a == Etapa.FALLIDO
            Etapa.CERRADO -> a == Etapa.FALLIDO
            Etapa.FALLIDO -> false
        }
    }

    enum class Reanudacion { CON_PROXY, SIN_PROXY, NO }

    /** A partir de aquí el cierre se deja para revisarlo a mano. */
    const val MAX_INTENTOS = 4

    /**
     * Cómo retomar un cierre cortado, tras [intentos] anteriores. Solo desde
     * `ensamblado` y con el vídeo que se unió. El primer intento hace el proxy; si
     * también se cortó, los siguientes van sin él: pudo ser el proxy lo que tumbó la
     * app, y repetirlo en cada arranque sería un bucle.
     */
    fun planDeReanudacion(h: Hechos, intentos: Int): Reanudacion {
        val marca = (h.lectura as? Lectura.Leida)?.marca ?: return Reanudacion.NO
        return when {
            marca.etapa != Etapa.ENSAMBLADO || marca.parada <= 0 -> Reanudacion.NO
            retencion(h, Salida.TRANSCRIPCION) != null -> Reanudacion.NO
            intentos <= 0 -> Reanudacion.CON_PROXY
            intentos < MAX_INTENTOS -> Reanudacion.SIN_PROXY
            else -> Reanudacion.NO
        }
    }

    // ── Disco ────────────────────────────────────────────────────────────────

    /** [publica] es la carpeta de la sdcard y [privada], la de filesDir. */
    /** [claro]: la carpeta privada del vídeo sin cifrar; [publica] puede tener aún el de versiones viejas. */
    fun leer(publica: File, privada: File, claro: File = publica): Hechos {
        fun mp4(dir: File) = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
        val videos = (mp4(claro).toList() + mp4(publica)).distinctBy { it.name }

        val manifest = leerManifest(
            // Como EvidenceStore.manifestOf, pero sin mudar ni recifrar nada.
            File(privada, MANIFEST).takeIf { it.isFile } ?: File(publica, MANIFEST)
        )
        return Hechos(
            lectura = leerMarca(privada),
            controlado = runCatching {
                JSONObject(File(privada, OFICIAL).readText()).has(CONTROL)
            }.getOrDefault(false),
            manifest = manifest,
            videos = videos.sortedBy { it.name }.map { Fichero(it.name, it.length()) },
            cifradoEnDisco = manifest?.cifrado?.nombre?.takeIf { '/' !in it && '\\' !in it }
                ?.let { File(publica, it) }?.takeIf { it.isFile }
                ?.let { Fichero(it.name, it.length()) },
            hayTemporal = File(publica, TEMPORAL).exists() || File(claro, TEMPORAL).exists(),
            hayPiezas = !File(publica, PIEZAS).list().isNullOrEmpty() || !File(claro, PIEZAS).list().isNullOrEmpty(),
        )
    }

    fun leerMarca(privada: File): Lectura {
        val f = File(privada, MARCA)
        if (!f.exists()) return Lectura.Ausente
        return runCatching<Lectura> {
            val j = JSONObject(f.readText())
            val etapa = Etapa.values().first { it.name.lowercase() == j.getString("etapa") }
            val video = j.optJSONObject("video")?.let { Fichero(it.getString("nombre"), it.getLong("bytes")) }
            Lectura.Leida(
                Marca(
                    etapa, video, j.optString("motivo").ifBlank { null },
                    j.optLong("armado_ms"), j.optLong("disparo_ms"), j.optLong("parada_ms"),
                )
            )
        }.getOrDefault(Lectura.Ilegible)
    }

    /**
     * Pasa a [nueva] si la etapa actual lo permite. Se escribe aparte, se sincroniza
     * y se renombra: un corte deja la marca anterior o la nueva, nunca media.
     */
    @Synchronized
    fun marcar(privada: File, nueva: Marca): Boolean {
        if (!puedePasar(leerMarca(privada), nueva.etapa)) return false
        return runCatching {
            privada.mkdirs()
            val j = JSONObject()
                .put("formato", 1)
                .put("etapa", nueva.etapa.name.lowercase())
                .put("armado_ms", nueva.armado)
                .put("disparo_ms", nueva.disparo)
                .put("parada_ms", nueva.parada)
            nueva.video?.let { j.put("video", JSONObject().put("nombre", it.nombre).put("bytes", it.bytes)) }
            nueva.motivo?.let { j.put("motivo", it) }
            val tmp = File(privada, "$MARCA.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(j.toString(2).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            tmp.renameTo(File(privada, MARCA))
        }.getOrDefault(false)
    }

    private fun leerManifest(f: File): Manifest? = runCatching {
        val j = JSONObject(f.readText())
        val arr = j.getJSONArray("segments")
        Manifest(
            parada = j.optLong("stopped_epoch_ms"),
            cuenta = j.optInt("segment_count", -1),
            segmentos = (0 until arr.length()).map {
                val s = arr.getJSONObject(it)
                Fichero(s.getString("filename"), s.getLong("size_bytes"))
            },
            cifrado = j.optJSONObject("crypto")
                ?.let { Fichero(it.optString("encrypted_filename"), it.optLong("encrypted_bytes")) }
                ?.takeIf { it.nombre.isNotBlank() },
            proxy = j.optJSONObject("proxy")?.optString("encrypted_filename")?.ifBlank { null },
        )
    }.getOrNull()

    // ── Copia al PC ──────────────────────────────────────────────────────────

    /**
     * Si un `.fev` puede ir en el índice del PC. [ruta] es relativa a FalconOne/, con
     * barras `/`. De un incidente solo salen el vídeo y el proxy que declara su
     * manifest, el propio manifest y la transcripción, y solo si no está retenido.
     */
    fun publicable(ruta: String, hechosDe: (String) -> Hechos): Boolean {
        val p = ruta.split('/')
        if (p.size == 1) return true                 // grabaciones y fotos antiguas
        if (p[0] == "photos") return p.size == 2     // PhotoEvidence
        if (p[0] != "incidents" || p.size !in 3..4) return false
        val h = hechosDe(p[1])
        if (retencion(h, Salida.EVIDENCIA) != null) return false
        val m = h.manifest ?: return false
        return if (p.size == 3) {
            p[2] == "$MANIFEST.fev" || p[2] == m.cifrado?.nombre
        } else {
            (p[2] == "proxy" && p[3] == m.proxy) ||
                (p[2] == "transcript" && p[3].endsWith(".transcript.json.fev"))
        }
    }
}
