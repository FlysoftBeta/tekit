package app.tekit.daemon

import android.app.IActivityTaskManager
import android.app.usage.IUsageStatsManager
import android.content.IContentProvider
import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.IWindowManager
import app.tekit.daemon.system.ProviderClient
import app.tekit.protocol.Endpoints
import app.tekit.protocol.AppRole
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
    private class Attachment(val provider: IContentProvider, val session: AppSession) : IBinder.DeathRecipient {
        val binder: IBinder = provider.asBinder()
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

    @Volatile
    private var targetUserId: Int = Endpoints.USER_ID

    /** Chooses which Android user's exported provider receives this daemon's binder. */
    fun setTargetUser(userId: Int) {
        if (userId < 0) return
        if (targetUserId == userId) return
        targetUserId = userId
        Log.i(TAG, "bridge target user changed to $userId")
        reattach()
    }

    fun requestActionKeyDehydrate() {
        val attachment = current ?: return
        callForActionKey(attachment, Endpoints.BRIDGE_METHOD_ACTION_KEY_DEHYDRATE)
    }

    fun closeDockFromActionKey(): Boolean {
        val attachment = current ?: return false
        val reply = callForActionKey(attachment, Endpoints.BRIDGE_METHOD_ACTION_KEY_CLOSE_DOCK)
        if (reply == null || !reply.containsKey(Endpoints.BRIDGE_REPLY_DOCK_CLOSED)) {
            throw RpcException(ErrorCode.PROTOCOL, "the App bridge returned no Dock close result")
        }
        return reply.getBoolean(Endpoints.BRIDGE_REPLY_DOCK_CLOSED)
    }

    private fun callForActionKey(attachment: Attachment, method: String): Bundle? {
        val authority = Endpoints.BRIDGE_AUTHORITY
        return providers.call(
            attachment.provider,
            authority,
            method,
            null,
            Bundle().apply { putBinder(Endpoints.BRIDGE_EXTRA_DAEMON, daemon) },
        )
    }

    /** Starts the attach loop; a second call while it runs is ignored. */
    fun start() {
        synchronized(guard) {
            if (job?.isActive == true) {
                return
            }
            job = scope.launch(Dispatchers.IO) { run() }
        }
    }

    /**
     * Pushes the daemon binder into the App once, before this instance owns the lock, and waits up
     * to [timeoutMs] for it. The App then holds both daemons, so the running one can leave without
     * the App ever being disconnected. The session is not published; [start] does that later.
     *
     * An App process that outlived the replacement of its package runs the replaced APK. It is
     * ended once, and the next attempt starts it from the installed APK. A persistent one would be
     * restarted from the replaced APK, so it is left running and reported as
     * [Announcement.PERSISTENT]: it can only be ended once the running daemon, which may keep the
     * App in the persistent list, has left.
     */
    fun announce(timeoutMs: Long): Announcement {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var mayEndProcess = true
        while (true) {
            val answer = try {
                val attachment = attach()
                unlink(attachment)
                val session = attachment.session
                appProcessAnswer(session.processSourceDir, session.sourceDir)
            } catch (failure: RpcException) {
                Log.i(TAG, "could not announce to the App yet: ${failure.describe()}")
                appProcessFailure(failure)
            }
            if (answer == AppProcessAnswer.CURRENT) {
                return Announcement.ANSWERED
            }
            if (answer == AppProcessAnswer.REPLACED) {
                if (isPersistent()) {
                    Log.i(TAG, "the App process runs a replaced APK and is persistent")
                    return Announcement.PERSISTENT
                }
                if (!mayEndProcess) {
                    Log.w(TAG, "the App process still runs a replaced APK")
                    return Announcement.ANSWERED
                }
                mayEndProcess = false
                endReplacedProcess()
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                return Announcement.NO_ANSWER
            }
            SystemClock.sleep(ANNOUNCE_RETRY_MS)
        }
    }

    /** An unreadable process counts as persistent: the steps for that also end an ordinary one. */
    private fun isPersistent(): Boolean = try {
        providers.isPersistent(Endpoints.APP_PACKAGE)
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the App process: ${failure.describe()}", failure)
        true
    }

    private fun endReplacedProcess() {
        try {
            val ended = providers.endProcess(Endpoints.APP_PACKAGE)
            Log.i(TAG, "the App process runs a replaced APK; ended: $ended")
        } catch (failure: RpcException) {
            Log.w(TAG, "could not end the replaced App process: ${failure.describe()}", failure)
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
        val target = targetUserId
        val handle = providers.open(Endpoints.BRIDGE_AUTHORITY, target)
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
            val session = sessionFrom(reply, target)
            val attachment = Attachment(provider, session)
            try {
                attachment.binder.linkToDeath(attachment, 0)
            } catch (failure: RemoteException) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the App died while attaching", failure)
            }
            return attachment
        } finally {
            handle.close()
        }
    }

    private fun sessionFrom(reply: Bundle, targetUserId: Int): AppSession = try {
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
        if (appUid / PER_USER_RANGE != targetUserId) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "the App uid $appUid does not belong to target user $targetUserId",
            )
        }
        val role = reply.getString(Endpoints.BRIDGE_REPLY_ROLE)?.let { value ->
            AppRole.entries.firstOrNull { it.name == value }
                ?: throw RpcException(ErrorCode.PROTOCOL, "unknown App role: $value")
        } ?: if (targetUserId == Endpoints.USER_ID) {
            // Replies from pre-Companion builds have no role fields; only user 0 can be Main.
            AppRole.MAIN
        } else {
            throw RpcException(ErrorCode.PROTOCOL, "the Companion bridge reply has no role")
        }
        val userId = if (reply.containsKey(Endpoints.BRIDGE_REPLY_USER_ID)) {
            requiredInt(reply, Endpoints.BRIDGE_REPLY_USER_ID)
        } else if (targetUserId == Endpoints.USER_ID) {
            Endpoints.USER_ID
        } else {
            throw RpcException(ErrorCode.PROTOCOL, "the Companion bridge reply has no userId")
        }
        val expectedRole = if (targetUserId == Endpoints.USER_ID) AppRole.MAIN else AppRole.COMPANION
        if (userId != targetUserId || role != expectedRole) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "bridge reply role $role user $userId does not match target user $targetUserId",
            )
        }
        AppSession(
            role = role,
            userId = userId,
            appUid = appUid,
            packageName = requiredString(reply, Endpoints.BRIDGE_REPLY_PACKAGE),
            sourceDir = requiredString(reply, Endpoints.BRIDGE_REPLY_SOURCE_DIR),
            processSourceDir = reply.getString(Endpoints.BRIDGE_REPLY_PROCESS_SOURCE_DIR),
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
        const val ANNOUNCE_RETRY_MS = 200L
        const val PER_USER_RANGE = 100_000
    }
}

/** How [AppBridge.announce] ended. */
internal enum class Announcement {
    /** The App holds this daemon's binder. */
    ANSWERED,

    /** The App process runs a replaced APK and is persistent. */
    PERSISTENT,

    /** The App could not be reached in time. */
    NO_ANSWER,
}

/** What one announce attempt tells about the App process. */
internal enum class AppProcessAnswer {
    /** The process runs the installed APK. */
    CURRENT,

    /** The process runs an APK that has been replaced. */
    REPLACED,

    /** No answer; the App is absent, starting or being replaced. */
    NONE,
}

/**
 * A process that does not report its own APK path runs a build without that reply key, which cannot
 * be the installed build because the announcing daemon comes from the same APK.
 */
internal fun appProcessAnswer(processSourceDir: String?, sourceDir: String): AppProcessAnswer =
    if (processSourceDir == sourceDir) AppProcessAnswer.CURRENT else AppProcessAnswer.REPLACED

/**
 * A running App refuses the attach with [IllegalStateException] when it cannot describe its
 * package, for example because the APK it was started from is gone.
 */
internal fun appProcessFailure(failure: RpcException): AppProcessAnswer =
    if (failure.cause is IllegalStateException) AppProcessAnswer.REPLACED else AppProcessAnswer.NONE
