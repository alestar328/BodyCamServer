package com.falconone.bodycamserver

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

private const val TAG = "FalconKeys"

/**
 * Captures physical button presses (F2/F3/F4) even when the screen is off
 * or our Activities are not in the foreground.
 *
 * Activation (one-time, user must do this after first install):
 *   Settings → Accessibility → FalconOne → Enable
 *
 * Button layout (YIMAO W1):
 *   F2 = PTT                  → NO se toca aquí; lo lleva BtServerService
 *   F3 = SOS                  → NO se toca aquí; lo lleva BtServerService
 *   F4 = grabar               → NO se toca aquí; lo lleva BtServerService
 *
 * Resuelto el 12-dic: aquí F3 y F4 ponían el IR y la linterna, en contra del mapa
 * de BtServerService. Ya no se consume ninguna tecla.
 */
class ButtonAccessibilityService : AccessibilityService() {

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        Log.d(TAG, "KeyEvent: ${event.keyCode}")
        return when (event.keyCode) {
            // F2 es el PTT y se atiende SOLO en el broadcast SIDE_KEY_INTENT de
            // BtServerService, que llega igual con la pantalla apagada. Si también
            // se conmutase aquí, el broadcast (que el firmware emite al SOLTAR) y
            // este onKeyEvent (que llega al PULSAR) se separarían más que los
            // 300 ms de ButtonDebounce en cualquier pulsación larga, y el micro se
            // abriría y cerraría de golpe. Se deja pasar sin consumir.
            // F3 (SOS) y F4 (grabar) los lleva SOLO el broadcast del firmware en
            // BtServerService. Hasta el 12-dic este servicio les ponía además el IR y
            // la linterna: con el servicio encendido (lo encienden los guiones de
            // aprovisionamiento), un SOS encendía el IR y grabar, la linterna. La
            // linterna y el IR están ahora en el carrusel de la pantalla.
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {}
    override fun onInterrupt() {}
}
