package com.falconone.bodycamserver

import android.os.Environment
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Date

private const val TAG = "FalconPhotoEv"

/**
 * Fotos como evidencia (CRY-002): cifradas a `.fev` y subidas por tus como un
 * incidente propio cada una (`upload-protocol.md` §6, acordado el 2026-10-25).
 *
 *     FalconOne/photos/                 con .nomedia: fuera de la galería
 *         <placa>_<fecha>_<hora>.jpg        claro (se conserva por EVD-007)
 *         <placa>_<fecha>_<hora>.jpg.fev    lo que se sube
 *     filesDir/photos/IMG_<fecha>_<hora>.json   metadatos: agente, hashes, recibo
 *
 * Los metadatos van en almacenamiento privado por lo mismo que el officer.json de
 * los incidentes (EVD-002): llevan el nombre y la identidad del agente.
 *
 * Una foto no pertenece a ningún incidente de vídeo (no se puede hacer mientras se
 * graba), y por eso su `incident_id` es `<BWC>/IMG_<fecha>_<hora>`: no gasta un
 * número de la secuencia INC_, cuyos huecos tienen que significar algo.
 */
object PhotoEvidence {

    private const val DIR = "photos"
    private const val META_SUFFIX = ".json"

    val dir: File
        get() = File(File(Environment.getExternalStorageDirectory(), "FalconOne"), DIR).also {
            it.mkdirs()
            val nomedia = File(it, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
        }

    private val privateDir: File
        get() = File(FalconApp.context.filesDir, DIR).also { it.mkdirs() }

    /** El JPG en claro: privado, fuera del alcance de MTP (16-dic-2026). En [dir], solo el .fev. */
    val claroDir: File
        get() = File(EvidenceStore.claroRoot, DIR).also { it.mkdirs() }

    /**
     * Guarda [data], lo cifra y anota los metadatos. Devuelve el id de la foto, o
     * null si ni siquiera se pudo escribir. Si el cifrado falla la foto se queda
     * igualmente: [ensureSealed] lo reintenta antes de subirla, y nunca sale en claro.
     */
    @Synchronized
    fun save(data: ByteArray, oficial: Officer = AgenteDeServicio.oficial()): String? {
        val now = System.currentTimeMillis()
        var stamp = EvidenceStore.selloDeNombre().format(Date(now))
        // Dos fotos en el mismo segundo: se desambigua con los milisegundos.
        if (File(privateDir, "IMG_$stamp$META_SUFFIX").exists()) stamp += "_%03d".format(now % 1000)
        val id = "IMG_$stamp"
        val plain = File(claroDir, "${oficial.badge}_$stamp.jpg")
        return try {
            plain.writeBytes(data)
            val meta = JSONObject().apply {
                put("photo_id", id)
                put("filename", plain.name)
                put("captured_at_epoch_ms", now)
                put("officer", oficial.toJson())
            }
            writeMeta(id, meta)
            Log.d(TAG, "$id guardada (${data.size / 1024} KB)")
            ensureSealed(id)
            id
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo guardar la foto: ${e.message}")
            null
        }
    }

    /** Lo que hace falta para subirla. */
    data class Sealed(val fev: File, val sha256Cipher: String, val sha256Plain: String)

    /** El `.fev` de la foto, cifrándola ahora si al guardarla no se pudo. */
    @Synchronized
    fun ensureSealed(id: String): Sealed? {
        val meta = meta(id) ?: return null
        meta.optJSONObject("crypto")?.let { c ->
            val fev = File(dir, c.optString("encrypted_filename"))
            if (fev.isFile) return Sealed(fev, c.optString("sha256_cipher"), c.optString("sha256_plain"))
        }
        val plain = plainOf(id) ?: run {
            Log.e(TAG, "$id: ni .fev ni claro — no hay foto que subir")
            return null
        }
        val sealed = EvidenceCrypto.seal(plain, File(dir, plain.name + EvidenceCrypto.EXTENSION)) ?: run {
            Log.e(TAG, "$id: no se pudo cifrar — se reintentará antes de subirla")
            return null
        }
        meta.put("crypto", JSONObject().apply {
            put("format", "FEVD1")
            put("encrypted_filename", sealed.file.name)
            put("sha256_plain", sealed.plainSha256)
            put("sha256_cipher", sealed.cipherSha256)
            put("recipients", JSONArray(sealed.recipients))
        })
        writeMeta(id, meta)
        DescargaPc.alCambiarEvidencia()
        return Sealed(sealed.file, sealed.cipherSha256, sealed.plainSha256)
    }

    fun ids(): List<String> =
        privateDir.listFiles { f -> f.isFile && f.name.endsWith(META_SUFFIX) }
            ?.map { it.name.removeSuffix(META_SUFFIX) }?.sorted() ?: emptyList()

    fun meta(id: String): JSONObject? =
        runCatching { JSONObject(File(privateDir, id + META_SUFFIX).readText()) }.getOrNull()

    fun oficialDe(id: String): Officer =
        meta(id)?.optJSONObject("officer")?.let { Officer.fromJson(it) } ?: SinAgente

    fun plainOf(id: String): File? =
        meta(id)?.optString("filename")?.takeIf { it.isNotBlank() }
            ?.let { n -> File(claroDir, n).takeIf { it.isFile } ?: File(dir, n) }?.takeIf { it.isFile }

    fun isDelivered(id: String): Boolean = meta(id)?.optBoolean("delivered") ?: false

    /** Anota el resultado de una subida, con el recibo entero del servidor. */
    @Synchronized
    fun saveUpload(id: String, outcome: ChunkedUploader.Outcome, sha256Cipher: String) {
        val meta = meta(id) ?: return
        meta.put("delivered", outcome.delivered && !ChunkedUploader.falloDeIntegridad(outcome, sha256Cipher))
        meta.put("verified_by_server", outcome.verified ?: JSONObject.NULL)
        meta.put("receipt", outcome.receipt ?: JSONObject.NULL)
        meta.put("upload_at_epoch_ms", System.currentTimeMillis())
        if (outcome.error != null) meta.put("error", outcome.error) else meta.remove("error")
        if (outcome.rejection != null) meta.put("rejected", outcome.rejection) else meta.remove("rejected")
        writeMeta(id, meta)
    }

    private fun writeMeta(id: String, meta: JSONObject) {
        File(privateDir, id + META_SUFFIX).writeText(meta.toString(2))
    }
}
