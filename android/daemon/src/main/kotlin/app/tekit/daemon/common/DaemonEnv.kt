package app.tekit.daemon.common

import android.net.LocalSocket
import android.os.SystemClock
import android.system.Os
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.PingResult
import app.tekit.protocol.Role
import app.tekit.protocol.StreamTransport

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

fun LocalSocket.transport(): FrameTransport = StreamTransport(inputStream, outputStream, this)

val LocalSocket.peerUid: Int
    get() = peerCredentials.uid
