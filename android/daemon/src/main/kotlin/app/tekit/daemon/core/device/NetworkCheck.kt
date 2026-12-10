package app.tekit.daemon.core.device

import app.tekit.daemon.BuildConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.NetworkStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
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
 * The network module serves the MITM certificate compiled into this build, so a certificate
 * pinned TLS handshake doubles as "the interception is active".
 */
internal object NetworkCheck {
    fun check(): NetworkStatus {
        val certificate = selectCertificate()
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
                    "the network module is unreachable at ${Endpoints.NETWORK_STATUS_URL}: ${failure.describe()}",
                    failure,
                )
            }
            if (code != 200) {
                throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the network module answered HTTP $code; the device is not using the boot network",
                )
            }
            val body = try {
                connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (failure: java.io.IOException) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the network module closed the status response", failure)
            }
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
                    "the endpoint reports network '${status.network}', " +
                        "expected '${Endpoints.NETWORK_STATUS_REQUIRED_NETWORK}'",
                )
            }
            return status
        } finally {
            connection.disconnect()
        }
    }

    /** Trust anchor: the first certificate of the PEM the boot network serves. */
    private fun selectCertificate(): X509Certificate {
        val pem = BuildConfig.DEFAULT_MITM_PEM.takeIf { it.isNotEmpty() }
            ?: throw RpcException(ErrorCode.INTERNAL, "the compiled MITM certificate is missing")
        return try {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))) as X509Certificate
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.INTERNAL, "invalid compiled MITM certificate: ${failure.describe()}", failure)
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

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
}
