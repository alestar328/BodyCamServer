package com.falconone.bodycamserver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import java.io.File

private const val TAG = "BwcAlta"

/**
 * Alta de la identidad de la bodycam por cable (workflows 13 y 31), ahora también en
 * release: la hace la Raspberry al aprovisionar (decisión del usuario, 16-dic-2026).
 * Antes solo existía en debug, y una W1 release no tenía forma de darse de alta.
 *
 *     # 1. clave y CSR; el CSR queda en /sdcard/FalconOne/alta/bwc.csr.pem
 *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es bwc_enroll 1
 *     # 2. la Pi lo manda a POST /api/iam/devices/enroll y devuelve lo emitido
 *     adb shell am start -n …/.MainActivity --es bwc_cert … --es bwc_anchor … --es bwc_user_anchor …
 *     # 3. la unidad escribe /sdcard/FalconOne/alta/resultado.txt: «OK BWC-xxxx» o «FALLO …»
 *
 * En release solo se atiende si la unidad **aún no tiene certificado emitido** y adb
 * está encendido: nadie puede cambiar la identidad de una unidad ya dada de alta, y
 * fuera del aprovisionamiento no hay adb. Mientras no tenga alta, la release deja adb
 * abierto ([DeviceOwner.adbAbierto]) para que la Pi pueda terminarla; al instalarse el
 * certificado, las políticas se vuelven a aplicar y adb se cierra (unos segundos
 * después, para que la Pi lea el resultado).
 *
 * El CSR no es secreto (lleva la clave pública), por eso puede ir a /sdcard. La clave
 * privada no sale nunca del Keystore.
 */
object AltaPorCable {

    private const val CIERRE_ADB_MS = 8_000L
    private val ORDENES = listOf("bwc_enroll", "bwc_cert", "bwc_anchor", "bwc_user_anchor")

    /** `/sdcard/FalconOne/alta`: lo que la Pi lee por adb (o MTP). */
    val carpeta: File
        get() = File(File(Environment.getExternalStorageDirectory(), "FalconOne"), "alta")

    internal fun permitida(debug: Boolean, dadaDeAlta: Boolean, adbActivo: Boolean): Boolean =
        debug || (!dadaDeAlta && adbActivo)

    /**
     * `alta/estado` para la Pi: `DADA_DE_ALTA <BWC>`, `SIN_ALTA`, o `SIN_ALTA OCUPADA <motivo>`
     * si ahora no se puede cortar la app (recording, sos, live, ptt, closing). El alta hace
     * `am force-stop`: la Pi solo la relanza con `SIN_ALTA` a secas (acordado con Nexus el 16-dic).
     */
    internal fun textoEstado(dadaDeAlta: Boolean, bwc: String?, ocupada: String?): String = when {
        dadaDeAlta -> "DADA_DE_ALTA $bwc\n"
        ocupada != null -> "SIN_ALTA OCUPADA $ocupada\n"
        else -> "SIN_ALTA\n"
    }

    @Volatile private var ultimoEstado: String? = null

    /** Al arrancar y cada [ActualizacionApp.DOCK_CADA_S] s con el USB puesto; solo escribe si cambia. */
    fun publicarEstado(context: Context) {
        runCatching {
            val alta = BodycamIdentity.dadaDeAlta()
            val ocupada = if (alta) null else ActualizacionApp.motivoParaEsperar(
                grabando = RecordingActivity.isRecording,
                postGrabacion = RecordingActivity.postRollRestanteS() > 0,
                sos = LivestreamService.sosActivo,
                directo = LivestreamService.isStreaming,
                ptt = LivestreamService.isMicEnabled,
                bateria = 100, cargando = true,
                cerrando = CierreIncidente.cerrando(),
            )
            val texto = textoEstado(alta, if (alta) BodycamIdentity.bwcId(context) else null, ocupada)
            val fichero = File(carpeta, "estado")
            if (texto == ultimoEstado && fichero.isFile) return@runCatching
            carpeta.mkdirs()
            fichero.writeText(texto)
            ultimoEstado = texto
        }.onFailure { Log.w(TAG, "no se pudo publicar el estado del alta: ${it.message}") }
    }

