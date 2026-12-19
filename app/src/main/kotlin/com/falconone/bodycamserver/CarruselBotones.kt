package com.falconone.bodycamserver

import android.app.Activity
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.composed
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Botones en pantalla con deslizamiento horizontal (pedido del 12-dic): una página por
 * función, con su icono y su etiqueta. Tocar la activa.
 *
 * Grabar y SOS hacen EXACTAMENTE lo mismo que los botones físicos, por el mismo camino
 * (BtServerService.botonEnPantalla). El SOS pide mantener [SOS_MANTENER_MS] con un
 * anillo de progreso: un roce con el uniforme no debe lanzarlo. El PTT es mantener
 * para hablar, como un walkie.
 *
 * Se ve en reposo (anillo armado) y grabando; grabando, la primera página es «STOP».
 */
enum class Pagina { GRABAR, SOS, PTT, LINTERNA, IR, BLUETOOTH, WIFI, SESION }

/** El orden de las páginas. Grabar va primero: es lo que más se usa. */
internal val PAGINAS = Pagina.values().toList()

internal const val SOS_MANTENER_MS = 2_000

data class EstadoCarrusel(
    val grabando: Boolean = false,
    /** Tiempo de grabación ya en texto («00:42»), o null. */
    val elapsed: String? = null,
    val sos: Boolean = false,
    val sosConectando: Boolean = false,
    val ptt: Boolean = false,
    val linterna: Boolean = false,
    /** null = automático. */
    val ir: Boolean? = null,
    val bluetooth: Boolean = false,
    val telefono: String? = null,
    val wifi: Boolean = false,
    val red: String? = null,
    /** Buscando un QR de red wifi con la cámara. */
    val escaneandoQr: Boolean = false,
    /** El agente con sesión (propia o del teléfono), o null. */
    val agente: String? = null,
    /** Su placa (badge), o null sin sesión. */
    val placa: String? = null,
    /** Hora de la unidad («14:32»), para la línea del agente. */
    val hora: String? = null,
    val bateria: Int? = null,
    /** Mensaje breve tras una acción (p. ej. «no disponible»), o null. */
    val mensaje: String? = null,
) {
    companion object {
        /** Lee el estado de la unidad. Barato: se llama cada segundo. */
        fun leer(activity: Activity, elapsed: String?, mensaje: String?): EstadoCarrusel {
            val oficial = AgenteDeServicio.oficial()
            return EstadoCarrusel(
                grabando = RecordingActivity.isRecording,
                elapsed = elapsed,
                sos = LivestreamService.sosActivo || LivestreamService.isStreaming,
                ptt = LivestreamService.isMicEnabled && !LivestreamService.sosActivo,
                linterna = TorchController.isOn,
                ir = ModoNoche.irForzado,
                bluetooth = RadiosUnidad.bluetoothEncendido(),
                telefono = BtServerService.connectedClient?.substringBefore(" ("),
                wifi = RadiosUnidad.wifiEncendido(activity),
                red = RadiosUnidad.redActual(activity),
                escaneandoQr = EscanerQrWifi.activo,
                agente = oficial.takeIf { it !== SinAgente }?.name,
                placa = oficial.takeIf { it !== SinAgente }?.badge,
                hora = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date()),
                bateria = Bateria.nivel.takeIf { it in 0..100 },
                mensaje = mensaje,
            )
        }
    }
}

