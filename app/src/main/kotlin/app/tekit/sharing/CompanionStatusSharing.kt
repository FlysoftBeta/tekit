package app.tekit.sharing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Process
import android.os.RemoteException
import android.os.UserHandle
import app.tekit.protocol.Endpoints
import app.tekit.state.SharedPrimaryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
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
    private var approval: IncomingStatusApproval? = null
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver

    private fun incomingGrant(intent: Intent, caller: ComponentName?): StatusGrant? {
        if (caller != ComponentName(context, PrimaryConnectionActivity::class.java) || !access.companionAllowed() ||
            intent.action != STATUS_AUTHORIZATION_ACTION || intent.flags and STATUS_GRANT_FLAGS != STATUS_GRANT_FLAGS ||
            intent.flags and FORBIDDEN_FLAGS != 0 || intent.clipData != null || intent.selector != null
        ) return null
        val uri = intent.data ?: return null
        return access.parseQualifiedUri(uri)?.takeIf { isReadable(uri, it) }
    }

    suspend fun acceptGrant(
        intent: Intent,
        caller: ComponentName?,
        createEndpoint: (PrimaryPreferenceSync.Connection) -> PrimaryPreferenceSync.Endpoint,
    ): StatusGrantAcceptance {
        val grant = companionStatusOperation(null) { incomingGrant(intent, caller) }
            ?: return StatusGrantAcceptance.Rejected
        val deadlineMs = companionStatusOperation(Long.MIN_VALUE) {
            intent.getLongExtra(EXTRA_PAIRING_DEADLINE, Long.MIN_VALUE)
        }
        if (pairingTimeRemainingMs(deadlineMs, System.currentTimeMillis()) == 0L) return StatusGrantAcceptance.Rejected
        return companionStatusOperation(StatusGrantAcceptance.Failed) {
            val uri = access.qualifiedUri(grant)
            val attempt = IncomingStatusApproval(uri.toString())
            // Android 9 verifies the monitor regions in the individual grant operations.
            acceptStatusGrant(
                queryScope = grantQueries,
                deadlineMs = deadlineMs,
                nowMs = System::currentTimeMillis,
                reserve = { reserveGrant(uri, grant, attempt, it) && grant.userId == access.managedProfileUser },
                query = { queryPrimary(uri) },
                complete = { bridge, stillAccepting ->
                    preferenceSync.open(
                        uri.toString(), grant, bridge, createEndpoint,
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
        if (approval != null || !stillAccepting() || !access.companionAllowed() ||
            grant.userId != access.managedProfileUser
        ) {
            return@synchronized false
        }
        val previous = access.recordedUri(GRANT)
        if (previous != null && access.parseQualifiedUri(previous) != null && isPersisted(previous)) return@synchronized false
        val pendingRelease = access.recordedUri(REVOKING)
        if (pendingRelease != null) {
            if (pendingRelease == uri || access.parseQualifiedUri(pendingRelease) == null ||
                !isReadable(uri, grant) || !stillAccepting() || !revokeRecordedGrant(pendingRelease)
            ) return@synchronized false
            if (!access.companionAllowed() || !isReadable(uri, grant)) return@synchronized false
        }
        if (!stillAccepting()) return@synchronized false
        approval = attempt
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
            current = approval,
            recordedUri = settings.getString(GRANT, null),
            verifyGrant = { access.companionAllowed() && isReadable(uri, grant) && isPersisted(uri) },
            select = select,
        )
        if (accepted) approval = null
        accepted
    }

    private fun discardUnfinishedGrant(uri: Uri, attempt: IncomingStatusApproval) {
        synchronized(grantLock) {
            if (approval !== attempt) return
            approval = null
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

    fun currentConnection(): PrimaryPreferenceSync.Connection? = preferenceSync.currentConnection()

    fun openPrimaryConnection(
        attempt: CompanionRefreshes.Attempt,
        createEndpoint: (PrimaryPreferenceSync.Connection) -> PrimaryPreferenceSync.Endpoint,
    ): PrimaryPreferenceSync.Connection? =
        companionStatusOperation(null) {
            val (uri, grant) = activeGrant() ?: return@companionStatusOperation null
            if (!attempt.isOpening()) return@companionStatusOperation null
            // Acceptance can select a connection between the refresh's first check and the active grant check.
            preferenceSync.currentConnection()?.let { return@companionStatusOperation it.takeIf(attempt::tryBind) }
            val bridge = queryPrimary(uri) ?: return@companionStatusOperation null
            if (!attempt.isOpening()) return@companionStatusOperation null
            preferenceSync.open(
                uri.toString(), grant, bridge, createEndpoint,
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
            if (!access.companionAllowed() || !profileAvailable(grant) || isPersisted(uri)) return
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
        if (!access.companionAllowed() || !isReadable(uri, grant) || !isPersisted(uri)) return null
        return synchronized(grantLock) {
            if (grantChangeInProgress() || access.recordedUri(GRANT) != uri) null else action()
        }
    }

    private fun grantChangeInProgress(): Boolean = approval != null || settings.contains(REVOKING)

    private fun queryPrimary(uri: Uri): IPrimaryBridge? =
        resolver.query(uri, null, null, null, null)?.use(::readPrimaryBridge)

    private fun isReadable(uri: Uri, grant: StatusGrant): Boolean =
        profileAvailable(grant) && access.hasReadGrant(uri, Process.myPid(), access.uid)

    private fun profileAvailable(grant: StatusGrant): Boolean {
        if (grant.userId != access.managedProfileUser) return false
        val profile = UserHandle.getUserHandleForUid(grant.userId * Endpoints.USER_ID_RANGE)
        val users = access.users
        return users.isUserUnlocked && profile in users.userProfiles && !users.isQuietModeEnabled(profile) &&
            users.isUserUnlocked(profile)
    }

    fun revoke(): Boolean = companionStatusOperation(false) {
        synchronized(grantLock) {
            if (!access.companionAllowed()) return@synchronized false
            approval = null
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
        const val FORBIDDEN_FLAGS = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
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

/** The saved URI wakes the reconnect loop. Each attempt independently checks the actual grant. */
internal fun incomingGrantPresence(settings: SharedPreferences): Flow<Boolean> = callbackFlow {
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == GRANT) trySend(Unit)
    }
    settings.registerOnSharedPreferenceChangeListener(listener)
    trySend(Unit)
    awaitClose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
}.conflate().map { settings.contains(GRANT) }.distinctUntilChanged()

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
