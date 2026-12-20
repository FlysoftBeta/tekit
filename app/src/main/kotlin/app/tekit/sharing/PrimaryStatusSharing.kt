package app.tekit.sharing

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PatternMatcher
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints
import app.tekit.state.AppStateStore
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.state.readSavedPrimaryPreferences
import java.io.File
import java.util.UUID

internal class PrimaryStatusSharing(private val context: Context) {
    private val access = ProfileStatusAccess(context)
    private val settings get() = access.settings
    private val resolver get() = context.contentResolver

    fun prepareAuthorization(): StatusPairingLaunch? = statusOperation(null) {
        synchronized(grantLock) {
            if (!access.primaryAllowed() || readSharingState() != PrimarySharingView.Inactive) return@synchronized null
            val grant = StatusGrant(access.userId, UUID.randomUUID().toString())
            val uri = access.qualifiedUri(grant)
            val intent = authorizationIntent(uri) ?: return@synchronized null
            if (access.managedProfileUser != access.userId) return@synchronized null
            try {
                check(settings.edit()
                    .putString(GRANT, uri.toString())
                    .putLong(DEADLINE, System.currentTimeMillis() + PAIRING_WINDOW_MS)
                    .putBoolean(CONFIRMED, false)
                    .commit())
                StatusPairingLaunch(grant.token, intent)
            } catch (failure: RuntimeException) {
                revokeRecordedGrant(uri)
                throw failure
            }
        }
    }

    private fun authorizationIntent(uri: Uri): Intent? {
        val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
        val admin = ComponentName(context, PrimaryAdminReceiver::class.java)
        val receiver = ComponentName(context, ProfileStatusAuthorizationActivity::class.java)
        context.packageManager.setComponentEnabledSetting(
            receiver, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP,
        )
        val filter = IntentFilter(STATUS_AUTHORIZATION_ACTION).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("content")
            addDataAuthority(access.authority, null)
            addDataPath(PATH_PREFIX, PatternMatcher.PATTERN_PREFIX)
        }
        manager.addCrossProfileIntentFilter(admin, filter, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        val intent = Intent(STATUS_AUTHORIZATION_ACTION, uri).addCategory(Intent.CATEGORY_DEFAULT).addFlags(STATUS_GRANT_FLAGS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
        val forwarder = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .singleOrNull()?.activityInfo ?: return null
        if (forwarder.packageName != "android" || forwarder.name != FORWARD_TO_PARENT ||
            forwarder.applicationInfo.uid % Endpoints.USER_ID_RANGE != Endpoints.SYSTEM_UID
        ) return null
        return intent.setComponent(ComponentName("android", forwarder.name))
    }

    fun finishAuthorization(token: String) = statusOperation(Unit) {
        synchronized(grantLock) {
            val uri = access.recordedUri(GRANT) ?: return@synchronized
            val grant = access.parseQualifiedUri(uri) ?: return@synchronized
            if (outgoingGrant(grant).canDiscard(token)) revokeRecordedGrant(uri)
            Unit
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
        val companionUid = access.uid % Endpoints.USER_ID_RANGE
        if (hasGrant && !access.hasReadGrant(access.localUri(uri), -1, companionUid)) return PrimarySharingView.Unavailable
        val view = outgoing?.view(System.currentTimeMillis(), hasGrant) ?: PrimarySharingView.Inactive
        if (view == PrimarySharingView.Inactive && !revokeRecordedGrant(uri)) return PrimarySharingView.Unavailable
        return view
    }

    fun revoke(): Boolean = statusOperation(false) {
        synchronized(grantLock) {
            if (!access.primaryAllowed()) return@synchronized false
            val uri = access.recordedUri(GRANT) ?: return@synchronized true
            revokeRecordedGrant(uri)
        }
    }

    private fun revokeRecordedGrant(uri: Uri): Boolean = revokeStatusGrant(
        blockReads = { settings.edit().remove(CONFIRMED).remove(DEADLINE).commit() },
        release = { context.revokeUriPermission(access.localUri(uri), STATUS_READ) },
        clearRecord = { settings.edit().remove(GRANT).commit() },
    )

    fun queryFrom(uri: Uri, callerPackage: String?, uid: Int, pid: Int): SharedPrimaryPreferences? {
        synchronized(grantLock) { requireAuthorization(uri, callerPackage, uid, pid) }
        val preferences = readSavedPrimaryPreferences(File(access.storage.filesDir, AppStateStore.FILE_NAME))
        synchronized(grantLock) {
            val outgoing = requireAuthorization(uri, callerPackage, uid, pid)
            if (preferences != null && !outgoing.confirmed && !settings.edit().putBoolean(CONFIRMED, true).commit()) {
                revokeRecordedGrant(uri)
                throw IllegalStateException("Cannot confirm status sharing")
            }
        }
        return preferences
    }

    private fun requireAuthorization(uri: Uri, callerPackage: String?, uid: Int, pid: Int): OutgoingStatusGrant =
        statusOperation(null) {
            if (callerPackage != context.packageName || !matchesStatusPeer(access.uid, uid, Endpoints.USER_ID) ||
                !access.primaryAllowed() || !access.users.isUserUnlocked || access.managedProfileUser != access.userId
            ) return@statusOperation null
            val recorded = access.recordedUri(GRANT) ?: return@statusOperation null
            val grant = access.parseQualifiedUri(recorded)?.takeIf { it.userId == access.userId }
                ?: return@statusOperation null
            outgoingGrant(grant).takeIf {
                it.acceptsQuery(System.currentTimeMillis()) && uri == access.localUri(recorded) &&
                    access.hasReadGrant(uri, pid, uid) && access.isPersisted(recorded, resolver.outgoingPersistedUriPermissions)
            }
        } ?: throw SecurityException("Status sharing grant required")

    private fun outgoingGrant(grant: StatusGrant): OutgoingStatusGrant = OutgoingStatusGrant(
        grant.token, settings.getLong(DEADLINE, Long.MIN_VALUE), settings.getBoolean(CONFIRMED, false),
    )

    private companion object {
        const val FORWARD_TO_PARENT = "com.android.internal.app.ForwardIntentToParent"
        const val GRANT = "outgoing"
        const val CONFIRMED = "outgoing_confirmed"
        const val DEADLINE = "outgoing_deadline"
        val grantLock = Any()
    }
}

internal data class StatusPairingLaunch(val token: String, val intent: Intent)
