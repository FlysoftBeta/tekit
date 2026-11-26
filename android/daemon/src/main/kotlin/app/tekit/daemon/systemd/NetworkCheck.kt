package app.tekit.daemon.systemd

import app.tekit.protocol.BootstrapConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.NetworkStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.ByteArrayInputStream
import java.net.URL
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * Verifies that the device is talking to the tekit network module rather than the real origin.
 * The network module serves the certificate carried by the bootstrap configuration, so a
 * certificate-pinned TLS handshake doubles as "the interception is active".
 */
internal object NetworkCheck {
    fun check(config: BootstrapConfig): NetworkStatus {
        val certificate = selectCertificate(config)
        val connection = try {
            URL(Endpoints.NETWORK_STATUS_URL).openConnection() as HttpsURLConnection
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.UNAVAILABLE, "could not open ${Endpoints.NETWORK_STATUS_URL}", failure)
        }
        try {
            connection.sslSocketFactory = sslContext(certificate).socketFactory
            connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            val code = try {
                connection.responseCode
            } catch (failure: Exception) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the network module is unreachable at ${Endpoints.NETWORK_STATUS_URL}: ${failure.message}",
                    failure,
                )
            }
            if (code != 200) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the network module answered HTTP $code; the device is not using the boot network",
                )
            }
            val body = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val status = try {
                WireJson.json.decodeFromString(NetworkStatus.serializer(), body)
            } catch (failure: IllegalArgumentException) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the endpoint at ${Endpoints.NETWORK_STATUS_URL} is not a tekit network module",
                    failure,
                )
            }
            if (status.network != Endpoints.NETWORK_STATUS_REQUIRED_NETWORK) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the endpoint reports network '${status.network}', expected '${Endpoints.NETWORK_STATUS_REQUIRED_NETWORK}'",
                )
            }
            return status
        } finally {
            connection.disconnect()
        }
    }

    private fun selectCertificate(config: BootstrapConfig): X509Certificate {
        val certs = config.appConfig.mitm.certs
        val entry = certs.firstOrNull { matches(it.hostPattern, Endpoints.NETWORK_HOST) }
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the bootstrap configuration has no MITM certificate for ${Endpoints.NETWORK_HOST}",
            )
        return try {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(entry.pem.toByteArray(Charsets.UTF_8))) as X509Certificate
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid MITM certificate: ${failure.message}", failure)
        }
    }

    private fun sslContext(certificate: X509Certificate): SSLContext {
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null, null)
        store.setCertificateEntry("network", certificate)
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return SSLContext.getInstance("TLS").apply {
            init(null, factory.trustManagers, null)
        }
    }

    private fun matches(pattern: String, host: String): Boolean {
        val folded = pattern.lowercase()
        return folded == host.lowercase() ||
            (folded.startsWith("*.") && host.lowercase().endsWith(folded.substring(1)))
    }

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
}
