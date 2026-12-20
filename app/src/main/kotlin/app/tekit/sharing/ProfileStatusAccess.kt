package app.tekit.sharing

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserManager
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.protocol.Endpoints

internal const val STATUS_AUTHORIZATION_ACTION = "app.tekit.status.AUTHORIZE_COMPANION"
internal const val STATUS_READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
internal const val STATUS_GRANT_FLAGS = STATUS_READ or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION

internal fun profileStatusAuthority(packageName: String): String = "$packageName.status-sharing"

internal class ProfileStatusAccess(private val context: Context) {
    val uid = Process.myUid()
    val userId = uid / Endpoints.USER_ID_RANGE
    val authority = profileStatusAuthority(context.packageName)
    val users get() = checkNotNull(context.getSystemService(UserManager::class.java))
    val managedProfileUser get() = ManagedProfilePointer.read(context)
    val storage by lazy { context.createDeviceProtectedStorageContext() }
    val settings by lazy { storage.getSharedPreferences("status-sharing", Context.MODE_PRIVATE) }
    private val management = ManagementAuthority(context)

    fun primaryAllowed(): Boolean = management.sharingRole() == RuntimeRole.PRIMARY && ownsAppUid()

    fun companionAllowed(): Boolean = userId == Endpoints.USER_ID &&
        management.mainUserSharingAllowed() && ownsAppUid()

    private fun ownsAppUid(): Boolean = context.packageManager.getPackagesForUid(uid)
        ?.singleOrNull() == context.packageName

    fun recordedUri(key: String): Uri? = settings.getString(key, null)?.let(Uri::parse)

    fun hasReadGrant(uri: Uri, pid: Int, uid: Int): Boolean =
        context.checkUriPermission(uri, pid, uid, STATUS_READ) == PackageManager.PERMISSION_GRANTED

    fun isPersisted(uri: Uri, permissions: List<UriPermission>): Boolean {
        val local = localUri(uri)
        return permissions.any { it.isReadPermission && !it.isWritePermission && (it.uri == uri || it.uri == local) }
    }

    fun qualifiedUri(grant: StatusGrant): Uri = Uri.Builder().scheme("content")
        .encodedAuthority("${grant.userId}@$authority").path("$PATH_PREFIX${grant.userId}/${grant.token}").build()

    @Suppress("DEPRECATION")
    fun notifyPreferencesChanged() = statusOperation(Unit) {
        val uri = Uri.Builder().scheme("content").authority(authority).path("$PATH_PREFIX$userId").build()
        context.contentResolver.notifyChange(uri, null, false)
    }

    fun parseQualifiedUri(uri: Uri): StatusGrant? = parseStatusGrantPath(uri.encodedPath.orEmpty())
        ?.takeIf { uri == qualifiedUri(it) }

    fun localUri(uri: Uri): Uri = uri.buildUpon().authority(authority).build()
}

internal inline fun <T> statusOperation(fallback: T, action: () -> T): T = try {
    action()
} catch (_: RuntimeException) {
    fallback
}
