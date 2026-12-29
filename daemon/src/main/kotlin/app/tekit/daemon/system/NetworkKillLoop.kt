package app.tekit.daemon.system

import android.app.IActivityManager
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Repeats two writes while tekit is being unhidden: the system private DNS hostname is pointed at
 * `127.0.0.1`, and the OEM mdmservice UID is killed through `IActivityManager.killUid`.
 *
 * The caller starts the loop before the unhide and stops it after the synchronous VPN ensure pass
 * that follows the unhide. [stop] cancels the loop and returns private DNS to its default automatic
 * mode. Each action is best effort; a failure is logged and the loop continues.
 */
internal class NetworkKillLoop(
    private val setPrivateDns: () -> Unit,
    private val killMdmService: () -> Unit,
    private val resetPrivateDns: () -> Unit = {},
    private val intervalMs: Long = INTERVAL_MS,
    private val onFailure: (String, Throwable) -> Unit = { what, failure ->
        Log.w(TAG, "$what failed: ${failure.describe()}", failure)
    },
) {
    constructor(settings: SettingsStore, packages: Packages) : this(
        setPrivateDns = {
            settings.putGlobal(PRIVATE_DNS_SPECIFIER, PRIVATE_DNS_HOSTNAME)
            settings.putGlobal(PRIVATE_DNS_MODE, PRIVATE_DNS_MODE_HOSTNAME)
        },
        killMdmService = { killMdmServiceUid(packages) },
        resetPrivateDns = { resetDefaultPrivateDns(settings) },
    )

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            step("set the private DNS hostname") { setPrivateDns() }
            step("kill ${Endpoints.MDM_SERVICE_PACKAGE}") { killMdmService() }
            delay(intervalMs)
        }
    }

    /** Cancels the loop, waits for it to end, then restores the default private DNS settings. */
    suspend fun stop(job: Job) {
        withContext(NonCancellable) {
            job.cancelAndJoin()
            step("restore the default private DNS settings") { resetPrivateDns() }
        }
    }

    private fun step(what: String, block: () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Throwable) {
            onFailure(what, failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-network-kill"
        const val PRIVATE_DNS_HOSTNAME = "127.0.0.1"
        const val PRIVATE_DNS_MODE_HOSTNAME = "hostname"
        const val INTERVAL_MS = 100L
    }
}

private const val PRIVATE_DNS_SPECIFIER = "private_dns_specifier"
private const val PRIVATE_DNS_MODE = "private_dns_mode"
private const val PRIVATE_DNS_MODE_DEFAULT = "opportunistic"
private const val PER_USER_RANGE = 100_000
private const val KILL_REASON = "tekit: network kill loop"

/** Returns private DNS to automatic mode and removes the manual provider hostname. */
private fun resetDefaultPrivateDns(settings: SettingsStore) {
    settings.putGlobal(PRIVATE_DNS_MODE, PRIVATE_DNS_MODE_DEFAULT)
    settings.putGlobal(PRIVATE_DNS_SPECIFIER, null)
}

/** Kills every process of [packages]'s mdmservice user id; a missing package is a no-op. */
private fun killMdmServiceUid(packages: Packages) {
    val uid = try {
        packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) return
        throw failure
    }
    val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")
    activityManager.killUid(
        uid % PER_USER_RANGE,
        uid / PER_USER_RANGE,
        KILL_REASON,
    )
}
