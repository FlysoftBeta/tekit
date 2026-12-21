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

private const val STATUS_AUTHORIZATION_ACTION = "app.tekit.status.AUTHORIZE_COMPANION"
private const val STATUS_GRANT_FLAGS = STATUS_READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
private const val FORBIDDEN_GRANT_FLAGS = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

/** Prepares the Android handoff of Primary's exact, user-qualified grant URI to Companion. */
internal fun prepareCompanionGrantIntent(context: Context, uri: Uri): Intent? {
    val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return null
    val packageManager = context.packageManager
    val filter = IntentFilter(STATUS_AUTHORIZATION_ACTION).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataScheme("content")
        // The filter matches the provider host. The intent data keeps the source user ID.
        addDataAuthority(profileStatusAuthority(context.packageName), null)
        addDataPath(PATH_PREFIX, PatternMatcher.PATTERN_PREFIX)
    }
    try {
        packageManager.setComponentEnabledSetting(
            ComponentName(context, ProfileStatusAuthorizationActivity::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    } catch (_: RuntimeException) {
        return null
    }
    manager.addCrossProfileIntentFilter(
        ComponentName(context, PrimaryAdminReceiver::class.java),
        filter,
        DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED,
    )
    val intent = Intent(STATUS_AUTHORIZATION_ACTION, uri).addCategory(Intent.CATEGORY_DEFAULT)
        .addFlags(STATUS_GRANT_FLAGS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
    val forwarder = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        .singleOrNull()?.activityInfo ?: return null
    val uid = forwarder.applicationInfo?.uid ?: return null
    if (!isCompanionGrantForwarder(forwarder.packageName, forwarder.name, uid)) return null
    return intent.setComponent(ComponentName(forwarder.packageName, forwarder.name))
}

internal data class CompanionGrantRequest(val uri: Uri, val grant: StatusGrant, val deadlineMs: Long)

internal fun parseCompanionGrantIntent(
    context: Context,
    access: ProfileStatusAccess,
    intent: Intent,
    caller: ComponentName?,
): CompanionGrantRequest? {
    if (caller != ComponentName(context, PrimaryConnectionActivity::class.java) || !access.companionAllowed() ||
        intent.action != STATUS_AUTHORIZATION_ACTION || intent.flags and STATUS_GRANT_FLAGS != STATUS_GRANT_FLAGS ||
        intent.flags and FORBIDDEN_GRANT_FLAGS != 0 || intent.clipData != null || intent.selector != null
    ) return null
    val uri = intent.data ?: return null
    val grant = access.parseQualifiedUri(uri) ?: return null
    if (!access.hasReadablePrimaryGrant(uri, grant)) return null
    val deadlineMs = intent.getLongExtra(EXTRA_PAIRING_DEADLINE, Long.MIN_VALUE)
    if (pairingTimeRemainingMs(deadlineMs, System.currentTimeMillis()) == 0L) return null
    return CompanionGrantRequest(uri, grant, deadlineMs)
}

internal fun isCompanionGrantForwarder(packageName: String?, className: String?, uid: Int): Boolean =
    packageName == "android" && className == "com.android.internal.app.ForwardIntentToParent" &&
        uid % Endpoints.USER_ID_RANGE == Endpoints.SYSTEM_UID
