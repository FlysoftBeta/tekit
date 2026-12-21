package app.tekit.sharing

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.protocol.Endpoints

internal const val STATUS_READ = Intent.FLAG_GRANT_READ_URI_PERMISSION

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

    fun primaryAllowed(): Boolean = management.primaryAllowed()

    fun companionAllowed(): Boolean = management.companionAllowed()

    fun recordedUri(key: String): Uri? = settings.getString(key, null)?.let(Uri::parse)

    fun hasReadGrant(uri: Uri, pid: Int, uid: Int): Boolean =
        context.checkUriPermission(uri, pid, uid, STATUS_READ) == PackageManager.PERMISSION_GRANTED

    fun hasReadablePrimaryGrant(uri: Uri, grant: StatusGrant): Boolean =
        isPrimaryProfileAvailable(grant) && hasReadGrant(uri, Process.myPid(), uid)

    fun isPrimaryProfileAvailable(grant: StatusGrant): Boolean {
        if (grant.userId != managedProfileUser) return false
        val profile = UserHandle.getUserHandleForUid(grant.userId * Endpoints.USER_ID_RANGE)
        val users = this.users
        return users.isUserUnlocked && profile in users.userProfiles && !users.isQuietModeEnabled(profile) &&
            users.isUserUnlocked(profile)
    }

    fun isPersisted(uri: Uri, permissions: List<UriPermission>): Boolean {
        val local = localUri(uri)
        return permissions.any { it.isReadPermission && !it.isWritePermission && (it.uri == uri || it.uri == local) }
    }

    fun qualifiedUri(grant: StatusGrant): Uri = Uri.Builder().scheme("content")
        .encodedAuthority("${grant.userId}@$authority").path("$PATH_PREFIX${grant.userId}/${grant.token}").build()

    fun parseQualifiedUri(uri: Uri): StatusGrant? = parseStatusGrantPath(uri.encodedPath.orEmpty())
        ?.takeIf { uri == qualifiedUri(it) }

    fun localUri(uri: Uri): Uri = uri.buildUpon().authority(authority).build()
}

internal inline fun <T> statusOperation(fallback: T, action: () -> T): T = try {
    action()
} catch (_: RuntimeException) {
    fallback
}
