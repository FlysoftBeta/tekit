package app.tekit

import android.content.Context
import android.os.Process
import app.tekit.protocol.AppRole
import app.tekit.protocol.Endpoints

/**
 * Resolves the role of this App process from the Android user it runs in. The role is not a
 * preference or a stored flag: the fresh APK installed in the managed profile is always Companion,
 * and the owner-user installation is always Main.
 */
internal object AppIdentity {
    fun currentUserId(): Int = Process.myUid() / 100_000

    @Suppress("UNUSED_PARAMETER")
    fun role(context: Context): AppRole? {
        val uid = Process.myUid()
        if (uid % 100_000 < 10_000) return null
        return if (currentUserId() == Endpoints.USER_ID) AppRole.MAIN else AppRole.COMPANION
    }

    fun isMain(context: Context): Boolean = role(context) == AppRole.MAIN

    fun isCompanion(context: Context): Boolean = role(context) == AppRole.COMPANION

}
