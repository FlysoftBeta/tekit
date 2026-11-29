package app.tekit.vpn

import app.tekit.mitm.BootNetworkPassthrough
import app.tekit.mitm.LocalPassthroughServer
import app.tekit.mitm.MitmRelay
import app.tekit.mitm.MitmResponse
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.RpcException
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/**
 * The process-wide boot-network passthrough owned by the VPN. The loopback listener starts on the
 * first [ensureEndpoint] call and lives for the process; the MITM shares the same
 * [BootNetworkPassthrough] through [mitmRelay]. No Context is needed.
 */
object NetworkPassthrough {
    /** The loopback listener the App posts passthrough frames to. */
    data class Endpoint(val port: Int, val token: String)

    private val lock = Any()
    private var bootNetwork: BootNetworkPassthrough? = null
    private var endpoint: Endpoint? = null

    /** Starts the relay and the local listener on first use; blocking and idempotent. */
    fun ensureEndpoint(): Endpoint = synchronized(lock) {
        endpoint ?: start()
    }

    /** The MITM's adapter: no boot network means a direct forward, a relay failure is propagated. */
    fun mitmRelay(): MitmRelay {
        ensureEndpoint()
        val client = synchronized(lock) {
            bootNetwork ?: throw RpcException(ErrorCode.INTERNAL, "the boot network passthrough is not initialized")
        }
        return MitmRelay { method, url, headers, body ->
            if (!client.available()) {
                null
            } else {
                val response = client.relay(method, url, headers, body)
                MitmResponse(response.status, response.headers, response.body)
            }
        }
    }

    /** Must be called while holding [lock]. */
    private fun start(): Endpoint {
        val pem = BuildConfig.DEFAULT_MITM_PEM
        if (pem.isBlank()) {
            throw RpcException(ErrorCode.INTERNAL, "the compiled MITM certificate is missing")
        }
        val client = BootNetworkPassthrough(pem)
        val sessionToken = randomToken()
        val server = LocalPassthroughServer({ request -> respond(client, request) }, sessionToken)
        val port = try {
            server.start()
        } catch (error: IOException) {
            client.close()
            throw error
        }
        bootNetwork = client
        // Its daemon accept thread owns the listener object for the rest of the process.
        return Endpoint(port, sessionToken).also { endpoint = it }
    }

    private fun respond(client: BootNetworkPassthrough, request: PassthroughRequest): PassthroughResponse {
        val headers = request.headers.map { pair ->
            if (pair.size != HEADER_PAIR_SIZE) {
                throw IllegalArgumentException("the passthrough header is not a [name, value] pair")
            }
            pair[0] to pair[1]
        }
        val body = request.bodyBase64?.let { Base64.getDecoder().decode(it) }
        val response = client.execute(request.method, request.url, headers, body)
        return PassthroughResponse(
            id = request.id,
            status = response.status,
            headers = response.headers.map { (name, value) -> listOf(name, value) },
            bodyBase64 = Base64.getEncoder().encodeToString(response.body),
        )
    }

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private const val TOKEN_BYTES = 16
    private const val HEADER_PAIR_SIZE = 2
}
