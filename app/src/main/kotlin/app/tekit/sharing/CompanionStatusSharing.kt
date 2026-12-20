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
import kotlinx.coroutines.CancellationException

internal class CompanionStatusSharing(private val context: Context) {
    private val access = ProfileStatusAccess(context)
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver

    fun canReceive(intent: Intent, caller: ComponentName?): Boolean = companionStatusOperation(false) {
        incomingGrant(intent, caller) != null
    }

    private fun incomingGrant(intent: Intent, caller: ComponentName?): StatusGrant? {
        if (caller != ComponentName(context, ProfileStatusSharingActivity::class.java) || !access.companionAllowed() ||
            intent.action != STATUS_AUTHORIZATION_ACTION || intent.flags and STATUS_GRANT_FLAGS != STATUS_GRANT_FLAGS ||
            intent.flags and FORBIDDEN_FLAGS != 0 || intent.clipData != null || intent.selector != null
        ) return null
        val uri = intent.data ?: return null
        return access.parseQualifiedUri(uri)?.takeIf { isReadable(uri, it) }
    }

    fun acceptGrant(intent: Intent, caller: ComponentName?, stillApproving: () -> Boolean): Boolean = companionStatusOperation(false) {
        val grant = incomingGrant(intent, caller) ?: return@companionStatusOperation false
        val uri = access.qualifiedUri(grant)
        val attempt = IncomingStatusApproval(uri.toString())
        var accepted = false
        // Android 9 verifies the monitor regions in the individual grant operations.
        try {
            if (!reserveGrant(uri, grant, attempt, stillApproving) || grant.userId != access.managedProfileUser) {
                return@companionStatusOperation false
            }
            if (queryReader(uri) == null) return@companionStatusOperation false
            accepted = canCompleteGrant(uri, grant, attempt, stillApproving)
            accepted
        } finally {
            finishGrant(uri, attempt, accepted)
        }
    }

    private fun reserveGrant(
        uri: Uri,
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        stillApproving: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        if (approval != null || !stillApproving() || !access.companionAllowed() || settings.contains(REVOKING)) {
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

    private fun canCompleteGrant(
        uri: Uri,
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        stillApproving: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        attempt.canComplete(approval, settings.getString(GRANT, null)) && stillApproving() && access.companionAllowed() &&
            isReadable(uri, grant) && isPersisted(uri)
    }

    private fun finishGrant(uri: Uri, attempt: IncomingStatusApproval, accepted: Boolean) {
        synchronized(grantLock) {
            if (approval !== attempt) return
            approval = null
            if (accepted) return
            revokeRecordedGrant(uri)
        }
    }

    fun view(session: CompanionStatusReadSession): CompanionStatusView = session.refresh {
        companionStatusOperation(CompanionStatusView.Unavailable) {
            if (!access.companionAllowed()) return@companionStatusOperation CompanionStatusView.Unavailable
            val (uri, grant) = synchronized(grantLock) {
                if (approval != null || settings.contains(REVOKING)) return@companionStatusOperation CompanionStatusView.Unavailable
                val uri = access.recordedUri(GRANT) ?: return@companionStatusOperation CompanionStatusView.Unpaired
                val grant = access.parseQualifiedUri(uri) ?: return@companionStatusOperation CompanionStatusView.Unpaired
                if (!isPersisted(uri)) return@companionStatusOperation CompanionStatusView.Unpaired
                uri to grant
            }
            if (!isReadable(uri, grant)) return@companionStatusOperation CompanionStatusView.Unavailable
            val preferences = session.read(uri.toString()) { queryReader(uri) }
                ?: return@companionStatusOperation CompanionStatusView.Unavailable
            synchronized(grantLock) {
                if (access.recordedUri(GRANT) == uri && access.companionAllowed() && isReadable(uri, grant) && isPersisted(uri)) {
                    CompanionStatusView.Ready(preferences)
                } else CompanionStatusView.Unavailable
            }
        }
    }

    private fun queryReader(uri: Uri): PrimaryStatusSnapshot? =
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.columnNames.contentEquals(STATUS_COLUMNS)) return@use null
            val preferences = when (cursor.count) {
                0 -> null
                1 -> {
                    if (!cursor.moveToFirst() || (0..1).any { cursor.getType(it) != Cursor.FIELD_TYPE_INTEGER }) {
                        return@use null
                    }
                    decodeStatusValues(cursor.getLong(0), cursor.getLong(1)) ?: return@use null
                }
                else -> return@use null
            }
            val binder = cursor.extras.getBinder(STATUS_READER) ?: return@use null
            if (binder.interfaceDescriptor != IPrimaryStatusReader.DESCRIPTOR) return@use null
            val reader = IPrimaryStatusReader.Stub.asInterface(binder)
            PrimaryStatusSnapshot(preferences, reader::readPreferences)
        }

    private fun isReadable(uri: Uri, grant: StatusGrant): Boolean {
        if (grant.userId != access.managedProfileUser) return false
        val profile = UserHandle.getUserHandleForUid(grant.userId * Endpoints.USER_ID_RANGE)
        val users = access.users
        return profile in users.userProfiles && !users.isQuietModeEnabled(profile) && users.isUserUnlocked(profile) &&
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
        blockReads = { settings.edit().putString(REVOKING, uri.toString()).remove(GRANT).commit() },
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

private inline fun <T> companionStatusOperation(fallback: T, action: () -> T): T = try {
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
