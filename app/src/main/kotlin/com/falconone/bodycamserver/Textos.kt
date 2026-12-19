package com.falconone.bodycamserver

import androidx.annotation.StringRes

/**
 * Texto de pantalla en el idioma del aparato (19-dic-2026, acordado con el móvil).
 *
 * Los textos están en res/values/strings.xml (inglés, por defecto) y en values-xx por
 * idioma; Android elige según el aparato y no se fuerza ninguno. Va por el contexto de
 * la aplicación porque muchos se componen en `object` sin contexto. Los tests que los
 * miran corren con Robolectric (inglés).
 *
 * No pasa por aquí lo que no es pantalla: el rótulo quemado en el vídeo (evidencia, fijo
 * en inglés), el protocolo BT, los nombres de fichero ni las fechas ISO.
 */
internal fun tx(@StringRes id: Int, vararg args: Any): String =
    FalconApp.context.getString(id, *args)
