package app.tekit.primary.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.WireJson
import app.tekit.vpn.BuildConfig as VpnBuildConfig
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

/** The boot host's answer to the private status request. */
@Serializable
@SerialName("app.tekit.BootNetworkStatus")
internal data class BootNetworkStatus(
    val network: String,
    val role: String,
    val version: Int,
)

/** What the App could establish about the boot network on the last probe. */
internal enum class BootNetworkState {
    Connected,
    Disconnected,
    Uncertain,
}

/**
 * Reads the boot host's private status over TLS, pinning the combined rewriter certificate.
 *
 * The VPN excludes the App's own sockets, so this probe reaches the physical network even while
 * tekit's VPN runs. An unreachable host is [BootNetworkState.Disconnected]; a missing certificate,
 * a pin failure or an unreadable answer stays [BootNetworkState.Uncertain] instead of claiming
 * either outcome.
 */
internal class BootNetworkProbe(
    private val pem: String = VpnBuildConfig.DEFAULT_REWRITER_PEM,
    private val url: String = Endpoints.NETWORK_STATUS_URL,
) {
    private val socketFactory = PinnedTls.socketFactory(pem)

    suspend fun probe(): BootNetworkState = withContext(Dispatchers.IO) {
        val factory = socketFactory ?: return@withContext BootNetworkState.Uncertain
        val connection = try {
            (java.net.URL(url).openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = factory
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                requestMethod = "GET"
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Connection", "close")
            }
        } catch (failure: IOException) {
            return@withContext BootNetworkState.Disconnected
        }
        try {
            if (connection.responseCode != HttpsURLConnection.HTTP_OK) {
                return@withContext BootNetworkState.Uncertain
            }
            val text = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val status = WireJson.json.decodeFromString(BootNetworkStatus.serializer(), text)
            if (status.matchesContract()) {
                BootNetworkState.Connected
            } else {
                BootNetworkState.Uncertain
            }
        } catch (failure: UnknownHostException) {
            BootNetworkState.Disconnected
        } catch (failure: ConnectException) {
            BootNetworkState.Disconnected
        } catch (failure: SocketTimeoutException) {
            BootNetworkState.Disconnected
        } catch (failure: SSLException) {
            // The peer answered but did not prove the pinned boot-host identity.
            BootNetworkState.Uncertain
        } catch (failure: SerializationException) {
            BootNetworkState.Uncertain
        } catch (failure: IOException) {
            BootNetworkState.Uncertain
        } finally {
            connection.disconnect()
        }
    }

    private fun BootNetworkStatus.matchesContract(): Boolean =
        network == Endpoints.NETWORK_STATUS_NETWORK &&
            role == Endpoints.NETWORK_STATUS_ROLE &&
            version == Endpoints.NETWORK_STATUS_VERSION

    private companion object {
        const val TIMEOUT_MS = 3_000
    }
}