/** Lo que hace cada página. [avisar] enseña un mensaje breve en la página. */
class AccionesCarrusel(private val activity: Activity, private val avisar: (String) -> Unit) {
    fun grabar() = BtServerService.botonEnPantalla(KeyEvent.KEYCODE_F4)
    fun sos() = BtServerService.botonEnPantalla(KeyEvent.KEYCODE_F3)
    fun ptt(hablar: Boolean) = BtServerService.pttEnPantalla(hablar)
    fun linterna() {
        // Camera1: con la cámara armada no se puede (TorchController). Igual que el botón.
        if (!TorchController.isOn && RecordingActivity.isHoldingCamera) {
            avisar(tx(R.string.car_no_con_camara)); return
        }
        Thread {
            val estaba = TorchController.isOn
            val ahora = TorchController.toggle()
            if (!estaba && !ahora) avisar(tx(R.string.car_linterna_no))
        }.start()
    }
    fun ir() { ModoNoche.ciclarIr() }
    fun bluetooth() { if (!RadiosUnidad.conmutarBluetooth()) avisar(tx(R.string.car_bt_no)) }
    fun wifi() { if (!RadiosUnidad.conmutarWifi(activity)) avisar(tx(R.string.car_wifi_no)) }
    /** La franja de la página WIFI: siguiente red guardada; tras la última, leer un QR. */
    fun siguienteRed() {
        if (EscanerQrWifi.activo) { EscanerQrWifi.cancelar(); return }
        Thread {
            val red = RadiosUnidad.siguienteRed(activity)
            if (red != null) avisar(tx(R.string.car_conectando, red)) else escanearQr()
        }.start()
    }

    private fun escanearQr() = EscanerQrWifi.escanear(activity) { fin ->
        avisar(textoQr(fin))
    }
    fun sesion() = LoginActivity.abrir(activity)
}

// ── Textos (puros, para los tests) ────────────────────────────────────────────

internal fun textoIr(ir: Boolean?): String = when (ir) { null -> tx(R.string.et_auto); true -> tx(R.string.et_on); false -> tx(R.string.et_off) }
internal fun textoOnOff(on: Boolean): String = if (on) tx(R.string.et_on) else tx(R.string.et_off)

internal fun textoQr(fin: EscanerQrWifi.Fin): String = when (fin) {
    is EscanerQrWifi.Fin.Guardada -> tx(R.string.car_qr_guardada, fin.ssid)
    is EscanerQrWifi.Fin.Fallo -> tx(R.string.car_qr_fallo, fin.ssid)
    EscanerQrWifi.Fin.NoEsWifi -> tx(R.string.car_qr_no_wifi)
    EscanerQrWifi.Fin.SinCamara -> tx(R.string.car_qr_sin_camara)
    EscanerQrWifi.Fin.Agotado -> tx(R.string.car_qr_agotado)
    EscanerQrWifi.Fin.Cancelado -> tx(R.string.car_qr_cancelado)
}

/** El texto de la franja de la página WIFI. */
internal fun textoFranjaWifi(e: EstadoCarrusel): String = when {
    e.escaneandoQr -> tx(R.string.car_franja_escaneando)
    e.mensaje != null -> e.mensaje
    e.red != null -> "${e.red}  ›"
    e.wifi -> tx(R.string.car_franja_anadir)
    else -> tx(R.string.car_franja_apagado)
}

// ── UI ────────────────────────────────────────────────────────────────────────

private val FONDO = Color(0xFF12121C)
private val ROJO = Color(0xFFC0392B)
private val ROJO_OSCURO = Color(0xFF6E1F18)
private val VERDE = Color(0xFF2ECC71)
private val GRIS = Color(0xFF8A8A8A)
private val AZUL = Color(0xFF1565C0)
private val AMBAR = Color(0xFFF0A500)
private val ICONO = 64.dp
private val ETIQUETA = 24.dp
private val DETALLE = 22.dp   // 22 por petición del usuario (13-dic); antes 15
private val BARRA = 15.dp
/** La batería, más grande que el resto de la barra (pedido el 13-dic: 18 y luego 22). */
private val BATERIA = 22.dp
/** Su margen izquierdo: los 10,8 dp de la primera versión más 9 dp (13-dic). */
private val BATERIA_MARGEN = 19.8.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CarruselBotones(estado: EstadoCarrusel, acciones: AccionesCarrusel?) {
    val pager = rememberPagerState(pageCount = { PAGINAS.size })
    // Al empezar o parar de grabar, a la primera página: «STOP» a mano.
    LaunchedEffect(estado.grabando) { pager.scrollToPage(0) }
    // Se lee al tocar, no al componer: un toque con la página a medio pasar es un
    // deslizamiento, no una pulsación.
    val quieto = { carruselQuieto(pager.isScrollInProgress, pager.currentPageOffsetFraction) }
    Column(Modifier.fillMaxSize().background(FONDO).padding(4.dp)) {
        BarraSuperior(estado)
        BarraAgente(estado)
        HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().weight(1f)) { i ->
            PaginaDelCarrusel(PAGINAS[i], estado, acciones, quieto)
        }
        Puntos(PAGINAS.size, pager.currentPage)
    }
}

