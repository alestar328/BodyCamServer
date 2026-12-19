package com.falconone.bodycamserver

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Lógica del teclado de login (transport.md §4.6), sin Android: paso 1 la placa,
 * paso 2 el PIN de 6 dígitos (en puntos). «⌫» borra; con el campo vacío vuelve
 * atrás (del PIN a la placa) o cierra (en la placa). «OK» avanza o envía.
 */
class TecladoLogin {
    enum class Paso { PLACA, PIN }
    enum class Accion { NADA, ENVIAR, CERRAR }

    var paso = Paso.PLACA
        private set
    var placa = ""
        private set
    var pin = ""
        private set

    fun pulsar(tecla: Char): Accion {
        when (tecla) {
            in '0'..'9' -> when (paso) {
                Paso.PLACA -> if (placa.length < MAX_PLACA) placa += tecla
                Paso.PIN -> if (pin.length < LARGO_PIN) pin += tecla
            }
            BORRAR -> when {
                paso == Paso.PIN && pin.isNotEmpty() -> pin = pin.dropLast(1)
                paso == Paso.PIN -> paso = Paso.PLACA
                placa.isNotEmpty() -> placa = placa.dropLast(1)
                else -> return Accion.CERRAR
            }
            OK -> when (paso) {
                Paso.PLACA -> if (placa.isNotEmpty()) paso = Paso.PIN
                Paso.PIN -> if (pin.length == LARGO_PIN) return Accion.ENVIAR
            }
        }
        return Accion.NADA
    }

    /** Tras un fallo: el PIN se teclea de nuevo, la placa se conserva. */
    fun limpiarPin() { pin = "" }

    /** Lo que se ve arriba: la placa tal cual, el PIN en puntos. */
    fun pantalla(): String = when (paso) {
        Paso.PLACA -> tx(R.string.log_placa, placa)
        Paso.PIN -> "PIN: " + "●".repeat(pin.length) + "○".repeat(LARGO_PIN - pin.length)
    }

    companion object {
        const val BORRAR = '⌫'
        const val OK = '✓'
        const val LARGO_PIN = 6
        const val MAX_PLACA = 12
        val TECLAS = listOf("123", "456", "789", "${BORRAR}0$OK")
    }
}

/**
 * Pantalla «Sign in» de la W1 (transport.md §4.6): teclado numérico 3×4 a pantalla
 * completa, para guantes. Con sesión, enseña el agente y «Sign out».
 *
 * La pantalla de la W1 mide ~3 cm (unos 190 dp de lado): 12 teclas de 64 dp no caben.
 * Cada tecla ocupa todo lo que da el panel (~60 × 38 dp) y sin márgenes muertos.
 *
 * Se cierra sola si empieza una grabación o sale la pregunta «Send to the server?»,
 * para no taparla, y tras [INACTIVIDAD_MS] sin tocar nada. Los botones físicos de
 * grabar y SOS van por el broadcast del firmware (BtServerService) y funcionan igual.
 */
class LoginActivity : ComponentActivity() {

