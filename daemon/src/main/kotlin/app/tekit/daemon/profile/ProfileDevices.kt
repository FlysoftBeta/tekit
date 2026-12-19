package app.tekit.daemon.profile

import android.content.Context
import android.os.RemoteException
import android.os.UserManager
import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * Reads profile groups and requests profile removal via the system Context's UserManager.
 * Some builds expose only `getProfiles(int)`, which returns enabled and disabled profiles.
 * `UserInfo` is hidden, so its public `id` and `flags` fields are read reflectively.
 */
internal class ProfileDevices(private val context: Context) : ManagedProfileDeleteDevices {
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
            twoArgument.invoke(manager, parentUserId, false)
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
        const val GET_PROFILES = "getProfiles"
        const val REMOVE_USER = "removeUser"
        const val GET_USER_INFO = "getUserInfo"
    }
}
