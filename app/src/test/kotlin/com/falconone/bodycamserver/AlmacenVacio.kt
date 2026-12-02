package com.falconone.bodycamserver

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/**
 * Robolectric no trae AndroidKeyStore. Este está vacío: es una unidad sin identidad,
 * que sube sin sello. No sirve para probar ni la firma ni el cifrado.
 */
class AlmacenVacio : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(a: String?, k: Key?, p: CharArray?, c: Array<out Certificate>?) = no()
    override fun engineSetKeyEntry(a: String?, k: ByteArray?, c: Array<out Certificate>?) = no()
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = no()
    override fun engineDeleteEntry(alias: String?) = no()
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineContainsAlias(alias: String?) = false
    override fun engineSize() = 0
    override fun engineIsKeyEntry(alias: String?) = false
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineStore(stream: OutputStream?, password: CharArray?) = no()
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

    private fun no(): Nothing = throw UnsupportedOperationException("almacén de pruebas vacío")

    private class Proveedor : Provider("AndroidKeyStore", 1.0, "vacío, para los tests") {
        init { put("KeyStore.AndroidKeyStore", AlmacenVacio::class.java.name) }
    }

    companion object {
        fun instalar() {
            if (Security.getProvider("AndroidKeyStore") == null) Security.addProvider(Proveedor())
        }
    }
}
