package com.tesmaps.aap

import com.tesmaps.net.TlsIdentity
import java.io.File
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509TrustManager

/**
 * The client certificate that Android Auto requires. It accepts only certificates issued by
 * "Google Automotive Link", so a self-made one does not work. The files are not part of this repository;
 * `tools/fetch-aa-identity.ps1` installs the pair that the aasdk project publishes.
 */
class HeadUnitIdentity private constructor(private val context: SSLContext) {

    internal fun engine(preferAes128: Boolean = false): SSLEngine = context.createSSLEngine("android-auto", 5277).apply {
        useClientMode = true
        enabledProtocols = arrayOf("TLSv1.2")
        if (preferAes128) {
            enabledCipherSuites = preferHardwareCiphers(enabledCipherSuites)
        }
    }

    companion object {
        const val CERT_FILE = "headunit.crt"
        const val KEY_FILE = "headunit.key"

        /**
         * Hardware-accelerated AES-128-GCM suites first (10 AES rounds vs 14 for AES-256,
         * and SHA-256 vs SHA-384), while retaining all other supported suites as fallback.
         */
        internal val PREFERRED_CIPHER_SUITES: List<String> = listOf(
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        )

        internal fun preferHardwareCiphers(available: Array<String>): Array<String> {
            val availableSet = available.toHashSet()
            val ordered = ArrayList<String>(available.size)
            for (cipher in PREFERRED_CIPHER_SUITES) {
                if (cipher in availableSet) ordered.add(cipher)
            }
            val prioritized = ordered.toHashSet()
            for (cipher in available) {
                if (cipher !in prioritized) ordered.add(cipher)
            }
            return ordered.toTypedArray()
        }

        /** Returns null if [dir] does not contain both files. The key must be unencrypted PKCS#8. */
        fun load(dir: File): HeadUnitIdentity? =
            TlsIdentity.load(dir, CERT_FILE, KEY_FILE)?.let { HeadUnitIdentity(it.leafOnly().sslContext(TrustAnyPhone)) }
    }

    /**
     * The phone's certificate cannot be checked usefully: its issuer is private to Google, and the certificate in
     * current Android Auto releases expires on 2026-12-31. The connection never leaves the phone (or the USB cable).
     */
    private object TrustAnyPhone : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
