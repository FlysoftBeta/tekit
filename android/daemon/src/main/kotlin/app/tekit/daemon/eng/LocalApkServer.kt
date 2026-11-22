package app.tekit.daemon.eng

import android.util.Log
import app.tekit.protocol.Endpoints
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Serves the pushed bootstrap APK to the OEM MDM store on loopback. The installer points the MDM
 * record at this URL, so bootstrap does not need the external server after the APK is pushed.
 */
internal class LocalApkServer(
    private val apk: File,
    private val md5: String,
    private val port: Int = Endpoints.BOOTSTRAP_APK_PORT,
) {
    private var socket: ServerSocket? = null
    private var thread: Thread? = null

    val url: String = "http://127.0.0.1:$port/$md5.apk"

    @Synchronized
    fun start() {
        check(socket == null) { "local APK server already started" }
        check(apk.isFile) { "bootstrap APK is missing: ${apk.path}" }
        val server = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
        socket = server
        thread = Thread({ acceptLoop(server) }, "tekit-apk-server").apply {
            isDaemon = true
            start()
        }
        Log.i(engLogTag, "serving bootstrap APK at $url")
    }

    @Synchronized
    fun close() {
        val server = socket ?: return
        socket = null
        try {
            server.close()
        } catch (failure: IOException) {
            Log.w(engLogTag, "could not close local APK server", failure)
        }
        thread?.join(1_000)
        thread = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            try {
                server.accept().use(::handle)
            } catch (failure: IOException) {
                if (!server.isClosed) Log.w(engLogTag, "local APK server accept failed", failure)
            }
        }
    }

    private fun handle(client: Socket) {
        try {
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(input) ?: return
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(' ')
            if (parts.size < 2 || parts[0] != "GET" || parts[1].substringBefore('?') != "/$md5.apk") {
                writeHeaders(client.getOutputStream(), 404, 0)
                return
            }
            writeHeaders(client.getOutputStream(), 200, apk.length())
            apk.inputStream().use { it.copyTo(client.getOutputStream()) }
        } catch (failure: IOException) {
            Log.w(engLogTag, "local APK request failed", failure)
        }
    }

    private fun writeHeaders(output: OutputStream, status: Int, length: Long) {
        val reason = if (status == 200) "OK" else "Not Found"
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            if (status == 200) append("Content-Type: application/vnd.android.package-archive\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>(128)
        while (true) {
            val value = input.read()
            if (value == -1) return if (bytes.isEmpty()) null else bytes.toByteArray().toString(Charsets.US_ASCII)
            if (value == '\n'.code) {
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
                return bytes.toByteArray().toString(Charsets.US_ASCII)
            }
            if (bytes.size >= MAX_LINE) throw IOException("HTTP header line too long")
            bytes.add(value.toByte())
        }
    }

    private companion object {
        const val MAX_LINE = 8 * 1024
    }
}
