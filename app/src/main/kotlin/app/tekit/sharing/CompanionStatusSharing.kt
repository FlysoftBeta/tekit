package app.tekit.sharing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.RemoteException
import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

private const val GRANT = "incoming"

internal class CompanionStatusSharing(
    private val context: Context,
    private val access: ProfileStatusAccess,
    private val preferenceSync: PrimaryPreferenceSync,
) {
    private val grantLock = Any()
    // One stalled query can finish in the background while a replacement request proceeds.
    private val grantQueries = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val approval = MutableStateFlow<IncomingStatusApproval?>(null)
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver

    suspend fun acceptGrant(
        intent: Intent,
        caller: ComponentName?,
        createEndpoint: (PrimaryPreferenceSync.Connection) -> PrimaryPreferenceSync.Endpoint,
    ): StatusGrantAcceptance {
        val startedIn = preferenceSync.currentManagementGeneration()
        val (uri, grant, deadlineMs) = companionStatusOperation(null) {
            parseCompanionGrantIntent(context, access, intent, caller)
        } ?: return StatusGrantAcceptance.Rejected
        return companionStatusOperation(StatusGrantAcceptance.Failed) {
            val attempt = IncomingStatusApproval(uri.toString())
            // Android 9 verifies the monitor regions in the individual grant operations.
            acceptStatusGrant(
                queryScope = grantQueries,
                deadlineMs = deadlineMs,
                nowMs = System::currentTimeMillis,
                reserve = { stillAccepting ->
                    reserveGrant(uri, grant, attempt) {
                        stillAccepting() && startedIn == preferenceSync.currentManagementGeneration()
                    } && grant.userId == access.managedProfileUser
                },
                query = { queryPrimary(uri) },
                complete = { bridge, stillAccepting ->
                    preferenceSync.open(
                        uri.toString(), grant, bridge, startedIn, createEndpoint,
                        canSelect = { stillAccepting() },
                        selectWithGrant = { select -> completeGrant(uri, grant, attempt, select) },
                    ) { withLocalStatusIdentity { isActive(uri, grant) } } != null
                },
                discard = { discardUnfinishedGrant(uri, attempt) },
            )
        }
    }

    private fun reserveGrant(
        uri: Uri,
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        stillAccepting: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        if (approval.value != null || !stillAccepting() || !access.companionAllowed() ||
            grant.userId != access.managedProfileUser
        ) {
            return@synchronized false
        }
        val previous = access.recordedUri(GRANT)
        if (previous != null && access.parseQualifiedUri(previous) != null && isPersisted(previous)) return@synchronized false
        val pendingRelease = access.recordedUri(REVOKING)
        if (pendingRelease != null) {
            if (pendingRelease == uri || access.parseQualifiedUri(pendingRelease) == null ||
                !access.hasReadablePrimaryGrant(uri, grant) || !stillAccepting() || !revokeRecordedGrant(pendingRelease)
            ) return@synchronized false
            if (!access.companionAllowed() || !access.hasReadablePrimaryGrant(uri, grant)) return@synchronized false
        }
        if (!stillAccepting()) return@synchronized false
        approval.value = attempt
        check(settings.edit().putString(GRANT, uri.toString()).commit())
        resolver.takePersistableUriPermission(uri, STATUS_READ)
        true
    }

    private fun completeGrant(
        uri: Uri,
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        select: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        val accepted = attempt.tryComplete(
            current = approval.value,
            recordedUri = settings.getString(GRANT, null),
            verifyGrant = {
                access.companionAllowed() && access.hasReadablePrimaryGrant(uri, grant) && isPersisted(uri)
            },
            select = select,
        )
        if (accepted) approval.value = null
        accepted
    }

    private fun discardUnfinishedGrant(uri: Uri, attempt: IncomingStatusApproval) {
        synchronized(grantLock) {
            if (approval.value !== attempt) return
            approval.value = null
            revokeRecordedGrant(uri)
        }
    }

    fun liveView(): CompanionStatusView = companionStatusOperation(CompanionStatusView.Unavailable) {
        val connection = preferenceSync.liveConnection()
        val preferences = connection?.synchronizedPreferences()
        if (connection != null && preferences != null) {
            CompanionStatusView.Ready(connection, preferences)
        } else {
            disconnectedView()
        }
    }

    private fun disconnectedView(): CompanionStatusView {
        if (!access.companionAllowed()) return CompanionStatusView.Unavailable
        val (uri) = synchronized(grantLock) {
            if (grantChangeInProgress()) return CompanionStatusView.Unavailable
            recordedGrant()
        } ?: return CompanionStatusView.Unpaired
        return if (isPersisted(uri)) CompanionStatusView.Unavailable else CompanionStatusView.Unpaired
    }

    fun savedGrantPresence(): Flow<Boolean> = incomingGrantPresence(settings)

    fun grantRefreshes(): Flow<Boolean> = incomingGrantRefreshes(settings, approval, grantLock)

    fun currentConnection(): PrimaryPreferenceSync.Connection? = preferenceSync.currentConnection()

    fun onManagementLost(worker: CoroutineScope) = preferenceSync.onManagementLost(worker)

    fun openPrimaryConnection(
        attempt: CompanionRefreshes.Attempt,
        createEndpoint: (PrimaryPreferenceSync.Connection) -> PrimaryPreferenceSync.Endpoint,
    ): PrimaryPreferenceSync.Connection? =
        companionStatusOperation(null) {
            val startedIn = preferenceSync.currentManagementGeneration()
            val (uri, grant) = activeGrant() ?: return@companionStatusOperation null
            if (!attempt.isOpening()) return@companionStatusOperation null
            // Acceptance can select a connection between the refresh's first check and the active grant check.
            preferenceSync.currentConnection()?.let { return@companionStatusOperation it.takeIf(attempt::tryBind) }
            val bridge = queryPrimary(uri) ?: return@companionStatusOperation null
            if (!attempt.isOpening()) return@companionStatusOperation null
            preferenceSync.open(
                uri.toString(), grant, bridge, startedIn, createEndpoint,
                canSelect = attempt::tryBind,
                selectWithGrant = { select -> withActiveGrant(uri, grant, select) == true },
            ) { withLocalStatusIdentity { isActive(uri, grant) } }
        }

    private fun activeGrant(): Pair<Uri, StatusGrant>? {
        val recorded = synchronized(grantLock) {
            if (grantChangeInProgress()) return null
            recordedGrant()
        } ?: return null
        val (uri, grant) = recorded
        if (isActive(uri, grant)) return recorded
        clearRevokedGrant(uri, grant)
        return null
    }

    private fun clearRevokedGrant(uri: Uri, grant: StatusGrant) {
        synchronized(grantLock) {
            if (grantChangeInProgress() || access.recordedUri(GRANT) != uri) return
            if (!access.companionAllowed() || !access.isPrimaryProfileAvailable(grant) || isPersisted(uri)) return
            check(settings.edit().remove(GRANT).commit()) { "Could not clear the revoked Companion grant" }
        }
    }

    private fun recordedGrant(): Pair<Uri, StatusGrant>? {
        val uri = access.recordedUri(GRANT) ?: return null
        val grant = access.parseQualifiedUri(uri) ?: return null
        return uri to grant
    }

    private fun isActive(uri: Uri, grant: StatusGrant): Boolean = withActiveGrant(uri, grant) { true } == true

    private fun <T> withActiveGrant(uri: Uri, grant: StatusGrant, action: () -> T): T? {
        if (!access.companionAllowed() || !access.hasReadablePrimaryGrant(uri, grant) || !isPersisted(uri)) return null
        return synchronized(grantLock) {
            if (grantChangeInProgress() || access.recordedUri(GRANT) != uri) null else action()
        }
    }

    private fun grantChangeInProgress(): Boolean = approval.value != null || settings.contains(REVOKING)

    private fun queryPrimary(uri: Uri): IPrimaryBridge? =
        resolver.query(uri, null, null, null, null)?.use(::readPrimaryBridge)

    fun revoke(): Boolean = companionStatusOperation(false) {
        synchronized(grantLock) {
            if (!access.companionAllowed()) return@synchronized false
            approval.value = null
            val uri = access.recordedUri(REVOKING) ?: access.recordedUri(GRANT) ?: return@synchronized true
            revokeRecordedGrant(uri)
        }
    }

    private fun revokeRecordedGrant(uri: Uri): Boolean = revokeStatusGrant(
        blockReads = {
            settings.edit().putString(REVOKING, uri.toString()).remove(GRANT).commit().also { blocked ->
                if (blocked) preferenceSync.revoke(uri.toString())
            }
        },
        release = { releaseGrant(uri) },
        clearRecord = { settings.edit().remove(REVOKING).commit() },
    )

    private fun releaseGrant(uri: Uri) {
        if (access.parseQualifiedUri(uri) == null || !isPersisted(uri)) return
        try {
            resolver.releasePersistableUriPermission(uri, STATUS_READ)
        } catch (failure: SecurityException) {
            if (isPersisted(uri)) throw failure
        }
    }

    private fun isPersisted(uri: Uri): Boolean = access.isPersisted(uri, resolver.persistedUriPermissions)

    private companion object {
        const val REVOKING = "incoming_revoking"
    }
}

