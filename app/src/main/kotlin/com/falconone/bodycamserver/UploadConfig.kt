package com.falconone.bodycamserver

import android.os.Environment
import android.util.Log
import java.io.File

private const val TAG = "FalconUploadCfg"

/**
 * Dónde sube la unidad y con qué credencial.
 *
 * ── Por qué esto existe como fichero de configuración ─────────────────────────
 *
 * Nexus todavía no expone endpoint de subida por bloques. Backend pidió no
 * bloquearse por eso, así que el cliente se desarrolla y valida contra el stub de
 * `tools/tus_stub_server.py`, que implementa el mismo contrato
 * (`docs/UPLOAD-PROTOCOL.md`). Para que cambiar de destino no sea recompilar, la
 * configuración se lee de un fichero en la sdcard:
 *
 *     FalconOne/upload.conf
 *     base_url=http://192.168.1.40:1080/files/
 *     token=stub-token
 *
 * Se pone por adb sin tocar el APK:
 *
 *     adb shell "echo base_url=http://192.168.1.40:1080/files/ > /sdcard/FalconOne/upload.conf"
 *
 * Nota de red: tiene que ser la IP del PC en la LAN. `localhost` desde la unidad
 * es la unidad, no el PC.
 *
 * ── Lo que aquí es stub y lo que no ───────────────────────────────────────────
 *
 * La credencial es, desde el 2026-09-25, la de la sesión del agente que presta el
 * teléfono. La línea `token=` del fichero queda solo para el stub de pruebas, que no
 * valida nada: desde el 2026-10-25 solo se lee en depuración, y desde el 2026-11-29
 * solo se usa contra una IP local ([credencialPara]). En release,
 * además, `base_url` y `api_url` tienen que ser `https://` (COM-004).
 *
 * [DEFAULT_BASE_URL] queda vacío a propósito. Un default apuntando a producción
 * haría que una unidad sin `upload.conf` empezara a mandar evidencia a un sitio
 * que nadie ha confirmado; preferimos que no suba y lo diga en el log.
 */
object UploadConfig {

    private const val CONF_NAME = "upload.conf"

    /** TODO: la URL real de Nexus cuando backend confirme el endpoint. */
    private const val DEFAULT_BASE_URL = ""

    private const val DEFAULT_TOKEN = "stub-token"

    /**
     * Texto plano por petición PATCH. Cada PATCH que responde 204 es un punto de
     * reanudación: más pequeño reanuda con menos pérdida, más grande gasta menos
     * peticiones. 8 MB es aproximadamente un segmento del anillo y, a 20 Mbps,
     * unos 3 s de subida — que es lo que como mucho se repite tras un corte.
     */
    private const val DEFAULT_CHUNK_BYTES = 8 * 1024 * 1024

    private val confFile: File
        get() = File(File(Environment.getExternalStorageDirectory(), "FalconOne"), CONF_NAME)

    /**
     * Se relee en cada acceso en vez de cachearse. Una subida puede durar minutos
     * y estar reintentando durante horas; poder corregir la URL por adb sin
     * reiniciar la app ahorra un ciclo entero de prueba en la unidad.
     */
    private fun conf(): Map<String, String> {
        val file = confFile
        if (!file.isFile) return emptyMap()
        return try {
            file.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
                .associate { line ->
                    val i = line.indexOf('=')
                    line.substring(0, i).trim() to line.substring(i + 1).trim()
                }
        } catch (e: Exception) {
            Log.w(TAG, "no se pudo leer $CONF_NAME: ${e.message}")
            emptyMap()
        }
    }

    /** Siempre con barra final: la URL de creación es un directorio, no un recurso. */
    fun baseUrl(): String {
        val raw = conf()["base_url"]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL
        return segura("base_url", if (raw.isBlank() || raw.endsWith("/")) raw else "$raw/")
    }

    /**
     * Base de la API del backend: hoy solo los avisos del SOS (SosNotifier), con la
     * clave `api_url` del mismo upload.conf. Vacía mientras no se configure, por el
     * mismo motivo que [DEFAULT_BASE_URL].
     */
    fun apiUrl(): String {
        val raw = conf()["api_url"].orEmpty()
        return segura("api_url", if (raw.isBlank() || raw.endsWith("/")) raw else "$raw/")
    }

