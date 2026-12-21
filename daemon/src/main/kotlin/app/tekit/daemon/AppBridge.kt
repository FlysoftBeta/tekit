package app.tekit.daemon

import android.app.IActivityTaskManager
import android.app.usage.IUsageStatsManager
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
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Pushes the daemon binder into the App through the App's exported bridge provider.
 *
 * The App may be starting, restarting or reinstalling, so attachment is a loop: while no reply
 * arrives it retries every [RETRY_MS]. Once attached it waits for the provider binder to die and
 * then attaches again. The provider handle is closed after the attach call, but the
 * provider binder is kept linked for death notification. The authoritative session belongs to
 * [DaemonAppSessions]. [onAttached] publishes a reply and [onDetached] withdraws it. The bridge opens the
 * provider in [appUserId] and verifies the reply identifies the App in that same user. Primary
 * uses the configured Managed Profile and Companion uses Main User.
 */
internal class AppBridge(
    private val providers: ProviderClient,
    private val daemon: IBinder,
    scope: CoroutineScope,
    private val appUserId: Int,
    private val onAttached: (AppSession) -> Unit,
    private val onDetached: () -> Unit,
) {
    private class Attachment(val binder: IBinder, val session: AppSession) : IBinder.DeathRecipient {
        val gone = CompletableDeferred<Unit>()

        override fun binderDied() {
            gone.complete(Unit)
        }
    }

    private val connection = AppBridgeConnection<Attachment>(
        scope = CoroutineScope(scope.coroutineContext + Dispatchers.IO),
        publishSession = { onAttached(it.session) },
        withdrawSession = ::withdrawSession,
        release = ::unlink,
    )

    /** Starts the attach loop; a second call while it runs is ignored. */
    fun start() = connection.start(::run)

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
                AppProcessAnswer.CURRENT
            } catch (failure: RpcException) {
                Log.i(TAG, "could not announce to the App in user $appUserId: ${failure.describe()}")
                appProcessFailure(failure)
            }
            if (answer == AppProcessAnswer.CURRENT) {
                return Announcement.ANSWERED
            }
            if (answer == AppProcessAnswer.REPLACED && mayEndProcess) {
                if (isPersistent()) {
                    Log.i(TAG, "the App process runs a replaced APK and is persistent")
                    return Announcement.PERSISTENT
                }
                mayEndProcess = false
                endReplacedProcess()
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                if (answer == AppProcessAnswer.REPLACED) {
                    Log.w(TAG, "the App process still runs a replaced APK")
                }
                return Announcement.NO_ANSWER
            }
            SystemClock.sleep(ANNOUNCE_RETRY_MS)
        }
    }

    /** An unreadable process counts as persistent: the steps for that also end an ordinary one. */
    private fun isPersistent(): Boolean = try {
        providers.isPersistent(Endpoints.APP_PACKAGE, appUserId)
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the App process in user $appUserId: ${failure.describe()}", failure)
        true
    }

    private fun endReplacedProcess() {
        try {
            val ended = providers.endProcess(Endpoints.APP_PACKAGE, appUserId)
            Log.i(TAG, "the App process in user $appUserId runs a replaced APK (ended=$ended)")
        } catch (failure: RpcException) {
            Log.w(TAG, "could not end the replaced App process in user $appUserId: ${failure.describe()}", failure)
        }
    }

    /** Permanently stops the loop and withdraws any published session. */
    fun stop() = connection.stop()

    private suspend fun run() {
        while (currentCoroutineContext().isActive) {
            val next = try {
                attach()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                Log.d(TAG, "App bridge attach pending for user $appUserId: ${failure.describe()}")
                null
            } catch (failure: Throwable) {
                Log.w(TAG, "App bridge attach failed for user $appUserId: ${failure.describe()}", failure)
                null
            }
            if (next == null || !publish(next)) {
                delay(RETRY_MS)
                continue
            }
            try {
                next.gone.await()
                Log.i(TAG, "the App bridge in user $appUserId went away")
            } finally {
                connection.detach(next)
            }
        }
    }

    private fun publish(attachment: Attachment): Boolean = try {
        connection.publish(attachment)
    } catch (failure: Throwable) {
        Log.e(TAG, "could not publish the App session for user $appUserId: ${failure.describe()}", failure)
        false
    }

    private fun withdrawSession() {
        try {
            onDetached()
        } catch (failure: Throwable) {
            Log.e(TAG, "could not withdraw the App session for user $appUserId: ${failure.describe()}", failure)
        }
    }

    private fun attach(): Attachment {
        var linked: Attachment? = null
        return try {
            providers.open(Endpoints.BRIDGE_AUTHORITY, appUserId).use { handle ->
                val provider = handle.provider
                val extras = Bundle().apply {
                    putBinder(Endpoints.BRIDGE_EXTRA_DAEMON, daemon)
                    putString(Endpoints.BRIDGE_EXTRA_PRODUCT_VERSION, DaemonVersion.productVersion)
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
                linked = attachment
                attachment
            }
        } catch (failure: Throwable) {
            linked?.let(::unlink)
            throw failure
        }
    }

    private fun sessionFrom(reply: Bundle): AppSession = try {
        val versionCode = bridgeSessionVersionCode(
            replyProductVersion = reply.getString(Endpoints.BRIDGE_REPLY_PRODUCT_VERSION),
            replyVersionCode = optionalInt(reply, Endpoints.BRIDGE_REPLY_VERSION_CODE),
        )
        val userId = bridgeSessionUserId(
            optionalInt(reply, Endpoints.BRIDGE_REPLY_APP_USER_ID),
            appUserId,
        )
        val appUid = optionalInt(reply, Endpoints.BRIDGE_REPLY_APP_UID)
            ?: throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has no appUid")
        val packageName = requiredString(reply, Endpoints.BRIDGE_REPLY_PACKAGE)
        val versionName = requiredString(reply, Endpoints.BRIDGE_REPLY_VERSION_NAME)
        requireBridgeSessionIdentity(appUid, userId, packageName, versionName)
        val sourceDir = requiredString(reply, Endpoints.BRIDGE_REPLY_SOURCE_DIR)
        val processSourceDir = requiredString(reply, Endpoints.BRIDGE_REPLY_PROCESS_SOURCE_DIR)
        if (appProcessAnswer(processSourceDir, sourceDir) == AppProcessAnswer.REPLACED) {
            val message = "the App process runs $processSourceDir, installed APK is $sourceDir"
            throw RpcException(ErrorCode.PROTOCOL, message, IllegalStateException(message))
        }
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
        AppSession(
            appUid = appUid,
            userId = userId,
            packageName = packageName,
            sourceDir = sourceDir,
            versionCode = versionCode,
            versionName = versionName,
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

    /** Reads an identity field with a sentinel outside the valid range of each field. */
    private fun optionalInt(reply: Bundle, key: String): Int? =
        reply.getInt(key, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }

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
            Log.w(TAG, "could not unlink the App death recipient: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-bridge"
        const val RETRY_MS = 1_000L
        const val ANNOUNCE_RETRY_MS = 200L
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
 * The process must report the path of the installed APK as its startup path.
 */
internal fun appProcessAnswer(processSourceDir: String, sourceDir: String): AppProcessAnswer =
    if (processSourceDir == sourceDir) AppProcessAnswer.CURRENT else AppProcessAnswer.REPLACED

/**
 * A running App refuses the attach with [IllegalStateException] when it cannot describe its
 * package, for example because the APK it was started from is gone.
 */
internal fun appProcessFailure(failure: RpcException): AppProcessAnswer =
    if (failure.cause is IllegalStateException) AppProcessAnswer.REPLACED else AppProcessAnswer.NONE

/**
 * Validates the reply's user against the bridge's expected App user. A reply without the user key
 * or from another user is rejected.
 */
internal fun bridgeSessionUserId(replyUserId: Int?, expectedUserId: Int): Int {
    if (replyUserId == null) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply has no userId",
        )
    }
    if (replyUserId != expectedUserId) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply is for user $replyUserId, not expected user $expectedUserId",
        )
    }
    return expectedUserId
}