internal suspend fun acceptStatusGrant(
    queryScope: CoroutineScope,
    deadlineMs: Long,
    nowMs: () -> Long,
    reserve: (() -> Boolean) -> Boolean,
    query: () -> IPrimaryBridge?,
    complete: (IPrimaryBridge, () -> Boolean) -> Boolean,
    discard: () -> Unit,
): StatusGrantAcceptance {
    val acceptance = currentCoroutineContext()
    val stillAccepting = { acceptance.isActive && pairingTimeRemainingMs(deadlineMs, nowMs()) > 0 }
    var accepted = false
    try {
        if (!reserve(stillAccepting)) return StatusGrantAcceptance.Failed
        val bridge = withTimeoutOrNull(pairingTimeRemainingMs(deadlineMs, nowMs())) {
            // The synchronous Provider call can outlive the wait and owns no grant state.
            val pending = queryScope.async { if (stillAccepting()) query() else null }
            try {
                pending.await()
            } finally {
                pending.cancel()
            }
        } ?: return StatusGrantAcceptance.Failed
        accepted = complete(bridge, stillAccepting)
        return if (accepted) StatusGrantAcceptance.Accepted else StatusGrantAcceptance.Failed
    } finally {
        if (!accepted) discard()
    }
}

internal fun incomingGrantRefreshes(
    settings: SharedPreferences,
    approval: StateFlow<IncomingStatusApproval?>,
    grantLock: Any,
): Flow<Boolean> = combine(incomingGrantChanges(settings), approval) { _, _ ->
    companionStatusOperation(null) { refreshGrantUri(settings, approval, grantLock) }
}.distinctUntilChanged().map { it != null }

