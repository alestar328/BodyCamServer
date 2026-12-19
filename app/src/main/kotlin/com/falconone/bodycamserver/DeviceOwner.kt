package com.falconone.bodycamserver

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log

/**
 * Modo kiosco: la unidad como aparato de un solo uso.
 *
 * La app pasa a ser **device owner** del aparato. No es root ni firmware propio:
 * es el mecanismo estándar de Android para flotas gestionadas, y en Android 9 da
 * casi todo lo que pide el cliente —que el agente no pueda salir de la app ni
 * llegar a los ajustes, y que las apps del fabricante no compitan con nosotros
 * por la cámara.
 *
 * ## Cómo se pone (y por qué no se puede poner solo)
 *
 * El rol solo se puede asignar sobre un aparato **sin ninguna cuenta configurada**,
 * y siempre desde fuera. Lo hace `tools/kiosco.sh` con `adb shell dpm`. Un
 * restablecimiento de fábrica se lo lleva por delante y hay que repetir el proceso
 * con el cable: no hay vía remota, porque el aprovisionamiento por QR o NFC exige
 * el asistente de bienvenida de Google y esta unidad no lo trae.
 *
 * ## Las dos reglas que no se tocan
 *
 * 1. **adb solo se cierra en la versión release** (decisión del usuario del
 *    12-dic-2026, que sustituye a la regla de septiembre «nunca»). En debug,
 *    [aplicarPoliticas] **fuerza** `ADB_ENABLED` y quita `DISALLOW_DEBUGGING_FEATURES`.
 *    En release pone las dos cosas al revés: sin adb, la única forma de arreglar una
 *    unidad es una actualización desde Nexus (TOR 128, instalación silenciosa), y
 *    si la app no arranca, un borrado desde recovery. Por eso una release se prueba
 *    en una unidad antes de aprovisionar la tanda.
 * 2. **Siempre hay salida en debug.** [renunciar] quita el rol sin borrar nada, y
 *    [soltarPantalla] deja la app sin anclar. Las dos se alcanzan por adb con
 *    `am start` (ver [atenderOrdenDeMantenimiento]), incluso con el kiosco puesto:
 *    el anclaje bloquea las apps de terceros, no los intents a la nuestra. En
 *    release esas órdenes se ignoran: MainActivity está exportada y cualquier app
 *    podría mandarlas.
 *
 * ## Lo que NO se restringe, a propósito
 *
 *  - `DISALLOW_INSTALL_APPS`: bloquearía también `adb install`, que es como
 *    actualizamos la app en la unidad. La instalación queda cerrada de hecho
 *    porque en kiosco no hay forma de llegar a un instalador.
 *  - `DISALLOW_CONFIG_BLUETOOTH` / `_WIFI`: las dos conexiones son producto (el
 *    enlace con el teléfono y la subida de evidencia); se gobiernan desde nuestra
 *    pantalla, no capándolas a nivel de usuario.
 */
object DeviceOwner {

    const val TAG = "FalconOwner"

    private const val PREFS = "kiosco"
    private const val CLAVE_KIOSCO = "anclar_pantalla"

    /**
     * Apps del fabricante que se esconden al aplicar las políticas.
     *
     * Compiten con nosotros por el HAL de cámara y son la vía por la que un agente
     * acaba grabando fuera de la cadena de custodia. Esconder no es desinstalar
     * (`setApplicationHidden`): siguen en la partición de sistema y vuelven solas
     * si algún día se renuncia al rol.
     *
     * La lista es deliberadamente corta y explícita. Antes de ampliarla, mirar
     * `adb shell pm list packages -3` y `pm list packages | grep wiite` en la
     * unidad: esconder un paquete de sistema equivocado (teléfono, ajustes del
     * operador) deja la unidad sin llamadas y cuesta un reaprovisionamiento.
     */
    private val APPS_DEL_FABRICANTE = listOf(
        "com.wiite.camera",
    )

    // ── Estado ────────────────────────────────────────────────────────────────

    fun admin(context: Context) = ComponentName(context, FalconDeviceAdmin::class.java)

    private fun dpm(context: Context) =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    /** La app es device owner de este aparato. Todo lo de aquí depende de esto. */
    fun esPropietario(context: Context): Boolean =
        runCatching { dpm(context).isDeviceOwnerApp(context.packageName) }.getOrDefault(false)