/** Checks the package, Android version name and application UID for the validated user. */
internal fun requireBridgeSessionIdentity(
    appUid: Int,
    userId: Int,
    packageName: String,
    versionName: String,
) {
    val appId = appUid % Endpoints.USER_ID_RANGE
    if (appId !in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID ||
        appUid / Endpoints.USER_ID_RANGE != userId
    ) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply has invalid appUid $appUid for user $userId",
        )
    }
    if (packageName != Endpoints.APP_PACKAGE) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App bridge reply has packageName $packageName, expected ${Endpoints.APP_PACKAGE}",
        )
    }
    if (versionName != DaemonVersion.name) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App versionName $versionName does not match ${DaemonVersion.name}",
        )
    }
}

/** Checks the App's product version and Android package code before accepting session data. */
internal fun bridgeSessionVersionCode(replyProductVersion: String?, replyVersionCode: Int?): Int {
    if (replyProductVersion.isNullOrBlank()) {
        throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has no productVersion")
    }
    if (replyProductVersion != DaemonVersion.productVersion) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App productVersion $replyProductVersion does not match ${DaemonVersion.productVersion}",
        )
    }
    if (replyVersionCode == null) {
        throw RpcException(ErrorCode.PROTOCOL, "the App bridge reply has no versionCode")
    }
    if (replyVersionCode <= 0 || replyVersionCode != DaemonVersion.code) {
        throw RpcException(
            ErrorCode.PROTOCOL,
            "the App versionCode $replyVersionCode does not match ${DaemonVersion.code}",
        )
    }
    return replyVersionCode
}
