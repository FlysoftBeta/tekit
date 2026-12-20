package app.tekit.sharing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Process
import android.os.RemoteException
import android.os.UserHandle
import app.tekit.protocol.Endpoints
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.PrimaryConnection
import kotlinx.coroutines.CancellationException

internal class CompanionStatusSharing(private val context: Context) {
    private val access = ProfileStatusAccess(context)
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver

    private fun incomingGrant(intent: Intent, caller: ComponentName?): StatusGrant? {
        if (caller != ComponentName(context, ProfileStatusSharingActivity::class.java) || !access.companionAllowed() ||
            intent.action != STATUS_AUTHORIZATION_ACTION || intent.flags and STATUS_GRANT_FLAGS != STATUS_GRANT_FLAGS ||
            intent.flags and FORBIDDEN_FLAGS != 0 || intent.clipData != null || intent.selector != null
        ) return null
        val uri = intent.data ?: return null
        return access.parseQualifiedUri(uri)?.takeIf { isReadable(uri, it) }
    }

    fun acceptGrant(intent: Intent, caller: ComponentName?, stillAccepting: () -> Boolean): StatusGrantAcceptance {
        val grant = companionStatusOperation(null) { incomingGrant(intent, caller) }
            ?: return StatusGrantAcceptance.Rejected
        return companionStatusOperation(StatusGrantAcceptance.Failed) {
            val uri = access.qualifiedUri(grant)
            val attempt = IncomingStatusApproval(uri.toString())
            // Android 9 verifies the monitor regions in the individual grant operations.
            acceptStatusGrant(
                tryAccept = {
                    if (!reserveGrant(uri, grant, attempt, stillAccepting) || grant.userId != access.managedProfileUser) {
                        return@acceptStatusGrant false
                    }
                    if (queryPrimary(uri) == null) return@acceptStatusGrant false
                    completeGrant(uri, grant, attempt, stillAccepting)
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
        if (approval != null || !stillAccepting() || !access.companionAllowed() || settings.contains(REVOKING)) {
            return@synchronized false
        }
        val previous = access.recordedUri(GRANT)
        if (previous != null && access.parseQualifiedUri(previous) != null && isPersisted(previous)) return@synchronized false
        if (grant.userId != access.managedProfileUser) return@synchronized false
        approval = attempt
        check(settings.edit().putString(GRANT, uri.toString()).commit())
        resolver.takePersistableUriPermission(uri, STATUS_READ)
        true
    }

    private fun completeGrant(
        uri: Uri,
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        stillAccepting: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        val accepted = attempt.canComplete(
            current = approval,
            recordedUri = settings.getString(GRANT, null),
            verifyGrant = { access.companionAllowed() && isReadable(uri, grant) && isPersisted(uri) },
            stillAccepting = stillAccepting,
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

    fun readLivePreferences(): SharedPrimaryPreferences? = companionStatusOperation(null) {
        val uri = synchronized(grantLock) { access.recordedUri(GRANT) } ?: return@companionStatusOperation null
        primaryPreferenceSync.liveConnection(uri.toString())?.readPreferences()
    }

    fun liveView(preferences: SharedPrimaryPreferences?): CompanionStatusView =
        companionStatusOperation(CompanionStatusView.Unavailable) { viewWithPreferences(preferences) }

    private fun viewWithPreferences(preferences: SharedPrimaryPreferences?): CompanionStatusView {
        if (!access.companionAllowed()) return CompanionStatusView.Unavailable
        val recorded = synchronized(grantLock) {
            if (grantChangeInProgress()) return CompanionStatusView.Unavailable
            recordedGrant()
        }
        val persisted = recorded?.takeIf { (uri) -> isPersisted(uri) }
        val visible = persisted?.let { (uri, grant) ->
            preferences?.takeIf { isActive(uri, grant) }
        }
        return companionStatusView(persisted != null, visible)
    }

    /** Checks the local grant records and Android permission without contacting Primary. */
    fun connectionId(): String? = companionStatusOperation(null) { activeGrant()?.second?.token }

    fun primaryConnection(): PrimaryConnection? = companionStatusOperation(null) {
        val (uri, grant) = activeGrant() ?: return@companionStatusOperation null
        val snapshot = queryPrimary(uri) ?: return@companionStatusOperation null
        withActiveGrant(uri, grant) {
            primaryPreferenceSync.open(uri.toString(), snapshot.bridge) {
                withLocalStatusIdentity { isActive(uri, grant) }
            }
        }
    }

    private fun activeGrant(): Pair<Uri, StatusGrant>? {
        val recorded = synchronized(grantLock) {
            if (grantChangeInProgress()) return null
            recordedGrant()
        } ?: return null
        return recorded.takeIf { (uri, grant) -> isActive(uri, grant) }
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

    private fun queryPrimary(uri: Uri): PrimaryStatusSnapshot? =
        resolver.query(uri, null, null, null, null)?.use(::decodePrimaryStatusSnapshot)

    private fun isReadable(uri: Uri, grant: StatusGrant): Boolean {
        if (grant.userId != access.managedProfileUser) return false
        val profile = UserHandle.getUserHandleForUid(grant.userId * Endpoints.USER_ID_RANGE)
        val users = access.users
        return users.isUserUnlocked && profile in users.userProfiles && !users.isQuietModeEnabled(profile) &&
            users.isUserUnlocked(profile) &&
            access.hasReadGrant(uri, Process.myPid(), access.uid)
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
                if (blocked) primaryPreferenceSync.revoke(uri.toString())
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
        const val GRANT = "incoming"
        const val REVOKING = "incoming_revoking"
        val grantLock = Any()
        var approval: IncomingStatusApproval? = null
    }
}

internal fun decodePrimaryStatusSnapshot(cursor: Cursor): PrimaryStatusSnapshot? {
    if (!cursor.columnNames.contentEquals(STATUS_COLUMNS) || cursor.count != 1 || !cursor.moveToFirst()) return null
    if (cursor.getType(0) != Cursor.FIELD_TYPE_INTEGER || cursor.getType(1) != Cursor.FIELD_TYPE_INTEGER) return null
    val preferences = decodeStatusValues(cursor.getLong(0), cursor.getLong(1)) ?: return null
    val binder = cursor.extras.getBinder(STATUS_READER) ?: return null
    if (binder.interfaceDescriptor != IPrimaryBridge.DESCRIPTOR) return null
    return PrimaryStatusSnapshot(preferences, IPrimaryBridge.Stub.asInterface(binder))
}

internal data class PrimaryStatusSnapshot(
    val preferences: SharedPrimaryPreferences,
    val bridge: IPrimaryBridge,
)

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
    data class Ready(val preferences: SharedPrimaryPreferences) : CompanionStatusView
}

internal fun companionStatusView(
    hasPersistedGrant: Boolean,
    preferences: SharedPrimaryPreferences?,
): CompanionStatusView = when {
    !hasPersistedGrant -> CompanionStatusView.Unpaired
    preferences == null -> CompanionStatusView.Unavailable
    else -> CompanionStatusView.Ready(preferences)
}
