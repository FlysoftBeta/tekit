package app.tekit.e2e

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.Connection
import app.tekit.SystemdConnection
import app.tekit.SystemdState
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

internal const val APP = "app.tekit"
internal val instrumentation get() = InstrumentationRegistry.getInstrumentation()
internal val appContext get() = instrumentation.targetContext

internal fun evidence(message: String) {
    instrumentation.sendStatus(2, Bundle().apply { putString("e2e", message) })
}

internal suspend fun hostCheck(phase: String) {
    val ready = appContext.cacheDir.resolve("e2e-$phase-ready")
    val resume = appContext.cacheDir.resolve("e2e-$phase-resume")
    check(ready.createNewFile()) { "Stale host checkpoint $phase" }
    try {
        check(withTimeoutOrNull(60_000) {
            while (!resume.isFile) delay(100)
            true
        } == true) { "Host did not complete checkpoint $phase" }
    } finally {
        ready.delete()
        resume.delete()
    }
}

internal suspend fun awaitSystemdConnection(timeoutMs: Long = 120_000): SystemdState =
    withTimeoutOrNull(timeoutMs) {
        SystemdConnection.state.first { it.connection is Connection.Connected }
    } ?: error("Expected the App to attach to teksystemd; last state: ${SystemdConnection.state.value}")

internal suspend fun awaitSystemdStatus(timeoutMs: Long = 30_000): app.tekit.protocol.SystemdStatus =
    withTimeoutOrNull(timeoutMs) {
        SystemdConnection.state.first { it.connection is Connection.Connected && it.status != null }.status!!
    } ?: error("Expected teksystemd to answer systemd.status; last state: ${SystemdConnection.state.value}")

internal suspend fun awaitDaemonDisconnect(timeoutMs: Long = 30_000) {
    check(withTimeoutOrNull(timeoutMs) {
        SystemdConnection.state.first { it.connection !is Connection.Connected }
        true
    } == true) { "Expected the daemon link to drop; last state: ${SystemdConnection.state.value}" }
}

internal suspend fun expectRpcError(expected: ErrorCode, action: suspend () -> Unit) {
    try {
        action()
        fail("Expected RPC error $expected")
    } catch (error: RpcException) {
        assertEquals(error.message, expected, error.code)
        evidence("${error.code}: ${error.message}")
    }
}

/** The subset of an HTTP response the MITM probes assert on. */
internal data class ProbeResponse(val status: Int, val headers: Map<String, String>, val body: String)

/**
 * Speaks the HTTP CONNECT proxy protocol to the VPN MITM's loopback listener, which the App can
 * reach even though it is excluded from the VPN itself.
 */
internal fun probeMitm(
    port: Int,
    host: String,
    targetPort: Int = 80,
    method: String,
    path: String,
    body: String? = null,
    contentType: String? = null,
): ProbeResponse {
    Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 20_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        writeAscii(output, "CONNECT $host:$targetPort HTTP/1.1\r\nHost: $host:$targetPort\r\n\r\n")
        output.flush()
        val connect = readResponse(input)
        check(connect.status == 200) { "MITM CONNECT failed with ${connect.status}" }
        val head = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: $host\r\n")
            append("Connection: close\r\n")
            if (contentType != null) append("Content-Type: $contentType\r\n")
            if (body != null) append("Content-Length: ${body.toByteArray().size}\r\n")
            append("\r\n")
        }
        writeAscii(output, head)
        if (body != null) writeAscii(output, body)
        output.flush()
        return readResponse(input)
    }
}

private fun writeAscii(output: OutputStream, text: String) {
    output.write(text.toByteArray(Charsets.UTF_8))
}

private fun readResponse(input: InputStream): ProbeResponse {
    val statusLine = readLine(input) ?: error("MITM closed the connection before responding")
    val parts = statusLine.split(' ')
    val status = parts.getOrNull(1)?.toIntOrNull() ?: error("Malformed status line: $statusLine")
    val headers = LinkedHashMap<String, String>()
    while (true) {
        val line = readLine(input) ?: error("MITM closed the connection inside the headers")
        if (line.isEmpty()) break
        val separator = line.indexOf(':')
        if (separator <= 0) continue
        headers[line.substring(0, separator).trim().lowercase()] = line.substring(separator + 1).trim()
    }
    val length = headers["content-length"]?.toIntOrNull() ?: 0
    val bytes = ByteArray(length)
    var read = 0
    while (read < length) {
        val count = input.read(bytes, read, length - read)
        if (count < 0) throw IOException("MITM body ended after $read of $length bytes")
        read += count
    }
    return ProbeResponse(status, headers, String(bytes, Charsets.UTF_8))
}

private fun readLine(input: InputStream): String? {
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
        val byte = input.read()
        if (byte < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
        if (byte == '\n'.code) {
            val text = bytes.toString("UTF-8")
            return text.removeSuffix("\r")
        }
        bytes.write(byte)
    }
}