@Composable
private fun BarraSuperior(e: EstadoCarrusel) {
    Row(Modifier.fillMaxWidth().height(26.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            e.bateria?.let { "BAT $it%" }.orEmpty(),
            color = if ((e.bateria ?: 100) < BATERIA_BAJA) ROJO else GRIS,
            fontSize = BATERIA.asFixedSp(), fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = BATERIA_MARGEN),
        )
        Spacer(Modifier.weight(1f))
        if (e.grabando) Text("● ${e.elapsed.orEmpty()}", color = ROJO, fontSize = BARRA.asFixedSp(), fontWeight = FontWeight.Bold)
        else Text(if (e.telefono != null) tx(R.string.et_telefono) else "", color = VERDE, fontSize = BARRA.asFixedSp(), fontWeight = FontWeight.Bold)
    }
}

/**
 * Quién tiene la sesión, siempre a la vista (decisión del usuario, 13-dic): nombre,
 * placa y hora, o «No session initialized». Así nadie graba sin darse cuenta a
 * nombre del turno anterior.
 */
@Composable
private fun BarraAgente(e: EstadoCarrusel) {
    Text(
        lineaAgente(e.agente, e.placa, e.hora),
        color = if (e.agente != null) VERDE else AMBAR,
        // 25 por decisión del usuario (13-dic), sabiendo que en la W1 ocupa dos líneas
        // y quita sitio a las páginas; el alto lo da el texto.
        fontSize = 25.dp.asFixedSp(), fontWeight = FontWeight.Bold, lineHeight = 26.dp.asFixedSp(),
        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

internal val SIN_SESION: String get() = tx(R.string.car_sin_sesion)

internal fun lineaAgente(agente: String?, placa: String?, hora: String?): String =
    if (agente == null) SIN_SESION
    else listOfNotNull(agente, placa?.takeIf { it.isNotBlank() }, hora).joinToString(" · ")

@Composable
private fun Puntos(n: Int, actual: Int) {
    Row(Modifier.fillMaxWidth().height(12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        repeat(n) { i ->
            Box(Modifier.padding(horizontal = 3.dp).size(if (i == actual) 8.dp else 5.dp)
                .background(if (i == actual) Color.White else GRIS, CircleShape))
        }
    }
}

@Composable
private fun PaginaDelCarrusel(p: Pagina, e: EstadoCarrusel, a: AccionesCarrusel?, quieto: () -> Boolean) {
    when (p) {
        Pagina.GRABAR -> Tocable(a?.let { it::grabar }, quieto) {
            Canvas(Modifier.size(ICONO)) {
                if (e.grabando) drawRect(ROJO, topLeft = Offset(size.width * 0.2f, size.height * 0.2f), size = Size(size.width * 0.6f, size.height * 0.6f))
                else drawCircle(ROJO, radius = size.minDimension * 0.4f)
            }
            Etiqueta(if (e.grabando) tx(R.string.et_stop) else tx(R.string.et_rec), if (e.grabando) ROJO else Color.White)
            Detalle(e.mensaje ?: if (e.grabando) tx(R.string.car_toca_parar) else tx(R.string.car_toca_grabar))
        }
        Pagina.SOS -> MantenerSos(e, a, quieto)
        Pagina.PTT -> MantenerPtt(e, a, quieto)
        Pagina.LINTERNA -> Tocable(a?.let { it::linterna }, quieto) {
            Icono(R.drawable.ic_linterna, if (e.linterna) AMBAR else Color.White)
            Etiqueta(tx(R.string.et_luz, textoOnOff(e.linterna)))
            Detalle(e.mensaje ?: tx(R.string.car_toca_cambiar))
        }
        Pagina.IR -> Tocable(a?.let { it::ir }, quieto) {
            Icono(R.drawable.ic_noche, if (e.ir == true) AMBAR else Color.White)
            Etiqueta("IR ${textoIr(e.ir)}")
            Detalle(e.mensaje ?: tx(R.string.car_ir_ciclo))
        }
        Pagina.BLUETOOTH -> Tocable(a?.let { it::bluetooth }, quieto) {
            Icono(R.drawable.ic_bluetooth, if (e.bluetooth) AZUL else GRIS)
            Etiqueta("BT ${textoOnOff(e.bluetooth)}")
            Detalle(e.mensaje ?: e.telefono ?: if (e.bluetooth) tx(R.string.car_sin_telefono) else tx(R.string.car_toca_encender))
        }
        Pagina.WIFI -> Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.fillMaxWidth().weight(1f).tocar(a != null, quieto) { a?.wifi() },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icono(R.drawable.ic_wifi, if (e.wifi) VERDE else GRIS)
                Etiqueta("WIFI ${textoOnOff(e.wifi)}")
            }
            // La franja de abajo cambia de red y, tras la última, lee un QR; el resto enciende o apaga.
            Box(Modifier.fillMaxWidth().height(34.dp).background(Color(0xFF2C3446), RoundedCornerShape(6.dp))
                .tocar(a != null && e.wifi, quieto) { a?.siguienteRed() }, contentAlignment = Alignment.Center) {
                Detalle(textoFranjaWifi(e))
            }
        }
        Pagina.SESION -> Tocable(a?.let { it::sesion }, quieto) {
            Icono(R.drawable.ic_persona, if (e.agente != null) VERDE else Color.White)
            Etiqueta(if (e.agente != null) tx(R.string.et_sesion_iniciada) else tx(R.string.et_iniciar_sesion), if (e.agente != null) VERDE else Color.White)
            Detalle(e.agente ?: tx(R.string.car_placa_y_pin))
        }
    }
}

@Composable
private fun Tocable(onClick: (() -> Unit)?, quieto: () -> Boolean, contenido: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().tocar(onClick != null, quieto) { onClick?.invoke() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) { contenido() }
}

/**
 * Un toque que no se confunde con un deslizamiento. `clickable` daba por buena la
 * pulsación que paraba la página a medio pasar; aquí solo vale con el carrusel
 * quieto al tocar y al soltar. Si el dedo se desplaza, el pager se queda el gesto
 * y onTap no llega.
 */
private fun Modifier.tocar(habilitado: Boolean, quieto: () -> Boolean, accion: () -> Unit): Modifier =
    if (!habilitado) this else composed {
        // Las lambdas cambian en cada refresco del carrusel (cada segundo): con ellas
        // de clave, pointerInput se reiniciaría y cortaría el toque en curso.
        val q by rememberUpdatedState(quieto)
        val hacer by rememberUpdatedState(accion)
        pointerInput(Unit) {
            var quietoAlTocar = false
            detectTapGestures(onPress = { quietoAlTocar = q() }, onTap = { if (quietoAlTocar && q()) hacer() })
        }
    }

@Composable
private fun Icono(@DrawableRes id: Int, color: Color) =
    Icon(painterResource(id), contentDescription = null, tint = color, modifier = Modifier.size(ICONO))

@Composable
private fun Etiqueta(texto: String, color: Color = Color.White) =
    Text(texto, color = color, fontSize = ETIQUETA.asFixedSp(), fontWeight = FontWeight.Bold, maxLines = 1)

@Composable
private fun Detalle(texto: String) =
    Text(texto, color = GRIS, fontSize = DETALLE.asFixedSp(), maxLines = 1, overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 4.dp))

