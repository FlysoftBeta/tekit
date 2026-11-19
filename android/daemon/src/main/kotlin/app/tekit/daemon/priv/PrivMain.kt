package app.tekit.daemon.priv

import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Identity
import app.tekit.protocol.Methods
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.StreamTransport
import java.io.Closeable
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

object PrivMain {
    private val tag = DaemonEnv.tag(Role.CMDSRV_PRIV)

    @JvmStatic
    fun main(args: Array<String>) {
        val input = FileInputStream(FileDescriptor.`in`)
        val output = FileOutputStream(FileDescriptor.out)
        System.setOut(System.err)

        val packageName = args.getOrNull(1)
        val uid = args.getOrNull(3)?.toIntOrNull()
        if (args.size != 4 || args[0] != "--package" || packageName.isNullOrBlank() ||
            args[2] != "--uid" || uid == null || uid < 10_000
        ) {
            Log.e(tag, "usage: PrivMain --package <pkg> --uid <uid>")
            exitProcess(1)
        }
        @Suppress("DEPRECATION")
        try {
            Os.setgid(uid)
            Os.setuid(uid)
        } catch (failure: ErrnoException) {
            System.err.println("Could not drop privileges to UID $uid: $failure")
            Log.e(tag, "Could not drop privileges to UID $uid", failure)
            exitProcess(1)
        }
        if (Os.getuid() != uid || Os.geteuid() != uid) {
            System.err.println("Privilege drop did not set real and effective UID to $uid")
            Log.e(tag, "Privilege drop did not set real and effective UID to $uid")
            exitProcess(1)
        }

        val pipes = Closeable { input.use { output.close() } }
        val transport = StreamTransport(input, output, pipes)
        exitProcess(runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                serve(transport, packageName, scope)
            } finally {
                scope.cancel()
            }
        })
    }

    private suspend fun serve(transport: FrameTransport, packageName: String, scope: CoroutineScope): Int {
        val handshakeTransport = object : FrameTransport by transport {
            override fun close() {
                // The standard-input stream borrows fd 0 and close cannot interrupt its read.
                Log.e(tag, "cmdsrv handshake timed out")
                exitProcess(1)
            }
        }
        try {
            Handshake.accept(handshakeTransport, DaemonEnv.ack(Role.CMDSRV_PRIV), Role.CMDSRV) { null }
        } catch (failure: RpcException) {
            Log.e(tag, "cmdsrv handshake failed", failure)
            return 1
        }

        val shutdown = CompletableDeferred<Unit>()
        val handlers = Handlers().apply {
            on(Methods.Ping) { DaemonEnv.ping(Role.CMDSRV_PRIV) }
            on(Methods.Shutdown) {
                shutdown.complete(Unit)
            }
            on(Methods.PrivWhoami) { Identity(Os.getuid(), Os.getgid(), Os.getpid()) }
            on(Methods.PrivWriteFile, PrivFiles::write)
            on(Methods.PrivReadFile, PrivFiles::read)
            on(Methods.PrivMdmUpsert) { MdmDatabases.upsert(packageName, it) }
            on(Methods.PrivMdmRemove) { MdmDatabases.remove(packageName, it.packageName) }
            on(Methods.PrivMdmPackages) { MdmDatabases.packages(packageName) }
        }
        val peer = RpcPeer("cmdsrv", transport, handlers, {}, scope)
        peer.start()
        val reason = peer.closed.await()
        if (shutdown.isCompleted) {
            Log.i(tag, "cmdsrv disconnected after requesting shutdown")
        } else {
            Log.i(tag, "cmdsrv disconnected: ${reason.message}")
        }
        return 0
    }
}
