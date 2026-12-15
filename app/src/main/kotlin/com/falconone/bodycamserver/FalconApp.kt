package com.falconone.bodycamserver

import android.app.Application
import android.content.Context

/**
 * Arranca antes que cualquier actividad, servicio o receptor de la app. Solo sirve
 * para que los `object` que no reciben contexto (EvidenceStore) lleguen al
 * almacenamiento privado de la app.
 */
class FalconApp : Application() {

    override fun onCreate() {
        super.onCreate()
        context = applicationContext
        // TOR 114: un incidente que quedó abierto es una grabación cortada por apagado.
        FallosGrabacion.revisarAlArrancar(this)
    }

    companion object {
        lateinit var context: Context
            private set

        /** El contexto, o null si la aplicación no ha arrancado (tests sin Robolectric). */
        fun contextoSiHay(): Context? = if (::context.isInitialized) context else null
    }
}
