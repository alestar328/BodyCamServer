package com.falconone.bodycamserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

private const val TAG = "FalconDescargaPc"

/**
 * Descarga de la evidencia a un disco del PC al enchufar la unidad por USB
 * (pedido del cliente, 27-nov-2026).
 *
 * La unidad no puede escribir en los discos del PC: por USB el PC es el anfitrión.
 * La copia la hace el programa de Windows `tools/descarga-pc` (AeriaDescarga.exe),
 * que lee la unidad por MTP. Lo que pone la unidad es esto:
 *
 *     FalconOne/descarga_pc.json   índice: BWC, y cada .fev con su tamaño y SHA-256
 *
 * Con el índice el PC comprueba que su copia es idéntica sin tener ninguna clave:
 * el `.fev` va cifrado y el hash no revela nada (el mismo argumento que la subida).
 * Al PC solo se le ofrecen `.fev`: el claro que conserva EVD-007 no está en el índice.
 * De los incidentes, solo los cerrados ([EstadoIncidente.publicable]). Eso lo garantiza
 * el formato 2: el programa del PC no acepta el 1 ni copia nada sin índice.
 *
 * Se publica al conectar el USB (`USB_STATE`), que es cuando el PC lo va a leer, y
 * también al cerrarse un incidente o cifrarse una foto ([alCambiarEvidencia]): una
 * unidad que se queda en el dock no tiene más flancos de USB (16-dic-2026, la Pi
 * leía un índice de antes de la grabación). El
 * hash de cada fichero se guarda en caché por tamaño y fecha: un vídeo de dos minutos
 * no se vuelve a leer entero en cada enchufada.
 *
 * El fichero se escribe en uno temporal y se renombra: el PC nunca lee uno a medias.
 */
object DescargaPc {

    const val INDICE = "descarga_pc.json"
    private const val FORMATO = 2
    private const val CACHE = "descarga_pc_cache.json"
    private const val ACCION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    /** Carpetas de FalconOne que no son evidencia: el anillo y las sondas. */
    private val EXCLUIDAS = setOf("buffer")

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var conectadoAntes = false

    /** Receptor de `USB_STATE`; lo registra BtServerService, que vive siempre. */
    val receptor = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val conectado = intent.getBooleanExtra("connected", false)
            // USB_STATE se repite al cambiar de modo (carga → MTP): solo cuenta el flanco.
            if (conectado && !conectadoAntes) {
                Log.d(TAG, "USB conectado: se publica el índice para el PC")
                publicar(context.applicationContext)
            }
            // Actualización por el dock: se mira mientras siga enchufada.
            if (conectado != conectadoAntes) ActualizacionApp.vigilarDock(context, conectado)
            conectadoAntes = conectado
        }
    }

    val filtro: IntentFilter get() = IntentFilter(ACCION_USB_STATE)

    /** Evidencia nueva lista para el PC: se rehace el índice, enchufada o no. */
    fun alCambiarEvidencia() {
        FalconApp.contextoSiHay()?.let { publicar(it.applicationContext) }
    }

    fun publicar(context: Context) = executor.execute {
        runCatching { escribirIndice(context) }
            .onFailure { Log.e(TAG, "no se pudo publicar el índice", it) }
    }

    private val root: File
        get() = File(Environment.getExternalStorageDirectory(), "FalconOne")

    private fun escribirIndice(context: Context) {
        val raiz = root
        if (!raiz.isDirectory) return
        val cacheFile = File(context.filesDir, CACHE)
        val cacheVieja = runCatching { JSONObject(cacheFile.readText()) }.getOrDefault(JSONObject())
        val cacheNueva = JSONObject()

        val ficheros = JSONArray()
        val rutasAbsolutas = mutableListOf<String>()
        val hechos = HashMap<String, EstadoIncidente.Hechos>()
        raiz.walkTopDown()
            .onEnter { dir -> dir == raiz || dir.parentFile != raiz || dir.name !in EXCLUIDAS }
            .filter { it.isFile && it.name.endsWith(EvidenceCrypto.EXTENSION) }
            .filter { f ->
                EstadoIncidente.publicable(f.relativeTo(raiz).invariantSeparatorsPath) { id ->
                    hechos.getOrPut(id) { EvidenceStore.hechosDe(id) }
                }
            }
            .sortedBy { it.path }
            .forEach { f ->
                val ruta = f.relativeTo(raiz).invariantSeparatorsPath
                val bytes = f.length()
                val fecha = f.lastModified()
                val previa = cacheVieja.optJSONObject(ruta)
                val sha = if (previa != null && previa.optLong("bytes") == bytes &&
                    previa.optLong("fecha") == fecha) {
                    previa.getString("sha256")
                } else {
                    EvidenceCrypto.sha256(f)
                }
                cacheNueva.put(ruta, JSONObject().put("bytes", bytes).put("fecha", fecha).put("sha256", sha))
                ficheros.put(JSONObject()
                    .put("ruta", ruta)
                    .put("bytes", bytes)
                    .put("sha256", sha)
                    .put("modificado_ms", fecha))
                rutasAbsolutas += f.absolutePath
            }

        val indice = JSONObject()
            .put("formato", FORMATO)
            .put("bwc", BodycamIdentity.bwcId(context))
            .put("generado_ms", System.currentTimeMillis())
            // Versión instalada: la Pi decide con esto si copia un APK nuevo (16-dic).
            .apply { ActualizacionApp.versionParaIndice(context)?.let { put("app", it) } }
            .put("ficheros", ficheros)

        val tmp = File(raiz, "$INDICE.tmp")
        tmp.writeText(indice.toString(2))
        val destino = File(raiz, INDICE)
        if (!tmp.renameTo(destino)) {
            destino.delete()
            tmp.renameTo(destino)
        }
        cacheFile.writeText(cacheNueva.toString())
        Log.d(TAG, "índice publicado: ${ficheros.length()} .fev")
        hechos.forEach { (id, h) ->
            EstadoIncidente.retencion(h, EstadoIncidente.Salida.EVIDENCIA)
                ?.let { Log.w(TAG, "$id fuera del índice: $it") }
        }

        // En Android 9 el MTP lee el sistema de ficheros directamente, pero si algún
        // firmware tira de MediaStore, un fichero sin escanear no lo vería el PC.
        // Los .fev no son medios: no aparecen en la galería por escanearlos.
        MediaScannerConnection.scanFile(context, (rutasAbsolutas + destino.absolutePath).toTypedArray(), null, null)
    }
}
