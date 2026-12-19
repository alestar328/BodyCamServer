package com.falconone.bodycamserver

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

/**
 * Todo lo que se pinta **encima** del preview de cámara durante la grabación: el
 * contador, la capa de reposo y la pregunta de envío.
 *
 * Vive aparte de [RecordingActivity] a propósito. La activity se queda con la
 * cámara (Camera2, MediaRecorder, el `TextureView` del que se alimenta el monitor
 * remoto), que no gana nada en Compose; el overlay es UI pura y sí gana: los
 * `@Preview` del final permiten ajustar la pregunta sin desplegar en la unidad,
 * que es lo que antes obligaba a compilar e instalar por cada cambio de tamaño.
 *
 * ## El giro
 *
 * Desde el 9-dic las activities van en `nosensor` y [OVERLAY_ROTATION_DEGREES]
 * vale 0: la pantalla se lee igual que el sistema y la barra de la W1 no se tumba.
 * Antes iban en landscape y todo se compensaba con −90°; lo que sigue explica
 * aquel montaje, que se conserva por si un modelo lo necesitara.
 *
 * Estas vistas se dibujan con la orientación que reporta el sistema, que en esta
 * unidad no coincidía con cómo se lee la pantalla. El preview de cámara ya lo
 * compensa por su lado con una `Matrix` (`applyPreviewTransform`), pero eso solo
 * afecta al `TextureView`, no a lo que va encima.
 *
 * `Modifier.rotate` gira sin cambiar las medidas del layout, igual que
 * `View.setRotation`, así que la capa se mide con **ancho y alto intercambiados**
 * y se centra: ya rotada, cubre la pantalla exacta. Compose invierte la matriz
 * para el táctil, de modo que Yes/No se pulsan donde se ven.
 */
const val OVERLAY_ROTATION_DEGREES = 0f

/**
 * Pregunta de envío en curso. [label] es lo que se enseña bajo la pregunta —
 * hoy, el id del incidente recién cerrado. [secondsLeft] es la cuenta atrás
 * hasta el "No" por defecto.
 */
data class PromptState(
    val label: String,
    val secondsLeft: Int,
)

/**
 * @param elapsed texto del contador, o null si no se muestra (parado o en reposo).
 * @param covered capa de reposo puesta. No apaga el panel — Android no lo permite
 *   sin permisos de administrador de dispositivo, y por esa vía el despertar
 *   pasaría por la pantalla de bloqueo, que es justo lo que no queremos aquí.
 * @param prompt pregunta de envío, o null.
 * @param aviso algo que no se pudo guardar y el agente tiene que saber, o null.
 */
data class OverlayState(
    val elapsed: String? = null,
    val covered: Boolean = false,
    val prompt: PromptState? = null,
    val aviso: String? = null,
    /** Carga en %, junto al contador (TOR línea 21, 2026-12-02); null si no se sabe. */
    val bateria: Int? = null,
)

/** Por debajo de esto el % se pinta en rojo: el agente tiene que verlo. */
internal const val BATERIA_BAJA = 20

/** Texto de la batería bajo el contador, o null si el valor no es válido. */
internal fun textoBateria(porcentaje: Int?): String? =
    porcentaje?.takeIf { it in 0..100 }?.let { "BAT $it%" }

// ── Medidas ───────────────────────────────────────────────────────────────────
// El panel de la unidad mide ~3 cm de lado. Como es cuadrado, el giro no cambia
// las dimensiones disponibles: se diseña para el mismo cuadrado que MainActivity.

private val ELAPSED_TEXT_SIZE  = 30.dp
private val OFFICER_TEXT_SIZE  = 16.dp
private val QUESTION_TEXT_SIZE = 35.dp
private val FILENAME_TEXT_SIZE = 25.dp
private val ANSWER_TEXT_SIZE   = 20.dp
private val HINT_TEXT_SIZE     = 20.dp
private val LOGIN_BADGE_TEXT_SIZE = 24.dp
private val ANSWER_HEIGHT      = 40.dp
private val PROMPT_PADDING     = 10.dp

private val REC_RED      = Color(0xFFFF5555)
private val SCRIM        = Color(0xE6000000)
private val ANSWER_YES   = Color(0xFF2E7D32)
private val ANSWER_NO    = Color(0xFF5A5A5A)
private val FILENAME_GREY = Color(0xFF888888)
private val HINT_GREY     = Color(0xFFAAAAAA)

/** Texto medido en dp: inmune al ajuste de tamaño de fuente del sistema. */
@Composable
internal fun Dp.asFixedSp(): TextUnit = with(LocalDensity.current) { this@asFixedSp.toSp() }

// ── UI ────────────────────────────────────────────────────────────────────────

/**
 * @param panel si no es null, se dibuja el panel de control encima del preview.
 *   Se usa en ARMED: con el buffer armado esta pantalla tapa a MainActivity
 *   durante todo el servicio, y el SOS y el estado del enlace tienen que seguir
 *   a la vista. Es el mismo [ControlPanel] de MainActivity, girado como el resto
 *   del overlay.
 * @param rotationDegrees expuesto solo para los `@Preview`: pasando 0 se ve el
 *   contenido derecho, como lo lee el agente, en vez de girado como queda en el
 *   framebuffer. En la app siempre va con el valor por defecto.
 */
