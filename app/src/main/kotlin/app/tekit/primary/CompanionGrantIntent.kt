package app.tekit.primary

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PatternMatcher
import app.tekit.protocol.Endpoints

/** Prepares the Android handoff of a channel's exact, user-qualified URI to Companion. */
internal fun prepareCompanionGrantIntent(
    context: Context,
    action: String,
    uri: Uri,
    pathPrefix: String,
    receiverClass: Class<out Activity>,
): Intent? {
    val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return null
    val packageManager = context.packageManager
    val filter = IntentFilter(action).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataScheme("content")
        // The filter matches the provider host. The intent data keeps the source user ID.
        addDataAuthority(checkNotNull(uri.host), null)
        addDataPath(pathPrefix, PatternMatcher.PATTERN_PREFIX)
    }
    try {
        packageManager.setComponentEnabledSetting(
            ComponentName(context, receiverClass), PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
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
    val intent = Intent(action, uri).addCategory(Intent.CATEGORY_DEFAULT)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
    val forwarder = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        .singleOrNull()?.activityInfo ?: return null
    val uid = forwarder.applicationInfo?.uid ?: return null
    if (!isCompanionGrantForwarder(forwarder.packageName, forwarder.name, uid)) return null
    return intent.setComponent(ComponentName(forwarder.packageName, forwarder.name))
}

internal fun isCompanionGrantForwarder(packageName: String?, className: String?, uid: Int): Boolean =
    packageName == "android" && className == "com.android.internal.app.ForwardIntentToParent" &&
        uid % Endpoints.USER_ID_RANGE == Endpoints.SYSTEM_UID
