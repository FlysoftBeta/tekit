package app.tekit.sharing

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.UriPermission
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PatternMatcher
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.RuntimeRole
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints
import app.tekit.state.AppStateStore
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.ui.ManagementUiAuthority
import java.io.File
import java.util.UUID

internal class ProfileStatusSharing(private val context: Context) {
    private val packageName get() = context.packageName
    private val authority get() = "$packageName.status-sharing"
    private val ownUid get() = Process.myUid()
    private val ownUser get() = ownUid / Endpoints.USER_ID_RANGE
    private val users get() = checkNotNull(context.getSystemService(UserManager::class.java))
    private val resolver get() = context.contentResolver
    private val storage get() = context.createDeviceProtectedStorageContext()
    private val settings get() = storage.getSharedPreferences("status-sharing", Context.MODE_PRIVATE)
    private val management = ManagementUiAuthority(context)

    private fun primaryAllowed(): Boolean = management.sharingRole() == RuntimeRole.PRIMARY && ownsAppUid()

    private fun companionAllowed(): Boolean = ownUser == Endpoints.USER_ID &&
        management.mainUserSharingAllowed() && ownsAppUid()

    private fun ownsAppUid(): Boolean = context.packageManager.getPackagesForUid(ownUid)
        ?.singleOrNull() == packageName

    private fun user(id: Int): UserHandle = UserHandle.getUserHandleForUid(id * Endpoints.USER_ID_RANGE)

    private fun hasProfile(id: Int): Boolean = validStatusUser(id) && user(id) in users.userProfiles