// The notifications can arrive separately. Sample the approval and the record together.
private fun refreshGrantUri(
    settings: SharedPreferences,
    approval: StateFlow<IncomingStatusApproval?>,
    grantLock: Any,
): String? = synchronized(grantLock) {
    if (approval.value == null) settings.getString(GRANT, null) else null
}

internal fun incomingGrantPresence(settings: SharedPreferences): Flow<Boolean> =
    incomingGrantChanges(settings).map { settings.contains(GRANT) }.distinctUntilChanged()

private fun incomingGrantChanges(settings: SharedPreferences): Flow<Unit> = callbackFlow<Unit> {
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == GRANT) trySend(Unit)
    }
    settings.registerOnSharedPreferenceChangeListener(listener)
    trySend(Unit)
    awaitClose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
}.conflate()

internal fun readPrimaryBridge(cursor: Cursor): IPrimaryBridge? {
    if (cursor.columnCount != 0 || cursor.count != 0) return null
    val binder = cursor.extras.getBinder(STATUS_READER) ?: return null
    if (binder.interfaceDescriptor != IPrimaryBridge.DESCRIPTOR) return null
    return IPrimaryBridge.Stub.asInterface(binder)
}

internal enum class StatusGrantAcceptance { Accepted, Rejected, Failed }

internal inline fun <T> companionStatusOperation(fallback: T, action: () -> T): T = try {
    action()
} catch (failure: CancellationException) {
    throw failure
} catch (_: RemoteException) {
    fallback
} catch (_: RuntimeException) {
    fallback
}

internal sealed interface CompanionStatusView {
    data object Unpaired : CompanionStatusView
    data object Unavailable : CompanionStatusView
    data class Ready(
        val connection: PrimaryPreferenceSync.Connection,
        val preferences: SharedPrimaryPreferences,
    ) : CompanionStatusView
}
