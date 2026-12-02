package com.falconone.bodycamserver

/**
 * Recorte vertical en la cabecera H.264 (SPS), sin volver a codificar nada.
 *
 * POR QUÉ (TOR línea 1, 2026-12-02). La cámara de la W1 no le ofrece al grabador
 * 1920x1080 exacto sino 1920x1088, y el codificador escribe un SPS sin recorte: el
 * vídeo sale de 1920x1088. Con `frame_cropping` en el SPS, el decodificador muestra
 * 1920x1080 y las 8 líneas sobrantes no se ven, igual que hacen las cámaras que
 * graban 1080p con un códec que trabaja en bloques de 16. Los fotogramas son los
 * mismos bytes: solo cambia la cabecera, que en la W1 va únicamente en el `avcC`
 * de cada segmento (comprobado en INC_000051/52: ningún SPS dentro del vídeo).
 *
 * QUÉ SE PIERDE. Las líneas recortadas ya no se ven al reproducir, aunque siguen en
 * el fichero. Se reparten arriba y abajo para no descentrar la imagen.
 *
 * LÍMITES, a propósito: solo SPS con los campos que conocemos. Con matrices de
 * escalado (perfiles altos) o con un recorte ya puesto, devuelve null y el llamante
 * graba como siempre. Nunca se arriesga la grabación por esto.
 */
internal object SpsRecorte {

    /** Lo que se lee de un SPS: tamaño codificado y recorte que ya trae. */
    data class Dimensiones(
        val anchoCodificado: Int,
        val altoCodificado: Int,
        val recorte: IntArray,   // izquierda, derecha, arriba, abajo, en píxeles
        val unidadX: Int,
        val unidadY: Int,
    ) {
        val ancho get() = anchoCodificado - recorte[0] - recorte[1]
        val alto get() = altoCodificado - recorte[2] - recorte[3]
        override fun equals(other: Any?) = other is Dimensiones && anchoCodificado == other.anchoCodificado &&
            altoCodificado == other.altoCodificado && recorte.contentEquals(other.recorte) &&
            unidadX == other.unidadX && unidadY == other.unidadY
        override fun hashCode() = anchoCodificado * 31 + altoCodificado
    }

    private val PERFILES_ALTOS = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /** Posiciones, en bits del RBSP, que hacen falta para reescribir. */
    private class Lectura(
        val dimensiones: Dimensiones,
        val inicioRecorte: Int,   // donde está frame_cropping_flag
        val finRecorte: Int,      // primer bit después de los desplazamientos
        val bitFinal: Int,        // el rbsp_stop_one_bit
    )

    /** Dimensiones de un NAL SPS (con su byte de cabecera), o null si no se entiende. */
    fun dimensiones(nal: ByteArray): Dimensiones? = leer(nal)?.dimensiones

    /**
     * El mismo SPS con [arriba] y [abajo] líneas recortadas, o null si no se puede
     * hacer sin riesgo: no es un SPS, no se entiende, ya trae recorte o las líneas
     * no son múltiplo de la unidad de recorte.
     */
    fun recortarVertical(nal: ByteArray, arriba: Int, abajo: Int): ByteArray? {
        val l = leer(nal) ?: return null
        val d = l.dimensiones
        if (d.recorte.any { it != 0 }) return null
        if (arriba < 0 || abajo < 0 || arriba % d.unidadY != 0 || abajo % d.unidadY != 0) return null
        if (arriba + abajo >= d.altoCodificado) return null

        val rbsp = quitarPrevencion(nal, 1)
        val w = Escritor()
        w.copiar(rbsp, 0, l.inicioRecorte)
        w.bit(1)
        w.ue(0)
        w.ue(0)
        w.ue(arriba / d.unidadY)
        w.ue(abajo / d.unidadY)
        w.copiar(rbsp, l.finRecorte, l.bitFinal)
        w.bit(1)                     // rbsp_stop_one_bit
        w.alinear()
        return byteArrayOf(nal[0]) + ponerPrevencion(w.bytes())
    }

    /**
     * Lo mismo sobre un `csd-0` de MediaCodec (Annex B, con códigos de inicio):
     * se recortan los SPS y el resto de NAL se deja tal cual. Null si no hay
     * ningún SPS o alguno no se puede recortar.
     */
    fun recortarCsd(csd: ByteArray, arriba: Int, abajo: Int): ByteArray? {
        val trozos = partirAnnexB(csd) ?: return null
        var algunSps = false
        val salida = java.io.ByteArrayOutputStream()
        for ((prefijo, nal) in trozos) {
            salida.write(prefijo)
            if (nal.isNotEmpty() && nal[0].toInt() and 0x1F == 7) {
                algunSps = true
                salida.write(recortarVertical(nal, arriba, abajo) ?: return null)
            } else {
                salida.write(nal)
            }
        }
        return if (algunSps) salida.toByteArray() else null
    }

    // ── Lectura del SPS ───────────────────────────────────────────────────────

