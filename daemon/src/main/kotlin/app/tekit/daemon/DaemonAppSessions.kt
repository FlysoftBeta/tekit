package app.tekit.daemon

import android.os.IBinder
import android.util.Log
import app.tekit.daemon.system.ProviderClient
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope

/** Owns the Primary binding and Main User Companion session published by the App bridges. */
internal class DaemonAppSessions(
    providers: ProviderClient,
    daemon: IBinder,
    scope: CoroutineScope,
    targets: DaemonBridgeTargets,
    private val firstPrimary: CompletableJob,
    private val initializePrimary: () -> Unit,
    private val onCompanionAttached: (AppSession) -> Unit,
) {
    @Volatile
    var primaryBinding: PrimaryBinding? = null
        private set

    @Volatile
    var companionSession: AppSession? = null
        private set

    private val primaryBridge = AppBridge(
        providers = providers,
        daemon = daemon,
        scope = scope,
        appUserId = targets.primaryUserId,
        onAttached = ::attachPrimary,
        onDetached = ::detachPrimary,
    )

    private val companionBridge = AppBridge(
        providers = providers,
        daemon = daemon,
        scope = scope,
        appUserId = targets.companionUserId,
        onAttached = ::attachCompanion,
        onDetached = ::detachCompanion,
    )

    fun start() = primaryBridge.start()

    fun announce(timeoutMs: Long): Announcement = primaryBridge.announce(timeoutMs)

    fun stopPrimary() = primaryBridge.stop()

    fun stopCompanion() = companionBridge.stop()

    private fun attachPrimary(session: AppSession) {
        val binding = PrimaryBinding(session)
        initializePrimary()
        primaryBinding = binding
        firstPrimary.complete()
        // Begin offering the daemon to Companion once the first Primary binding is published.
        companionBridge.start()
        Log.i(
            TAG,
            "Primary ${session.packageName} ${DaemonVersion.productVersion} (versionCode ${session.versionCode}) " +
                "attached as uid ${session.appUid} in Managed Profile user ${session.userId}",
        )
    }

    private fun detachPrimary() {
        val detached = primaryBinding
        primaryBinding = null
        if (detached != null) {
            Log.i(TAG, "Primary detached from Managed Profile user ${detached.session.userId}")
        }
    }

    private fun attachCompanion(session: AppSession) {
        companionSession = session
        Log.i(
            TAG,
            "Companion ${session.packageName} ${DaemonVersion.productVersion} " +
                "(versionCode ${session.versionCode}) attached as uid ${session.appUid} in Main User",
        )
        onCompanionAttached(session)
    }

    private fun detachCompanion() {
        if (companionSession != null) {
            Log.i(TAG, "Companion detached from Main User")
        }
        companionSession = null
    }

    private companion object {
        const val TAG = "tekit-daemon"
    }
}
