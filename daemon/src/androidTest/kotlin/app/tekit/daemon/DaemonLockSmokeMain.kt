package app.tekit.daemon

import android.os.Build
import android.os.Process
import app.tekit.protocol.Endpoints
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Runs one side of the instance lock handoff in a disposable Android 9 emulator. */
object DaemonLockSmokeMain {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            check(
                Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                    Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64",
            ) { "The lock smoke requires an Android 9 x86_64 emulator" }
            check(Process.myUid() == Endpoints.SYSTEM_UID) { "The lock smoke requires the system UID" }

            when (args.singleOrNull()) {
                "holder" -> runHolder()
                "successor" -> runSuccessor()
                else -> error("Expected exactly one role: holder or successor")
            }
            System.out.flush()
        } catch (failure: Throwable) {
            System.err.println("Daemon lock smoke failed")
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun runHolder() {
        val lock = checkNotNull(DaemonLock.acquire()) { "The instance lock is already held" }
        val yieldRequested = CountDownLatch(1)
        lock.serve(yieldRequested::countDown)
        println("DAEMON_LOCK_READY")
        System.out.flush()
        check(yieldRequested.await(HOLDER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "The holder did not receive a yield request"
        }
        println("DAEMON_LOCK_YIELDED")
    }

    private fun runSuccessor() {
        check(DaemonLock.acquire() == null) { "The successor did not find an existing holder" }
        DaemonLock.takeOver(TAKE_OVER_TIMEOUT_MS)
        println("DAEMON_LOCK_ACQUIRED")
    }

    private const val HOLDER_TIMEOUT_SECONDS = 20L
    private const val TAKE_OVER_TIMEOUT_MS = 5_000L
}
