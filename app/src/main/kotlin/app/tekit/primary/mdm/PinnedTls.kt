package app.tekit.primary.mdm

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Builds a trust store holding exactly the certificates in one combined PEM.
 *
 * Used for the boot host's private port: the boot network serves the rewriter certificate, not a
 * public origin certificate, so the App proves the peer identity by pinning this chain.
 */
internal object PinnedTls {
    fun socketFactory(pem: String): SSLSocketFactory? {
        if (pem.isBlank()) return null
        val certificates = try {
            CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8)))
                .filterIsInstance<X509Certificate>()
        } catch (failure: Exception) {
            return null
        }
        if (certificates.isEmpty()) return null
        return try {
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            certificates.forEachIndexed { index, certificate ->
                store.setCertificateEntry("boot-$index", certificate)
            }
            val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(store) }
            SSLContext.getInstance("TLS").apply {
                init(null, managers.trustManagers, SecureRandom())
            }.socketFactory
        } catch (failure: Exception) {
            null
        }
    }
}