    /**
     * El anclaje de pantalla está pedido.
     *
     * Se guarda aparte del rol porque son cosas distintas: una unidad puede ser
     * propietaria (con las apps del fabricante escondidas y los ajustes cerrados)
     * y estar sin anclar mientras se depura. Por defecto va puesto: si alguien se
     * ha molestado en aprovisionar la unidad, quiere el kiosco.
     */
    fun kioscoPedido(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(CLAVE_KIOSCO, true)

    private fun anotarKiosco(context: Context, pedido: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(CLAVE_KIOSCO, pedido).apply()
    }

    // ── Políticas ─────────────────────────────────────────────────────────────

    /**
     * Deja el aparato en el estado que queremos. Es idempotente y se llama en cada
     * arranque de [MainActivity]: así una unidad aprovisionada con una versión
     * vieja de la app recoge las políticas nuevas al actualizarse, sin volver a
     * pasar por el cable.
     *
     * Sin el rol no hace nada (y no es un error: las compilaciones de desarrollo
     * corren así a diario).
     */
    fun aplicarPoliticas(context: Context) {
        if (!esPropietario(context)) {
            Log.d(TAG, "Sin rol de propietario: la unidad va sin kiosco")
            return
        }
        val dpm = dpm(context)
        val admin = admin(context)
        val paquete = context.packageName

        // Anclaje: solo nuestra app puede entrar en lock task. Es el permiso, no
        // la acción — el anclaje lo pide la Activity con startLockTask().
        // Con BARRA_SISTEMA (etapa de pruebas, 16-dic) Ajustes también puede abrirse
        // dentro del anclaje; si no, solo nuestra app.
        val barra = BuildConfig.BARRA_SISTEMA
        runCatching { dpm.setLockTaskPackages(admin, paquetesAnclaje(paquete, barra).toTypedArray()) }
            .onFailure { Log.e(TAG, "No se pudo autorizar el anclaje", it) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // GLOBAL_ACTIONS = el menú de mantener pulsado el botón de encendido.
            // Se deja a posta: es la única forma de apagar o reiniciar la unidad
            // en mano sin cable. Sin BARRA_SISTEMA, todo lo demás (inicio, recientes,
            // notificaciones, bloqueo de pantalla) se queda fuera.
            runCatching {
                dpm.setLockTaskFeatures(admin, funcionesAnclaje(barra))
            }.onFailure { Log.e(TAG, "No se pudieron fijar las funciones del anclaje", it) }
        }

        // Sin BARRA_SISTEMA, barra de estado muerta: ni desplegable ni ajustes rápidos.
        // En una pantalla de 3 cm ya va escondida (ver goImmersive), pero esto cierra
        // también el deslizamiento que la saca un momento en modo STICKY. Con ella,
        // se desliza desde arriba y se llega a Ajustes.
        runCatching { dpm.setStatusBarDisabled(admin, !barra) }
            .onFailure { Log.e(TAG, "No se pudo fijar la barra de estado", it) }

        // Somos el lanzador. Dos cosas a cambio: el botón de inicio vuelve aquí en
        // vez de sacar al agente a la pantalla del fabricante, y la app arranca
        // sola al encender — que es justo lo que BOOT_COMPLETED no consigue en
        // esta unidad (ver el comentario de MainActivity.onCreate, 2026-08-26).
        runCatching {
            dpm.addPersistentPreferredActivity(
                admin,
                IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                },
                ComponentName(context, MainActivity::class.java),
            )
        }.onFailure { Log.e(TAG, "No se pudo fijar la app como lanzador", it) }

        restricciones(dpm, admin)
        ajustesGlobales(dpm, admin)
        fijarZona(dpm, admin)

        // El servicio de accesibilidad es como se capturan las teclas físicas con
        // la pantalla apagada, y hasta ahora había que activarlo a mano en
        // Ajustes → Accesibilidad. En kiosco no se llega a esa pantalla: aquí se
        // deja la lista de permitidos con la nuestra y nada más. Activarlo sigue
        // siendo cosa del aprovisionamiento (`tools/kiosco.sh`), porque ni
        // siquiera un device owner puede encender un servicio de accesibilidad.
        runCatching { dpm.setPermittedAccessibilityServices(admin, listOf(paquete)) }
            .onFailure { Log.e(TAG, "No se pudo restringir la accesibilidad", it) }

        // El serial es de donde sale el BWC-xxxx de la unidad (BodycamIdentity.bwcId)
        // y en Android 9 leerlo pide este permiso. Sin kiosco lo concede el guion de
        // alta por adb; aqui la unidad se lo da sola y nadie tiene que aceptar nada.
        runCatching {
            dpm.setPermissionGrantState(
                admin, paquete, Manifest.permission.READ_PHONE_STATE,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }.onFailure { Log.e(TAG, "No se pudo conceder el permiso para leer el serial", it) }

        // Posición de la unidad para el STATUS (PosicionGnss). En kiosco nadie puede
        // aceptar el diálogo; sin kiosco lo pide MainActivity al abrirse.
        runCatching {
            dpm.setPermissionGrantState(
                admin, paquete, Manifest.permission.ACCESS_FINE_LOCATION,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }.onFailure { Log.e(TAG, "No se pudo conceder el permiso de ubicación", it) }

        // Los permisos de ejecución, todos concedidos sin diálogo (12-dic). Los dos
        // de arriba quedan por historia; aquí van todos, y la política AUTO_GRANT
        // cubre los que se añadan en versiones futuras.
        runCatching { dpm.setPermissionPolicy(admin, DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT) }
            .onFailure { Log.e(TAG, "No se pudo fijar la política de permisos", it) }
        PERMISOS_DE_EJECUCION.forEach { permiso ->
            runCatching {
                dpm.setPermissionGrantState(admin, paquete, permiso, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }.onFailure { Log.e(TAG, "No se pudo conceder $permiso", it) }
        }

        // No se puede desinstalar. `adb install -r` (actualizar) sigue funcionando;
        // cambiar la clave de firma exige renunciar antes (ver renunciar()).
        runCatching { dpm.setUninstallBlocked(admin, paquete, true) }
            .onFailure { Log.e(TAG, "No se pudo bloquear la desinstalación", it) }

        esconderAppsDelFabricante(dpm, admin, context)

        Log.i(TAG, "Políticas aplicadas (anclaje pedido: ${kioscoPedido(context)}, adb cerrado: ${!adbAbierto()})")
    }

    /**
     * Las restricciones de usuario que se ponen. Pura, para los tests.
     *
     * - `DISALLOW_FACTORY_RESET`: el borrado desde los ajustes se lleva el rol y la
     *   evidencia sin subir. No protege del borrado por recovery con los botones
     *   físicos: eso no lo para ninguna política.
     * - `DISALLOW_SAFE_BOOT`: el modo seguro arranca sin apps de terceros; sería
     *   salir del kiosco reiniciando.
     * - `DISALLOW_CONFIG_DATE_TIME`: la hora es parte de la evidencia (rótulo y
     *   manifiesto). Junto a setAutoTimeRequired, la hora automática es obligatoria.
     * - `DISALLOW_INSTALL_UNKNOWN_SOURCES`: ninguna app puede instalar APKs. No afecta
     *   a `adb install` ni a la instalación silenciosa del device owner (TOR 128).
     * - `DISALLOW_DEBUGGING_FEATURES`: SOLO en release (ver la cabecera).
     *
     * NO se pone `DISALLOW_USB_FILE_TRANSFER`: la descarga por USB/dock está sin decidir.
     */
    internal fun restriccionesPara(debug: Boolean): List<String> = buildList {
        add(UserManager.DISALLOW_FACTORY_RESET)
        add(UserManager.DISALLOW_SAFE_BOOT)
        add(UserManager.DISALLOW_CONFIG_DATE_TIME)
        add(UserManager.DISALLOW_ADD_USER)
        add(UserManager.DISALLOW_CREATE_WINDOWS)
        add(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        if (!debug) add(UserManager.DISALLOW_DEBUGGING_FEATURES)
    }

    /** Ajustes del sistema: lo que se abre desde la barra con BARRA_SISTEMA. */
    internal const val AJUSTES = "com.android.settings"

    /** Paquetes que pueden estar en primer plano con la pantalla anclada. */
    internal fun paquetesAnclaje(paquete: String, barra: Boolean): List<String> =
        if (barra) listOf(paquete, AJUSTES) else listOf(paquete)

    /**
     * Funciones del sistema dentro del anclaje. Con la barra: notificaciones (bajar la
     * barra), información del sistema (hora, batería, wifi) e INICIO, que devuelve a la
     * app desde Ajustes porque somos el lanzador. Sin ella, solo el menú de apagado.
     */
    internal fun funcionesAnclaje(barra: Boolean): Int {
        var f = DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
        if (barra) f = f or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS or
            DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        return f
    }

    /** Todas las que alguna versión ha podido poner: renunciar() las quita todas. */
    private val TODAS_LAS_RESTRICCIONES = restriccionesPara(debug = false)

    /** Los permisos peligrosos del manifest: se conceden sin diálogo. */
    internal val PERMISOS_DE_EJECUCION = listOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )

    /**
     * adb abierto: en debug siempre; en release solo mientras la unidad no tenga alta
     * (16-dic-2026): la Raspberry la da de alta por cable al aprovisionar, y una unidad
     * sin identidad no puede emparejarse ni subir, así que no hay nada que proteger.
     * Al instalarse el certificado se cierra ([AltaPorCable]).
     */
    internal fun adbAbierto(debug: Boolean, dadaDeAlta: Boolean): Boolean = debug || !dadaDeAlta

    private fun adbAbierto(): Boolean = adbAbierto(BuildConfig.DEBUG, BodycamIdentity.dadaDeAlta())

    private fun restricciones(dpm: DevicePolicyManager, admin: ComponentName) {
        val debug = adbAbierto()
        restriccionesPara(debug).forEach { restriccion ->
            runCatching { dpm.addUserRestriction(admin, restriccion) }
                .onFailure { Log.e(TAG, "No se pudo aplicar $restriccion", it) }
        }
        // En debug (o release sin alta), por si venía cerrado: devuelve el acceso por adb.
        if (debug) runCatching { dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES) }
        // Hora automática obligatoria (integridad de la evidencia).
        @Suppress("DEPRECATION")
        runCatching { dpm.setAutoTimeRequired(admin, true) }
            .onFailure { Log.e(TAG, "No se pudo exigir la hora automática", it) }
    }

    private fun ajustesGlobales(dpm: DevicePolicyManager, admin: ComponentName) {
        // adb: encendido por política en debug (que un reinicio o un manotazo en
        // ajustes no nos deje fuera) y apagado en release (decisión del 12-dic).
        val adb = if (adbAbierto()) "1" else "0"
        runCatching { dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, adb) }
            .onFailure { Log.e(TAG, "No se pudo fijar ADB_ENABLED=$adb", it) }
        // Con el cable puesto, la pantalla no se duerme: en banco se depura sin
        // estar despertándola, y en el cargador la unidad enseña su estado.
        // 7 = AC | USB | inalámbrico.
        runCatching { dpm.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, "7") }
            .onFailure { Log.e(TAG, "No se pudo fijar STAY_ON_WHILE_PLUGGED_IN", it) }
    }

