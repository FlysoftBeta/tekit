package app.tekit.rewriter

import java.util.concurrent.atomic.AtomicLong

/**
 * The five local-policy overrides, one per OEM endpoint. A route is enabled only while
 * [RewriterPolicy.useLocalPolicy] is true and its own switch is true.
 */
data class LocalPolicy(
    val teaManage: Boolean = false,
    val userStrategy: Boolean = false,
    val devStrategy: Boolean = false,
    val wobSite: Boolean = false,
    val appSite: Boolean = false,
)

/**
 * One immutable snapshot of everything the server needs from the App/VPN. A new snapshot is
 * published on every settings change; the server reads the current one for each request.
 *
 * [hiddenPackages] are the managed and pending packages. tekit itself is added by the rules, so the
 * publisher does not have to include it.
 */
data class RewriterPolicy(
    val blockTelemetry: Boolean = false,
    val useLocalPolicy: Boolean = false,
    val localPolicy: LocalPolicy = LocalPolicy(),
    val hiddenPackages: List<String> = emptyList(),
    /**
     * Forces the local-admin routes on. The normal path is [RewriterServer.activateLocalAdmin],
     * which starts a five-minute window in the server's [LocalAdmin]; this flag lets the App keep
     * the window open when it owns the timing instead.
     */
    val localAdmin: Boolean = false,
)

/**
 * The transient local-admin window. While [active], the rules answer the OEM admin's verify-code
 * and send-message requests locally. The first verify-code request closes the window before its
 * response is written; it also expires after [windowMillis] without one.
 */
class LocalAdmin(
    private val windowMillis: Long = WINDOW_MILLIS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val deadline = AtomicLong(0)

    /** Turns the window on and restarts it from now. */
    fun activate() {
        deadline.set(nanoTime() + windowMillis * NANOS_PER_MILLI)
    }

    /** Turns the window off. Safe to call when it is already off. */
    fun close() {
        deadline.set(0)
    }

    val active: Boolean
        get() {
            val until = deadline.get()
            return until != 0L && nanoTime() < until
        }

    /** Milliseconds left in the window; zero when it is off. */
    val remainingMillis: Long
        get() {
            val until = deadline.get()
            if (until == 0L) return 0
            return ((until - nanoTime()) / NANOS_PER_MILLI).coerceAtLeast(0)
        }

    companion object {
        const val WINDOW_MILLIS = 5 * 60 * 1000L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
