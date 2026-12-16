package app.tekit.daemon.system

import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** The internal restore stage; it stays inside the daemon and is not part of the RPC result. */
internal enum class VpnRestoreStage {
    ALWAYS_ON,
    APP_OPS,
    CONFIRM_DIALOG,
}

/** One failed restore item with the stage the daemon used internally. */
internal data class VpnRestoreItem(val stage: VpnRestoreStage, val error: RpcError)

/**
 * The one-shot undo of the VPN state the ensure pass writes while the App's VPN is enabled.
 *
 * It runs on the transition to `vpnEnabled=false` and from an explicit repair or companion removal,
 * never from the ten-second ensure loop. The settings, package service and App UID are the main
 * user's scope, the fixed scope the cleanup applies to. Each item runs best effort: a failed item
 * is reported and the remaining items still run. The App's own `activate_vpn` op is restored to
 * `MODE_DEFAULT`, and so is mdmservice's when that package is installed; [Packages] is the only
 * package service the daemon may use, so its absence is reported per item instead of guessed.
 */
internal class VpnRestore(
    private val settings: SettingsStore,
    private val appOps: AppOps,
    private val packages: Packages?,
    private val appUid: Int?,
) {
    fun run(): List<VpnRestoreItem> {
        val failures = mutableListOf<VpnRestoreItem>()
        clearAlwaysOnVpn(failures)
        restoreAppOps(failures)
        restoreConfirmDialog(failures)
        return failures
    }

    /** Clears always-on VPN only while tekit is still the always-on package. */
    private fun clearAlwaysOnVpn(failures: MutableList<VpnRestoreItem>) {
        attempt(VpnRestoreStage.ALWAYS_ON, "clear tekit's always-on VPN", failures) {
            if (settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) != Endpoints.APP_PACKAGE) {
                return@attempt
            }
            // Lockdown first: if the package write fails, a retry still sees tekit as the VPN app.
            settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_LOCKDOWN, null)
            settings.putSecure(EnsureTargets.ALWAYS_ON_VPN_APP, null)
        }
    }

    /** Restores the App's and, when installed, mdmservice's `activate_vpn` op. */
    private fun restoreAppOps(failures: MutableList<VpnRestoreItem>) {
        val uid = appUid
        if (uid == null) {
            failures += toFailure(
                VpnRestoreStage.APP_OPS,
                "restore the App's activate_vpn app op",
                RpcException(ErrorCode.UNAVAILABLE, "the App is not attached"),
            )
        } else {
            attempt(VpnRestoreStage.APP_OPS, "restore the App's activate_vpn app op", failures) {
                appOps.setMode(
                    AppOps.ACTIVATE_VPN,
                    uid,
                    Endpoints.APP_PACKAGE,
                    AppOpsManager.MODE_DEFAULT,
                )
            }
        }
        val manager = packages
        if (manager == null) {
            failures += toFailure(
                VpnRestoreStage.APP_OPS,
                "look up ${Endpoints.MDM_SERVICE_PACKAGE}",
                RpcException(ErrorCode.UNAVAILABLE, "the package service is not available"),
            )
            return
        }
        val mdmserviceUid = try {
            manager.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                failures += toFailure(
                    VpnRestoreStage.APP_OPS,
                    "look up ${Endpoints.MDM_SERVICE_PACKAGE}",
                    failure,
                )
            }
            return
        }
        attempt(VpnRestoreStage.APP_OPS, "restore the MDM activate_vpn app op", failures) {
            appOps.setMode(
                AppOps.ACTIVATE_VPN,
                mdmserviceUid,
                Endpoints.MDM_SERVICE_PACKAGE,
                AppOpsManager.MODE_DEFAULT,
            )
        }
    }

    /** Restores the system VPN consent dialog; an absent dialog package is already restored. */
    private fun restoreConfirmDialog(failures: MutableList<VpnRestoreItem>) {
        attempt(VpnRestoreStage.CONFIRM_DIALOG, "restore the VPN confirmation dialog", failures) {
            val manager = packages
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
            try {
                if (manager.getComponentEnabledSetting(EnsureTargets.VPN_CONFIRM_DIALOG) !=
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                ) {
                    manager.setComponentEnabledSetting(
                        EnsureTargets.VPN_CONFIRM_DIALOG,
                        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                        0,
                    )
                }
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.NOT_FOUND) {
                    throw failure
                }
            } catch (failure: IllegalArgumentException) {
                // The dialog package is not installed; there is no component state to restore.
            }
        }
    }

    private inline fun attempt(
        stage: VpnRestoreStage,
        what: String,
        failures: MutableList<VpnRestoreItem>,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (failure: Exception) {
            Log.w(TAG, "$stage: $what failed: ${failure.describe()}", failure)
            failures += toFailure(stage, what, failure)
        }
    }

    private fun toFailure(
        stage: VpnRestoreStage,
        what: String,
        failure: Exception,
    ): VpnRestoreItem = VpnRestoreItem(stage, toError(what, failure))

    /** Keeps the failed operation's code and describes it the same way the companion removal report does. */
    private fun toError(what: String, failure: Exception): RpcError {
        if (failure is RpcException) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
            return RpcError(failure.code, "$what: $detail")
        }
        return RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}")
    }

    private companion object {
        const val TAG = "tekit-daemon-vpn-restore"
    }
}
