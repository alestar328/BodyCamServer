package com.falconone.bodycamserver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val TAG = "FalconUpdate"

/**
 * Actualización centralizada de la app de la W1 (TOR 128, aeria-contracts
 * app-updates.md, 7-dic-2026).
 *
 * 1. Pide el anuncio (`GET /api/app-updates/bodycam`) a la vez que las anclas: tras
 *    emparejar y una vez al día ([CicloDeVida]). 204 = nada nuevo.
 * 2. Descarga el APK a la caché y lo comprueba (§3): sha256, mismo paquete,
 *    versionCode anunciado y mayor que el instalado, y MISMO firmante que la app
 *    instalada. Si algo falla, lo borra.
 * 3. Lo ofrece (§4) solo sin grabación, post-grabación, SOS, directo ni PTT, y con
 *    la batería por encima del 30 % o cargando. Si no se puede, vuelve a mirar cada
 *    [REINTENTO_MIN] minutos.
 * 4. Instala con PackageInstaller. La W1 no es device owner: Android pide
 *    confirmación en la pantalla, y la app necesita «Instalar apps desconocidas»
 *    (REQUEST_INSTALL_PACKAGES). Sin ese permiso se queda en `blocked`.
 *
 * El resultado lo ve Nexus por `app_version_code` en `health` cuando la nueva arranca,
 * y mientras tanto por `health.app_update` ([estadoParaSalud]).
 *
 * **Desde el dock, sin red ni adb (16-dic-2026, encargo de Nexus aprobado por el
 * usuario):** la Raspberry ve la versión instalada en `descarga_pc.json` (`app`) y,
 * si tiene una mayor, la copia por MTP a `/sdcard/FalconOne/actualizar/app.apk`
 * (escrita como `.part` y renombrada). La W1 la mira al enchufarse y cada
 * [DOCK_CADA_S] s mientras sigue enchufada ([vigilarDock]): la copia a privado, borra
 * la de /sdcard y aplica las MISMAS comprobaciones (paquete, mayor que la instalada,
 * mismo firmante) y las mismas esperas, más «cerrando un incidente». El resultado va
 * a `actualizar/resultado.txt`: `OK <vc>`, `RECHAZADO <motivo>` o `PENDIENTE <motivo>`.
 * El OK lo escribe la versión nueva al arrancar ([alArrancar]): al instalarse, el
 * proceso viejo muere. Reinstalar el mismo paquete con la misma firma conserva
 * filesDir (claro, marcas, recibos) y /sdcard.
 */
object ActualizacionApp {

    const val BATERIA_MINIMA = 30
    const val REINTENTO_MIN = 10L
    private const val TIMEOUT_MS = 30_000
    private const val ACCION_RESULTADO = "com.falconone.bodycamserver.UPDATE_RESULT"

    data class Anuncio(
        val releaseId: String,
        val versionName: String,
        val versionCode: Long,
        val sha256: String,
        val sizeBytes: Long,
        val url: String,
        val required: Boolean,
    )

    /** Último estado, para `health.app_update`; null si no ha habido nada. */
    data class Estado(val versionCode: Long, val estado: String, val detalle: String = "")

    @Volatile var estado: Estado? = null
        private set

