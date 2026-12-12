package com.falconone.bodycamserver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Arranca el servidor automáticamente cuando la bodycam enciende
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Tras una actualización silenciosa (device owner, TOR 128) el proceso muere
        // y nadie lo levanta: aquí vuelven el servidor y la pantalla (que reaplica
        // las políticas y el anclaje).
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            context.startForegroundService(Intent(context, BtServerService::class.java))
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            UploadService.resumePending(context)
            CierreIncidente.reanudar(context)
            return
        }
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Red de seguridad del apagado seco: si la unidad se quedó sin batería o
            // la mataron sin darle tiempo a ApagadoReceiver, los nodos sysfs siguen
            // encendidos desde antes. La unidad arranca siempre a oscuras.
            HardwareController.apagarTodo()
            context.startForegroundService(Intent(context, BtServerService::class.java))
            // Un corte de red o un apagado deja subidas a medias. Aquí es donde se
            // retoman: UploadSessions recuerda el offset, esto vuelve a intentarlo.
            UploadService.resumePending(context)
            // Los cierres que el apagado dejó a medias.
            CierreIncidente.reanudar(context)
            // Y las transcripciones que el apagado cortó (solo las marcadas pendientes).
            Transcriber.resumePending(context)
            // Copia cifrada de los ficheros del modelo anterior (sin borrarlos).
            LegacyEvidence.sealPending()
        }
    }
}
