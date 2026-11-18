package app.tekit.daemon.common

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.PingResult
import app.tekit.protocol.Role
import app.tekit.protocol.StreamTransport
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException

/** Facts about the current daemon process, shared by every role. */
object DaemonEnv {
    private val startedAt = SystemClock.elapsedRealtime()

    val pid: Int
        get() = Os.getpid()

    val uid: Int
        get() = Os.getuid()

    /** The APK that app_process loaded us from; children are started from the same APK. */
    val apkPath: String = System.getProperty("java.class.path")!!

    fun hello(role: Role, token: String?): Frame.Hello =
        Frame.Hello(role, Endpoints.PROTOCOL_VERSION, pid, uid, token)

    fun ack(role: Role): Frame.HelloAck = Frame.HelloAck(role, pid, uid)

    fun ping(role: Role): PingResult =
        PingResult(role, pid, uid, SystemClock.elapsedRealtime() - startedAt)

    fun tag(role: Role): String = "tekit-" + role.name.lowercase()
}

/** Command line that runs [mainClass] from our APK under app_process. */
object AppProcess {
    fun command(mainClass: String, niceName: String, args: List<String>): List<String> =
        listOf(
            "/system/bin/app_process",
            "-Djava.class.path=${DaemonEnv.apkPath}",
            "/system/bin",
            "--nice-name=$niceName",
            mainClass,
        ) + args
}

/**
 * Frames over a local socket. Closing shuts the socket down first: a native read blocked on
 * another thread is not woken by close(2) alone.
 */
fun LocalSocket.transport(): FrameTransport =
    StreamTransport(inputStream, outputStream, ::closeSocket)

internal fun LocalSocket.closeSocket() = synchronized(this) {
    shutdownAndClose(fileDescriptor, this)
}

internal fun LocalServerSocket.closeSocket() = synchronized(this) {
    shutdownAndClose(fileDescriptor, this)
}

private fun shutdownAndClose(descriptor: FileDescriptor?, socket: Closeable) {
    try {
        if (descriptor != null && descriptor.valid()) {
            Os.shutdown(descriptor, OsConstants.SHUT_RDWR)
        }
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.ENOTCONN) throw IOException(e)
    } finally {
        socket.close()
    }
}

internal inline fun closeWithLog(name: String, tag: String, close: () -> Unit) {
    try {
        close()
    } catch (failure: IOException) {
        Log.w(tag, "Could not close $name", failure)
    }
}

val LocalSocket.peerUid: Int
    get() = peerCredentials.uid
