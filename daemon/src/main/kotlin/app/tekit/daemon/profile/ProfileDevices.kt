package app.tekit.daemon.profile

import android.app.IActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.RemoteException
import android.os.ServiceManager
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * The Android bindings of the managed-profile lifecycle: read the profiles of a parent user, ask
 * whether another managed profile can be added, create one, start it in the background and delete
 * one.
 *
 * The system Context has a UserManager (`user` service is reachable from the system uid), but the
 * profile methods it needs are hidden on API 28, so they are invoked by reflection with the API 28
 * signatures:
 * `getProfiles(int, boolean)`, `canAddMoreManagedProfiles(int, boolean)`,
 * `createProfileForUserEvenWhenDisallowed(String, int, int, String[])` and
 * `removeUser(int)` and `getUserInfo(int)`. Some builds expose only the one-argument `getProfiles(int)`,
 * which returns the same list of enabled and disabled profiles; that method is used when the
 * two-argument one is absent.
 *
 * `UserInfo` is a hidden class, so its public `id` and `flags` fields are read reflectively and
 * mapped by [ProfileUser.fromFlags]. `isUserRunning(UserHandle)` and `isUserUnlocked(UserHandle)`
 * are public; their UserHandle comes from the public `UserHandle.getUserHandleForUid` with the
 * user's first uid, not from a hidden constructor. Starting a user goes through the hidden
 * `IActivityManager.startUserInBackground(int)`; the daemon never brings a managed profile to the
 * foreground.
 */