    private fun leer(nal: ByteArray): Lectura? = try {
        if (nal.size < 4 || nal[0].toInt() and 0x1F != 7) null else leerRbsp(quitarPrevencion(nal, 1))
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    private fun leerRbsp(rbsp: ByteArray): Lectura? {
        val r = Lector(rbsp)
        val perfil = r.u(8)
        r.u(8)                       // restricciones
        r.u(8)                       // nivel
        r.ue()                       // seq_parameter_set_id
        var chroma = 1
        var colorSeparado = false
        if (perfil in PERFILES_ALTOS) {
            chroma = r.ue()
            if (chroma == 3) colorSeparado = r.u(1) == 1
            r.ue(); r.ue()           // profundidades de bit
            r.u(1)                   // qpprime_y_zero_transform_bypass
            if (r.u(1) == 1) return null   // matrices de escalado: no las tocamos
        }
        r.ue()                       // log2_max_frame_num_minus4
        when (r.ue()) {              // pic_order_cnt_type
            0 -> r.ue()
            1 -> {
                r.u(1); r.se(); r.se()
                repeat(r.ue()) { r.se() }
            }
            2 -> Unit
            else -> return null
        }
        r.ue()                       // max_num_ref_frames
        r.u(1)                       // gaps_in_frame_num_allowed
        val anchoMb = r.ue() + 1
        val altoUnidades = r.ue() + 1
        val soloCuadros = r.u(1) == 1
        if (!soloCuadros) r.u(1)     // mb_adaptive_frame_field
        r.u(1)                       // direct_8x8_inference
        val inicioRecorte = r.pos
        val recorte = IntArray(4)
        val tipoCroma = if (colorSeparado) 0 else chroma
        val subX = if (tipoCroma == 1 || tipoCroma == 2) 2 else 1
        val subY = if (tipoCroma == 1) 2 else 1
        val unidadX = if (tipoCroma == 0) 1 else subX
        val unidadY = (if (tipoCroma == 0) 1 else subY) * (if (soloCuadros) 1 else 2)
        if (r.u(1) == 1) {
            recorte[0] = r.ue() * unidadX
            recorte[1] = r.ue() * unidadX
            recorte[2] = r.ue() * unidadY
            recorte[3] = r.ue() * unidadY
        }
        val finRecorte = r.pos
        val bitFinal = ultimoUno(rbsp)
        if (bitFinal < finRecorte) return null
        val alto = altoUnidades * 16 * (if (soloCuadros) 1 else 2)
        return Lectura(Dimensiones(anchoMb * 16, alto, recorte, unidadX, unidadY), inicioRecorte, finRecorte, bitFinal)
    }

    /** Posición del último bit a 1 (el de parada), o -1. */
    private fun ultimoUno(b: ByteArray): Int {
        for (i in b.indices.reversed()) {
            val v = b[i].toInt() and 0xFF
            if (v != 0) return i * 8 + 7 - Integer.numberOfTrailingZeros(v)
        }
        return -1
    }

    private class Lector(private val b: ByteArray) {
        var pos = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val bit = (b[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }
        fun ue(): Int {
            var ceros = 0
            while (u(1) == 0) {
                ceros++
                if (ceros > 31) throw IndexOutOfBoundsException("ue demasiado largo")
            }
            return ((1L shl ceros) - 1 + u(ceros).toLong()).toInt()
        }
        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }

    private class Escritor {
        private val salida = java.io.ByteArrayOutputStream()
        private var actual = 0
        private var n = 0
        fun bit(v: Int) {
            actual = (actual shl 1) or (v and 1)
            if (++n == 8) { salida.write(actual); actual = 0; n = 0 }
        }
        fun ue(v: Int) {
            val x = v.toLong() + 1
            val bits = 64 - java.lang.Long.numberOfLeadingZeros(x)
            repeat(bits - 1) { bit(0) }
            for (i in bits - 1 downTo 0) bit(((x ushr i) and 1).toInt())
        }
        fun copiar(b: ByteArray, desde: Int, hasta: Int) {
            for (p in desde until hasta) bit((b[p ushr 3].toInt() ushr (7 - (p and 7))) and 1)
        }
        fun alinear() { while (n != 0) bit(0) }
        fun bytes(): ByteArray = salida.toByteArray()
    }

    // ── Bytes de prevención de emulación (00 00 03) ───────────────────────────

    /** El RBSP de [nal] a partir de [desde], sin los 0x03 de prevención. */
    internal fun quitarPrevencion(nal: ByteArray, desde: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var ceros = 0
        for (i in desde until nal.size) {
            val v = nal[i].toInt() and 0xFF
            if (ceros >= 2 && v == 3) { ceros = 0; continue }
            out.write(v)
            ceros = if (v == 0) ceros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Vuelve a poner los 0x03 donde dos ceros irían seguidos de un byte ≤ 3. */
    internal fun ponerPrevencion(rbsp: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var ceros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (ceros >= 2 && v <= 3) { out.write(3); ceros = 0 }
            out.write(v)
            ceros = if (v == 0) ceros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Pares (código de inicio, NAL) de un flujo Annex B, o null si no empieza por uno. */
    private fun partirAnnexB(b: ByteArray): List<Pair<ByteArray, ByteArray>>? {
        fun inicioEn(i: Int): Int = when {
            i + 3 < b.size && b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 0 && b[i + 3].toInt() == 1 -> 4
            i + 2 < b.size && b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1 -> 3
            else -> 0
        }
        if (inicioEn(0) == 0) return null
        val trozos = ArrayList<Pair<ByteArray, ByteArray>>()
        var i = 0
        while (i < b.size) {
            val largo = inicioEn(i)
            val desde = i + largo
            var j = desde
            while (j < b.size && inicioEn(j) == 0) j++
            trozos.add(b.copyOfRange(i, desde) to b.copyOfRange(desde, j))
            i = j
        }
        return trozos
    }
}
