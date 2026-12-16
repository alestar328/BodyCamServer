package com.falconone.bodycamserver

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

private const val TAG = "FalconCierre"

/**
 * Los pasos del cierre de un incidente, anotados en `cierre.json` ([EstadoIncidente]).
 * Si falla la unión o el manifest, el incidente queda `fallido`: ni se sube ni se
 * copia al PC, y no se borra nada.
 *
 * Los usa RecordingActivity al parar y [reanudar] al abrir la app. Con el proxy en la
 * unidad, que tardaba más o menos lo que dura el vídeo, era fácil que un apagado
 * cortara el cierre entre `ensamblado` y `cerrado`; desde el 2026-12-02 no se hace
 * ([IncidentProxy.EN_LA_UNIDAD]) y el cierre es unir + cifrar + manifest. Ahí el vídeo ya está unido y comprobado, y la marca guarda
 * las horas: se repiten el cifrado, el proxy y el manifest, de los que aún no ha
 * salido nada. Un incidente `abierto` no se reanuda: le pueden faltar trozos.
 */
object CierreIncidente {

    private const val INTENTOS = "cierre_intentos"

    /** Si el cierre de [id] ya no se va a reanudar más: se queda en la unidad. Solo lee. */
    fun intentosAgotados(id: String): Boolean = runCatching {
        File(EvidenceStore.privadaSinCrear(id), INTENTOS).readText().trim().toInt() >= EstadoIncidente.MAX_INTENTOS
    }.getOrDefault(false)

    private val enCurso = Collections.synchronizedSet(HashSet<String>())
    private val ejecutor = Executors.newSingleThreadExecutor()

    /**
     * Reserva el cierre de [id] en este proceso. Al parar se reserva antes de empezar:
     * si no, abrir la app a mitad lo reanudaría por segunda vez.
     */
    fun reservar(id: String): Boolean = enCurso.add(id)

    fun liberar(id: String) { enCurso.remove(id) }

    /** Hay algún cierre (unir, cifrar, manifest) en marcha en este proceso. */
    fun cerrando(): Boolean = enCurso.isNotEmpty()

    /** Une el vídeo y lo anota como `ensamblado`. Null si algo falla. */
    fun unir(id: String, armado: Long, disparo: Long, parada: Long): File? {
        val marca = (EvidenceStore.hechosDe(id).lectura as? EstadoIncidente.Lectura.Leida)?.marca
        if (marca?.etapa != EstadoIncidente.Etapa.ABIERTO) {
            // Falta un trozo, falló el grabador o no se pudo anotar el inicio.
            EvidenceStore.cierreFallido(id, "no constaba como abierto al cerrarlo")
            Log.e(TAG, "$id no se une: se conservan los segmentos")
            ProgresoSubida.cierreFallido(id)
            return null
        }
        val file = IncidentAssembler.assemble(id)
        if (file == null) {
            EvidenceStore.cierreFallido(id, "no se pudo unir el vídeo")
            ProgresoSubida.cierreFallido(id)
            return null
        }
        val anotado = EvidenceStore.marcarCierre(
            id,
            EstadoIncidente.Marca(
                EstadoIncidente.Etapa.ENSAMBLADO,
                video = EstadoIncidente.Fichero(file.name, file.length()),
                armado = armado, disparo = disparo, parada = parada,
            ),
        )
        if (!anotado) {
            EvidenceStore.cierreFallido(id, "no se pudo anotar el vídeo unido")
            ProgresoSubida.cierreFallido(id)
        }
        return file.takeIf { anotado }
    }

