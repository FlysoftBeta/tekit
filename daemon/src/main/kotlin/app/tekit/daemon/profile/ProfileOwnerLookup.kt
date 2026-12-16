package app.tekit.daemon.profile

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.os.Bundle
import android.os.ServiceManager
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/**
 * Reads the profile owner of one profile user.
 *
 * Android 9 exposes `DevicePolicyManager.getProfileOwnerAsUser(int)` only as a hidden method; it is
 * invoked reflectively. The daemon's vendor domain may not be allowed to look up the
 * `device_policy` service at all, in which case the DPM lookup cannot succeed even though the call
 * returns null. The local attempt therefore first checks that the service binder exists and treats
 * a missing service, a failed reflection or a failed binder call as an unknown answer.
 *
 * A failed local lookup falls back to the App's own `DevicePolicyManager` through the bridge
 * provider (`Endpoints.BRIDGE_METHOD_PROFILE_OWNER`). The App's `ownerKnown` answer is parsed with
 * [ProfileOwners.fromBridgeReply]; a failed provider call, a missing key or `ownerKnown=false` all
 * stay unknown. No owner is guessed when both sources fail.
 */
internal class ProfileOwnerLookup(private val runtime: DaemonRuntime) {
    fun lookup(profileUserId: Int): ProfileOwner {
        val local = localOwner(profileUserId)
        if (local.ownerKnown) {
            return local
        }
        val bridge = bridgeOwner(profileUserId)
        return ProfileOwners.resolve(local, bridge)
    }

    private fun localOwner(profileUserId: Int): ProfileOwner = try {
        if (ServiceManager.getService(DEVICE_POLICY_SERVICE) == null) {
            ProfileOwners.unknown()
        } else {
            val manager = runtime.system.getSystemService(DevicePolicyManager::class.java)
            if (manager == null) {
                ProfileOwners.unknown()
            } else {
                val owner = manager.javaClass
                    .getMethod(GET_PROFILE_OWNER_AS_USER, Int::class.javaPrimitiveType)
                    .invoke(manager, profileUserId) as? ComponentName
                ProfileOwners.known(owner?.flattenToString())
            }
        }
    } catch (failure: Exception) {
        Log.i(TAG, "the daemon could not query the owner of profile $profileUserId: ${failure.describe()}")
        ProfileOwners.unknown()
    } catch (failure: LinkageError) {
        Log.i(TAG, "the daemon could not query the owner of profile $profileUserId: ${failure.describe()}")
        ProfileOwners.unknown()
    }

    private fun bridgeOwner(profileUserId: Int): ProfileOwner = try {
        val extras = Bundle().apply {
            putInt(Endpoints.BRIDGE_EXTRA_PROFILE_USER_ID, profileUserId)
        }
        val reply = runtime.providers.withProvider(
            Endpoints.BRIDGE_AUTHORITY,
            runtime.targetUserId,
        ) { provider ->
            runtime.providers.call(
                provider,
                Endpoints.BRIDGE_AUTHORITY,
                Endpoints.BRIDGE_METHOD_PROFILE_OWNER,
                null,
                extras,
            )
        }
        if (reply == null) {
            ProfileOwners.unknown()
        } else {
            ProfileOwners.fromBridgeReply(
                if (reply.containsKey(Endpoints.BRIDGE_REPLY_PROFILE_OWNER_KNOWN)) {
                    reply.getBoolean(Endpoints.BRIDGE_REPLY_PROFILE_OWNER_KNOWN)
                } else {
                    null
                },
                reply.getString(Endpoints.BRIDGE_REPLY_PROFILE_OWNER),
            )
        }
    } catch (failure: Exception) {
        Log.i(TAG, "the App could not query the owner of profile $profileUserId: ${failure.describe()}")
        ProfileOwners.unknown()
    } catch (failure: LinkageError) {
        Log.i(TAG, "the App could not query the owner of profile $profileUserId: ${failure.describe()}")
        ProfileOwners.unknown()
    }

    private companion object {
        const val TAG = "tekit-daemon-profile"
        const val DEVICE_POLICY_SERVICE = "device_policy"
        const val GET_PROFILE_OWNER_AS_USER = "getProfileOwnerAsUser"
    }
}