    private fun esconderAppsDelFabricante(dpm: DevicePolicyManager, admin: ComponentName, context: Context) {
        APPS_DEL_FABRICANTE.forEach { paquete ->
            runCatching {
                // No se esconde lo que no está: en una unidad de otro lote el
                // paquete puede no existir, y eso no es un fallo.
                context.packageManager.getPackageInfo(paquete, 0)
                val hecho = dpm.setApplicationHidden(admin, paquete, true)
                Log.i(TAG, "Escondida $paquete: $hecho")
            }.onFailure { Log.d(TAG, "No está $paquete en esta unidad") }
        }
    }

    // ── Anclaje de pantalla ───────────────────────────────────────────────────

    /**
     * Ancla la Activity: el agente no puede salir de ella.
     *
     * Se llama junto a `goImmersive()` en las dos pantallas, y por el mismo
     * motivo: el sistema puede deshacerlo (al volver de un diálogo de permisos,
     * al recuperar el foco), así que se reaplica en vez de pedirse una sola vez.
     * Si ya está anclada, no hace nada.
     *
     * **El BACK del PTT.** El firmware inyecta BACK al mantener F2 un segundo (ver
     * `SondaEscuchaPtt`). Con la app anclada y siendo el lanzador, ese BACK ya no
     * tiene a dónde ir. Queda por comprobar en la unidad si además deja de llegar
     * a `RecordingActivity`, que es lo que de verdad queremos saber.
     */
    fun sujetarPantalla(activity: Activity) {
        if (!esPropietario(activity) || !kioscoPedido(activity)) return
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) return
        runCatching { activity.startLockTask() }
            .onSuccess { Log.i(TAG, "Pantalla anclada: ${activity.javaClass.simpleName}") }
            .onFailure { Log.e(TAG, "No se pudo anclar la pantalla", it) }
    }

    /** Suelta el anclaje de esta Activity. No toca el rol ni las políticas. */
    fun soltarPantalla(activity: Activity) {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) return
        runCatching { activity.stopLockTask() }
            .onSuccess { Log.i(TAG, "Pantalla suelta") }
            .onFailure { Log.e(TAG, "No se pudo soltar la pantalla", it) }
    }

    // ── Mantenimiento ─────────────────────────────────────────────────────────

    /**
     * Reinicia la unidad. Solo con el rol puesto.
     *
     * Es la forma limpia de reiniciar en kiosco: sin cable y sin menú de apagado.
     * El sistema lo rechaza si hay una llamada en curso, y ahí no hay nada que
     * hacer salvo repetirlo después.
     */
    fun reiniciar(context: Context): Boolean {
        if (!esPropietario(context)) {
            Log.w(TAG, "Reinicio pedido sin rol de propietario: ignorado")
            return false
        }
        return runCatching { dpm(context).reboot(admin(context)); true }
            .onFailure { Log.e(TAG, "No se pudo reiniciar (¿llamada en curso?)", it) }
            .getOrDefault(false)
    }

    /**
     * Zona de la unidad: la de la evidencia ([EvidenceStore.ZONA_EVIDENCIA]), fija y no
     * automática (TOR 169, 2026-12-02). La hora automática (NTP) se deja encendida: el
     * reloj UTC de la W1 es correcto; lo que se movía era la zona, que el 2-dic pasó sola
     * de +08 a Asia/Dubai. `setTimeZone` exige la zona automática apagada.
     */
    private fun fijarZona(dpm: DevicePolicyManager, admin: ComponentName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        runCatching {
            dpm.setGlobalSetting(admin, Settings.Global.AUTO_TIME_ZONE, "0")
            // La hora automática (NTP), encendida: es lo que mantiene el reloj en hora.
            dpm.setGlobalSetting(admin, Settings.Global.AUTO_TIME, "1")
            dpm.setTimeZone(admin, EvidenceStore.ZONA_EVIDENCIA.id)
        }.onSuccess { Log.i(TAG, "Zona fijada: ${EvidenceStore.ZONA_EVIDENCIA.id}") }
            .onFailure { Log.e(TAG, "No se pudo fijar la zona", it) }
    }

    /**
     * Pone la hora del sistema en milisegundos de época. **No usar para el «desfase»
     * de la W1**: era la zona, no el reloj (el reloj UTC va bien), y esto apaga la
     * hora automática. Solo para una unidad sin red cuyo reloj se haya perdido.
     *
     * Premisa antigua, equivocada: «esta unidad va 6 h por delante del PC». `setTime` existe desde API 28, que es justo la de la unidad, y
     * exige que la hora automática esté apagada — de ahí el `AUTO_TIME` a 0.
     *
     * Sin verificar todavía en la unidad: hay firmwares que reponen su propia hora
     * al reiniciar. Se comprueba con `tools/kiosco.sh hora` y un reinicio después.
     */
    fun ajustarHora(context: Context, epocaMs: Long, volverAAutomatica: Boolean = false): Boolean {
        if (!esPropietario(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val dpm = dpm(context)
        val admin = admin(context)
        // setTime exige la hora automática apagada, y la política la exige encendida:
        // se suelta para esto. La próxima aplicarPoliticas la vuelve a exigir.
        @Suppress("DEPRECATION")
        runCatching { dpm.setAutoTimeRequired(admin, false) }
        runCatching { dpm.setGlobalSetting(admin, Settings.Global.AUTO_TIME, "0") }
        val ok = runCatching { dpm.setTime(admin, epocaMs) }
            .onSuccess { Log.i(TAG, "Hora ajustada a $epocaMs: $it") }
            .onFailure { Log.e(TAG, "No se pudo ajustar la hora", it) }
            .getOrDefault(false)
        if (volverAAutomatica) {
            // HoraGnss: la hora del satélite tapa la falta de red, no sustituye a NTP.
            // Sin red NTP no la toca; con red, la afina.
            runCatching { dpm.setGlobalSetting(admin, Settings.Global.AUTO_TIME, "1") }
            @Suppress("DEPRECATION")
            runCatching { dpm.setAutoTimeRequired(admin, true) }
        }
        return ok
    }

    /**
     * Renuncia al rol de propietario. **No borra nada**: la unidad se queda con sus
     * vídeos, su identidad y la app instalada, pero deja de estar gestionada.
     *
     * Es la salida que evita tener que restaurar de fábrica. Se deshace todo en
     * orden inverso a [aplicarPoliticas] porque algunas cosas sobreviven a la
     * renuncia si no se quitan antes: las restricciones de usuario y las apps
     * escondidas se quedarían puestas sin nadie que pueda levantarlas.
     */
    fun renunciar(context: Context) {
        if (!esPropietario(context)) return
        val dpm = dpm(context)
        val admin = admin(context)
        val paquete = context.packageName

        APPS_DEL_FABRICANTE.forEach { p -> runCatching { dpm.setApplicationHidden(admin, p, false) } }
        TODAS_LAS_RESTRICCIONES.forEach { r -> runCatching { dpm.clearUserRestriction(admin, r) } }
        runCatching { dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1") }
        @Suppress("DEPRECATION")
        runCatching { dpm.setAutoTimeRequired(admin, false) }
        runCatching { dpm.setUninstallBlocked(admin, paquete, false) }
        runCatching { dpm.setPermissionPolicy(admin, DevicePolicyManager.PERMISSION_POLICY_PROMPT) }
        runCatching { dpm.setStatusBarDisabled(admin, false) }
        runCatching { dpm.clearPackagePersistentPreferredActivities(admin, paquete) }
        runCatching { dpm.setPermittedAccessibilityServices(admin, null) }
        runCatching { dpm.setLockTaskPackages(admin, emptyArray()) }

        anotarKiosco(context, false)

        @Suppress("DEPRECATION")
        runCatching { dpm.clearDeviceOwnerApp(paquete) }
            .onSuccess { Log.w(TAG, "Rol de propietario RENUNCIADO. Nada borrado.") }
            .onFailure { Log.e(TAG, "No se pudo renunciar al rol", it) }
    }

    // ── Órdenes de mantenimiento por adb ────────────────────────────────────────────────────────

    /**
     * Atiende una orden de mantenimiento que llega como extras de un intent.
     *
     * Misma vía que el alta de identidad (ver el final de `MainActivity`): en una
     * pantalla de 3 cm no hay sitio para una pantalla de administración, así que
     * el mantenimiento se conduce con `adb` desde el PC.
     *
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es kiosco off
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es kiosco on
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es admin politicas
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es admin soltar
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --es admin reboot
     *     adb shell am start -n com.falconone.bodycamserver/.MainActivity --el hora 1758300000000
     *
     * `tools/kiosco.sh` envuelve todo esto y es lo que conviene usar.
     *
     * **Lo que esto no comprueba.** `MainActivity` está exportada, así que estos
     * extras los podría mandar cualquier app instalada. Hoy es aceptable porque en
     * kiosco no hay forma de instalar otra app ni de ejecutarla, pero no es una
     * autorización de verdad.
     * TODO: mover las órdenes al canal Bluetooth con el teléfono emparejado, que ya
     * va autenticado con el certificado de la unidad (ver `BodycamIdentity`).
     */
    /**
     * Si una orden de mantenimiento por intent se atiende. En release solo las que no
     * abren la unidad: MainActivity está exportada y cualquier app podría mandarlas.
     */
    internal fun ordenPermitida(orden: String, debug: Boolean): Boolean =
        debug || orden in setOf("kiosco on", "admin politicas", "admin reboot")

    fun Activity.atenderOrdenDeMantenimiento(intent: Intent) {
        val debug = BuildConfig.DEBUG
        intent.getStringExtra("kiosco")?.let { if (!ordenPermitida("kiosco $it", debug)) { Log.w(TAG, "orden kiosco=$it ignorada en release"); return } }
        intent.getStringExtra("admin")?.let { if (!ordenPermitida("admin $it", debug)) { Log.w(TAG, "orden admin=$it ignorada en release"); return } }
        if (intent.getLongExtra("hora", 0L) > 0L && !debug) { Log.w(TAG, "orden hora ignorada en release"); return }
        when (intent.getStringExtra("kiosco")) {
            "on" -> {
                anotarKiosco(this, true)
                aplicarPoliticas(this)
                sujetarPantalla(this)
            }
            "off" -> {
                anotarKiosco(this, false)
                soltarPantalla(this)
                Log.w(TAG, "Kiosco desactivado por adb: la unidad queda abierta")
            }
        }

        when (intent.getStringExtra("admin")) {
            "politicas" -> aplicarPoliticas(this)
            "soltar" -> soltarPantalla(this)
            "reboot" -> reiniciar(this)
            // Renunciar deja la unidad sin gestionar: volver a ponerla exige el
            // cable y `tools/kiosco.sh poner`.
            "renunciar" -> { soltarPantalla(this); renunciar(this) }
        }

        intent.getLongExtra("hora", 0L).takeIf { it > 0L }?.let { ajustarHora(this, it) }
    }
}
