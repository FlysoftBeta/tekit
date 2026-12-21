package app.tekit.adb

import android.app.IActivityManager
import android.app.admin.DevicePolicyManager
import android.app.admin.IDevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.IPackageManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.ServiceManager
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import app.tekit.protocol.Endpoints

/** Android 9 profile administration through the shell's own platform identity. */
internal class AndroidProfilePlatform(private val context: Context) : ProfilePlatform {
    private val users by lazy {
        checkNotNull(context.getSystemService(UserManager::class.java)) { "the user service is unavailable" }
    }
    private val policy by lazy {
        checkNotNull(IDevicePolicyManager.Stub.asInterface(ServiceManager.getService(Context.DEVICE_POLICY_SERVICE))) {
            "the device policy service is unavailable to the shell"
        }
    }
    private val packages by lazy {
        checkNotNull(IPackageManager.Stub.asInterface(ServiceManager.getService("package"))) {
            "the package service is unavailable"
        }
    }
    private val admin = checkNotNull(ComponentName.unflattenFromString(EXPECTED_PROFILE_OWNER))

    override fun userInfo(userId: Int): ProfileUser? =
        UserManager::class.java.getMethod("getUserInfo", Int::class.javaPrimitiveType)
            .invoke(users, userId)?.let(::readUser)

    override fun readPointer(): String? = ShellSettings.getGlobal(Endpoints.MANAGED_PROFILE_USER_KEY)

    override fun writePointer(userId: Int) =
        ShellSettings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, userId.toString())

    override fun isProvisioningAllowed(): Boolean =
        policy.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE, context.packageName)

    override fun profileOwner(userId: Int): String? = policy.getProfileOwner(userId)?.flattenToString()

    override fun isTekitAdminActive(userId: Int): Boolean = policy.isAdminActive(admin, userId)

    private fun systemPackageInventory(): List<ProfilePackageFact> {
        val result = checkNotNull(
            packages.getInstalledPackages(MATCH_ANY_USER or PackageManager.MATCH_UNINSTALLED_PACKAGES, Endpoints.USER_ID),
        ) { "Android did not return a package inventory" }
        val facts = result.list.map { entry ->
            val info = entry as? PackageInfo ?: error("unexpected entry in the Android package inventory")
            val application = checkNotNull(info.applicationInfo) { "could not read flags for ${info.packageName}" }
            ProfilePackageFact(info.packageName.orEmpty(), application.flags)
        }
        check(facts.any { it.name == "android" && it.flags and ManagedProfilePackagePolicy.FLAG_SYSTEM != 0 }) {
            "the Android package inventory does not include the system package"
        }
        return facts
    }

    override fun createProfile(): Int? {
        val disallowed = ManagedProfilePackagePolicy.disallowedPackages(systemPackageInventory())
        val profile = UserManager::class.java.getMethod(
            "createProfileForUser", String::class.java, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Array<String>::class.java,
        ).invoke(users, "tekit", FLAG_MANAGED_PROFILE, Endpoints.USER_ID, disallowed.toTypedArray())
        return profile?.javaClass?.getField("id")?.getInt(profile)
    }

    override fun registerProfileOwner(userId: Int) {
        policy.setActiveAdmin(admin, false, userId)
        if (!policy.setProfileOwner(admin, "tekit", userId)) {
            throw BootstrapFailure("Android refused to register the tekit Profile Owner in user $userId")
        }
    }

    override fun startAndAwaitReady(userId: Int): Boolean {
        val activityManager = checkNotNull(IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))) {
            "the activity manager is unavailable"
        }
        if (!activityManager.startUserInBackground(userId)) return false
        val deadline = SystemClock.elapsedRealtime() + PROFILE_READY_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val profile = userInfo(userId) ?: return false
            if (profile.initialized && !profile.quietModeEnabled && isRunningAndUnlocked(userId)) return true
            SystemClock.sleep(PROFILE_READY_POLL_MS)
        }
        return false
    }

    override fun isRunningAndUnlocked(userId: Int): Boolean {
        val user = userHandle(userId)
        return users.isUserRunning(user) && users.isUserUnlocked(user)
    }

    private fun userHandle(userId: Int): UserHandle =
        UserHandle.getUserHandleForUid(Math.multiplyExact(userId, Endpoints.USER_ID_RANGE))

    private fun readUser(info: Any): ProfileUser {
        val type = info.javaClass
        val id = type.getField("id").getInt(info)
        val flags = type.getField("flags").getInt(info)
        // Android 9 stores the parent of a managed profile as its profile group ID.
        val groupId = type.getField("profileGroupId").getInt(info)
        val enabledWorkProfileOfMain = flags and (FLAG_MANAGED_PROFILE or FLAG_DISABLED) == FLAG_MANAGED_PROFILE &&
            groupId == Endpoints.USER_ID && !type.getField("partial").getBoolean(info)
        return ProfileUser(
            userId = id,
            enabledWorkProfileOfMain = enabledWorkProfileOfMain,
            initialized = flags and FLAG_INITIALIZED != 0,
            quietModeEnabled = enabledWorkProfileOfMain && users.isQuietModeEnabled(userHandle(id)),
        )
    }

    private companion object {
        const val FLAG_INITIALIZED = 0x10
        const val FLAG_MANAGED_PROFILE = 0x20
        const val FLAG_DISABLED = 0x40
        const val MATCH_ANY_USER = 0x00400000
        const val PROFILE_READY_TIMEOUT_MS = 20_000L
        const val PROFILE_READY_POLL_MS = 200L
    }
}