    fun prepareAuthorization(): StatusPairingLaunch? = safely(null) {
        synchronized(grantLock) {
            check(primaryAllowed())
            if (readPrimarySharingState() != PrimarySharingView.Inactive) return@synchronized null
            val grant = StatusGrant(ownUser, UUID.randomUUID().toString())
            val uri = qualifiedUri(grant)
            val manager = checkNotNull(context.getSystemService(DevicePolicyManager::class.java))
            val admin = ComponentName(context, PrimaryAdminReceiver::class.java)
            val receiver = ComponentName(context, ProfileStatusAuthorizationActivity::class.java)
            context.packageManager.setComponentEnabledSetting(
                receiver, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP,
            )
            // Android registers forwarding for the route. The URI grant applies to this single URI.
            val filter = IntentFilter(ACTION).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("content")
                addDataAuthority(authority, null)
                addDataPath(PATH_PREFIX, PatternMatcher.PATTERN_PREFIX)
            }
            manager.addCrossProfileIntentFilter(admin, filter, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
            val intent = Intent(ACTION, uri).addCategory(Intent.CATEGORY_DEFAULT).addFlags(GRANT_FLAGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
            val forwarder = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                .singleOrNull()?.activityInfo ?: return@synchronized null
            if (forwarder.packageName != "android" || forwarder.name != FORWARD_TO_PARENT ||
                forwarder.applicationInfo.uid % Endpoints.USER_ID_RANGE != Endpoints.SYSTEM_UID
            ) return@synchronized null
            try {
                check(settings.edit()
                    .putString(PRIMARY_GRANT, uri.toString())
                    .putLong(PRIMARY_DEADLINE, System.currentTimeMillis() + PAIRING_WINDOW_MS)
                    .putBoolean(PRIMARY_CONFIRMED, false)
                    .commit())
                StatusPairingLaunch(grant.token, intent.setComponent(ComponentName("android", forwarder.name)))
            } catch (failure: RuntimeException) {
                revokePrimaryGrant()
                throw failure
            }
        }
    }

    fun finishAuthorization(token: String) = safely(Unit) {
        synchronized(grantLock) {
            val uri = recordedUri(PRIMARY_GRANT) ?: return@synchronized
            if (outgoingGrant(uri)?.canDiscard(token) == true) revokePrimaryGrant()
            Unit
        }
    }

    fun incomingGrant(intent: Intent, caller: ComponentName?): Uri? = safely(null) {
        if (caller != ComponentName(context, ProfileStatusSharingActivity::class.java) || !companionAllowed() ||
            intent.action != ACTION || intent.flags and GRANT_FLAGS != GRANT_FLAGS ||
            intent.flags and FORBIDDEN_FLAGS != 0 || intent.clipData != null || intent.selector != null
        ) return@safely null
        val uri = intent.data ?: return@safely null
        val grant = parseQualifiedUri(uri)?.takeIf(::availableSource) ?: return@safely null
        qualifiedUri(grant).takeIf { hasReadGrant(it, Process.myPid(), ownUid) }
    }

    fun acceptGrant(intent: Intent, caller: ComponentName?, stillApproving: () -> Boolean): Boolean {
        return try {
            val uri = incomingGrant(intent, caller) ?: return false
            val grant = parseQualifiedUri(uri) ?: return false
            acceptIncomingGrant(uri, grant, stillApproving)
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun acceptIncomingGrant(uri: Uri, grant: StatusGrant, stillApproving: () -> Boolean): Boolean {
        val attempt = IncomingStatusApproval(grant.token)
        var accepted = false
        // Android 9 verifies the monitor regions in the individual grant operations.
        try {
            if (!reserveIncomingGrant(uri, attempt, stillApproving)) return false
            // An authorized provider can return an empty cursor while the record is unavailable.
            checkNotNull(resolver.query(uri, null, null, null, null)).close()
            accepted = canCompleteIncomingGrant(grant, attempt, stillApproving)
            return accepted
        } finally {
            finishIncomingGrant(uri, attempt, accepted)
        }
    }

    private fun reserveIncomingGrant(uri: Uri, attempt: IncomingStatusApproval, stillApproving: () -> Boolean): Boolean =
        synchronized(grantLock) {
            if (companionApproval != null || !stillApproving() || !companionAllowed()) return@synchronized false
            val previous = recordedUri(COMPANION_GRANT)?.let(::parseQualifiedUri)
            if (previous != null && persisted(previous, resolver.persistedUriPermissions)) return@synchronized false
            companionApproval = attempt
            check(settings.edit().putString(COMPANION_GRANT, uri.toString()).commit())
            resolver.takePersistableUriPermission(uri, READ)
            true
        }

    private fun canCompleteIncomingGrant(
        grant: StatusGrant,
        attempt: IncomingStatusApproval,
        stillApproving: () -> Boolean,
    ): Boolean = synchronized(grantLock) {
        val recordedToken = recordedUri(COMPANION_GRANT)?.let(::parseQualifiedUri)?.token
        attempt.canComplete(companionApproval, recordedToken) && stillApproving() &&
            companionAllowed() && companionAuthorized(grant)
    }

    private fun finishIncomingGrant(uri: Uri, attempt: IncomingStatusApproval, accepted: Boolean) {
        synchronized(grantLock) {
            if (companionApproval !== attempt) return@synchronized
            companionApproval = null
            if (!accepted) discardIncomingGrant(uri)
        }
    }

    private fun discardIncomingGrant(uri: Uri) {
        safely(Unit) { releaseCompanionGrant(uri) }
        settings.edit().remove(COMPANION_GRANT).commit()
    }

    fun primarySharingState(): PrimarySharingView = safely(PrimarySharingView.Unavailable) {
        synchronized(grantLock) {
            if (!primaryAllowed()) return@synchronized PrimarySharingView.Unavailable
            readPrimarySharingState()
        }
    }

    private fun readPrimarySharingState(): PrimarySharingView {
        val uri = recordedUri(PRIMARY_GRANT) ?: return PrimarySharingView.Inactive
        val grant = parseQualifiedUri(uri)
        val outgoing = outgoingGrant(uri)
        val companionUid = ownUid % Endpoints.USER_ID_RANGE
        val hasGrant = outgoing?.confirmed == true && grant != null &&
            persisted(grant, resolver.outgoingPersistedUriPermissions)
        if (hasGrant && !hasReadGrant(localUri(uri), -1, companionUid)) return PrimarySharingView.Unavailable
        val view = outgoing?.view(System.currentTimeMillis(), hasGrant) ?: PrimarySharingView.Inactive
        if (view == PrimarySharingView.Inactive && !revokePrimaryGrant()) return PrimarySharingView.Unavailable
        return view
    }

    fun revoke(): Boolean = safely(false) {
        synchronized(grantLock) {
            when {
                primaryAllowed() -> revokePrimaryGrant()
                companionAllowed() -> {
                    companionApproval = null
                    val revoked = safely(false) {
                        recordedUri(COMPANION_GRANT)?.let(::releaseCompanionGrant)
                        true
                    }
                    val cleared = settings.edit().remove(COMPANION_GRANT).commit()
                    revoked && cleared
                }
                else -> false
            }
        }
    }

    private fun revokePrimaryGrant(): Boolean {
        val revoked = safely(false) {
            recordedUri(PRIMARY_GRANT)?.let { context.revokeUriPermission(localUri(it), READ) }
            true
        }
        val cleared = settings.edit().remove(PRIMARY_GRANT).remove(PRIMARY_CONFIRMED).remove(PRIMARY_DEADLINE).commit()
        return revoked && cleared
    }

    private fun releaseCompanionGrant(uri: Uri) {
        val grant = parseQualifiedUri(uri) ?: return
        if (persisted(grant, resolver.persistedUriPermissions)) {
            try {
                resolver.releasePersistableUriPermission(uri, READ)
            } catch (failure: SecurityException) {
                if (persisted(grant, resolver.persistedUriPermissions)) throw failure
            }
        }
    }

    fun companionView(): CompanionStatusView = safely(CompanionStatusView.Unavailable) {
        if (!companionAllowed()) return@safely CompanionStatusView.Unavailable
        val (uri, grant) = synchronized(grantLock) {
            if (companionApproval != null) return@safely CompanionStatusView.Unavailable
            val uri = recordedUri(COMPANION_GRANT) ?: return@safely CompanionStatusView.Unpaired
            val grant = parseQualifiedUri(uri) ?: return@safely CompanionStatusView.Unpaired
            if (!persisted(grant, resolver.persistedUriPermissions)) return@safely CompanionStatusView.Unpaired
            uri to grant
        }
        if (!companionAuthorized(grant)) return@safely CompanionStatusView.Unavailable
        val preferences = resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.columnNames.contentEquals(STATUS_COLUMNS) || cursor.count != 1 || !cursor.moveToFirst() ||
                (0..1).any { cursor.getType(it) != android.database.Cursor.FIELD_TYPE_INTEGER }
            ) return@use null
            decodeStatusValues(cursor.getLong(0), cursor.getLong(1))
        }
        synchronized(grantLock) {
            if (preferences != null && recordedUri(COMPANION_GRANT) == uri && companionAllowed() &&
                companionAuthorized(grant)
            ) CompanionStatusView.Ready(preferences) else CompanionStatusView.Unavailable
        }
    }

    private fun companionAuthorized(grant: StatusGrant): Boolean = availableSource(grant) &&
        hasReadGrant(qualifiedUri(grant), Process.myPid(), ownUid) && persisted(grant, resolver.persistedUriPermissions)

    private fun availableSource(grant: StatusGrant): Boolean = grant.userId != Endpoints.USER_ID &&
        hasProfile(grant.userId) && !users.isQuietModeEnabled(user(grant.userId)) && users.isUserUnlocked(user(grant.userId))

    fun queryFrom(uri: Uri, callerPackage: String?, uid: Int, pid: Int): SharedPrimaryPreferences? {
        synchronized(grantLock) { requirePrimaryAuthorization(uri, callerPackage, uid, pid) }
        val preferences = AppStateStore(File(storage.filesDir, AppStateStore.FILE_NAME)).readSharedPreferences()
        synchronized(grantLock) {
            val outgoing = requirePrimaryAuthorization(uri, callerPackage, uid, pid)
            if (!outgoing.confirmed && !settings.edit().putBoolean(PRIMARY_CONFIRMED, true).commit()) {
                revokePrimaryGrant()
                throw IllegalStateException("Cannot confirm status sharing")
            }
        }
        return preferences
    }

    private fun requirePrimaryAuthorization(uri: Uri, callerPackage: String?, uid: Int, pid: Int): OutgoingStatusGrant {
        if (callerPackage != packageName || !matchesStatusPeer(ownUid, uid, Endpoints.USER_ID) || !primaryAllowed() ||
            !users.isUserUnlocked
        ) throw SecurityException("Status sharing grant required")
        val active = recordedUri(PRIMARY_GRANT) ?: throw SecurityException("Status sharing grant required")
        val grant = parseQualifiedUri(active)?.takeIf { it.userId == ownUser }
            ?: throw SecurityException("Status sharing grant required")
        val outgoing = outgoingGrant(active) ?: throw SecurityException("Status sharing grant required")
        if (!outgoing.acceptsQuery(System.currentTimeMillis()) || uri != localUri(active) || !hasReadGrant(uri, pid, uid) ||
            !persisted(grant, resolver.outgoingPersistedUriPermissions)
        ) throw SecurityException("Status sharing grant required")
        return outgoing
    }

    private fun outgoingGrant(uri: Uri): OutgoingStatusGrant? = parseQualifiedUri(uri)?.let { grant ->
        OutgoingStatusGrant(grant.token, settings.getLong(PRIMARY_DEADLINE, 0L), settings.getBoolean(PRIMARY_CONFIRMED, false))
    }

    private fun recordedUri(key: String): Uri? = settings.getString(key, null)?.let(Uri::parse)

    private fun hasReadGrant(uri: Uri, pid: Int, uid: Int): Boolean =
        context.checkUriPermission(uri, pid, uid, READ) == PackageManager.PERMISSION_GRANTED

    private fun persisted(grant: StatusGrant, permissions: List<UriPermission>): Boolean {
        val uri = qualifiedUri(grant)
        return permissions.any { it.isReadPermission && !it.isWritePermission && (it.uri == uri || it.uri == localUri(uri)) }
    }

    private fun qualifiedUri(grant: StatusGrant): Uri = Uri.Builder().scheme("content")
        .encodedAuthority("${grant.userId}@$authority").path("$PATH_PREFIX${grant.userId}/${grant.token}").build()

    private fun parseQualifiedUri(uri: Uri): StatusGrant? {
        val grant = parseStatusGrantPath(uri.encodedPath.orEmpty()) ?: return null
        return grant.takeIf { uri == qualifiedUri(it) }
    }

    private fun localUri(uri: Uri): Uri = uri.buildUpon().authority(authority).build()

    private inline fun <T> safely(fallback: T, action: () -> T): T = try {
        action()
    } catch (_: RuntimeException) {
        fallback
    }

    private companion object {
        const val ACTION = "app.tekit.status.AUTHORIZE_COMPANION"
        const val FORWARD_TO_PARENT = "com.android.internal.app.ForwardIntentToParent"
        const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
        const val GRANT_FLAGS = READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        const val FORBIDDEN_FLAGS = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        const val PRIMARY_GRANT = "outgoing"
        const val PRIMARY_CONFIRMED = "outgoing_confirmed"
        const val PRIMARY_DEADLINE = "outgoing_deadline"
        const val COMPANION_GRANT = "incoming"
        val grantLock = Any()
        var companionApproval: IncomingStatusApproval? = null
    }
}

internal sealed interface CompanionStatusView {
    data object Unpaired : CompanionStatusView
    data object Unavailable : CompanionStatusView
    data class Ready(val preferences: SharedPrimaryPreferences) : CompanionStatusView
}

internal data class StatusPairingLaunch(val token: String, val intent: Intent)
