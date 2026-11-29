package app.tekit

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.LauncherAppRow
import app.tekit.protocol.LauncherEnsureParams
import app.tekit.protocol.LauncherRemoveParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns tekit's rows in the OEM launcher's per-user hidden application table.
 *
 * The App holds only the login trigger; teksystemd reads the identity. A daemon connection and a
 * login change both upsert every managed app for the logged-in user, which also repairs rows lost
 * to a crashed daemon, a missing launcher database or a process restart; an install or uninstall
 * is applied to the single package directly.
 */
internal object LauncherSync {
    private const val TAG = "LauncherSync"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Serialises the triggers so their calls reach teksystemd in the order they were observed. */
    private val callLock = Mutex()

    /** Packages whose rows still have to be deleted; a failure waits for the next connection. */
    private val pendingRemovals = mutableSetOf<String>()

    private var started = false

    fun start(application: Application) {
        if (started) return
        started = true
        UnlockState.runWhenUnlocked(application) { startLocked(application) }
    }

    private fun startLocked(application: Application) {
        IflyLoginObserver.start(application)
        scope.launch { watchManagedApps(application) }
        scope.launch { watchDaemon(application) }
        scope.launch { watchLoginChanges(application) }
        Log.i(TAG, "Launcher synchronization started")
    }

    private fun enqueue(work: suspend () -> Unit) {
        scope.launch {
            callLock.withLock { work() }
        }
    }

    private suspend fun watchManagedApps(application: Application) {
        var known: Set<String>? = null
        ProductRuntime.state.collect { state ->
            val managed = state?.managedApps.orEmpty().toSet()
            val previous = known
            known = managed
            // The first snapshot is only the baseline; the connection and login triggers sync all.
            if (previous == null) return@collect
            val added = managed - previous
            val removed = previous - managed
            if (added.isEmpty() && removed.isEmpty()) return@collect
            enqueue {
                for (packageName in removed) remove(packageName)
                if (added.isNotEmpty()) ensureForCurrentUser(application, added)
            }
        }
    }

    /**
     * Reacts once the daemon is usable and again whenever tekrootd is replaced: a self update runs
     * the new daemon against the old tekrootd for a moment, so a helper failure then must be
     * repaired after the new binary is launched.
     */
    private suspend fun watchDaemon(application: Application) {
        SystemdConnection.state
            .map { state ->
                if (state.connection is Connection.Connected) state.status?.rootd?.pid else null
            }
            .distinctUntilChanged()
            .collect { rootdPid ->
                if (rootdPid == null) return@collect
                enqueue { onDaemonReady(application) }
            }
    }

    private suspend fun watchLoginChanges(application: Application) {
        IflyLoginObserver.changes
            .drop(1)
            .collect {
                enqueue { ensureAllForCurrentLogin(application) }
            }
    }

    /** Applies the removals that failed while the daemon was away, then the recovery full sync. */
    private suspend fun onDaemonReady(application: Application) {
        flushPendingRemovals()
        ensureAllForCurrentLogin(application)
    }

    private suspend fun ensureAllForCurrentLogin(application: Application) {
        val login = readLogin() ?: return
        if (!login.loggedIn) return
        val managed = ProductRuntime.state.value?.managedApps.orEmpty()
        ensure(login.userId, installedRows(application, managed))
    }

    private suspend fun ensureForCurrentUser(application: Application, packages: Set<String>) {
        val login = readLogin() ?: return
        if (!login.loggedIn) return
        ensure(login.userId, installedRows(application, packages))
    }

    private suspend fun ensure(userId: String, rows: List<LauncherAppRow>) {
        if (rows.isEmpty()) return
        val result = try {
            SystemdConnection.call(Methods.SystemdLauncherEnsure, LauncherEnsureParams(userId, rows))
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not ensure ${rows.size} launcher row(s) for user $userId", failure)
            return
        }
        Log.i(TAG, "Launcher rows for user $userId: ${result.inserted} inserted, ${result.updated} updated")
    }

    private suspend fun remove(packageName: String) {
        val result = try {
            SystemdConnection.call(Methods.SystemdLauncherRemove, LauncherRemoveParams(packageName))
        } catch (failure: RpcException) {
            pendingRemovals += packageName
            Log.w(TAG, "Could not remove $packageName from the launcher; retrying on the next connection", failure)
            return
        }
        pendingRemovals -= packageName
        Log.i(TAG, "Removed $packageName from the launcher: ${result.deleted} row(s)")
    }

    private suspend fun flushPendingRemovals() {
        for (packageName in pendingRemovals.toList()) {
            remove(packageName)
        }
    }

    /** Pulls the identity afresh; teksystemd keeps no cache, so the App must not keep one either. */
    private suspend fun readLogin(): IflyLoginState? = try {
        SystemdConnection.call(Methods.SystemdIflyLogin, Unit)
    } catch (failure: RpcException) {
        Log.w(TAG, "Could not read the login state", failure)
        null
    }

    private fun installedRows(application: Application, packages: Collection<String>): List<LauncherAppRow> {
        val packageManager = application.packageManager
        return packages.mapNotNull { installedRow(packageManager, it) }
    }

    private fun installedRow(packageManager: PackageManager, packageName: String): LauncherAppRow? {
        val info = try {
            packageManager.getApplicationInfo(packageName, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            // The managed list drops a vanished package on its next refresh.
            return null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not read $packageName from PackageManager", failure)
            return null
        }
        return LauncherAppRow(packageName, label(packageManager, info, packageName))
    }

    private fun label(packageManager: PackageManager, info: ApplicationInfo, packageName: String): String =
        try {
            packageManager.getApplicationLabel(info).toString().ifBlank { packageName }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not read the label of $packageName", failure)
            packageName
        }
}
