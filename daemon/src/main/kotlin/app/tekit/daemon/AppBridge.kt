package app.tekit.daemon

import android.app.IActivityTaskManager
import android.app.usage.IUsageStatsManager
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import android.view.IWindowManager
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pushes the daemon binder into the App through the App's exported bridge provider.
 *
 * The App may be starting, restarting or reinstalling, so attachment is a loop: while no reply
 * arrives it retries every [RETRY_MS]; once attached it waits for the provider binder to die or for
 * [reattach] and then attaches again. The provider handle is closed after the attach call, but the
 * provider binder is kept linked for death notification. The authoritative session belongs to
 * [DaemonRuntime]: [onAttached] publishes a reply, [onDetached] withdraws it.
 */
internal class AppBridge(
    private val providers: ProviderClient,
    private val daemon: IBinder,
    private val scope: CoroutineScope,
    private val onAttached: (AppSession) -> Unit,
    private val onDetached: () -> Unit,
) {
    private class Attachment(val binder: IBinder, val session: AppSession) : IBinder.DeathRecipient {
        val gone = CompletableDeferred<Unit>()

        override fun binderDied() {
            gone.complete(Unit)
        }
    }

    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val guard = Any()
    private var job: Job? = null

    @Volatile
    private var current: Attachment? = null

    /** Starts the attach loop; a second call while it runs is ignored. */
    fun start() {
        synchronized(guard) {
            if (job?.isActive == true) {
                return
            }
            job = scope.launch(Dispatchers.IO) { run() }
        }
    }

    /** Asks the loop to push this daemon's binder into the App again. */
    fun reattach() {
        kick.trySend(Unit)
    }

    /** Stops the loop and drops the current death recipient. */
    fun stop() {
        val running = synchronized(guard) {
            val active = job
            job = null
            active
        }
        running?.cancel()
        val attachment = current
        current = null
        if (attachment != null) {
            unlink(attachment)
        }
    }

    private enum class End {
        DEATH,
        REATTACH,
    }

    private suspend fun run() {
        try {
            while (currentCoroutineContext().isActive) {
                val next = try {
                    attach()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: RpcException) {
                    Log.d(TAG, "App bridge attach pending: ${failure.describe()}")
                    null
                } catch (failure: Throwable) {
                    Log.w(TAG, "App bridge attach failed: ${failure.describe()}", failure)
                    null
                }
                if (next == null) {
                    clearIfDead()
                    withTimeoutOrNull(RETRY_MS) { kick.receive() }
                    continue
                }
                val previous = current
                current = next
                try {
                    onAttached(next.session)
                    Log.i(TAG, "attached to ${next.session.packageName} (uid ${next.session.appUid})")
                } catch (failure: Throwable) {
                    Log.e(TAG, "could not publish the App session: ${failure.describe()}", failure)
                } finally {
                    if (previous != null && previous !== next) {
                        unlink(previous)
                    }
                }
                val end = select<End> {
                    next.gone.onAwait {
                        Log.i(TAG, "the App went away; attaching again")
                        End.DEATH
                    }
                    kick.onReceive {
                        Log.i(TAG, "the App asked for a new attach")
                        End.REATTACH
                    }
                }
                if (end == End.DEATH) {
                    clearIfCurrent(next)
                }
            }
        } finally {
            val attachment = current
            current = null
            if (attachment != null) {
                unlink(attachment)
            }
        }
    }

    /** Withdraws the published session when the App died during an attach attempt. */
    private fun clearIfDead() {
        val attachment = current ?: return
        if (attachment.gone.isCompleted) {
            clearIfCurrent(attachment)
        }
    }

    private fun clearIfCurrent(attachment: Attachment) {
        synchronized(guard) {
            if (current !== attachment) {
                return
            }
            current = null
        }
        unlink(attachment)
        try {
            onDetached()
        } catch (failure: Throwable) {
            Log.e(TAG, "could not withdraw the App session: ${failure.describe()}", failure)
        }
    }

    private fun attach(): Attachment {
        val handle = providers.open(Endpoints.BRIDGE_AUTHORITY)
        try {
            val provider = handle.provider
            val extras = Bundle().apply {
                putBinder(Endpoints.BRIDGE_EXTRA_DAEMON, daemon)
                putInt(Endpoints.BRIDGE_EXTRA_PROTOCOL, Endpoints.PROTOCOL_VERSION)
                putInt(Endpoints.BRIDGE_EXTRA_PID, Process.myPid())
                putInt(Endpoints.BRIDGE_EXTRA_UID, Process.myUid())
            }
            val reply = providers.call(
                provider,
                Endpoints.BRIDGE_AUTHORITY,
                Endpoints.BRIDGE_METHOD_ATTACH,
                null,
                extras,
            ) ?: throw RpcException(ErrorCode.PROTOCOL, "the App bridge attach returned no reply")
            val session = sessionFrom(reply)
            val binder = provider.asBinder()
            val attachment = Attachment(binder, session)
            try {
                binder.linkToDeath(attachment, 0)
            } catch (failure: RemoteException) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the App died while attaching", failure)
            }
            return attachment
        } finally {
            handle.close()
        }
    }

    private fun sessionFrom(reply: Bundle): AppSession = try {
        val packageManager = reply.getBinder(Endpoints.BRIDGE_REPLY_PACKAGE_MANAGER)
            ?.let { binder -> IPackageManager.Stub.asInterface(binder) }
            ?: throw RpcException(
                ErrorCode.PROTOCOL,
                "the App bridge reply has no packageManager binder",
            )
        val packageInstaller = reply.getBinder(Endpoints.BRIDGE_REPLY_PACKAGE_INSTALLER)
            ?.let { binder -> IPackageInstaller.Stub.asInterface(binder) }
            ?: throw RpcException(
                ErrorCode.PROTOCOL,
                "the App bridge reply has no packageInstaller binder",
            )
        val windowManager = reply.getBinder(Endpoints.BRIDGE_REPLY_WINDOW_MANAGER)
            ?.let { binder -> IWindowManager.Stub.asInterface(binder) }
            ?: throw RpcException(
                ErrorCode.PROTOCOL,
                "the App bridge reply has no windowManager binder",
            )
        val activityTaskManager = reply.getBinder(Endpoints.BRIDGE_REPLY_ACTIVITY_TASK_MANAGER)
            ?.let { binder -> IActivityTaskManager.Stub.asInterface(binder) }
        val usageStatsManager = reply.getBinder(Endpoints.BRIDGE_REPLY_USAGE_STATS_MANAGER)
            ?.let { binder -> IUsageStatsManager.Stub.asInterface(binder) }
            ?: throw RpcException(
                ErrorCode.PROTOCOL,
                "the App bridge reply has no usageStatsManager binder",
            )
        val appUid = requiredInt(reply, Endpoints.BRIDGE_REPLY_APP_UID)
        if (appUid < 0) {
            throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has appUid $appUid")
        }
        AppSession(
            appUid = appUid,
            packageName = requiredString(reply, Endpoints.BRIDGE_REPLY_PACKAGE),
            sourceDir = requiredString(reply, Endpoints.BRIDGE_REPLY_SOURCE_DIR),
            nativeLibraryDir = requiredString(reply, Endpoints.BRIDGE_REPLY_NATIVE_LIBRARY_DIR),
            primaryAbi = requiredString(reply, Endpoints.BRIDGE_REPLY_PRIMARY_ABI),
            versionCode = requiredInt(reply, Endpoints.BRIDGE_REPLY_VERSION_CODE),
            versionName = requiredString(reply, Endpoints.BRIDGE_REPLY_VERSION_NAME),
            signature = requiredString(reply, Endpoints.BRIDGE_REPLY_SIGNATURE),
            md5 = requiredString(reply, Endpoints.BRIDGE_REPLY_MD5),
            size = requiredLong(reply, Endpoints.BRIDGE_REPLY_SIZE),
            packageManager = packageManager,
            packageInstaller = packageInstaller,
            windowManager = windowManager,
            activityTaskManager = activityTaskManager,
            usageStatsManager = usageStatsManager,
        )
    } catch (failure: RuntimeException) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply is malformed: ${failure.describe()}",
            failure,
        )
    }

    private fun requiredString(reply: Bundle, key: String): String =
        reply.getString(key) ?: throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply has no $key",
        )

    private fun requiredInt(reply: Bundle, key: String): Int =
        if (reply.containsKey(key)) {
            reply.getInt(key)
        } else {
            throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has no $key")
        }

    private fun requiredLong(reply: Bundle, key: String): Long =
        if (reply.containsKey(key)) {
            reply.getLong(key)
        } else {
            throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has no $key")
        }

    private fun unlink(attachment: Attachment) {
        try {
            attachment.binder.unlinkToDeath(attachment, 0)
        } catch (failure: RemoteException) {
            // The App is already gone; there is no local death recipient left.
        } catch (failure: RuntimeException) {
            // The recipient was already unlinked by another path.
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-bridge"
        const val RETRY_MS = 1_000L
    }
}
