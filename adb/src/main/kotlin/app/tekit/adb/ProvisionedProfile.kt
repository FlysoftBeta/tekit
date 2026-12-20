package app.tekit.adb

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.ServiceManager
import android.os.UserHandle
import android.os.UserManager
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/** Resolves the target of an administrator-authorized Android work profile deployment. */
internal class ProvisionedProfile(private val context: Context) {
    fun requireReady(expectedUserId: Int? = null): Int {
        val users = query("read the Android profile list") {
            context.getSystemService(UserManager::class.java)
                ?: error("the user service is unavailable")
        }
        val profiles = query("read the Android profile list") { managedProfiles(users) }
        val userId = selectProvisionedUser(profiles.map { it.userId }, readMarker(), expectedUserId)
        val policy = query("access the device policy service") {
            if (ServiceManager.getService(Context.DEVICE_POLICY_SERVICE) == null) {
                error("the device policy service is unavailable to the shell")
            }
            context.getSystemService(DevicePolicyManager::class.java)
                ?: error("the device policy manager is unavailable")
        }
        val owner = query("verify the Profile Owner for user $userId") {
            DevicePolicyManager::class.java
                .getMethod("getProfileOwnerAsUser", Int::class.javaPrimitiveType)
                .invoke(policy, userId) as ComponentName?
        }
        verifyProvisionedOwner(userId, owner?.flattenToString())
        val active = query("verify the active administrator for user $userId") {
            DevicePolicyManager::class.java.getMethod(
                "isAdminActiveAsUser", ComponentName::class.java, Int::class.javaPrimitiveType,
            ).invoke(policy, owner, userId) as Boolean
        }
        if (!active) {
            throw BootstrapFailure("The tekit administrator is inactive for user $userId. $REDEPLOY_PROFILE")
        }
        if (!profiles.single().enabledAndInitialized) {
            throw BootstrapFailure(
                "Managed profile user $userId is disabled or provisioning is incomplete. $REDEPLOY_PROFILE",
            )
        }
        val ready = query("read the state of managed profile user $userId") {
            val uid = Math.multiplyExact(userId, Endpoints.USER_ID_RANGE)
            val user = UserHandle.getUserHandleForUid(uid)
            !users.isQuietModeEnabled(user) && users.isUserRunning(user) && users.isUserUnlocked(user)
        }
        if (!ready) {
            throw BootstrapFailure(
                "Managed profile user $userId is paused, stopped or locked. " +
                    "Enable and unlock it through Android, finish provisioning, and rerun Bootstrap.",
            )
        }
        return userId
    }

    fun recordTarget(userId: Int) {
        val marker = readMarker()
        verifyTargetMarker(marker, userId)
        if (marker == null) {
            ShellSettings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, userId.toString())
            if (readMarker() != userId.toString()) {
                throw BootstrapFailure("Could not record verified managed profile user $userId")
            }
        }
    }

    fun requireRecordedTarget(userId: Int) {
        val marker = readMarker()
        verifyTargetMarker(marker, userId)
        if (marker == null) {
            throw BootstrapFailure("The deployment marker for managed profile user $userId is missing. $REDEPLOY_PROFILE")
        }
    }

    private fun readMarker(): String? = query("read ${Endpoints.MANAGED_PROFILE_USER_KEY}") {
        ShellSettings.getGlobal(Endpoints.MANAGED_PROFILE_USER_KEY)
    }

    private fun managedProfiles(manager: UserManager): List<ManagedUser> {
        val result = try {
            UserManager::class.java.getMethod(
                "getProfiles", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            ).invoke(manager, Endpoints.USER_ID, false)
        } catch (_: NoSuchMethodException) {
            UserManager::class.java.getMethod("getProfiles", Int::class.javaPrimitiveType)
                .invoke(manager, Endpoints.USER_ID)
        }
        val profiles = result as? List<*> ?: error("UserManager.getProfiles did not return a list")
        return profiles.mapNotNull { info ->
            requireNotNull(info) { "UserManager.getProfiles returned a null user" }
            val type = info.javaClass
            val id = type.getField("id").getInt(info)
            val flags = type.getField("flags").getInt(info)
            if (id == Endpoints.USER_ID || flags and FLAG_MANAGED_PROFILE == 0) {
                null
            } else {
                ManagedUser(id, flags and (FLAG_DISABLED or FLAG_INITIALIZED) == FLAG_INITIALIZED)
            }
        }
    }

    private inline fun <T> query(step: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw queryFailure(step, failure.targetException)
    } catch (failure: Exception) {
        throw queryFailure(step, failure)
    } catch (failure: LinkageError) {
        throw queryFailure(step, failure)
    }

    private fun queryFailure(step: String, failure: Throwable): BootstrapFailure = BootstrapFailure(
        "Could not $step (${failure.describe()}). Resolve device policy access or redeploy " +
            "through authorized Android work profile provisioning, then rerun Bootstrap.",
        failure,
    )

    private data class ManagedUser(val userId: Int, val enabledAndInitialized: Boolean)

    private companion object {
        const val FLAG_INITIALIZED = 0x10
        const val FLAG_MANAGED_PROFILE = 0x20
        const val FLAG_DISABLED = 0x40
    }
}

private const val EXPECTED_PROFILE_OWNER =
    "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.primary.PrimaryAdminReceiver"

private const val REDEPLOY_PROFILE = "Ask the authorized administrator to verify the profile " +
    "or redeploy it through Android work profile provisioning with $EXPECTED_PROFILE_OWNER, " +
    "then rerun Bootstrap."

internal fun selectProvisionedUser(profiles: List<Int>, marker: String?, expectedUserId: Int?): Int {
    if (profiles.isEmpty()) {
        throw BootstrapFailure("No managed profile exists under the main user. $REDEPLOY_PROFILE")
    }
    val userId = profiles.singleOrNull()
        ?: throw BootstrapFailure("Multiple managed profiles exist under the main user. $REDEPLOY_PROFILE")
    if (userId !in 1..Endpoints.MAX_USER_ID || expectedUserId != null && expectedUserId != userId) {
        throw BootstrapFailure("The managed profile target is invalid or changed. $REDEPLOY_PROFILE")
    }
    verifyTargetMarker(marker, userId)
    return userId
}

private fun verifyTargetMarker(marker: String?, userId: Int) {
    if (marker != null && marker != userId.toString()) {
        throw BootstrapFailure(
            "${Endpoints.MANAGED_PROFILE_USER_KEY} conflicts with managed profile user $userId. " +
                "Ask the authorized administrator to reconcile the deployment marker. $REDEPLOY_PROFILE",
        )
    }
}

internal fun verifyProvisionedOwner(userId: Int, owner: String?) {
    if (owner == null) {
        throw BootstrapFailure("Android reported no Profile Owner for user $userId. $REDEPLOY_PROFILE")
    }
    if (owner != EXPECTED_PROFILE_OWNER) {
        throw BootstrapFailure("Managed profile user $userId has a different Profile Owner ($owner). $REDEPLOY_PROFILE")
    }
}