    /**
     * Cifra el vídeo, hace su proxy, escribe el manifest y, solo si cuadra con el
     * disco, da el incidente por cerrado. [file] es null si la unión falló: entonces
     * solo se escribe el manifest, que guarda las horas.
     */
    fun completar(
        id: String, armado: Long, disparo: Long, parada: Long, file: File?, conProxy: Boolean = IncidentProxy.EN_LA_UNIDAD,
    ) {
        // El claro es privado; el .fev va a la carpeta pública, la que ve el PC.
        val sealed = file?.let { EvidenceCrypto.seal(it, EvidenceStore.cifradoDe(id, it)) }
        if (file != null && sealed == null) Log.e(TAG, "$id quedó SIN cifrar")
        // El proxy sale del original en claro, que la unidad conserva (EVD-007).
        // Va detrás del cifrado: el hash de custodia no espera a nada.
        val proxy = file?.takeIf { conProxy }?.let {
            IncidentProxy.make(id, it, proxyOf = sealed?.plainSha256 ?: EvidenceCrypto.sha256(it))
        }

        val antes = EvidenceStore.hechosDe(id)
        if (antes.lectura == EstadoIncidente.Lectura.Ausente && !antes.controlado) {
            // Sin marca ni control, el manifest lo haría pasar por un incidente antiguo.
            Log.e(TAG, "$id sin marca de cierre: no se escribe el manifest")
            return
        }
        val escrito = EvidenceStore.writeManifest(id, armado, disparo, parada, sealed, proxy)
        if (file == null) return
        val video = EstadoIncidente.Fichero(file.name, file.length())
        val problema = if (!escrito) "no se pudo escribir el manifest"
            else EstadoIncidente.incoherencia(EvidenceStore.hechosDe(id), video)
        val cerrado = problema == null && EvidenceStore.marcarCierre(
            id,
            EstadoIncidente.Marca(
                EstadoIncidente.Etapa.CERRADO, video = video,
                armado = armado, disparo = disparo, parada = parada,
            ),
        )
        if (!cerrado) {
            EvidenceStore.cierreFallido(id, problema ?: "no se pudo anotar el cierre")
            ProgresoSubida.cierreFallido(id)
        } else {
            // Si está en el dock, el PC tiene que verlo ya: no habrá otro flanco de USB.
            DescargaPc.alCambiarEvidencia()
        }
    }

    // ── Reanudación ──────────────────────────────────────────────────────────

    /** Termina, en segundo plano, los cierres que un apagado dejó en `ensamblado`. */
    fun reanudar(context: Context) {
        val app = context.applicationContext
        ejecutor.execute {
            val cerrados = EvidenceStore.incidentIds().count { id ->
                runCatching { reanudarUno(app, id) }
                    .onFailure { Log.e(TAG, "$id: no se pudo reanudar el cierre: ${it.message}", it) }
                    .getOrDefault(false)
            }
            // El resumePending del arranque ya pasó y los dejó fuera.
            if (cerrados > 0) UploadService.resumePending(app)
        }
    }

    /** True si ha quedado cerrado. */
    internal fun reanudarUno(app: Context, id: String): Boolean {
        if (!estaEnsamblado(id)) return false
        if (!reservar(id)) return false
        try {
            // El cifrado y el proxy compiten con el grabador: la grabación va primero.
            while (RecordingActivity.isRecording) Thread.sleep(1_000)

            // Se lee ya con la reserva: el cierre normal pudo terminar entretanto.
            val h = EvidenceStore.hechosDe(id)
            val marca = (h.lectura as? EstadoIncidente.Lectura.Leida)?.marca ?: return false
            val contador = File(EvidenceStore.privateDir(id), INTENTOS)
            val intentos = runCatching { contador.readText().trim().toInt() }.getOrDefault(0)
            val plan = EstadoIncidente.planDeReanudacion(h, intentos)
            if (plan == EstadoIncidente.Reanudacion.NO) {
                if (marca.etapa == EstadoIncidente.Etapa.ENSAMBLADO) {
                    Log.e(TAG, "$id: el cierre no se reanuda ($intentos intentos) — se queda en la unidad")
                    ProgresoSubida.cierreFallido(id)
                }
                return false
            }
            val video = marca.video ?: return false
            // Se anota antes de empezar: si el proxy tumba la app, el siguiente va sin
            // él. Si no se puede anotar, tampoco se arriesga.
            val anotado = runCatching { contador.writeText("${intentos + 1}") }.isSuccess
            val conProxy = plan == EstadoIncidente.Reanudacion.CON_PROXY && anotado &&
                IncidentProxy.EN_LA_UNIDAD
            Log.w(TAG, "$id: se reanuda el cierre (intento ${intentos + 1}, proxy=$conProxy)")
            ProgresoSubida.cerrando(id)

            val file = EvidenceStore.claroDe(id, video.nombre)
            // El corte pudo llegar antes de encolar la transcripción.
            if (Transcriber.estado(id) == Transcriber.Estado.NONE && !Transcriber.necesitaElVideo(id)) {
                Transcriber.enqueue(app, id, file)
            }
            completar(id, marca.armado, marca.disparo, marca.parada, file, conProxy)
            return EvidenceStore.retencion(id) == null
        } finally {
            liberar(id)
        }
    }

    private fun estaEnsamblado(id: String): Boolean =
        (EvidenceStore.hechosDe(id).lectura as? EstadoIncidente.Lectura.Leida)
            ?.marca?.etapa == EstadoIncidente.Etapa.ENSAMBLADO
}