    private val teclado = TecladoLogin()
    private var cabecera by mutableStateOf(teclado.pantalla())
    private var mensaje by mutableStateOf<String?>(null)
    private var ocupado by mutableStateOf(false)
    private var ultimoToque = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())

    private val vigilante = object : Runnable {
        override fun run() {
            val tapar = RecordingActivity.isRecording || RecordingActivity.isAwaitingUploadAnswer
            val inactiva = !ocupado && SystemClock.elapsedRealtime() - ultimoToque > INACTIVIDAD_MS
            if (tapar || inactiva) { finish(); return }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        goImmersive()
        mensaje = SesionW1.avisoCierre
        setContent {
            Rotated(OVERLAY_ROTATION_DEGREES) {
                val propia = SesionW1.activa
                if (propia != null) Cuenta(propia.oficial) else Teclado()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ultimoToque = SystemClock.elapsedRealtime()
        handler.post(vigilante)
    }

    override fun onPause() {
        handler.removeCallbacks(vigilante)
        super.onPause()
    }

    private fun tocar(tecla: Char) {
        if (ocupado) return
        ultimoToque = SystemClock.elapsedRealtime()
        mensaje = null
        when (teclado.pulsar(tecla)) {
            TecladoLogin.Accion.CERRAR -> { finish(); return }
            TecladoLogin.Accion.ENVIAR -> enviar()
            TecladoLogin.Accion.NADA -> Unit
        }
        cabecera = teclado.pantalla()
    }

    private fun enviar() {
        ocupado = true
        mensaje = tx(R.string.log_entrando)
        val placa = teclado.placa
        val pin = teclado.pin
        val app = applicationContext
        Thread {
            val r = SesionW1.entrar(app, placa, pin)
            runOnUiThread {
                ocupado = false
                ultimoToque = SystemClock.elapsedRealtime()
                when (r) {
                    is SesionW1.Resultado.Ok -> {
                        // Lo pendiente sale ya con el token propio.
                        UploadService.resumePending(app)
                        // Agora con la sesión propia: sin teléfono, el SOS no tendría vídeo (§2.8).
                        AgoraDesdeNexus.pedir(app)
                        finish()
                    }
                    is SesionW1.Resultado.Error -> {
                        mensaje = r.texto
                        teclado.limpiarPin()
                        cabecera = teclado.pantalla()
                    }
                }
            }
        }.start()
    }

    private fun salir() {
        ocupado = true
        Thread {
            SesionW1.salir()
            runOnUiThread { ocupado = false; finish() }
        }.start()
    }

    // ── UI ────────────────────────────────────────────────────────────────────

    @Composable
    private fun Teclado() {
        Column(Modifier.fillMaxSize().background(FONDO).padding(2.dp)) {
            Text(
                text = mensaje ?: cabecera,
                color = if (mensaje != null && !ocupado) AVISO else Color.White,
                fontSize = CABECERA_TEXTO.asFixedSp(),
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().height(CABECERA_ALTO).padding(horizontal = 2.dp),
            )
            for (fila in TecladoLogin.TECLAS) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    for (t in fila) {
                        Tecla(t, Modifier.weight(1f))
                    }
                }
            }
        }
    }

    @Composable
    private fun Tecla(t: Char, modifier: Modifier) {
        val fondo = when (t) {
            TecladoLogin.OK -> VERDE
            TecladoLogin.BORRAR -> GRIS
            else -> TECLA
        }
        Box(
            modifier = modifier.fillMaxHeight().padding(1.dp)
                .background(fondo, RoundedCornerShape(6.dp))
                .clickable { tocar(t) },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (t == TecladoLogin.OK) "OK" else t.toString(),
                color = Color.White,
                fontSize = TECLA_TEXTO.asFixedSp(),
                fontWeight = FontWeight.Bold,
            )
        }
    }

    @Composable
    private fun Cuenta(oficial: Officer) {
        Column(
            Modifier.fillMaxSize().background(FONDO).padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(oficial.name, color = Color.White, fontSize = 20.dp.asFixedSp(), fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${oficial.rank} · #${oficial.badge}", color = Color.LightGray, fontSize = 16.dp.asFixedSp(),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier.fillMaxWidth().height(BOTON_ALTO).background(ROJO, RoundedCornerShape(8.dp))
                    .clickable { if (!ocupado) salir() },
                contentAlignment = Alignment.Center,
            ) {
                Text(if (ocupado) "…" else tx(R.string.log_cerrar_sesion), color = Color.White, fontSize = 24.dp.asFixedSp(),
                    fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier.fillMaxWidth().height(BOTON_ALTO).background(GRIS, RoundedCornerShape(8.dp))
                    .clickable { finish() },
                contentAlignment = Alignment.Center,
            ) {
                Text(tx(R.string.log_atras), color = Color.White, fontSize = 24.dp.asFixedSp(), fontWeight = FontWeight.Bold)
            }
        }
    }

    companion object {
        const val INACTIVIDAD_MS = 60_000L

        fun abrir(context: Context) {
            context.startActivity(
                Intent(context, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }

        private val FONDO = Color(0xFF12121C)
        private val TECLA = Color(0xFF2C3446)
        private val GRIS = Color(0xFF5A5A5A)
        private val VERDE = Color(0xFF2E7D32)
        private val ROJO = Color(0xFFC0392B)
        private val AVISO = Color(0xFFF0A500)
        private val CABECERA_ALTO = 36.dp
        private val CABECERA_TEXTO = 15.dp
        private val TECLA_TEXTO = 26.dp
        private val BOTON_ALTO = 56.dp
    }
}
