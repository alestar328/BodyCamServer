package com.falconone.bodycamserver

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "FalconLegacy"

/**
 * Fotos y vídeos del modelo anterior (`FalconOne/IMG_*.jpg`, `VID_*.mp4`), que
 * siguen en claro en la sdcard.
 *
 * **No se borra nada**: borrar evidencia lo decide el usuario o el manager. Lo que
 * se hace es ponerles al lado una copia cifrada (`<nombre>.fev`, FEVD v1) y
 * listarlos, en el log y con `LEGACY_LIST` por Bluetooth, para que quien tenga que
 * decidir sepa qué hay.
 */
object LegacyEvidence {

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "LegacyEvidence") }
    private val enCurso = AtomicBoolean(false)

    private fun sealedOf(f: File) = File(f.parentFile, f.name + EvidenceCrypto.EXTENSION)

    /**
     * Lista lo que hay en el log y cifra en segundo plano lo que aún no tenga
     * `.fev`. Se puede llamar en cada arranque: lo ya cifrado no se repite.
     */
    fun sealPending() {
        if (!enCurso.compareAndSet(false, true)) return
        executor.execute {
            try {
                val ficheros = EvidenceStore.legacyFiles()
                if (ficheros.isEmpty()) return@execute
                Log.w(TAG, "${ficheros.size} fichero(s) del modelo anterior en claro: " +
                    ficheros.joinToString { it.name })
                ficheros.filterNot { sealedOf(it).isFile }.forEach { f ->
                    if (EvidenceCrypto.seal(f, sealedOf(f)) != null) {
                        Log.i(TAG, "${f.name}: copia cifrada hecha; el claro se conserva")
                    } else {
                        Log.e(TAG, "${f.name}: no se pudo cifrar — se reintentará en el próximo arranque")
                    }
                }
            } finally {
                enCurso.set(false)
            }
        }
    }

    /** `LEGACY:[{"name","bytes","type","sealed"}]` para el teléfono. */
    fun listJson(): String {
        val arr = JSONArray()
        EvidenceStore.legacyFiles().forEach { f ->
            arr.put(JSONObject().apply {
                put("name", f.name)
                put("bytes", f.length())
                put("type", if (f.name.endsWith(".jpg")) "photo" else "video")
                put("sealed", sealedOf(f).isFile)
            })
        }
        return arr.toString()
    }
}
