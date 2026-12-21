package app.tekit.daemon.system

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.VpnManager
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/** The dispatcher authorizes and serializes the two role-scoped VPN policy calls. */
internal class VpnPolicyHandlers(private val runtime: DaemonRuntime, private val profileSettings: SettingsStore) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.MainUserVpnPolicy) { params ->
            val session = runtime.companionSession ?: throw noSession()
            applyPolicy(params.enabled, session, runtime.mainScope.settings) { runtime.companionSession === session }
        }
        on(Methods.ProfileVpnPolicy) { params ->
            val session = runtime.primarySession ?: throw noSession()
            applyPolicy(params.enabled, session, profileSettings) { runtime.primarySession === session }
        }
    }

    private fun applyPolicy(
        enabled: Boolean,
        session: AppSession,
        settings: SettingsStore,
        stillAttached: () -> Boolean,
    ) {
        val policy = AndroidVpnPolicy(runtime.system, session, settings)
        try {
            DaemonTarget.requireSelected(runtime.targetUserId, runtime.system, runtime.mainScope.settings)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.UNAVAILABLE, failure.describe(), failure)
        } catch (failure: IllegalStateException) {
            throw RpcException(ErrorCode.UNAVAILABLE, failure.describe(), failure)
        }
        applyTekitVpnPolicy(enabled, policy) {
            if (!stillAttached()) throw noSession()
        }
    }

    private fun noSession() = RpcException(ErrorCode.UNAVAILABLE, "The VPN policy App session is no longer attached")
}

internal interface LiveVpnPolicy {
    fun selectedPackage(): String?
    fun lockdownMatches(enabled: Boolean): Boolean
    fun requireChangeAllowed()
    fun setAlwaysOn(packageName: String?, lockdown: Boolean): Boolean
}

internal fun applyTekitVpnPolicy(enabled: Boolean, policy: LiveVpnPolicy, requireCurrent: () -> Unit) {
    val selected = policy.selectedPackage()
    if (selected != null && selected != Endpoints.APP_PACKAGE) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "Android selected another always-on VPN provider")
    }
    val wanted = Endpoints.APP_PACKAGE.takeIf { enabled }
    if (!enabled && selected == null) {
        if (policy.lockdownMatches(false)) return
        throw RpcException(ErrorCode.UNAVAILABLE, "Android reports Lockdown without a tekit always-on VPN selection")
    }

    // An enable request can restore Android authorization even when the selected package matches.
    policy.requireChangeAllowed()
    if (policy.selectedPackage() != selected) {
        throw RpcException(ErrorCode.UNAVAILABLE, "Android changed the always-on VPN selection during the request")
    }
    requireCurrent()
    if (!policy.setAlwaysOn(wanted, lockdown = enabled)) {
        throw RpcException(ErrorCode.UNAVAILABLE, "Android rejected the tekit always-on VPN policy")
    }
    if (policy.selectedPackage() != wanted || !policy.lockdownMatches(enabled)) {
        throw RpcException(ErrorCode.INTERNAL, "Could not verify the applied Android VPN policy")
    }
}

private class AndroidVpnPolicy(
    private val context: Context,
    session: AppSession,
    private val settings: SettingsStore,
) : LiveVpnPolicy {
    private val userId = session.userId
    private val user = UserHandle.getUserHandleForUid(session.appUid)
    private val sdk = Build.VERSION.SDK_INT

    override fun selectedPackage(): String? = platformCall("read the active always-on VPN package") {
        val manager = vpnManager()
        manager.javaClass.getMethod("getAlwaysOnVpnPackageForUser", Int::class.javaPrimitiveType)
            .invoke(manager, userId) as String?
    }

    override fun lockdownMatches(enabled: Boolean): Boolean {
        val persisted = settings.secure("always_on_vpn_lockdown")
        val persistedMatches = if (enabled) persisted == "1" else persisted == null || persisted == "0"
        if (!persistedMatches || sdk == Build.VERSION_CODES.P) return persistedMatches

        return platformCall("read Android's active VPN Lockdown policy") {
            val manager = vpnManager()
            val locked = manager.javaClass.getMethod("isVpnLockdownEnabled", Int::class.javaPrimitiveType)
                .invoke(manager, userId) as Boolean
            locked == enabled
        }
    }

    override fun requireChangeAllowed() {
        val restricted = platformCall("read the Android user's VPN configuration restriction") {
            val users = context.getSystemService(UserManager::class.java)
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "Android UserManager is unavailable")
            val method = if (sdk >= Build.VERSION_CODES.R) "hasUserRestrictionForUser" else "hasUserRestriction"
            users.javaClass.getMethod(method, String::class.java, UserHandle::class.java)
                .invoke(users, UserManager.DISALLOW_CONFIG_VPN, user) as Boolean
        }
        if (restricted) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "An Android user restriction disallows VPN configuration")
        }

        if (sdk >= Build.VERSION_CODES.R && administratorVpnPackage() != null) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "An Android administrator manages the always-on VPN policy")
        }
    }

    private fun administratorVpnPackage(): String? = platformCall("read the administrator's VPN policy") {
        val userContext = if (userId == Endpoints.USER_ID) context else {
            Context::class.java.getMethod("createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType)
                .invoke(context, user, 0) as Context
        }
        val admin = userContext.getSystemService(DevicePolicyManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "Android DevicePolicyManager is unavailable")
        admin.javaClass.getMethod("getAlwaysOnVpnPackage").invoke(admin) as String?
    }

    override fun setAlwaysOn(packageName: String?, lockdown: Boolean): Boolean =
        platformCall("set the live always-on VPN policy", mutating = true) {
            val manager = vpnManager()
            val parameterTypes = arrayOf(
                Int::class.javaPrimitiveType, String::class.java, Boolean::class.javaPrimitiveType,
            )
            if (sdk == Build.VERSION_CODES.P) {
                manager.javaClass.getMethod("setAlwaysOnVpnPackageForUser", *parameterTypes)
                    .invoke(manager, userId, packageName, lockdown) as Boolean
            } else {
                manager.javaClass.getMethod("setAlwaysOnVpnPackageForUser", *parameterTypes, List::class.java)
                    .invoke(manager, userId, packageName, lockdown, null) as Boolean
            }
        }

    private fun vpnManager(): Any {
        val manager = if (sdk >= Build.VERSION_CODES.S) context.getSystemService(VpnManager::class.java)
        else context.getSystemService(ConnectivityManager::class.java)
        return manager ?: throw RpcException(ErrorCode.UNAVAILABLE, "Android's live VPN policy service is unavailable")
    }
}

private inline fun <T> platformCall(operation: String, mutating: Boolean = false, action: () -> T): T = try {
    action()
} catch (failure: InvocationTargetException) {
    throw vpnPolicyFailure(operation, failure.targetException ?: failure, mutating)
} catch (failure: ReflectiveOperationException) {
    throw vpnPolicyFailure(operation, failure, mutating)
} catch (failure: LinkageError) {
    throw vpnPolicyFailure(operation, failure, mutating)
} catch (failure: RuntimeException) {
    throw vpnPolicyFailure(operation, failure, mutating)
}

private fun vpnPolicyFailure(operation: String, failure: Throwable, mutating: Boolean): RpcException {
    val code = when (failure) {
        is SecurityException -> ErrorCode.PERMISSION_DENIED
        is ReflectiveOperationException, is LinkageError, is UnsupportedOperationException -> ErrorCode.UNAVAILABLE
        else -> if (mutating) ErrorCode.INTERNAL else ErrorCode.UNAVAILABLE
    }
    return RpcException(code, "Could not $operation: ${failure.describe()}", failure)
}
