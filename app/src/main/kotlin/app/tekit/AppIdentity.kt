package app.tekit

import android.content.Context
import android.os.Process
import android.os.UserManager
import app.tekit.protocol.AppRole
import app.tekit.protocol.Endpoints

/**
 * Resolves the role of this App process from the Android user it runs in. The role is not a
 * preference or a stored flag: the fresh APK installed in the managed profile is always Companion,
 * and the owner-user installation is always Main.
 */
internal object AppIdentity {
    fun currentUserId(): Int = Process.myUid() / 100_000

    fun role(context: Context): AppRole? = try {
        val users = context.getSystemService(UserManager::class.java)
        when {
            users?.isManagedProfile == true -> AppRole.COMPANION
            currentUserId() == Endpoints.USER_ID -> AppRole.MAIN
            else -> null
        }
    } catch (_: RuntimeException) {
        null
    } catch (_: LinkageError) {
        null
    }

    fun isMain(context: Context): Boolean = role(context) == AppRole.MAIN

    fun isCompanion(context: Context): Boolean = role(context) == AppRole.COMPANION

}
