package app.tekit.daemon

import android.os.Build
import android.os.Process
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation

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
                "update-holder" -> {
                    reportVersion()
                    runHolder(UPDATE_HOLDER_TIMEOUT_SECONDS)
                }
                "update-successor" -> {
                    reportVersion()
                    runSuccessor()
                }
                else -> error("Expected one role: holder, successor, update-holder or update-successor")
            }
            System.out.flush()
        } catch (failure: Throwable) {
            System.err.println("Daemon lock smoke failed")
            failure.printStackTrace(System.err)
            exitProcess(1)
        }
        exitProcess(0)
    }

    private fun reportVersion() = with(DaemonVersion) {
        println("DAEMON_LOCK_VERSION productVersion=$productVersion name=$name code=$code")
    }

    private fun runHolder(timeoutSeconds: Long = HOLDER_TIMEOUT_SECONDS) {
        val lock = checkNotNull(DaemonLock.acquire()) { "The instance lock is already held" }
        val attachment = Any()
        val session = AtomicReference<Any?>()
        val attached = CountDownLatch(1)
        val bridgeEnded = CountDownLatch(1)
        val withdrawals = AtomicInteger()
        val releases = AtomicInteger()
        val cleanupRuns = AtomicInteger()
        val exitCalls = AtomicInteger()
        val exitCode = CompletableFuture<Int>()
        val bridge = AppBridgeConnection<Any>(
            scope = CoroutineScope(Dispatchers.Default),
            publishSession = { session.set(it) },
            withdrawSession = {
                session.set(null)
                withdrawals.incrementAndGet()
            },
            release = {
                check(it === attachment) { "The bridge released the wrong attachment" }
                releases.incrementAndGet()
            },
        )

        fun verifyCleanup() {
            check(cleanupRuns.get() == 1) { "The bridge exit hook must finish exactly once" }
            check(session.get() == null && withdrawals.get() == 1) {
                "The bridge must withdraw its session exactly once"
            }
            check(releases.get() == 1) { "The bridge must release its attachment exactly once" }
        }

        val lifecycle = Lifecycle(
            exit = { code ->
                check(exitCalls.incrementAndGet() == 1) { "Lifecycle requested exit more than once" }
                verifyCleanup()
                throw HolderExit(code)
            },
            hookTimeoutMs = BRIDGE_TIMEOUT_MS,
        )
        lifecycle.onExit("inert App bridge") {
            bridge.stop()
            cleanupRuns.incrementAndGet()
        }
        lifecycle.startServing()
        bridge.start {
            check(bridge.publish(attachment)) { "The bridge rejected its initial session" }
            try {
                attached.countDown()
                awaitCancellation()
            } finally {
                bridge.detach(attachment)
                bridgeEnded.countDown()
            }
        }
        check(attached.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS) && session.get() === attachment) {
            "The holder did not publish a session"
        }
        check(lifecycle.state == DaemonState.SERVING) { "The holder is not serving" }
        val exclusive = lifecycle.exclusive("lock smoke", 0)
        check(lifecycle.state == DaemonState.EXCLUSIVE) { "The holder did not enter EXCLUSIVE" }
        val handoff = Handoff()
        lock.serve {
            try {
                handoff.onYieldRequested(lifecycle::stop)
                error("The unsolicited yield returned without an exit request")
            } catch (exit: HolderExit) {
                exitCode.complete(exit.code)
            } catch (failure: Throwable) {
                exitCode.completeExceptionally(failure)
            }
        }

        println("DAEMON_LOCK_READY")
        System.out.flush()
        check(exitCode.get(timeoutSeconds, TimeUnit.SECONDS) == 0) {
            "Lifecycle requested an unsuccessful exit"
        }
        check(bridgeEnded.await(BRIDGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "The bridge loop did not end" }
        check(lifecycle.state == DaemonState.STOPPING) { "Yield did not stop the holder" }
        exclusive.close()
        check(lifecycle.state == DaemonState.STOPPING) { "Releasing the gate returned the holder to service" }
        val failure = runCatching { lifecycle.exclusive("after yield", 0) }.exceptionOrNull()
        check(failure is RpcException && failure.code == ErrorCode.UNAVAILABLE) {
            "The holder accepted an exclusive operation after yield"
        }
        lifecycle.stop()
        verifyCleanup()
        println("DAEMON_LOCK_CLEANUP")
        println("DAEMON_LOCK_YIELDED")
    }

    private fun runSuccessor() {
        check(DaemonLock.acquire() == null) { "The successor did not find an existing holder" }
        DaemonLock.takeOver(TAKE_OVER_TIMEOUT_MS)
        println("DAEMON_LOCK_ACQUIRED")
    }

    private class HolderExit(val code: Int) : RuntimeException()

    private const val BRIDGE_TIMEOUT_MS = 2_000L
    private const val HOLDER_TIMEOUT_SECONDS = 20L
    private const val UPDATE_HOLDER_TIMEOUT_SECONDS = 65L
    private const val TAKE_OVER_TIMEOUT_MS = 5_000L
}