@Composable
fun RecordingOverlay(
    state: OverlayState,
    onAnswer: (Boolean) -> Unit,
    panel: PanelState? = null,
    onSos: () -> Unit = {},
    /** «SIGN IN» o el agente con sesión propia (transport.md §4.6). */
    onCuenta: () -> Unit = {},
    // El agente atado ahora mismo (AgenteDeServicio): en pantalla se ve a quién sirve
    // la cámara en este instante, no a quién se atribuye el incidente en curso.
    officer: Officer = AgenteDeServicio.oficial(),
    /** Código del login en pantalla (SesionLogin), o null. */
    codigoLogin: String? = null,
    /**
     * Botones en pantalla con deslizamiento (CarruselBotones, 12-dic). Si no es null,
     * sustituye al panel de buffer y al contador mientras no haya pregunta, aviso ni
     * código de login en pantalla.
     */
    carrusel: (@Composable () -> Unit)? = null,
    rotationDegrees: Float = OVERLAY_ROTATION_DEGREES,
) {
    Box(Modifier.fillMaxSize()) {
        val conCarrusel = carrusel != null && state.prompt == null && state.aviso == null &&
            panel?.codigoLogin == null && codigoLogin == null
        if (conCarrusel) {
            Rotated(rotationDegrees) { carrusel!!() }
        } else {
        // Orden = profundidad: panel de buffer al fondo, contador y capa de
        // reposo encima, y la pregunta por encima de todo.
        if (panel != null && state.prompt == null && state.aviso == null) {
            Rotated(rotationDegrees) {
                ControlPanel(state = panel, onSos = onSos, onCuenta = onCuenta)
            }
        }

        state.elapsed?.let { text ->
            Rotated(rotationDegrees) {
                Column(Modifier.align(Alignment.TopStart).padding(10.dp)) {
                    ElapsedBadge(text)
                    // En su propia línea: junto al contador no cabe en los ~3 cm del panel.
                    textoBateria(state.bateria)?.let { BatteryBadge(it, state.bateria!! < BATERIA_BAJA) }
                    OfficerBadge(officer)
                    // Grabando no hay panel: el código del login va aquí (TOR 124/150),
                    // para que un agente que reconecta pueda hacerlo sin parar.
                    if (codigoLogin != null && state.prompt == null && state.aviso == null) {
                        Text(
                            text = "LOGIN ${textoCodigoLogin(codigoLogin)}",
                            color = Color(0xFF2ECC71),
                            fontSize = LOGIN_BADGE_TEXT_SIZE.asFixedSp(),
                            fontWeight = FontWeight.Bold,
                            style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 6f)),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        } // fin del modo sin carrusel

        if (state.covered) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        }

        state.aviso?.let { texto ->
            Rotated(rotationDegrees) {
                Aviso(texto)
            }
        }

        state.prompt?.let { prompt ->
            Rotated(rotationDegrees) {
                UploadPrompt(prompt, onAnswer)
            }
        }
    }
}

/**
 * Capa a pantalla completa girada, medida con las dimensiones **intercambiadas**:
 * ya rotada 90°, una caja de `alto × ancho` cubre exactamente un contenedor de
 * `ancho × alto`.
 *
 * `requiredSize` y no `size`: `size` respeta las constraints del padre, así que
 * la dimensión que excede al contenedor se recorta y la capa acaba cuadrada en
 * vez de traspuesta — se veían franjas sin cubrir a los lados del eje largo.
 * `requiredSize` ignora las constraints entrantes y deja que el hijo desborde,
 * que es justo lo que hace falta aquí.
 *
 * No es privada: [MainActivity] envuelve con ella su propio contenido. El giro de
 * esta unidad es uno solo y tiene que aplicarse igual en las dos pantallas.
 */
@Composable
internal fun Rotated(rotationDegrees: Float, content: @Composable BoxScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Solo con un cuarto de vuelta se intercambian ancho y alto.
        val cuarto = ((rotationDegrees % 180f) + 180f) % 180f == 90f
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .requiredSize(
                    width = if (cuarto) maxHeight else maxWidth,
                    height = if (cuarto) maxWidth else maxHeight,
                )
                .rotate(rotationDegrees),
            content = content,
        )
    }
}

@Composable
private fun ElapsedBadge(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = REC_RED,
        fontSize = ELAPSED_TEXT_SIZE.asFixedSp(),
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        // Sombra para que se lea sobre cualquier escena que esté grabando.
        style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 6f)),
        modifier = modifier,
    )
}

@Composable
private fun BatteryBadge(text: String, baja: Boolean) {
    Text(
        text = text,
        color = if (baja) REC_RED else Color.White,
        fontSize = OFFICER_TEXT_SIZE.asFixedSp(),
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        style = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 6f)),
    )
}

