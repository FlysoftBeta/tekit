package app.tekit.permissions

import android.os.SystemClock
import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Method
import app.tekit.protocol.RpcException
import app.tekit.protocol.VpnPolicyParams
import app.tekit.protocol.describe
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnStartBackoff
import kotlinx.coroutines.CancellationException

/** Reconciles Android VPN policy through the applicable automatic paths for one role. */
internal class VpnPolicyRecovery(
    private val read: (Boolean) -> ProfileVpnReadiness,
    private val readyDaemon: () -> DaemonPolicy?,
    private val applyLocally: (suspend (Boolean, () -> Boolean) -> Unit)? = null,
    now: () -> Long = SystemClock::elapsedRealtime,
    private val reportFailure: (String, Exception) -> Unit = { detail, failure ->
        Log.w("VpnPolicyRecovery", detail, failure)
    },
) {
    class DaemonPolicy(val generation: Long, val apply: suspend (Boolean) -> Unit)

    private val daemonRetries = VpnPolicyRetries(VpnStartBackoff(now))
    private val localBackoff = VpnStartBackoff(now)
    private var localIntent: Boolean? = null
    private var lastLocalFailure: String? = null

    suspend fun reconcile(
        enabled: Boolean,
        stillCurrent: () -> Boolean,
        onInitialRead: (ProfileVpnReadiness) -> Unit,
    ): ProfileVpnReadiness {
        var readiness = read(enabled)
        onInitialRead(readiness)
        if (localIntent != enabled || !readiness.needsPolicyChange(enabled)) {
            localIntent = enabled
            localBackoff.reset()
            lastLocalFailure = null
        }
        if (applyLocally != null && readiness.needsPolicyChange(enabled) && !localBackoff.waiting() && stillCurrent()) {
            localBackoff.arm()
            try {
                applyLocally(enabled, stillCurrent)
                lastLocalFailure = null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                val detail = failure.describe()
                if (lastLocalFailure != detail) reportFailure("Local VPN policy update failed: $detail", failure)
                lastLocalFailure = detail
            }
            readiness = read(enabled)
        }
        if (!readiness.needsPolicyChange(enabled)) {
            daemonRetries.resetDelay()
            return readiness
        }
        val daemon = readyDaemon() ?: return readiness
        if (!daemonRetries.canAttempt(daemon.generation, enabled) || !stillCurrent()) return readiness
        try {
            daemon.apply(enabled)
            daemonRetries.succeeded()
        } catch (failure: RpcException) {
            if (daemonRetries.failed(failure.code)) {
                reportFailure("Daemon VPN policy update failed: ${failure.describe()}", failure)
            }
        } finally {
            daemonRetries.attempted()
        }
        // A successful reply or a lost one may both have changed the Android policy.
        return read(enabled)
    }
}

internal fun attachedVpnPolicy(
    method: Method<VpnPolicyParams, Unit>,
    attachment: DaemonRegistry.Attachment?,
    clientFor: (DaemonRegistry.Attachment) -> DaemonClient,
): VpnPolicyRecovery.DaemonPolicy? {
    val live = attachment?.takeIf { it.daemon.asBinder().isBinderAlive } ?: return null
    return VpnPolicyRecovery.DaemonPolicy(live.generation) { enabled ->
        clientFor(live).call(method, VpnPolicyParams(enabled))
    }
}

private fun ProfileVpnReadiness.needsPolicyChange(enabled: Boolean): Boolean =
    if (enabled) {
        this == ProfileVpnReadiness.NEEDS_CONFIGURATION || this == ProfileVpnReadiness.NEEDS_AUTHORIZATION
    } else {
        this == ProfileVpnReadiness.NEEDS_CLEAR
    }

/** Backs off retriable failures and waits for a new attachment after a rejected operation. */
private class VpnPolicyRetries(private val backoff: VpnStartBackoff) {
    private var attachmentGeneration: Long? = null
    private var desired: Boolean? = null
    private var permissionDenials = 0
    private var rejected = false

    fun canAttempt(generation: Long, enabled: Boolean): Boolean {
        if (attachmentGeneration != generation) {
            attachmentGeneration = generation
            permissionDenials = 0
            rejected = false
            backoff.reset()
        }
        if (desired != enabled) {
            desired = enabled
            backoff.reset()
        }
        return !rejected && !backoff.waiting()
    }

    fun attempted() = backoff.arm()

    fun succeeded() {
        permissionDenials = 0
    }

    fun failed(code: ErrorCode): Boolean {
        if (code == ErrorCode.PERMISSION_DENIED) {
            // The Companion provider can publish the attachment before Daemon publishes its caller.
            // Allow one retry after backoff, then wait for a new attachment.
            permissionDenials++
            rejected = permissionDenials >= 2
            return permissionDenials == 1
        }
        rejected = code == ErrorCode.UNKNOWN_METHOD || code == ErrorCode.BAD_REQUEST || code == ErrorCode.PROTOCOL
        return true
    }

    fun resetDelay() = backoff.reset()
}
