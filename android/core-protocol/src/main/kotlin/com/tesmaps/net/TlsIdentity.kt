package com.tesmaps.net

import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager

/** A certificate chain and its key, for example the CA-issued pair for the phone-hosted web page. */
class TlsIdentity(private val chain: List<X509Certificate>, private val key: PrivateKey) {

    val hostName: String? = chain.first().subjectAlternativeNames
        ?.firstOrNull { it[0] == SAN_DNS_NAME }
        ?.get(1) as? String
    val expiresAt: Date = chain.first().notAfter

    fun isExpired(now: Date = Date()): Boolean = now.after(expiresAt)

    fun leafOnly(): TlsIdentity = TlsIdentity(chain.take(1), key)

    /** Pass [trust] only for a peer that the platform's certificate authorities cannot vouch for. */
    fun sslContext(trust: TrustManager? = null): SSLContext {
        val password = CharArray(0)
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("web", key, password, chain.toTypedArray())
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, password) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trust?.let { arrayOf(it) }, null) }
    }

    companion object {
        private const val SAN_DNS_NAME = 2
        private val PKCS8 = Regex("-----BEGIN PRIVATE KEY-----([A-Za-z0-9+/=\\s]+)-----END PRIVATE KEY-----")

        /** Loads a PEM chain and an unencrypted PKCS#8 key from [dir]; null if they are not installed. */
        fun load(dir: File, chainName: String = "fullchain.pem", keyName: String = "privkey.pem"): TlsIdentity? {
            val chainFile = File(dir, chainName)
            val keyFile = File(dir, keyName)
            if (!chainFile.isFile || !keyFile.isFile) return null
            val chain = chainFile.inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificates(it)
            }.map { it as X509Certificate }
            require(chain.isNotEmpty()) { "$chainName has no certificate" }
            return TlsIdentity(chain, parsePkcs8(keyFile.readText(), chain.first().publicKey.algorithm))
        }

        internal fun parsePkcs8(pem: String, algorithm: String): PrivateKey {
            val body = requireNotNull(PKCS8.find(pem)) { "the private key is not an unencrypted PKCS#8 key" }
            val der = Base64.getMimeDecoder().decode(body.groupValues[1])
            return KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(der))
        }
    }
}
