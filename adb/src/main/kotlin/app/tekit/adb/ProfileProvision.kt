package app.tekit.adb

import android.app.IActivityManager
import android.content.Context
import android.content.pm.IPackageManager
import android.os.Build
import android.os.ServiceManager
import android.os.UserManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/** Creates/adopts the one tekit managed profile and installs the existing APK into it. */
internal object ManagedProfileProvisioner {
    private const val TAG = "tekit-adb"

    fun provision(context: Context) {
        val users = context.getSystemService(UserManager::class.java)
            ?: throw BootstrapFailure("the user manager is unavailable")
        val managedFlag = managedProfileFlag()
        val profiles = profiles(users).filter { intField(it, "flags") and managedFlag != 0 }
        val owned = profiles.filter { stringField(it, "name") == Endpoints.COMPANION_PROFILE_NAME }
        if (owned.size > 1) {
            throw BootstrapFailure("more than one tekit Companion profile exists")
        }
        val profile = owned.singleOrNull() ?: run {
            if (profiles.isNotEmpty()) {
                throw BootstrapFailure(
                    "a different managed profile already exists; refusing to adopt or modify it",
                )
            }
            val facts = context.packageManager.getInstalledPackages(0).map { info ->
                ProfilePackageFact(
                    name = info.packageName.orEmpty(),
                    flags = info.applicationInfo?.flags ?: 0,
                )
            }
            createProfile(users, managedFlag, ManagedProfilePackagePolicy.disallowedPackages(facts))
        }
        val userId = intField(profile, "id")
        if (userId <= 0) throw BootstrapFailure("the Companion profile has invalid user id $userId")
        installExisting(userId)
        startUser(userId)
        Log.i(TAG, "Companion profile user $userId is ready")
    }

    private fun profiles(users: UserManager): List<Any> = try {
        val framework = UserManager::class.java
        val profileIds = framework
            .getMethod("getProfileIdsWithDisabled", Int::class.javaPrimitiveType)
            .invoke(users, Endpoints.USER_ID) as IntArray
        // Android 9 redacts names from getProfiles for same-user callers without MANAGE_USERS.
        val aliveUsers = framework.getMethod("getUsers", Boolean::class.javaPrimitiveType)
            .invoke(users, true) as List<*>
        aliveUsers.filterNotNull().filter { intField(it, "id") in profileIds }
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read Android profiles: ${failure.cause?.describe() ?: failure.describe()}", failure)
    }

    private fun managedProfileFlag(): Int = try {
        val type = Class.forName("android.content.pm.UserInfo")
        type.getField("FLAG_MANAGED_PROFILE").getInt(null)
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.FLAG_MANAGED_PROFILE: ${failure.describe()}", failure)
    }

    private fun createProfile(users: UserManager, managedFlag: Int, disallowed: List<String>): Any {
        val fourArgument = arrayOf(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Array<String>::class.java,
        )
        val fiveArgument = arrayOf(
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Array<String>::class.java,
        )
        val signatures = if (profileCreationPrefersUserType(Build.VERSION.SDK_INT)) {
            listOf(fiveArgument, fourArgument)
        } else {
            listOf(fourArgument, fiveArgument)
        }
        var method: java.lang.reflect.Method? = null
        var withUserType = false
        for (signature in signatures) {
            method = try {
                UserManager::class.java.getMethod("createProfileForUserEvenWhenDisallowed", *signature)
            } catch (_: ReflectiveOperationException) {
                null
            }
            if (method != null) {
                withUserType = signature === fiveArgument
                break
            }
        }
        val resolved = method ?: throw BootstrapFailure(
            "this Android release has no createProfileForUserEvenWhenDisallowed",
        )
        return try {
            val created = if (withUserType) {
                resolved.invoke(
                    users,
                    Endpoints.COMPANION_PROFILE_NAME,
                    USER_TYPE_PROFILE_MANAGED,
                    managedFlag,
                    Endpoints.USER_ID,
                    disallowed.toTypedArray(),
                )
            } else {
                resolved.invoke(
                    users,
                    Endpoints.COMPANION_PROFILE_NAME,
                    managedFlag,
                    Endpoints.USER_ID,
                    disallowed.toTypedArray(),
                )
            }
            created ?: throw BootstrapFailure("createProfileForUserEvenWhenDisallowed returned no profile")
        } catch (failure: InvocationTargetException) {
            val cause = failure.targetException ?: failure
            throw BootstrapFailure("could not create the Companion profile: ${cause.describe()}", cause)
        } catch (failure: ReflectiveOperationException) {
            throw BootstrapFailure("could not create the Companion profile: ${failure.describe()}", failure)
        }
    }

    private fun installExisting(userId: Int) {
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                packageManager.installExistingPackageAsUser(
                    Endpoints.APP_PACKAGE,
                    userId,
                    0,
                    INSTALL_REASON_UNKNOWN,
                    null,
                )
            } else {
                packageManager.installExistingPackageAsUser(
                    Endpoints.APP_PACKAGE,
                    userId,
                    0,
                    INSTALL_REASON_UNKNOWN,
                )
            }
            if (result != INSTALL_SUCCEEDED) {
                throw BootstrapFailure(
                    "installExistingPackageAsUser refused ${Endpoints.APP_PACKAGE} for user " +
                        "$userId with status $result",
                )
            }
            val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0L, userId)
            } else {
                packageManager.getPackageInfo(Endpoints.APP_PACKAGE, 0, userId)
            }
            if (installed == null) {
                throw BootstrapFailure("${Endpoints.APP_PACKAGE} is missing from Companion user $userId")
            }
        } catch (failure: BootstrapFailure) {
            throw failure
        } catch (failure: Exception) {
            throw BootstrapFailure(
                "installExistingPackageAsUser failed for ${Endpoints.APP_PACKAGE} in Companion user " +
                    "$userId: ${failure.describe()}",
                failure,
            )
        }
        Log.i(TAG, "installed existing ${Endpoints.APP_PACKAGE} in user $userId")
    }

    private fun startUser(userId: Int) {
        val activityManager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw BootstrapFailure("the activity service is unavailable")
        try {
            if (!activityManager.startUserInBackground(userId)) {
                throw BootstrapFailure("Android refused to start Companion user $userId")
            }
        } catch (failure: BootstrapFailure) {
            throw failure
        } catch (failure: Exception) {
            throw BootstrapFailure("could not start Companion user $userId: ${failure.describe()}", failure)
        }
        Log.i(TAG, "started Companion user $userId in the background")
    }

    private fun intField(target: Any, name: String): Int = try {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(target)
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.$name: ${failure.describe()}", failure)
    }

    private fun stringField(target: Any, name: String): String? = try {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
    } catch (failure: ReflectiveOperationException) {
        throw BootstrapFailure("cannot read UserInfo.$name: ${failure.describe()}", failure)
    }

    private const val INSTALL_REASON_UNKNOWN = 0
    private const val INSTALL_SUCCEEDED = 1
    private const val USER_TYPE_PROFILE_MANAGED = "android.os.usertype.profile.MANAGED"
}

/** Android 11 added the managed user-type argument; older releases use the four-argument call. */
internal fun profileCreationPrefersUserType(sdk: Int): Boolean = sdk >= 30
