package com.falconone.bodycamserver

import android.os.Environment
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private const val TAG = "FalconStore"

/**
 * Dueño del layout en disco de la evidencia capturada.
 *
 *     filesDir/claro/buffer/           anillo pre-evento (SEG_<epoch>.mp4), se borra solo
 *     filesDir/claro/incidents/<id>/   el vídeo EN CLARO (<placa>_<fecha>_<hora>.mp4)
 *     FalconOne/incidents/<id>/        lo cifrado: el .fev, manifest.json.fev, proxy/
 *     filesDir/incidents/<id>/         privado: manifest.json, officer.json, upload.json
 *
 * Nada en claro en /sdcard (decisión del usuario, 16-dic-2026): desde que el USB
 * abre MTP para la Raspberry, cualquier PC veía ahí el vídeo sin cifrar hasta el
 * recibo (EVD-007). En la W1 el almacenamiento es emulado sobre /data, el mismo
 * sistema de ficheros: no ocupa más, y anillo → incidente sigue siendo un rename.
 * Lo que dejaron en /sdcard las versiones anteriores se sigue leyendo y lo muda
 * [MudanzaClaro].
 *     FalconOne/photos/            fotos desde el 2026-10-25 (ver PhotoEvidence)
 *     FalconOne/VID_*.mp4          grabaciones del modelo anterior, intactas
 *     FalconOne/IMG_*.jpg          fotos del modelo anterior, intactas
 *
 * La regla que hace segura la eliminación automática: el anillo solo borra
 * dentro de buffer/. Una vez promovido, un segmento está fuera de su alcance
 * por construcción, no por una comprobación que se pueda olvidar.
 *
 * Promover es un renameTo() dentro del mismo sistema de ficheros, así que
 * mover dos minutos de vídeo al incidente no copia bytes.
 */
object EvidenceStore {

    /**
     * Tamaño de segmento para un bitrate de vídeo dado: el que da unos
     * [SEGMENT_SECONDS] s. La rotación de MediaRecorder es por tamaño, no por
     * duración: la API solo emite MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING, no
     * existe el equivalente de duración. Por eso depende del bitrate: los 8 MB fijos
     * de antes eran 15 s a 720p y serían 8 s a 1080p. La duración real varía con la
     * escena y el pre-roll no depende de ella: se resuelve con los instantes de
     * inicio reales embebidos en el nombre.
     */
    fun segmentBytes(videoBitRate: Int): Long =
        (videoBitRate.toLong() + AUDIO_BITRATE_ALLOWANCE) / 8 * SEGMENT_SECONDS

    private const val SEGMENT_SECONDS = 15
    private const val AUDIO_BITRATE_ALLOWANCE = 128_000L

    /**
     * Ventana que el anillo garantiza tener disponible al pulsar grabar.
     *
     * 30 s por decisión del usuario del 7-dic-2026 (TOR 91; antes, 20 s desde el
     * 23-ago). Como el corte se redondea a segmento entero (~15 s cada uno), el
     * pre-roll real entregado está entre 30 y 45 s — siempre de más, nunca de menos.
     * El real va en el manifest (`recording.pre_record_s`).
     */
    const val PRE_ROLL_MILLIS = 30_000L

    /**
     * Tope duro de segmentos en el anillo. El recorte normal es temporal; este
     * límite solo actúa si los timestamps dejan de ser fiables (cambio de hora,
     * NTP saltando hacia atrás) y el recorte temporal deja de converger.
     */
    const val RING_MAX_SEGMENTS = 32

    private const val SEGMENT_PREFIX = "SEG_"
    private const val SEGMENT_SUFFIX = ".mp4"
    private const val MANIFEST_NAME = "manifest.json"
    private const val OFFICER_NAME = "officer.json"

    private val root: File
        get() = File(Environment.getExternalStorageDirectory(), "FalconOne")

    /** Raíz de todo lo que está en claro: privada de la app, fuera del alcance de MTP. */
    val claroRoot: File
        get() = File(FalconApp.context.filesDir, "claro")

    val bufferDir: File
        get() = File(claroRoot, "buffer").also { it.mkdirs() }

    /** Donde las versiones anteriores dejaban el anillo (lo vacía [MudanzaClaro]). */
    val bufferViejo: File
        get() = File(root, "buffer")

    private val claroIncidentes: File
        get() = File(claroRoot, "incidents")

    /** Carpeta del claro del incidente, creada. */
    fun claroDir(incidentId: String): File {
        // La pública también: es la que lista [incidentIds] y donde va el manifest
        // cifrado. Antes la creaba la adopción del primer segmento.
        incidentDir(incidentId)
        return File(claroIncidentes, incidentId).also { it.mkdirs() }
    }