    /**
     * COM-004: la evidencia y la credencial solo salen por HTTPS. Una dirección
     * `http://` se descarta (vacía, como si no estuviera configurada) salvo en
     * depuración y hacia una IP de la red local, que es el stub de pruebas. En
     * release además el sistema bloquea el HTTP en claro (usesCleartextTraffic).
     */
    private fun segura(clave: String, url: String): String {
        if (url.isBlank() || SeleccionToken.destinoSeguro(url, BuildConfig.DEBUG)) return url
        Log.e(TAG, "$clave=$url rechazada: hace falta https:// (en depuración vale http:// a una IP local)")
        return ""
    }

    /**
     * Token de la sesión del agente, prestado por el teléfono por el enlace autenticado
     * (ver BtServerService.procesarToken). Solo en memoria: tras un reinicio no hay
     * credencial hasta que el teléfono vuelve a conectar y la reenvía.
     *
     * Vive hasta que caduca, el teléfono lo retira (`TOKEN_CLEAR`), se acredita OTRO
     * teléfono ([retirarSiNoEsDe]) o el backend lo rechaza ([rechazar]). La caída
     * del Bluetooth no lo retira: una subida larga no se para por un micro-corte.
     */
    @Volatile private var prestado: String? = null
    @Volatile private var prestadoHastaMillis = 0L
    @Volatile private var prestadoPor: String? = null

    /**
     * Por qué el backend rechazó el último token prestado (el `code` de
     * iam-session.md §5.7), o null. Mientras no es null no se sube nada: lo
     * pendiente espera a un token nuevo en vez de salir con el de upload.conf, que
     * contra el backend real es otro rechazo seguro.
     */
    @Volatile var rechazadoPor: String? = null
        private set

    /** Con segundos de vida y no con hora de caducidad: el reloj de la unidad no es fiable. */
    fun prestarToken(token: String, segundosDeVida: Long, telefono: String?) {
        prestadoHastaMillis = System.currentTimeMillis() + segundosDeVida * 1_000
        prestadoPor = telefono
        rechazadoPor = null
        prestado = token
    }

    fun retirarToken() {
        prestado = null
        prestadoPor = null
    }

    /**
     * Se ha acreditado [telefono]. Si el token lo prestó otro, se retira: la unidad
     * rota entre agentes y no debe seguir subiendo con la sesión del anterior.
     */
    fun retirarSiNoEsDe(telefono: String) {
        if (prestado != null && prestadoPor != telefono) {
            Log.i(TAG, "token retirado: lo prestó otro teléfono")
            retirarToken()
            rechazadoPor = null
        }
    }

    /**
     * El backend ha rechazado [token] por [motivo]. Solo actúa si sigue siendo el
     * prestado: si entretanto llegó uno nuevo, el rechazo era del anterior.
     */
    fun rechazar(token: String, motivo: String) {
        // La sesión propia de la W1: un 401/403 la cierra y vuelve la pantalla de login.
        SesionW1.rechazado(token)
        if (prestado != token) return
        Log.w(TAG, "token retirado: el backend lo rechaza ($motivo)")
        retirarToken()
        rechazadoPor = motivo
    }

    /**
     * Con qué credencial se puede hablar con [url], o null si con ninguna: entonces no
     * se cifra, no se conecta y no se toca ningún recibo. Depende del destino
     * ([SeleccionToken]): la de pruebas solo vale en depuración y contra una IP local.
     */
    fun credencialPara(url: String): SeleccionToken.Credencial? = SeleccionToken.elegir(
        url = url,
        // El del teléfono y, si no hay, el de la sesión propia de la W1 (transport.md §4.6).
        prestado = prestado?.takeIf { System.currentTimeMillis() < prestadoHastaMillis } ?: SesionW1.token(),
        dePruebas = if (BuildConfig.DEBUG) conf()["token"]?.takeIf { it.isNotBlank() } ?: DEFAULT_TOKEN else null,
        debug = BuildConfig.DEBUG,
    )

    /** Si hay credencial para subir a [baseUrl]. */
    fun hayCredencial(): Boolean = credencialPara(baseUrl()) != null

    fun chunkBytes(): Int =
        conf()["chunk_bytes"]?.toIntOrNull()?.takeIf { it in 64 * 1024..64 * 1024 * 1024 }
            ?: DEFAULT_CHUNK_BYTES

    /**
     * Si la subida por bloques está operativa. Sin destino no se intenta: dejarlo
     * fallar en bucle llenaría el log y gastaría batería de la unidad.
     */
    fun enabled(): Boolean {
        if (conf()["enabled"] == "false") return false
        if (baseUrl().isBlank()) {
            Log.w(TAG, "sin base_url — configura FalconOne/$CONF_NAME o espera el endpoint real")
            return false
        }
        return true
    }

    fun describe(): String = "base_url=${baseUrl()} chunk=${chunkBytes() / 1024} KB"
}
