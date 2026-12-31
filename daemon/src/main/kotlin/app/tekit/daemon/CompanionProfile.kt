package app.tekit.daemon

import android.content.Context
import android.os.UserManager
import app.tekit.protocol.Endpoints

/** Identifies tekit's one named managed profile before a cross-user or destructive action. */
internal object CompanionProfile {
    const val ACTIVITY = "app.tekit.CompanionActivity"

    /** All profiles named and flagged as tekit's Companion, or null when Android could not answer. */
    fun ownedUserIds(context: Context): List<Int>? {
        return try {
            val users = context.getSystemService(UserManager::class.java) ?: return null
            val profiles = UserManager::class.java
                .getMethod("getProfiles", Int::class.javaPrimitiveType)
                .invoke(users, Endpoints.USER_ID) as List<*>
            val managedFlag = Class.forName("android.content.pm.UserInfo")
                .getField("FLAG_MANAGED_PROFILE")
                .getInt(null)
            profiles.filter { profile ->
                profile != null &&
                    intField(profile, "flags") and managedFlag != 0 &&
                    stringField(profile, "name") == Endpoints.COMPANION_PROFILE_NAME
            }.map { intField(it!!, "id") }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    fun ownedUserId(context: Context): Int? = ownedUserIds(context)?.singleOrNull()

    fun owns(context: Context, userId: Int): Boolean = ownedUserId(context) == userId

    private fun intField(target: Any, name: String): Int =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(target)

    private fun stringField(target: Any, name: String): String? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
}