/**
 * Identidad del oficial bajo el contador. Solo mientras se graba: es contexto
 * de la evidencia en curso, no decoración del panel.
 *
 * OJO: esto se pinta en la PANTALLA, no queda grabado dentro del MP4 — la
 * cámara escribe directa al encoder sin pasar por esta UI. La identidad que
 * acompaña de verdad a la evidencia va en el manifest.json del incidente.
 */
@Composable
private fun OfficerBadge(officer: Officer) {
    val shadow = TextStyle(shadow = Shadow(color = Color.Black, blurRadius = 6f))
    Column {
        Text(
            text = tx(R.string.rec_agente, officer.name),
            color = Color.White,
            fontSize = OFFICER_TEXT_SIZE.asFixedSp(),
            fontWeight = FontWeight.Bold,
            style = shadow,
        )
        Text(
            text = tx(R.string.rec_rango, officer.rank),
            color = Color.White,
            fontSize = OFFICER_TEXT_SIZE.asFixedSp(),
            style = shadow,
        )
        Text(
            text = tx(R.string.rec_placa, officer.badge),
            color = Color.White,
            fontSize = OFFICER_TEXT_SIZE.asFixedSp(),
            style = shadow,
        )
    }
}

/**
 * "Send to the server?".
 *
 * El fichero se queda en la unidad en los dos casos: la respuesta decide la
 * subida, nunca si se guarda. Sin respuesta **no** se sube, y no al revés: subir
 * es la irreversible de las dos, y el vídeo sigue en la unidad para mandarlo
 * luego desde el teléfono.
 */
@Composable
private fun UploadPrompt(state: PromptState, onAnswer: (Boolean) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SCRIM)
            .padding(PROMPT_PADDING),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = tx(R.string.rec_enviar),
            color = Color.White,
            fontSize = QUESTION_TEXT_SIZE.asFixedSp(),
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = state.label,
            color = FILENAME_GREY,
            fontSize = FILENAME_TEXT_SIZE.asFixedSp(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth()) {
            AnswerButton(tx(R.string.rec_si), ANSWER_YES, Modifier.weight(1f)) { onAnswer(true) }
            Spacer(Modifier.width(8.dp))
            AnswerButton(tx(R.string.rec_no), ANSWER_NO, Modifier.weight(1f)) { onAnswer(false) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = tx(R.string.rec_sin_respuesta, state.secondsLeft),
            color = HINT_GREY,
            fontSize = HINT_TEXT_SIZE.asFixedSp(),
        )
    }
}

/** Sin botones: se quita con un toque en cualquier sitio. */
@Composable
private fun Aviso(texto: String) {
    Box(
        Modifier.fillMaxSize().background(SCRIM).padding(PROMPT_PADDING),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = texto,
            color = Color.White,
            fontSize = FILENAME_TEXT_SIZE.asFixedSp(),
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AnswerButton(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(ANSWER_HEIGHT)
            .background(color, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = ANSWER_TEXT_SIZE.asFixedSp(),
            fontWeight = FontWeight.Bold,
        )
    }
}

// ── Previews ──────────────────────────────────────────────────────────────────
// Al tamaño real del panel (~3 cm). Los tres primeros van sin girar, que es como
// lo lee el agente; el último lleva el giro real para comprobar que, ya rotado,
// sigue cabiendo.

private const val PANEL_DP = 190

@Preview(name = "1 · Pregunta de envío", widthDp = PANEL_DP, heightDp = PANEL_DP)
@Composable
private fun PreviewPrompt() = RecordingOverlay(
    state = OverlayState(prompt = PromptState("INC_20260823_181500", 30)),
    onAnswer = {},
    rotationDegrees = 0f,
)

@Preview(name = "2 · Pregunta a punto de vencer", widthDp = PANEL_DP, heightDp = PANEL_DP)
@Composable
private fun PreviewPromptExpiring() = RecordingOverlay(
    state = OverlayState(prompt = PromptState("INC_20260823_181500", 3)),
    onAnswer = {},
    rotationDegrees = 0f,
)

@Preview(name = "3 · Grabando", widthDp = PANEL_DP, heightDp = PANEL_DP)
@Composable
private fun PreviewRecording() = RecordingOverlay(
    state = OverlayState(elapsed = "● REC  00:12:34", bateria = 64),
    onAnswer = {},
    rotationDegrees = 0f,
)

@Preview(name = "4 · Pregunta girada (framebuffer real)", widthDp = PANEL_DP, heightDp = PANEL_DP)
@Composable
private fun PreviewPromptRotated() = RecordingOverlay(
    state = OverlayState(prompt = PromptState("INC_20260823_181500", 30)),
    onAnswer = {},
)

@Preview(name = "5 · En buffer (panel sobre el anillo)", widthDp = PANEL_DP, heightDp = PANEL_DP)
@Composable
private fun PreviewArmedPanel() = RecordingOverlay(
    state = OverlayState(),
    onAnswer = {},
    panel = PanelState(link = Link.WAITING, armed = true),
    rotationDegrees = 0f,
)
