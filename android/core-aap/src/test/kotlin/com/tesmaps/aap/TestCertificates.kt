package com.tesmaps.aap

import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Throwaway keys, made in [folder] with the JDK's keytool. */
internal class TestCertificates(folder: File) {
    val identity: HeadUnitIdentity
    val phoneTls: SSLContext

    init {
        val store = File(folder, "test.p12")
        val password = "throwaway"
        val tool = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "t", "-keyalg", "RSA",
            "-keysize", "2048", "-dname", "CN=test", "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password,
        ).redirectErrorStream(true).start()
        val output = tool.inputStream.bufferedReader().readText()
        check(tool.waitFor() == 0) { output }

        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
        fun pem(label: String, der: ByteArray) =
            "-----BEGIN $label-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $label-----\n"
        File(folder, HeadUnitIdentity.CERT_FILE).writeText(pem("CERTIFICATE", keys.getCertificate("t").encoded))
        File(folder, HeadUnitIdentity.KEY_FILE).writeText(pem("PRIVATE KEY", keys.getKey("t", password.toCharArray()).encoded))
        identity = HeadUnitIdentity.load(folder)!!

        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("t", keys.getCertificate("t")) })
        }
        phoneTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trust.trustManagers, null) }
    }
}