    private val hilo = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "actualizacion-app").apply { isDaemon = true }
    }
    @Volatile private var pendiente: Pair<Anuncio, File>? = null
    /** La pendiente vino del dock: su resultado se escribe en `actualizar/resultado.txt`. */
    @Volatile private var desdeDock = false
    @Volatile private var vigilancia: ScheduledFuture<*>? = null
    const val DOCK_CADA_S = 15L
    private const val MARCA_DOCK = "actualizacion_dock"
    @Volatile private var reintento: ScheduledFuture<*>? = null

    // ── Anuncio ────────────────────────────────────────────────────────────

    /** El objeto `app_update` (§2), o null si no vale. Exige HTTPS en la descarga. */
    internal fun leerAnuncio(json: JSONObject?): Anuncio? {
        val o = json?.optJSONObject("app_update") ?: json?.takeIf { it.has("version_code") } ?: return null
        if (o.optString("app", "bodycam") != "bodycam") return null
        val url = o.optString("url")
        val sha = o.optString("sha256").lowercase()
        val vc = o.optLong("version_code", 0L)
        if (!url.startsWith("https://") || !sha.matches(Regex("[0-9a-f]{64}")) || vc <= 0) return null
        return Anuncio(
            releaseId = o.optString("release_id"),
            versionName = o.optString("version_name"),
            versionCode = vc,
            sha256 = sha,
            sizeBytes = o.optLong("size_bytes", -1L),
            url = url,
            required = o.optBoolean("required", false),
        )
    }

    /**
     * Pide el anuncio. Lo llama [CicloDeVida] en su hilo, junto a trust-anchors.
     * [api] acaba en `/api/`.
     */
    fun revisar(context: Context, api: String) {
        val app = context.applicationContext
        val instalado = versionCodeInstalado(app) ?: return
        if (pendiente?.first?.versionCode?.let { it > instalado } == true) {
            ofrecerCuandoSePueda(app)   // ya descargada y comprobada
            return
        }
        val bwc = runCatching { BodycamIdentity.bwcId(app) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val url = api + "app-updates/bodycam?device_id=" + URLEncoder.encode(bwc, "UTF-8") +
            "&version_code=" + instalado
        val (codigo, texto) = get(url) ?: return
        if (codigo == 204) return
        if (codigo != 200) { Log.w(TAG, "anuncio: HTTP $codigo"); return }
        val anuncio = leerAnuncio(runCatching { JSONObject(texto) }.getOrNull())
        if (anuncio == null) { Log.w(TAG, "anuncio ilegible"); return }
        if (anuncio.versionCode <= instalado) return
        Log.i(TAG, "versión nueva anunciada: ${anuncio.versionName} (${anuncio.versionCode})")
        descargarYComprobar(app, anuncio)?.let { fichero ->
            pendiente = anuncio to fichero
            ofrecerCuandoSePueda(app)
        }
    }

    // ── Descarga y comprobaciones (§3) ─────────────────────────────────────

    private fun descargarYComprobar(context: Context, a: Anuncio): File? {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }   // solo una a la vez
        val fichero = File(dir, "bodycam-${a.versionCode}.apk")
        val sha = try {
            descargar(a.url, fichero)
        } catch (e: IOException) {
            Log.w(TAG, "descarga fallida: ${e.message}")
            fichero.delete()
            estado = Estado(a.versionCode, "failed", "download")
            return null
        }
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archivo = pm.getPackageArchiveInfo(fichero.absolutePath, flags)
        val propio = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        val motivo = comprobar(
            a, shaDescargado = sha,
            paqueteArchivo = archivo?.packageName, versionArchivo = archivo?.let { versionDe(it) },
            firmanteArchivo = archivo?.let { firmanteDe(it) },
            paqueteInstalado = context.packageName, versionInstalada = propio?.let { versionDe(it) },
            firmanteInstalado = propio?.let { firmanteDe(it) },
        )
        if (motivo != null) {
            Log.e(TAG, "APK rechazado ($motivo): se borra")
            fichero.delete()
            estado = Estado(a.versionCode, "failed", motivo)
            return null
        }
        estado = Estado(a.versionCode, "downloaded")
        return fichero
    }

    /** Null si el APK vale; si no, el motivo (§3). */
    internal fun comprobar(
        a: Anuncio,
        shaDescargado: String,
        paqueteArchivo: String?,
        versionArchivo: Long?,
        firmanteArchivo: String?,
        paqueteInstalado: String,
        versionInstalada: Long?,
        firmanteInstalado: String?,
    ): String? = when {
        !shaDescargado.equals(a.sha256, ignoreCase = true) -> "sha256"
        paqueteArchivo == null -> "not_an_apk"
        paqueteArchivo != paqueteInstalado -> "package"
        versionArchivo != a.versionCode -> "version_code"
        versionInstalada == null || versionArchivo <= versionInstalada -> "not_newer"
        firmanteArchivo == null || firmanteInstalado == null -> "signer_unknown"
        !firmanteArchivo.equals(firmanteInstalado, ignoreCase = true) -> "signer"
        else -> null
    }

    // ── Cuándo (§4) ────────────────────────────────────────────────────────

    /** Si se puede ofrecer ahora mismo, o el motivo para esperar. */
    internal fun motivoParaEsperar(
        grabando: Boolean, postGrabacion: Boolean, sos: Boolean, directo: Boolean, ptt: Boolean,
        bateria: Int, cargando: Boolean, cerrando: Boolean = false,
    ): String? = when {
        grabando || postGrabacion -> "recording"
        sos -> "sos"
        directo -> "live"
        ptt -> "ptt"
        cerrando -> "closing"
        !cargando && bateria in 0..BATERIA_MINIMA -> "battery"
        else -> null
    }

    private fun ofrecerCuandoSePueda(context: Context) {
        val (a, fichero) = pendiente ?: return
        val espera = motivoParaEsperar(
            grabando = RecordingActivity.isRecording,
            postGrabacion = RecordingActivity.postRollRestanteS() > 0,
            sos = LivestreamService.sosActivo,
            directo = LivestreamService.isStreaming,
            ptt = LivestreamService.isMicEnabled,
            bateria = Bateria.nivel,
            cargando = Bateria.enchufada,
            // Instalar mata el proceso: un cierre a medias se reanudaría, pero mejor no.
            cerrando = CierreIncidente.cerrando(),
        )
        // Como device owner, la sesión de PackageInstaller instala sin preguntar y sin
        // el permiso de «fuentes desconocidas» (12-dic).
        val propietario = DeviceOwner.esPropietario(context)
        val permitido = propietario || Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()
        if (espera != null || !permitido) {
            estado = Estado(a.versionCode, if (!permitido) "blocked" else "deferred", espera ?: "unknown_sources")
            if (desdeDock) resultadoDock("PENDIENTE ${espera ?: "unknown_sources"}")
            if (reintento == null) {
                reintento = hilo.schedule({ reintento = null; ofrecerCuandoSePueda(context) }, REINTENTO_MIN, TimeUnit.MINUTES)
            }
            return
        }
        instalar(context, a, fichero)
    }

    // ── Instalación ────────────────────────────────────────────────────────

    private fun instalar(context: Context, a: Anuncio, fichero: File) {
        try {
            val instalador = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                .apply { setAppPackageName(context.packageName) }
            val id = instalador.createSession(params)
            instalador.openSession(id).use { sesion ->
                sesion.openWrite("bodycam.apk", 0, fichero.length()).use { out ->
                    fichero.inputStream().use { it.copyTo(out) }
                    sesion.fsync(out)
                }
                val pi = PendingIntent.getBroadcast(
                    context, id,
                    Intent(ACCION_RESULTADO).setPackage(context.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT,
                )
                sesion.commit(pi.intentSender)
            }
            // La nueva arranca con el proceso nuevo y es la que escribe el OK.
            if (desdeDock) runCatching { File(context.filesDir, MARCA_DOCK).writeText("${a.versionCode}") }
            val silenciosa = DeviceOwner.esPropietario(context)
            // Estados de presence.md: «offered» con detalle «silent» = sin preguntar.
            estado = if (silenciosa) Estado(a.versionCode, "offered", "silent") else Estado(a.versionCode, "offered")
            Log.i(TAG, if (silenciosa) "instalación de ${a.versionCode} en marcha, sin preguntar (device owner)"
                       else "instalación de ${a.versionCode} ofrecida: espera confirmación en pantalla")
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo abrir la instalación: ${e.message}", e)
            estado = Estado(a.versionCode, "failed", "session")
            if (desdeDock) {
                resultadoDock("RECHAZADO session")
                File(context.filesDir, MARCA_DOCK).delete()
                limpiar(context)
            }
        }
    }

    /** Resultado de PackageInstaller: pide la confirmación o anota el fallo. */
    class Resultado : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val vc = pendiente?.first?.versionCode ?: 0L
            when (val s = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmar = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    context.startActivity(confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    Log.i(TAG, "actualización instalada")
                    limpiar(context)
                }
                else -> {
                    val detalle = if (s == PackageInstaller.STATUS_FAILURE_ABORTED) "declined"
                                  else intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().take(80)
                    Log.w(TAG, "actualización no instalada: $s $detalle")
                    // Si el agente la rechazó, se vuelve a ofrecer en la próxima revisión.
                    estado = Estado(vc, if (s == PackageInstaller.STATUS_FAILURE_ABORTED) "deferred" else "failed", detalle)
                    if (desdeDock) {
                        resultadoDock("RECHAZADO install: $detalle")
                        File(context.filesDir, MARCA_DOCK).delete()
                    }
                    if (s != PackageInstaller.STATUS_FAILURE_ABORTED || desdeDock) limpiar(context)
                }
            }
        }
    }

    private fun limpiar(context: Context) {
        pendiente = null
        desdeDock = false
        File(context.cacheDir, "update").listFiles()?.forEach { it.delete() }
    }

    // ── Desde el dock (MTP) ────────────────────────────────────────────────

    private val carpetaDock: File
        get() = File(File(android.os.Environment.getExternalStorageDirectory(), "FalconOne"), "actualizar")

    /** Mientras está enchufada, mira cada [DOCK_CADA_S] s si la Pi dejó un APK. */
    fun vigilarDock(context: Context, enchufada: Boolean) {
        val app = context.applicationContext
        vigilancia?.cancel(false)
        vigilancia = if (enchufada) hilo.scheduleWithFixedDelay(
            {
                runCatching { revisarDock(app) }.onFailure { Log.e(TAG, "dock", it) }
                AltaPorCable.publicarEstado(app)
            },
            0, DOCK_CADA_S, TimeUnit.SECONDS,
        ) else null
    }

    /** `app` de `descarga_pc.json`: lo que la Pi compara con su APK. */
    fun versionParaIndice(context: Context): JSONObject? = runCatching {
        val p = context.packageManager.getPackageInfo(context.packageName, 0)
        JSONObject().put("version_name", p.versionName.orEmpty()).put("version_code", versionDe(p))
    }.getOrNull()

    /** El APK que dejó la Pi: se copia a privado, se borra de /sdcard y se comprueba. */
    internal fun revisarDock(context: Context) {
        val apk = File(carpetaDock, "app.apk")
        if (!apk.isFile) return
        // Que la Pi haya terminado: el tamaño no cambia entre dos lecturas.
        val tam = apk.length()
        Thread.sleep(1_000)
        if (apk.length() != tam || tam == 0L) return
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val copia = File(dir, "dock.apk")
        val sha = try {
            val md = MessageDigest.getInstance("SHA-256")
            apk.inputStream().use { e ->
                copia.outputStream().use { s ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = e.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                        s.write(buf, 0, n)
                    }
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (e: IOException) {
            copia.delete()
            resultadoDock("RECHAZADO copy: ${e.message}")
            return
        } finally {
            // Se haya podido o no, en /sdcard no se queda: ni en bucle ni a la vista.
            apk.delete()
        }
        // Lo que hubiera pendiente de Nexus se descartó con la carpeta: manda el dock.
        pendiente = null
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archivo = pm.getPackageArchiveInfo(copia.absolutePath, flags)
        val propio = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        val vc = archivo?.let { versionDe(it) } ?: 0L
        // Aquí no hay anuncio de Nexus: lo pone el propio APK. Se exige lo mismo
        // (paquete, más nuevo, mismo firmante); el sha es el leído.
        val anuncio = Anuncio("dock", archivo?.versionName.orEmpty(), vc, sha, copia.length(), "dock", false)
        val motivo = comprobar(
            anuncio, shaDescargado = sha,
            paqueteArchivo = archivo?.packageName, versionArchivo = archivo?.let { versionDe(it) },
            firmanteArchivo = archivo?.let { firmanteDe(it) },
            paqueteInstalado = context.packageName, versionInstalada = propio?.let { versionDe(it) },
            firmanteInstalado = propio?.let { firmanteDe(it) },
        )
        if (motivo != null) {
            Log.e(TAG, "APK del dock rechazado ($motivo): se borra")
            copia.delete()
            estado = Estado(vc, "failed", "dock:$motivo")
            resultadoDock("RECHAZADO $motivo")
            return
        }
        Log.i(TAG, "APK del dock válido: ${anuncio.versionName} ($vc), sha $sha")
        estado = Estado(vc, "downloaded", "dock")
        desdeDock = true
        pendiente = anuncio to copia
        ofrecerCuandoSePueda(context)
    }

    /** La versión nueva, al arrancar: si la instaló el dock, lo confirma. */
    fun alArrancar(context: Context) {
        val marca = File(context.filesDir, MARCA_DOCK)
        val esperada = runCatching { marca.readText().trim().toLong() }.getOrNull() ?: return
        marca.delete()
        val instalada = versionCodeInstalado(context) ?: 0L
        resultadoDock(if (instalada >= esperada) "OK $instalada" else "RECHAZADO install: sigue la $instalada")
        Log.i(TAG, "actualización por el dock: instalada $instalada (esperada $esperada)")
    }

    private fun resultadoDock(texto: String) {
        runCatching {
            carpetaDock.mkdirs()
            val f = File(carpetaDock, "resultado.txt")
            f.writeText(texto + "\n")
            // Para que la Pi lo vea por MTP sin reconectar.
            android.media.MediaScannerConnection.scanFile(FalconApp.context, arrayOf(f.absolutePath), null, null)
        }.onFailure { Log.w(TAG, "no se pudo escribir el resultado del dock: ${it.message}") }
        Log.i(TAG, "dock: $texto")
    }

    // ── Para health ────────────────────────────────────────────────────────

    /** `health.app_update`: `{"version_code","state","detail"}`, o null. */
    fun estadoParaSalud(e: Estado? = estado): JSONObject? = e?.let {
        JSONObject().put("version_code", it.versionCode).put("state", it.estado)
            .apply { if (it.detalle.isNotEmpty()) put("detail", it.detalle) }
    }

    // ── Auxiliares ─────────────────────────────────────────────────────────

    private fun versionCodeInstalado(context: Context): Long? =
        runCatching { versionDe(context.packageManager.getPackageInfo(context.packageName, 0)) }.getOrNull()

    @Suppress("DEPRECATION")
    private fun versionDe(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    /** SHA-256 en hex del primer certificado del firmante. */
    @Suppress("DEPRECATION")
    private fun firmanteDe(p: PackageInfo): String? {
        val firmas = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        val der = firmas?.firstOrNull()?.toByteArray() ?: return null
        return MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
    }

    private fun get(url: String): Pair<Int, String>? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("Accept", "application/json")
            val codigo = c.responseCode
            val texto = if (codigo == 200) c.inputStream.bufferedReader().use { it.readText() } else ""
            codigo to texto
        } catch (e: IOException) {
            Log.w(TAG, "anuncio: sin respuesta (${e.message})")
            null
        } finally {
            c.disconnect()
        }
    }

    /** Descarga a [destino] y devuelve su sha256 en hex. */
    private fun descargar(url: String, destino: File): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { entrada ->
                destino.outputStream().use { salida ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = entrada.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                        salida.write(buf, 0, n)
                    }
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        } finally {
            c.disconnect()
        }
    }
}