    fun atender(activity: Activity, intent: Intent) {
        if (ORDENES.none { intent.hasExtra(it) }) return
        val adbActivo = Settings.Global.getInt(activity.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        val dadaDeAlta = BodycamIdentity.dadaDeAlta()
        if (!permitida(BuildConfig.DEBUG, dadaDeAlta, adbActivo)) {
            Log.w(TAG, "orden de alta ignorada (dada de alta: $dadaDeAlta, adb: $adbActivo)")
            if (dadaDeAlta) resultado("YA_DE_ALTA ${BodycamIdentity.bwcId(activity)}")
            return
        }

        if (intent.getStringExtra("bwc_enroll") != null) {
            runCatching {
                // El reto deberia venir del backend. Sin el, la cadena de atestacion
                // sale bien formada y NO prueba frescura.
                val reto = intent.getStringExtra("bwc_challenge")?.let { Base64.decode(it, Base64.DEFAULT) }
                BodycamIdentity.generarPar(reto)
                val csr = BodycamIdentity.crearCsr(activity)
                BodycamIdentity.guardarCsr(activity, csr)
                carpeta.mkdirs()
                File(carpeta, "resultado.txt").delete()
                File(carpeta, "bwc.csr.pem").writeText(csr)
                Log.i(TAG, "CSR de ${BodycamIdentity.bwcId(activity)} listo" +
                    if (reto == null) " (reto local: NO prueba frescura)" else " (con reto del backend)")
            }.onFailure {
                Log.e(TAG, "No se pudo preparar el alta", it)
                resultado("FALLO csr: ${it.message}")
            }
        }

        fun pem(extra: String) = intent.getStringExtra(extra)?.let { String(Base64.decode(it, Base64.DEFAULT)) }

        pem("bwc_anchor")?.let { p ->
            runCatching { BodycamIdentity.instalarAncla(activity, p) }
                .onFailure { Log.e(TAG, "No se pudo instalar el ancla", it); resultado("FALLO ancla: ${it.message}"); return }
        }
        pem("bwc_user_anchor")?.let { p ->
            runCatching { BodycamIdentity.instalarAnclaDeUsuario(activity, p) }
                .onFailure { Log.e(TAG, "No se pudo instalar el ancla de usuario", it); resultado("FALLO ancla de usuario: ${it.message}"); return }
        }
        pem("bwc_cert")?.let { p ->
            runCatching {
                val certificado = BodycamIdentity.instalarCertificado(p)
                // Prueba de posesion contra el certificado recien puesto: si verifica,
                // la clave del Keystore y la que certifico la CA son el mismo par.
                val reto = "prueba-de-posesion".toByteArray()
                val firma = BodycamIdentity.firmar(reto)
                val valida = java.security.Signature.getInstance(Pkcs10.ALGORITMO_FIRMA).run {
                    initVerify(certificado.publicKey); update(reto); verify(firma)
                }
                Log.i(TAG, "Certificado instalado para ${certificado.subjectX500Principal}")
                Log.i(TAG, "Emitido por ${certificado.issuerX500Principal}")
                Log.i(TAG, "Prueba de posesion: $valida")
                if (!valida) error("la prueba de posesion no verifica")
            }.onSuccess {
                File(carpeta, "bwc.csr.pem").delete()
                resultado("OK ${BodycamIdentity.bwcId(activity)}")
                publicarEstado(activity)
                // Ya tiene identidad: en release, las políticas cierran adb. Con un
                // margen para que la Pi lea el resultado antes de perder el cable.
                val app = activity.applicationContext
                Handler(Looper.getMainLooper()).postDelayed({ DeviceOwner.aplicarPoliticas(app) }, CIERRE_ADB_MS)
            }.onFailure {
                Log.e(TAG, "No se pudo instalar el certificado", it)
                resultado("FALLO certificado: ${it.message}")
            }
        }
    }

    private fun resultado(texto: String) {
        runCatching {
            carpeta.mkdirs()
            File(carpeta, "resultado.txt").writeText("$texto\n")
        }
    }
}
