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
    }

    companion object {
        lateinit var context: Context
            private set
    }
}