/** SOS: mantener [SOS_MANTENER_MS] con un anillo que se llena; soltar antes lo cancela. */
@Composable
private fun MantenerSos(e: EstadoCarrusel, a: AccionesCarrusel?, quieto: () -> Boolean) {
    val progreso = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().pointerInput(a) {
            if (a == null) return@pointerInput
            detectTapGestures(onPress = {
                if (!quieto()) return@detectTapGestures
                var job: Job? = null
                job = scope.launch {
                    // Esperar a ver si es un deslizamiento antes de empezar el anillo.
                    delay(PULSACION_ARMADO_MS)
                    progreso.snapTo(0f)
                    progreso.animateTo(1f, tween(SOS_MANTENER_MS, easing = LinearEasing))
                    a.sos()
                }
                tryAwaitRelease()
                job.cancel()
                scope.launch { progreso.snapTo(0f) }
            })
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(ICONO + 12.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(if (e.sos) ROJO else ROJO_OSCURO)
                if (progreso.value > 0f) drawArc(Color.White, -90f, 360f * progreso.value, false, style = Stroke(width = 8f))
            }
            Text("SOS", color = Color.White, fontSize = 22.dp.asFixedSp(), fontWeight = FontWeight.Bold)
        }
        Etiqueta(if (e.sos) "SOS ON" else "SOS", if (e.sos) ROJO else Color.White)
        Detalle(if (e.sos) tx(R.string.car_sos_parar) else tx(R.string.car_sos_mantener))
    }
}

