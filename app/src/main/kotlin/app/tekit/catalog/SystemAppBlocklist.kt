package app.tekit.catalog

import app.tekit.DaemonClient
import app.tekit.ProductRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import kotlinx.coroutines.CancellationException

/** Maintains the App-owned blocklist under the shared package mutation lock. */
internal object SystemAppBlocklist {
    private val packageNamePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val catalogueDependencies = setOf(
        Endpoints.APP_PACKAGE,
        Endpoints.MDM_SERVICE_PACKAGE,
        Endpoints.IFly_LOGIN_PACKAGE,
    )

    fun isPackageName(value: String): Boolean = value.length <= 255 && packageNamePattern.matches(value)

    fun requireUnblocked(state: AppState, packageName: String) {
        if (packageName in state.blockedSystemApps) {
            throw RpcException(ErrorCode.BAD_REQUEST, "系统应用 $packageName 已屏蔽")
        }
    }

    /** Saves the intent before either operation so a partial failure can be retried. */
    suspend fun block(runtime: ProductRuntime, packageName: String): String? {
        if (!isPackageName(packageName)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "包名无效：$packageName")
        }
        val state = runtime.state
        if (isProtected(state, packageName)) {
            throw RpcException(ErrorCode.BAD_REQUEST, "无法屏蔽系统应用 $packageName")
        }
        if (packageName !in state.blockedSystemApps) {
            runtime.persistState {
                it.copy(blockedSystemApps = (it.blockedSystemApps + packageName).sorted())
            }
        }
        return clean(runtime, packageName)
    }

    /** Clears a stale row before releasing the exclusion so it can return through an OEM sync. */
    suspend fun unblock(runtime: ProductRuntime, packageName: String) {
        val state = runtime.state
        if (packageName !in state.blockedSystemApps) return
        if (!isProtected(state, packageName)) {
            runtime.daemonClient.call(Methods.MdmRowDelete, PackageParams(packageName))
        }
        runtime.persistState { it.copy(blockedSystemApps = it.blockedSystemApps - packageName) }
    }

    /** Reapplies the blocklist when syncing so interrupted or failed cleanup can converge. */
    suspend fun enforce(runtime: ProductRuntime): List<String> {
        val state = runtime.state
        return state.blockedSystemApps.mapNotNull { packageName ->
            if (isProtected(state, packageName)) return@mapNotNull null
            clean(runtime, packageName)?.let { "$packageName：$it" }
        }
    }

    private fun isProtected(state: AppState, packageName: String): Boolean =
        packageName in catalogueDependencies || packageName in state.managedApps ||
            packageName in state.mdmScope || state.installClaims.any { it.packageName == packageName }

    /** Catalogue removal and uninstallation can each succeed independently. */
    private suspend fun clean(runtime: ProductRuntime, packageName: String): String? {
        val params = PackageParams(packageName)
        val errors = listOf(Methods.MdmRowDelete, Methods.MdmUninstall).mapNotNull { method ->
            val timeoutMs = when (method) {
                Methods.MdmUninstall -> DaemonClient.TIMEOUT_MS + Methods.PACKAGE_UNINSTALL_WAIT_MS
                else -> DaemonClient.TIMEOUT_MS
            }
            try {
                runtime.daemonClient.call(method, params, timeoutMs)
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                "${method.name}：${failure.describe()}"
            }
        }
        return errors.joinToString("；").ifEmpty { null }
    }
}
