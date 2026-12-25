package app.tekit.adb

import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/**
 * Package-service state changes for hydrate, run as shell (uid 2000).
 *
 * Hydrate unhides tekit only after its MDM self row is registered, then restores its enabled
 * setting to `DEFAULT`. The hidden-state and enabled-state results are read back: a binder that
 * reports success but leaves the package hidden or still disabled fails the helper.
 */
internal object PackageState {
    private const val TAG = "tekit-adb"
    private const val SHELL_PACKAGE = "com.android.shell"

    /** Unhides tekit and returns its enabled setting to `DEFAULT`. */
    fun unhideAndEnable() {
        val packageManager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw BootstrapFailure("the package service is unavailable")
        mapped("unhide ${Endpoints.APP_PACKAGE}") {
            val hidden = packageManager.getApplicationHiddenSettingAsUser(
                Endpoints.APP_PACKAGE,
                Endpoints.USER_ID,
            )
            if (hidden) {
                val changed = packageManager.setApplicationHiddenSettingAsUser(
                    Endpoints.APP_PACKAGE,
                    false,
                    Endpoints.USER_ID,
                )
                if (!changed) {
                    throw BootstrapFailure(
                        "the package service did not change the hidden setting of " +
                            Endpoints.APP_PACKAGE,
                    )
                }
                Log.i(TAG, "unhid ${Endpoints.APP_PACKAGE}")
            }
            val stillHidden = packageManager.getApplicationHiddenSettingAsUser(
                Endpoints.APP_PACKAGE,
                Endpoints.USER_ID,
            )
            if (stillHidden) {
                throw BootstrapFailure(
                    "${Endpoints.APP_PACKAGE} is still hidden after the unhide request",
                )
            }
        }
        mapped("restore the enabled setting of ${Endpoints.APP_PACKAGE}") {
            val current = packageManager.getApplicationEnabledSetting(
                Endpoints.APP_PACKAGE,
                Endpoints.USER_ID,
            )
            if (current != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                Log.i(
                    TAG,
                    "restoring ${Endpoints.APP_PACKAGE} enabled setting from $current to DEFAULT",
                )
                packageManager.setApplicationEnabledSetting(
                    Endpoints.APP_PACKAGE,
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    PackageManager.DONT_KILL_APP,
                    Endpoints.USER_ID,
                    SHELL_PACKAGE,
                )
            }
            val restored = packageManager.getApplicationEnabledSetting(
                Endpoints.APP_PACKAGE,
                Endpoints.USER_ID,
            )
            if (restored != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                throw BootstrapFailure(
                    "${Endpoints.APP_PACKAGE} enabled setting is $restored after restore; " +
                        "expected DEFAULT",
                )
            }
        }
    }

    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: BootstrapFailure) {
        throw failure
    } catch (failure: SecurityException) {
        throw BootstrapFailure(
            "the shell uid is not allowed to $what: ${failure.describe()}",
            failure,
        )
    } catch (failure: RemoteException) {
        throw BootstrapFailure("the package service failed to $what: ${failure.describe()}", failure)
    } catch (failure: LinkageError) {
        throw BootstrapFailure(
            "this release cannot $what: IPackageManager hidden-state methods are unavailable: " +
                failure.describe(),
            failure,
        )
    }
}