/** PTT: hablar mientras se mantiene, como el botón F2 de un walkie. */
@Composable
private fun MantenerPtt(e: EstadoCarrusel, a: AccionesCarrusel?, quieto: () -> Boolean) {
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize()
            .background(if (e.ptt) Color(0xFF1B5E20) else Color.Transparent, RoundedCornerShape(8.dp))
            .pointerInput(a) {
                if (a == null) return@pointerInput
                detectTapGestures(onPress = {
                    if (!quieto()) return@detectTapGestures
                    // Antes abría el micro al primer contacto, y cada swipe que pasaba
                    // por esta página emitía. Solo se habla si el dedo sigue quieto
                    // pasado [PULSACION_ARMADO_MS]; si se desplaza antes, el pager se
                    // queda el gesto, tryAwaitRelease vuelve y no se emite nada.
                    var hablando = false
                    val armar = scope.launch {
                        delay(PULSACION_ARMADO_MS)
                        hablando = true
                        a.ptt(true)
                    }
                    tryAwaitRelease()
                    armar.cancel()
                    if (hablando) a.ptt(false)
                })
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icono(R.drawable.ic_mic, if (e.ptt) VERDE else Color.White)
        Etiqueta(if (e.ptt) tx(R.string.et_hablando) else "PTT", if (e.ptt) VERDE else Color.White)
        Detalle(e.mensaje ?: tx(R.string.car_ptt_mantener))
    }
}

/**
 * Lo que hay que mantener el dedo quieto en PTT o SOS antes de que cuente. Un swipe
 * pasa el umbral de arrastre mucho antes; un walkie real también tarda en abrir.
 */
internal const val PULSACION_ARMADO_MS = 300L

/** El carrusel no se está moviendo: la página está asentada y nadie la arrastra. */
internal fun carruselQuieto(desplazando: Boolean, fraccion: Float) = !desplazando && abs(fraccion) < 0.01f

/** Marca de tiempo para dormir la pantalla grabando tras [INACTIVIDAD_GRABANDO_MS] sin tocar. */
internal const val INACTIVIDAD_GRABANDO_MS = 20_000L
internal fun hayQueDormir(grabando: Boolean, despierta: Boolean, ultimoToque: Long, ahora: Long = SystemClock.elapsedRealtime()) =
    grabando && despierta && ahora - ultimoToque > INACTIVIDAD_GRABANDO_MS

@Preview(widthDp = 190, heightDp = 190)
@Composable
private fun PreviewCarrusel() = CarruselBotones(EstadoCarrusel(bateria = 82, telefono = "Redmi"), null)

@Preview(widthDp = 190, heightDp = 190)
@Composable
private fun PreviewCarruselGrabando() = CarruselBotones(EstadoCarrusel(grabando = true, elapsed = "00:42", bateria = 15), null)