    fun claroSinCrear(incidentId: String): File = File(claroIncidentes, incidentId)

    /** Un fichero en claro del incidente: donde esté (privado o, si es antiguo, público). */
    fun claroDe(incidentId: String, nombre: String): File {
        val privado = File(claroSinCrear(incidentId), nombre)
        if (privado.exists()) return privado
        return File(File(incidentsDir, incidentId), nombre).takeIf { it.exists() } ?: privado
    }

    /** Dónde se escribe el .fev de un claro del incidente: en la carpeta pública. */
    fun cifradoDe(incidentId: String, plain: File): File =
        File(incidentDir(incidentId), plain.name + EvidenceCrypto.EXTENSION)
    val incidentsDir: File
        get() = File(root, "incidents").also {
            it.mkdirs()
            // .nomedia: la evidencia no es contenido de la galería. Sin esto el
            // escáner de Android la indexa igual al arrancar (25-oct-2026).
            val nomedia = File(it, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
        }

    // ── Anillo pre-evento ─────────────────────────────────────────────────────

    /**
     * El instante de inicio va embebido en el nombre con ancho fijo, así que
     * ordenar lexicográficamente equivale a ordenar cronológicamente. No
     * dependemos de lastModified(), que en almacenamiento externo es poco fiable.
     */
    fun newBufferSegment(startMillis: Long = System.currentTimeMillis()): File =
        File(bufferDir, "%s%013d%s".format(SEGMENT_PREFIX, startMillis, SEGMENT_SUFFIX))

    /** Los del anillo. Los retenidos están en la misma carpeta, pero no son del anillo. */
    fun bufferSegments(): List<File> = segmentsIn(bufferDir).filterNot { retenidos.contiene(it.name) }

    /** Un segmento que la adopción no pudo mover y que el anillo no debe borrar. */
    fun esRetenido(nombre: String): Boolean = retenidos.contiene(nombre)

    private val retenidos = SegmentosRetenidos { File(FalconApp.context.filesDir, "segmentos_retenidos") }

    /**
     * Instante de inicio de un segmento, leído de su nombre.
     *
     * Dos formatos conviven: `SEG_<epoch>.mp4` en el anillo (precisión de
     * milisegundo — de aquí salen el orden y el recorte del pre-roll) y
     * `<placa>_<yyyyMMdd>_<HHmmss>.mp4` en la evidencia ya adoptada (precisión
     * de segundo, suficiente para los offsets del manifest).
     */
    /**
     * Zona en la que se escriben y se leen las horas de los nombres de evidencia
     * (`<placa>_<yyyyMMdd>_<HHmmss>`). TOR 169, 2026-12-02: con la zona del sistema,
     * el nombre se escribía en una y se podía leer en otra, y `start_epoch_ms` del
     * manifest salía desplazado esas horas. La zona de la W1 es automática y cambia
     * sola: el 2-dic pasó de +08 a Asia/Dubai (+04) con el reloj UTC correcto.
     *
     * Filipinas (+08, sin horario de verano): es el cliente, y coincide con la zona
     * con la que la W1 escribió todo lo anterior, así que los nombres antiguos se
     * siguen leyendo igual. Solo afecta a los nombres: todo lo demás va en epoch o en UTC.
     */
    val ZONA_EVIDENCIA: TimeZone = TimeZone.getTimeZone("Asia/Manila")

    /** Formato de fecha y hora de los nombres de evidencia, en [ZONA_EVIDENCIA]. */
    fun selloDeNombre(): SimpleDateFormat =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { timeZone = ZONA_EVIDENCIA }

    fun startMillisOf(segment: File): Long {
        val name = segment.name
        if (name.startsWith(SEGMENT_PREFIX)) {
            return name.removePrefix(SEGMENT_PREFIX).removeSuffix(SEGMENT_SUFFIX).toLongOrNull() ?: 0L
        }
        val stamp = Regex("""(\d{8}_\d{6})""").find(name)?.groupValues?.get(1) ?: return 0L
        return try {
            selloDeNombre().parse(stamp)?.time ?: 0L
        } catch (_: Exception) { 0L }
    }

    /**
     * Nombre definitivo de un fichero de evidencia: placa del oficial, fecha y
     * hora de inicio del segmento. Ordenar por nombre sigue siendo ordenar
     * cronológicamente, porque dentro de un incidente la placa es la misma.
     *
     * La placa es la del agente congelado en el incidente ([oficialDe]).
     */
    fun evidenceName(incidentId: String, startMillis: Long): String =
        "%s_%s%s".format(
            oficialDe(incidentId).badge,
            selloDeNombre().format(Date(startMillis)),
            SEGMENT_SUFFIX,
        )

    /**
     * Descarta los segmentos que ya quedan por detrás de la ventana de pre-roll.
     *
     * Usa el mismo predicado que [promotePreRoll] —el segmento que contiene el
     * corte se conserva entero— así que lo que sobrevive al recorte es
     * exactamente lo que se promovería si se pulsara grabar en este instante.
     * Cualquier divergencia entre ambos sería un pre-roll incompleto.
     *
     * [active] son los segmentos que MediaRecorder puede tener abiertos: nunca
     * se tocan. Ver la nota de [promotePreRoll] sobre por qué son dos y no uno.
     */
    fun trimRing(nowMillis: Long, active: Set<File> = emptySet()) {
        val segments = bufferSegments()
        val keepFrom = preRollStartIndex(segments, nowMillis)
        val doomed = segments.take(keepFrom).toMutableList()

        // Backstop: si los timestamps se han vuelto locos el recorte temporal no
        // converge, y el anillo crecería sin límite sobre el disco.
        val excess = segments.size - doomed.size - RING_MAX_SEGMENTS
        if (excess > 0) {
            Log.w(TAG, "anillo por encima del tope ($excess de más) — recorte por número")
            doomed += segments.drop(doomed.size).take(excess)
        }

        doomed.forEach { seg ->
            if (seg in active) return@forEach
            if (seg.delete()) Log.d(TAG, "anillo: descartado ${seg.name}")
            else Log.w(TAG, "anillo: no se pudo borrar ${seg.name}")
        }
    }

    /**
     * Vacía el anillo. Se llama al armar: los restos de una sesión anterior no
     * tienen continuidad temporal con la nueva, y presentarlos como pre-roll
     * sería juntar dos momentos distintos en un mismo incidente.
     */
    fun clearRing() {
        val gone = bufferSegments().count { it.delete() }
        if (gone > 0) Log.d(TAG, "anillo vaciado ($gone segmentos)")
    }

    // ── Incidentes ────────────────────────────────────────────────────────────

    /**
     * Id del siguiente incidente: **secuencia monótona** `INC_000001`,
     * `INC_000002`… Un número por incidente, sin reutilización: en cadena de
     * custodia un hueco en la numeración tiene que cantar a la vista, y un id
     * basado en la hora (el formato anterior) no deja ver si falta algo.
     *
     * La secuencia sale del máximo de dos fuentes y por eso se auto-repara:
     *
     *  - el fichero contador en la raíz de FalconOne — sobrevive a reinicios
     *    y a reinstalar la app, porque vive en la sdcard y no en datos de app;
     *  - los incidentes que ya existen en disco — si el contador se pierde o
     *    corrompe, el escaneo impide volver a empezar por 1 y repartir números
     *    ya usados mientras quede algún incidente.
     *
     * Solo si se pierden ambos (sdcard nueva) arranca de 1 — y eso es un
     * suceso que la cadena de custodia registra por otras vías.
     *
     * Los incidentes del formato antiguo (INC_<fecha>_<hora>) no puntúan en el
     * escaneo y siguen sirviéndose con normalidad.
     */
    @Synchronized
    fun newIncidentId(): String = "INC_%06d".format(nextSequence())

    private const val COUNTER_NAME = ".incident_seq"

    private fun nextSequence(): Int {
        val counterFile = File(root, COUNTER_NAME)
        val fromCounter = counterFile.takeIf { it.isFile }
            ?.runCatching { readText().trim().toInt() }?.getOrNull() ?: 0
        val fromDisk = incidentIds().maxOfOrNull { sequenceOf(it) ?: 0 } ?: 0
        val next = maxOf(fromCounter, fromDisk) + 1
        runCatching { counterFile.writeText(next.toString()) }
            .onFailure { Log.w(TAG, "no se pudo persistir el contador de incidentes: ${it.message}") }
        return next
    }

    private fun sequenceOf(incidentId: String): Int? =
        Regex("""^INC_(\d{6})$""").find(incidentId)?.groupValues?.get(1)?.toIntOrNull()

    fun incidentDir(incidentId: String): File =
        File(incidentsDir, incidentId).also { it.mkdirs() }

    /**
     * Carpeta del proxy del incidente (ver IncidentProxy). Es una subcarpeta y no un
     * fichero más junto a la evidencia porque [incidentSegments], el servidor HTTP y
     * el manifest listan los .mp4 del incidente: ahí el proxy pasaría por evidencia.
     * No se crea al consultarla.
     */
    fun proxyDir(incidentId: String): File = File(File(incidentsDir, incidentId), PROXY_DIR)

    // ── A nombre de quién va el incidente ─────────────────────────────────────

    /** Incidente que empezó sin agente atado y puede completarse si se ata uno. */
    @Volatile private var pendienteDeAgente: String? = null

    /**
     * Congela el agente del incidente al empezar a grabar, en `officer.json`.
     *
     * Del incidente y no del momento: la atadura cae con el Bluetooth y la grabación
     * no, así que el rótulo, los nombres de fichero, el manifiesto, el proxy y la
     * subida —que llegan minutos u horas después— leen de aquí.
     */
    fun guardarOficial(incidentId: String, oficial: Officer) {
        pendienteDeAgente = incidentId.takeIf { oficial == SinAgente }
        val json = oficial.toJson().put(EstadoIncidente.CONTROL, 1)
        runCatching { File(privateDir(incidentId), OFFICER_NAME).writeText(json.toString(2)) }
            .onFailure { Log.e(TAG, "$incidentId: no se pudo guardar el agente: ${it.message}") }
    }

    // ── Ajustes de la grabación: perfil y parada (TOR 1 y 91, 7-dic-2026) ─────

    private const val GRABACION_NAME = "grabacion.json"

    private fun leerGrabacion(incidentId: String): JSONObject =
        runCatching { JSONObject(File(privateDir(incidentId), GRABACION_NAME).readText()) }.getOrElse { JSONObject() }

    private fun escribirGrabacion(incidentId: String, cambio: JSONObject.() -> Unit) {
        runCatching {
            val json = leerGrabacion(incidentId).apply(cambio)
            File(privateDir(incidentId), GRABACION_NAME).writeText(json.toString())
        }.onFailure { Log.w(TAG, "$incidentId: no se pudo anotar la grabación: ${it.message}") }
    }

    /** El perfil con el que se graba el incidente (`recording.profile`). */
    fun anotarPerfil(incidentId: String, calidad: CalidadGrabacion.Calidad, ancho: Int, alto: Int) =
        escribirGrabacion(incidentId) {
            put("profile", CalidadGrabacion.wire(calidad)); put("width", ancho); put("height", alto)
        }

    /**
     * Cuándo se pulsó parar. Con la post-grabación (TOR 91) el sello llega después:
     * la diferencia es `recording.post_record_s`. Null = se volvió a grabar.
     */
    fun anotarParada(incidentId: String, pulsadaMillis: Long?) =
        escribirGrabacion(incidentId) {
            if (pulsadaMillis == null) remove("stop_pressed_epoch_ms") else put("stop_pressed_epoch_ms", pulsadaMillis)
        }

    /** Bloque `recording` del manifest (manifest-schema.md), con los segundos reales. */
    internal fun bloqueGrabacion(anotado: JSONObject, preRollMs: Long, selladoMillis: Long): JSONObject =
        JSONObject().apply {
            anotado.optString("profile").takeIf { it.isNotBlank() }?.let { put("profile", it) }
            if (anotado.has("width")) put("width", anotado.getInt("width"))
            if (anotado.has("height")) put("height", anotado.getInt("height"))
            put("pre_record_s", maxOf(0L, preRollMs) / 1000)
            val pulsada = anotado.optLong("stop_pressed_epoch_ms", 0L)
            // Sin pulsación anotada (apagado, cámara caída): no hubo post-grabación.
            put("post_record_s", if (pulsada > 0) maxOf(0L, selladoMillis - pulsada) / 1000 else 0L)
        }

    // ── Metadatos en almacenamiento privado (EVD-002) ─────────────────────────
    //
    // officer.json y manifest.json llevan nombre, placa e identidad del agente. En
    // la sdcard los lee cualquier app con permiso de almacenamiento y cualquiera
    // con adb, así que van en filesDir, que solo ve esta app. En la sdcard queda
    // solo manifest.json.fev, cifrado igual que la evidencia: es lo que se sube.
    // Los incidentes de antes de este cambio se mudan solos la primera vez que se
    // leen (ver [migrar]).

    private const val PRIVATE_DIR = "incidents"

    // ── Cierre del incidente (ver EstadoIncidente) ────────────────────────────

    internal fun privadaSinCrear(incidentId: String): File =
        File(File(FalconApp.context.filesDir, PRIVATE_DIR), incidentId)

    /** Lo que se sabe del incidente. Solo lee: no crea, muda ni cifra nada. */
    fun hechosDe(incidentId: String): EstadoIncidente.Hechos =
        EstadoIncidente.leer(File(incidentsDir, incidentId), privadaSinCrear(incidentId), claroSinCrear(incidentId))

    /** Por qué [salida] tiene que esperar, o null si puede salir. */
    fun retencion(
        incidentId: String,
        salida: EstadoIncidente.Salida = EstadoIncidente.Salida.EVIDENCIA,
    ): String? = EstadoIncidente.retencion(hechosDe(incidentId), salida)

    fun marcarCierre(incidentId: String, marca: EstadoIncidente.Marca): Boolean {
        val ok = EstadoIncidente.marcar(privadaSinCrear(incidentId), marca)
        val texto = "$incidentId: cierre ${marca.etapa}" + (marca.motivo?.let { " ($it)" } ?: "")
        when {
            !ok -> Log.e(TAG, "$texto NO anotado")
            marca.etapa == EstadoIncidente.Etapa.FALLIDO -> Log.e(TAG, "$texto — se queda en la unidad")
            else -> Log.d(TAG, texto)
        }
        return ok
    }

    /** Si ya constaba como fallido se queda el primer motivo, que es el que lo explica. */
    fun cierreFallido(incidentId: String, motivo: String) {
        val actual = EstadoIncidente.leerMarca(privadaSinCrear(incidentId))
        if (!EstadoIncidente.puedePasar(actual, EstadoIncidente.Etapa.FALLIDO)) return
        marcarCierre(incidentId, EstadoIncidente.Marca(EstadoIncidente.Etapa.FALLIDO, motivo = motivo))
    }

    /** Carpeta privada del incidente, en filesDir. Se crea al consultarla. */
    fun privateDir(incidentId: String): File =
        File(File(FalconApp.context.filesDir, PRIVATE_DIR), incidentId).also { it.mkdirs() }

    /**
     * Mueve [name] de la carpeta del incidente en la sdcard a la privada, si aún
     * está allí. Copia y borra, no renameTo: son sistemas de ficheros distintos.
     */
    private fun migrar(incidentId: String, name: String): File {
        val privado = File(privateDir(incidentId), name)
        val publico = File(File(incidentsDir, incidentId), name)
        if (publico.isFile) {
            runCatching {
                if (!privado.isFile) publico.copyTo(privado)
                if (!publico.delete()) Log.w(TAG, "$incidentId: no se pudo borrar ${publico.name} de la sdcard")
                else Log.i(TAG, "$incidentId: ${publico.name} pasa a almacenamiento privado")
            }.onFailure { Log.e(TAG, "$incidentId: no se pudo mudar ${publico.name}: ${it.message}") }
        }
        return privado
    }

    /**
     * Un incidente que empezó sin agente (el Bluetooth caído justo al pulsar grabar)
     * pasa a nombre del agente que se ate MIENTRAS sigue grabando. Después de parar
     * no: quien se ata luego no estaba cuando se grabó.
     */
    fun completarOficial(oficial: Officer) {
        val id = pendienteDeAgente ?: return
        pendienteDeAgente = null
        if (!RecordingActivity.isRecording) return
        Log.i(TAG, "$id empezó sin agente: pasa a ${oficial.userId}")
        guardarOficial(id, oficial)
    }

    /**
     * El agente del incidente. [SinAgente] si no hay `officer.json`: los incidentes
     * de antes de este cambio llevan rotulado un agente de demostración que nadie
     * ató, y no se les inventa otro.
     */
    fun oficialDe(incidentId: String): Officer =
        runCatching { Officer.fromJson(JSONObject(migrar(incidentId, OFFICER_NAME).readText())) }
            .getOrDefault(SinAgente)

    const val PROXY_DIR = "proxy"

    /** Incidentes más recientes primero. */
    fun incidentIds(): List<String> =
        incidentsDir.listFiles { f -> f.isDirectory }
            ?.map { it.name }?.sortedDescending() ?: emptyList()

    /** Todo .mp4 del incidente, en orden cronológico. Acepta tanto los nombres
     *  nuevos (placa_fecha_hora) como los SEG_ de incidentes antiguos. */
    fun incidentSegments(incidentId: String): List<File> {
        fun mp4(dir: File) = dir.listFiles { f -> f.isFile && f.name.endsWith(SEGMENT_SUFFIX) }.orEmpty()
        // El privado manda; el público solo tiene lo que [MudanzaClaro] aún no ha movido.
        val privados = mp4(claroSinCrear(incidentId))
        val nombres = privados.map { it.name }.toSet()
        return (privados.toList() + mp4(File(incidentsDir, incidentId)).filter { it.name !in nombres })
            .sortedBy { it.name }
    }

    /**
     * Mueve al incidente los segmentos sellados que cubren la ventana de pre-roll
     * anterior a [triggerMillis].
     *
     * El segmento que contiene el instante de corte entra entero: recortar por
     * dentro exigiría recodificar. El pre-roll real va de PRE_ROLL_MILLIS a
     * PRE_ROLL_MILLIS + la duración de un segmento — siempre de más, nunca de
     * menos. El instante exacto del disparo queda en el manifest para que, si
     * alguna vez hace falta un corte al segundo, se haga en servidor.
     *
     * [active] son los segmentos que MediaRecorder puede tener abiertos, y se
     * excluyen: mover un fichero abierto lo saca de buffer/ sin que el grabador
     * se entere —en Linux la escritura sigue al inodo— y el segmento acaba en el
     * incidente por dos caminos a la vez.
     *
     * Son DOS y no uno porque el aviso de rotación (803) llega después de que
     * MediaRecorder haya abierto realmente el fichero siguiente: en esa ventana
     * el fichero abierto es el "pendiente", no el que consideramos en vuelo.
     * Verificado en dispositivo: promover con un solo exclusor movía el fichero
     * recién abierto.
     */
    fun promotePreRoll(incidentId: String, triggerMillis: Long, active: Set<File>): List<File> {
        val sealed = bufferSegments().filterNot { it in active }
        if (sealed.isEmpty()) {
            Log.w(TAG, "sin pre-roll disponible para $incidentId")
            return emptyList()
        }

        val from = preRollStartIndex(sealed, triggerMillis)
        val promoted = sealed.drop(from).mapNotNull { adoptIntoIncident(incidentId, it) }

        val covered = promoted.firstOrNull()?.let { triggerMillis - startMillisOf(it) } ?: 0L
        Log.d(TAG, "pre-roll de $incidentId: ${promoted.size} segmentos, ${covered / 1000}s")
        return promoted
    }

    /**
     * Traslada al incidente todo lo que quede en el anillo. Solo debe llamarse
     * con el grabador ya cerrado: en RECORDING cada segmento sellado se adopta
     * al vuelo, así que lo que queda en buffer/ es la cola del incidente.
     *
     * Evita tener que adivinar cuál de los ficheros activos era el último, que
     * es justo donde estaba la carrera entre la rotación real y su aviso.
     */
    fun drainBufferInto(incidentId: String): List<File> =
        bufferSegments().mapNotNull { adoptIntoIncident(incidentId, it) }

    /**
     * Mueve un segmento ya sellado del anillo al incidente y le da su nombre
     * definitivo de evidencia (placa_fecha_hora). Es la única vía por la que un
     * fichero sale de buffer/, y solo se invoca sobre ficheros cerrados — el
     * renombrado es el mismo renameTo del traslado, sin coste extra.
     */
    fun adoptIntoIncident(incidentId: String, segment: File): File? {
        if (!segment.exists()) {
            // Normal: GrabadorEvidencia borra el segmento que cierra sin muestras y
            // avisa igual de que está sellado. No falta nada en el incidente.
            Log.w(TAG, "${segment.name} ya no está: no se mueve a $incidentId")
            return null
        }
        val start = startMillisOf(segment)
        var dest = File(claroDir(incidentId), evidenceName(incidentId, start))
        if (dest.exists()) {
            // Dos segmentos arrancando en el mismo segundo: imposible con segmentos
            // de ~15 s, pero un nombre pisado destruiría evidencia. Se desambigua
            // con los milisegundos y listo.
            dest = File(
                claroDir(incidentId),
                dest.name.removeSuffix(SEGMENT_SUFFIX) +
                    "_%03d%s".format(start % 1000, SEGMENT_SUFFIX)
            )
        }
        return if (segment.renameTo(dest)) {
            dest
        } else {
            Log.e(TAG, "no se pudo mover ${segment.name} a $incidentId")
            // Lo primero, protegerlo: el siguiente vaciado del anillo lo borraría.
            if (!retenidos.retener(segment.name, incidentId)) {
                Log.e(TAG, "${segment.name}: retenido solo en memoria, hasta que se reinicie la app")
            }
            // Falta un trozo: lo que quede no puede pasar por el vídeo entero.
            cierreFallido(incidentId, "no se pudo mover ${segment.name}")
            null
        }
    }

    /**
     * Manifest de la sesión: lo que el teléfono y el repositorio necesitan para
     * reconstruir un incidente segmentado como una grabación continua, y para
     * situar un timestamp del transcript en el segmento correcto.
     */
    fun writeManifest(
        incidentId: String,
        armedAtMillis: Long,
        triggerMillis: Long,
        stoppedMillis: Long,
        sealed: EvidenceCrypto.Sealed? = null,
        proxy: IncidentProxy.Result? = null,
    ): Boolean {
        val segments = incidentSegments(incidentId)
        val origin = segments.firstOrNull()?.let { startMillisOf(it) } ?: triggerMillis

        val arr = JSONArray()
        segments.forEachIndexed { i, seg ->
            val start = startMillisOf(seg)
            arr.put(JSONObject().apply {
                put("index", i)
                put("filename", seg.name)
                put("size_bytes", seg.length())
                put("start_epoch_ms", start)
                // Desplazamiento desde el inicio del incidente: es lo que convierte
                // un timestamp del transcript en (segmento, offset).
                put("offset_ms", start - origin)
                // Anterior a la pulsación, no "vino del anillo": el segmento que
                // estaba en vuelo al disparar también empieza antes del disparo,
                // y para quien revise la evidencia eso es material pre-evento.
                put("pre_roll", start < triggerMillis)
            })
        }

        val manifest = JSONObject().apply {
            put("incident_id", incidentId)
            put("device_model", android.os.Build.MODEL)
            // Identidad del oficial portador — el "Officer ID" de EVD-002. Es el agente
            // atado al empezar a grabar, o UNASSIGNED si no habia ninguno.
            val oficial = oficialDe(incidentId)
            put("officer_name", oficial.name)
            put("officer_rank", oficial.rank)
            put("officer_badge", oficial.badge)
            put("officer_user_id", oficial.userId ?: JSONObject.NULL)
            put("binding_id", oficial.bindingId ?: JSONObject.NULL)
            put("armed_at_epoch_ms", armedAtMillis)
            put("trigger_epoch_ms", triggerMillis)
            put("stopped_epoch_ms", stoppedMillis)
            put("pre_roll_target_ms", PRE_ROLL_MILLIS)
            // Pre-roll realmente entregado: puede ser mayor que el objetivo por el
            // redondeo a segmento, o menor si se grabó antes de llenar el anillo.
            put("pre_roll_actual_ms", triggerMillis - origin)
            // Dónde cae la pulsación dentro de la línea de tiempo del incidente.
            // Sin esto no se puede distinguir lo pre-evento de lo grabado a petición.
            put("trigger_offset_ms", triggerMillis - origin)
            put("segment_count", segments.size)
            put("segments", arr)

            // Dónde estaba la unidad mientras grababa (TOR 172). En la misma línea de
            // tiempo que los segmentos; sin ninguna posición GNSS válida no va.
            RecorridoIncidente.bloque(
                RecorridoIncidente.leer(privateDir(incidentId)), triggerMillis - origin,
            )?.let { put("location", it) }

            // Desviación del reloj de la unidad frente a Nexus (TOR 169). Las horas de
            // arriba no se corrigen nunca: esto dice cuánto habría que corregir.
            RelojUnidad.bloque(FalconApp.context)?.let { put("device_clock", it) }

            // Con qué ajustes se grabó: perfil y segundos reales antes y después (TOR 1 y 91).
            put("recording", bloqueGrabacion(leerGrabacion(incidentId), triggerMillis - origin, stoppedMillis))

            // Qué efectos de audio (ruido, eco, ganancia) llevaba el micro (TOR 5).
            EfectosMicrofono.bloque()?.let { put("audio_processing", it) }

            // Cadena de custodia. sha256_plain identifica el vídeo con independencia
            // de cómo se haya cifrado; sha256_cipher permite verificar la subida sin
            // tener ninguna clave. recipients dice quién puede volver a abrirlo.
            // Formato del .fev: docs/CRYPTO-FORMAT.md.
            sealed?.let { put("crypto", cryptoBlock(it)) }

            // Copia ligera para el backend, hecha del original. No es evidencia:
            // proxy_of es el sha256_plain del original, que es lo que las enlaza.
            // UploadService lee de aquí lo que declara al subirla.
            proxy?.let { p ->
                put("proxy", JSONObject().apply {
                    put("encrypted_filename", p.sealed.file.name)
                    put("sha256_plain", p.sealed.plainSha256)
                    put("sha256_cipher", p.sealed.cipherSha256)
                    put("proxy_of", p.proxyOf)
                    put("width", p.width)
                    put("height", p.height)
                    put("fps", p.fps)
                })
            }
        }

        val escrito = saveManifest(incidentId, manifest)
        if (escrito) Log.d(TAG, "manifest escrito para $incidentId (${segments.size} segmentos)")
        return escrito
    }

    /**
     * Anota en el manifest un cifrado que llegó tarde: el vídeo no se pudo cifrar
     * al cerrar el incidente y UploadService lo ha reintentado antes de subirlo.
     */
    fun addCrypto(incidentId: String, sealed: EvidenceCrypto.Sealed): Boolean {
        val file = manifestOf(incidentId) ?: return false
        return runCatching {
            val manifest = JSONObject(file.readText()).put("crypto", cryptoBlock(sealed))
            saveManifest(incidentId, manifest)
        }.onFailure { Log.e(TAG, "$incidentId: no se pudo anotar el cifrado: ${it.message}") }
            .getOrDefault(false)
    }

    private fun cryptoBlock(s: EvidenceCrypto.Sealed) = JSONObject().apply {
        put("format", "FEVD1")
        put("algorithm", "AES-256-GCM")
        put("chunk_bytes", EvidenceCrypto.CHUNK)
        put("encrypted_filename", s.file.name)
        put("encrypted_bytes", s.cipherBytes)
        put("sha256_plain", s.plainSha256)
        put("sha256_cipher", s.cipherSha256)
        put("plain_bytes", s.plainBytes)
        put("plain_retained", !EvidenceCrypto.DELETE_PLAINTEXT)
        put("elapsed_ms", s.elapsedMillis)
        put("recipients", JSONArray(s.recipients))
    }

    /**
     * El claro va a la carpeta privada; a la sdcard, solo su `.fev`. Se vuelve a
     * cifrar en cada escritura: un `.fev` de una versión anterior del manifest no
     * diría lo mismo que el claro. Si el cifrado falla, no queda `.fev` viejo y la
     * subida usará el claro (por HTTPS) mientras el backend no exija el cifrado.
     */
    private fun saveManifest(incidentId: String, manifest: JSONObject): Boolean {
        val plain = File(privateDir(incidentId), MANIFEST_NAME)
        return try {
            plain.writeText(manifest.toString(2))
            val fev = sealedManifestFile(incidentId)
            fev.delete()
            if (EvidenceCrypto.seal(plain, fev) == null) {
                Log.e(TAG, "$incidentId: no se pudo cifrar el manifest")
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo escribir el manifest de $incidentId: ${e.message}")
            false
        }
    }

    /** Manifest en claro, en almacenamiento privado. */
    fun manifestOf(incidentId: String): File? =
        migrar(incidentId, MANIFEST_NAME).takeIf { it.isFile }
            ?.also { if (!sealedManifestFile(incidentId).isFile) resealManifest(incidentId, it) }

    /** Copia cifrada del manifest, en la carpeta del incidente de la sdcard. */
    fun sealedManifest(incidentId: String): File? =
        sealedManifestFile(incidentId).takeIf { it.isFile }

    private fun sealedManifestFile(incidentId: String): File =
        File(File(incidentsDir, incidentId), MANIFEST_NAME + EvidenceCrypto.EXTENSION)

    /** Un manifest mudado de la sdcard no tenía `.fev`: se le hace la primera vez. */
    private fun resealManifest(incidentId: String, plain: File) {
        if (!File(incidentsDir, incidentId).isDirectory) return
        if (EvidenceCrypto.seal(plain, sealedManifestFile(incidentId)) == null) {
            Log.e(TAG, "$incidentId: no se pudo cifrar el manifest mudado")
        }
    }

    fun incidentSizeBytes(incidentId: String): Long =
        incidentSegments(incidentId).sumOf { it.length() }

    // ── Modelo anterior ───────────────────────────────────────────────────────

    /**
     * Grabaciones y fotos del modelo de fichero único, en la raíz de FalconOne.
     * No se migran: mover evidencia ya capturada durante un refactor no aporta
     * nada y sí puede perderla. Se siguen listando y sirviendo tal cual.
     */
    fun legacyFiles(): List<File> =
        root.listFiles { f ->
            f.isFile && (f.name.endsWith(".mp4") || f.name.endsWith(".jpg"))
        }?.sortedByDescending { it.lastModified() } ?: emptyList()

    // ── Internos ──────────────────────────────────────────────────────────────

    private fun segmentsIn(dir: File): List<File> =
        dir.listFiles { f ->
            f.isFile && f.name.startsWith(SEGMENT_PREFIX) && f.name.endsWith(SEGMENT_SUFFIX)
        }?.sortedBy { it.name } ?: emptyList()

    /**
     * Índice del primer segmento que hay que conservar para cubrir la ventana de
     * pre-roll que termina en [atMillis]: el último que empieza en o antes del
     * corte —porque contiene el corte— y todo lo posterior.
     *
     * Si ningún segmento es anterior al corte, el anillo aún no cubre la ventana
     * completa (acaba de armarse) y se conserva todo lo que hay.
     */
    private fun preRollStartIndex(segments: List<File>, atMillis: Long): Int {
        if (segments.isEmpty()) return 0
        val cutoff = atMillis - PRE_ROLL_MILLIS
        return segments.indexOfLast { startMillisOf(it) <= cutoff }.coerceAtLeast(0)
    }
}