internal class ProfileDevices(private val context: Context) :
    ProfileSetupDevices,
    ManagedProfileDeleteDevices {
    /** `UserManager.getProfiles`'s second argument; false returns enabled and disabled profiles. */
    private val loadProfiles = false

    override fun profiles(parentUserId: Int): List<ProfileUser> =
        call("read the profiles of user $parentUserId") {
            readProfiles(userManager(), parentUserId).map(::profileUser)
        }

    override fun userExists(userId: Int): Boolean =
        call("check whether user $userId exists") {
            val manager = userManager()
            val method = manager.javaClass.getMethod(GET_USER_INFO, Int::class.javaPrimitiveType)
            method.invoke(manager, userId) != null
        }

    /** True when the policy-enforcing deletion method is exposed by this UserManager. */
    override fun supportsDelete(): Boolean = try {
        deleteUserMethod(userManager()) != null
    } catch (failure: Exception) {
        Log.w(
            TAG,
            "could not check the managed-profile deletion method: ${failure.describe()}",
            failure,
        )
        false
    } catch (failure: LinkageError) {
        Log.w(
            TAG,
            "could not check the managed-profile deletion method: ${failure.describe()}",
            failure,
        )
        false
    }

    /** Asks Android to delete [userId] subject to its user restrictions. */
    override fun deleteProfile(userId: Int): Boolean =
        call("delete managed profile $userId") {
            val manager = userManager()
            val method = deleteUserMethod(manager) ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "UserManager has no $REMOVE_USER(int) method",
            )
            val removed = method.invoke(manager, userId) as? Boolean
                ?: throw RpcException(
                    ErrorCode.INTERNAL,
                    "UserManager.$REMOVE_USER returned no boolean",
                )
            removed
        }

    private fun deleteUserMethod(manager: UserManager): java.lang.reflect.Method? = try {
        manager.javaClass.getMethod(REMOVE_USER, Int::class.javaPrimitiveType)
    } catch (_: NoSuchMethodException) {
        null
    }

    /**
     * Whether this device can add another managed profile: the App-supplied package service
     * reports `FEATURE_MANAGED_USERS`, and UserManager reports capacity. A failed query is reported
     * as false, never as true.
     */
    fun canCreate(parentUserId: Int, packages: Packages): Boolean = try {
        packages.hasSystemFeature(PackageManager.FEATURE_MANAGED_USERS) &&
            call("read whether user $parentUserId can add a managed profile") {
                val manager = userManager()
                val method = manager.javaClass.getMethod(
                    CAN_ADD_MORE_MANAGED_PROFILES,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
                method.invoke(manager, parentUserId, false) as? Boolean
                    ?: throw RpcException(
                        ErrorCode.INTERNAL,
                        "UserManager.canAddMoreManagedProfiles returned no boolean",
                    )
            }
    } catch (failure: Exception) {
        Log.w(
            TAG,
            "could not determine whether a managed profile can be created; " +
                "reporting canCreate=false: ${failure.describe()}",
        )
        false
    } catch (failure: LinkageError) {
        Log.w(
            TAG,
            "could not determine whether a managed profile can be created; " +
                "reporting canCreate=false: ${failure.describe()}",
            failure,
        )
        false
    }

    /**
     * Creates a managed profile of [parentUserId] with the given disallowed packages and returns
     * its user id, or null when the system refuses to create it. No profile owner is set and the
     * profile is not started here.
     */
    override fun createProfile(
        name: String,
        parentUserId: Int,
        disallowedPackages: Array<String>,
    ): Int? =
        call("create a managed profile for user $parentUserId") {
            val manager = userManager()
            val method = manager.javaClass.getMethod(
                CREATE_PROFILE_EVEN_WHEN_DISALLOWED,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Array<String>::class.java,
            )
            val created = method.invoke(
                manager,
                name,
                ProfileUser.FLAG_MANAGED_PROFILE,
                parentUserId,
                disallowedPackages,
            )
            created?.let { userInfoInt(it, "id") }
        }

    /** Starts [userId] in the background; the system reports whether it started it. */
    override fun startUserInBackground(userId: Int): Boolean =
        call("start user $userId in the background") {
            val manager = IActivityManager.Stub.asInterface(
                ServiceManager.getService(ACTIVITY_SERVICE),
            ) ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")
            manager.startUserInBackground(userId)
        }

    override fun isUserRunning(userId: Int): Boolean =
        call("check whether user $userId is running") {
            userManager().isUserRunning(userHandle(userId))
        }

    override fun isUserUnlocked(userId: Int): Boolean =
        call("check whether user $userId is unlocked") {
            userManager().isUserUnlocked(userHandle(userId))
        }

    /**
     * `UserHandle.of(int)` is not in the public SDK; the public `getUserHandleForUid` of the
     * user's first app uid returns the same handle without a hidden constructor.
     */
    private fun userHandle(userId: Int): UserHandle =
        UserHandle.getUserHandleForUid(userId * Endpoints.USER_ID_RANGE)

    private fun userManager(): UserManager =
        context.getSystemService(UserManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the system UserManager is unavailable")

    private fun readProfiles(manager: UserManager, parentUserId: Int): List<*> {
        val twoArgument = try {
            manager.javaClass.getMethod(
                GET_PROFILES,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
        } catch (_: NoSuchMethodException) {
            null
        }
        val result = if (twoArgument != null) {
            twoArgument.invoke(manager, parentUserId, loadProfiles)
        } else {
            manager.javaClass.getMethod(GET_PROFILES, Int::class.javaPrimitiveType)
                .invoke(manager, parentUserId)
        }
        return result as? List<*>
            ?: throw RpcException(ErrorCode.INTERNAL, "UserManager.getProfiles returned no list")
    }

    private fun profileUser(info: Any?): ProfileUser {
        if (info == null) {
            throw RpcException(ErrorCode.INTERNAL, "UserManager.getProfiles returned a null user")
        }
        val userId = userInfoInt(info, "id")
        val flags = userInfoInt(info, "flags")
        return ProfileUser.fromFlags(userId, flags)
    }

    private fun userInfoInt(info: Any, name: String): Int = try {
        info.javaClass.getField(name).getInt(info)
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "could not read UserInfo.$name: ${failure.describe()}",
            failure,
        )
    }

    private inline fun <T> call(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(what, failure.targetException ?: failure)
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: ReflectiveOperationException) {
        throw mapFailure(what, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw mapFailure(what, failure)
    }

    private fun mapFailure(what: String, failure: Throwable): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = when (failure) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is IllegalArgumentException -> ErrorCode.BAD_REQUEST
            else -> ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $what: ${failure.describe()}", failure)
    }

    private companion object {
        const val TAG = "tekit-daemon-profile"
        const val ACTIVITY_SERVICE = "activity"
        const val GET_PROFILES = "getProfiles"
        const val CAN_ADD_MORE_MANAGED_PROFILES = "canAddMoreManagedProfiles"
        const val CREATE_PROFILE_EVEN_WHEN_DISALLOWED = "createProfileForUserEvenWhenDisallowed"
        const val REMOVE_USER = "removeUser"
        const val GET_USER_INFO = "getUserInfo"
    }
}
