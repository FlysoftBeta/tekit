package app.tekit.sharing

import android.content.Context
import android.content.Intent
import android.net.Uri
import app.tekit.primary.prepareCompanionGrantIntent
import app.tekit.protocol.Endpoints
import app.tekit.state.SharedPrimaryPreferences
import java.util.UUID

internal class PrimaryStatusSharing(
    private val context: Context,
    private val readPublishedPreferences: () -> SharedPrimaryPreferences?,
) {
    private val access = ProfileStatusAccess(context)
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver
    private val grantLock = Any()
    val profileConnection = PrimaryProfileConnection(this)

    fun prepareAuthorization(): StatusPairingLaunch? = statusOperation(null) {
        synchronized(grantLock) {
            if (!access.primaryAllowed() || readSharingState() != PrimarySharingView.Inactive) return@synchronized null
            val grant = StatusGrant(access.userId, UUID.randomUUID().toString())
            val uri = access.qualifiedUri(grant)
            val intent = prepareCompanionGrantIntent(
                context, STATUS_AUTHORIZATION_ACTION, uri, PATH_PREFIX, ProfileStatusAuthorizationActivity::class.java,
            ) ?: return@synchronized null
            if (access.managedProfileUser != access.userId) return@synchronized null
            val pairing = StatusPairingLaunch(grant.token, intent)
            try {
                intent.putExtra(EXTRA_PAIRING_DEADLINE, pairing.deadlineMs)
                check(settings.edit()
                    .putString(GRANT, uri.toString())
                    .putLong(DEADLINE, pairing.deadlineMs)
                    .putBoolean(CONFIRMED, false)
                    .commit())
                pairing
            } catch (failure: RuntimeException) {
                revokeRecordedGrant(uri)
                throw failure
            }
        }
    }

    fun finishAuthorization(token: String, verify: Boolean): Boolean = statusOperation(false) {
        synchronized(grantLock) {
            val uri = access.recordedUri(GRANT) ?: return@synchronized false
            val grant = access.parseQualifiedUri(uri)?.let(::outgoingGrant) ?: return@synchronized false
            if (grant.canDiscard(token)) {
                revokeRecordedGrant(uri)
                return@synchronized false
            }
            verify && grant.token == token && grant.confirmed && access.primaryAllowed() &&
                access.managedProfileUser == access.userId &&
                access.isPersisted(uri, resolver.outgoingPersistedUriPermissions) && hasCompanionReadGrant(uri)
        }
    }

    fun view(): PrimarySharingView = statusOperation(PrimarySharingView.Unavailable) {
        synchronized(grantLock) {
            if (access.primaryAllowed()) readSharingState() else PrimarySharingView.Unavailable
        }
    }

    private fun readSharingState(): PrimarySharingView {
        if (access.managedProfileUser != access.userId) return PrimarySharingView.Unavailable
        val uri = access.recordedUri(GRANT) ?: return PrimarySharingView.Inactive
        val outgoing = access.parseQualifiedUri(uri)?.let(::outgoingGrant)
        val hasGrant = outgoing?.confirmed == true && access.isPersisted(uri, resolver.outgoingPersistedUriPermissions)
        if (hasGrant && !hasCompanionReadGrant(uri)) return PrimarySharingView.Unavailable
        val view = outgoing?.view(System.currentTimeMillis(), hasGrant) ?: PrimarySharingView.Inactive
        if (view == PrimarySharingView.Inactive && !revokeRecordedGrant(uri)) return PrimarySharingView.Unavailable
        return view
    }

    private fun hasCompanionReadGrant(uri: Uri): Boolean =
        access.hasReadGrant(access.localUri(uri), -1, access.uid % Endpoints.USER_ID_RANGE)

    fun revoke(): Boolean = statusOperation(false) {
        synchronized(grantLock) {
            if (!access.primaryAllowed()) return@synchronized false
            val uri = access.recordedUri(GRANT) ?: return@synchronized true
            revokeRecordedGrant(uri)
        }
    }

    private fun revokeRecordedGrant(uri: Uri): Boolean = revokeStatusGrant(
        blockReads = { settings.edit().remove(CONFIRMED).remove(DEADLINE).commit() },
        release = {
            parseStatusGrantPath(uri.encodedPath.orEmpty())?.let { profileConnection.withdrawCompanion(it.token) }
            context.revokeUriPermission(access.localUri(uri), STATUS_READ)
        },
        clearRecord = { settings.edit().remove(GRANT).commit() },
    )

    fun <T> readForCaller(
        uri: Uri,
        callerPackage: String?,
        uid: Int,
        pid: Int,
        allowPending: Boolean,
        result: (SharedPrimaryPreferences?, String) -> T,
    ): T = synchronized(grantLock) {
        val outgoing = requireAuthorization(uri, callerPackage, uid, pid, allowPending)
        val preferences = readPublishedPreferences()
        if (preferences != null && !outgoing.confirmed && !settings.edit().putBoolean(CONFIRMED, true).commit()) {
            revokeRecordedGrant(uri)
            throw IllegalStateException("Cannot confirm status sharing")
        }
        result(preferences, outgoing.token)
    }

    /** Samples preferences and completes sync with the grant locked across validation and publication. */
    fun <T> finishSync(connectionId: String, accept: (SharedPrimaryPreferences?) -> T): T = withLocalStatusIdentity {
        synchronized(grantLock) {
            val preferences = if (readConnectionId() == connectionId) readPublishedPreferences() else null
            accept(preferences)
        }
    }

    /** Reads the local grant state without contacting Companion. */
    fun connectionId(): String? = synchronized(grantLock) { readConnectionId() }

    private fun readConnectionId(): String? = statusOperation(null) {
        val companionUid = Endpoints.USER_ID * Endpoints.USER_ID_RANGE + access.uid % Endpoints.USER_ID_RANGE
        authorizedGrant(companionUid, -1, allowPending = false)?.token
    }

    private fun requireAuthorization(
        uri: Uri,
        callerPackage: String?,
        uid: Int,
        pid: Int,
        allowPending: Boolean,
    ): OutgoingStatusGrant = statusOperation(null) {
        if (callerPackage != context.packageName) return@statusOperation null
        authorizedGrant(uid, pid, allowPending, uri)
    } ?: throw SecurityException("Status sharing grant required")

    private fun authorizedGrant(uid: Int, pid: Int, allowPending: Boolean, requestedUri: Uri? = null): OutgoingStatusGrant? {
        if (!matchesStatusPeer(access.uid, uid, Endpoints.USER_ID) || !access.primaryAllowed() ||
            !access.users.isUserUnlocked
        ) return null
        val recorded = access.recordedUri(GRANT) ?: return null
        val localUri = access.localUri(recorded)
        if (requestedUri != null && requestedUri != localUri) return null
        val grant = access.parseQualifiedUri(recorded)?.takeIf { it.userId == access.userId } ?: return null
        return outgoingGrant(grant).takeIf {
            (it.confirmed || allowPending && it.acceptsQuery(System.currentTimeMillis())) &&
                access.hasReadGrant(localUri, pid, uid) && access.isPersisted(recorded, resolver.outgoingPersistedUriPermissions)
        }
    }

    private fun outgoingGrant(grant: StatusGrant): OutgoingStatusGrant = OutgoingStatusGrant(
        grant.token, settings.getLong(DEADLINE, Long.MIN_VALUE), settings.getBoolean(CONFIRMED, false),
    )

    private companion object {
        const val GRANT = "outgoing"
        const val CONFIRMED = "outgoing_confirmed"
        const val DEADLINE = "outgoing_deadline"
    }
}

internal data class StatusPairingLaunch(
    val token: String,
    val intent: Intent,
    val deadlineMs: Long = System.currentTimeMillis() + PAIRING_WINDOW_MS,
)
