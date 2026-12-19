package com.falconone.bodycamserver

import android.app.admin.DevicePolicyManager
import android.os.UserManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Encargo del 12-dic: la app como device owner de la W1. */
class DeviceOwnerPoliticasTest {

    @Test fun `debug no cierra adb, release si`() {
        assertFalse(UserManager.DISALLOW_DEBUGGING_FEATURES in DeviceOwner.restriccionesPara(debug = true))
        assertTrue(UserManager.DISALLOW_DEBUGGING_FEATURES in DeviceOwner.restriccionesPara(debug = false))
    }

    @Test fun `modo seguro, fuentes desconocidas y hora bloqueados en las dos`() {
        for (debug in listOf(true, false)) {
            val r = DeviceOwner.restriccionesPara(debug)
            assertTrue(UserManager.DISALLOW_SAFE_BOOT in r)
            assertTrue(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES in r)
            assertTrue(UserManager.DISALLOW_CONFIG_DATE_TIME in r)
            assertTrue(UserManager.DISALLOW_FACTORY_RESET in r)
        }
    }

    @Test fun `nunca se bloquea la transferencia USB ni la instalacion por adb`() {
        for (debug in listOf(true, false)) {
            val r = DeviceOwner.restriccionesPara(debug)
            assertFalse(UserManager.DISALLOW_USB_FILE_TRANSFER in r)
            assertFalse(UserManager.DISALLOW_INSTALL_APPS in r)
        }
    }

    @Test fun `se conceden todos los permisos peligrosos del manifest`() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File).first { it.exists() }.readText()
        val peligrosos = setOf("CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
            "READ_PHONE_STATE", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_CONTACTS", "CALL_PHONE",
            "SEND_SMS", "READ_SMS", "BODY_SENSORS", "READ_CALENDAR", "WRITE_CALENDAR")
        val pedidos = Regex("""uses-permission\s+android:name="android\.permission\.([A-Z_]+)"""")
            .findAll(manifest).map { it.groupValues[1] }.filter { it in peligrosos }.toSet()
        assertEquals(pedidos, DeviceOwner.PERMISOS_DE_EJECUCION.map { it.substringAfterLast('.') }.toSet())
    }

    @Test fun `en release las ordenes por intent no abren la unidad`() {
        assertFalse(DeviceOwner.ordenPermitida("admin renunciar", debug = false))
        assertFalse(DeviceOwner.ordenPermitida("kiosco off", debug = false))
        assertFalse(DeviceOwner.ordenPermitida("admin soltar", debug = false))
        assertTrue(DeviceOwner.ordenPermitida("admin politicas", debug = false))
        assertTrue(DeviceOwner.ordenPermitida("admin renunciar", debug = true))
    }

    @Test fun `con la barra del sistema se llega a Ajustes y se vuelve con inicio`() {
        val p = "com.falconone.bodycamserver"
        assertEquals(listOf(p), DeviceOwner.paquetesAnclaje(p, barra = false))
        assertEquals(listOf(p, "com.android.settings"), DeviceOwner.paquetesAnclaje(p, barra = true))

        val sin = DeviceOwner.funcionesAnclaje(barra = false)
        assertEquals(DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS, sin)
        val con = DeviceOwner.funcionesAnclaje(barra = true)
        for (f in listOf(
            DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS,
            DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS,
            DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO,
            DevicePolicyManager.LOCK_TASK_FEATURE_HOME,
        )) assertTrue(con and f != 0)
    }
}
