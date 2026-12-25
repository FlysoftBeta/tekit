package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * The MDM policy state teardown and dehydrate release: tekit's helper-policy rows and the install
 * whitelist. The catalogue rows and the service refresh stay with their callers.
 */
internal class MdmPolicyCleanup(
    private val settings: SettingsStore,
    private val helperPolicy: HelperPolicyStore,
) {
    /**
     * Removes tekit's helper-policy rows. A failed row is reported and the remaining rows still run.
     * The callback receives the device payload of the failed row.
     */
    fun removeHelperPolicies(onFailure: (device: String, failure: Exception) -> Unit) {
        for (device in MDM_POLICY_ROWS) {
            try {
                helperPolicy.remove(device)
            } catch (failure: Exception) {
                onFailure(device, failure)
            }
        }
    }

    /** Removes the packages from the install whitelist with one settings write. */
    fun removeInstallWhitelist(packages: Collection<String>) {
        val targets = packages.map(String::trim).filter(String::isNotEmpty).distinct()
        if (targets.isNotEmpty()) {
            settings.removeInstallWhitelist(targets)
        }
    }

    companion object {
        /** Device-policy payloads tekit owns in the helper-policy table. */
        val MDM_POLICY_ROWS = listOf(
            HelperPolicyStore.USB_ADB_DEVICE,
            HelperPolicyStore.BLUETOOTH_DEVICE,
        )

        /**
         * True when mdmservice is installed, false when it is absent. A missing package service or
         * any other package failure is thrown for the caller to report.
         */
        fun mdmServiceInstalled(packages: Packages?): Boolean {
            if (packages == null) {
                throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
            }
            return try {
                packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
                true
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.NOT_FOUND) {
                    Log.i(
                        TAG,
                        "${Endpoints.MDM_SERVICE_PACKAGE} is not installed; skipping its state",
                    )
                    false
                } else {
                    throw failure
                }
            }
        }

        private const val TAG = "tekit-daemon-mdm-policy"
    }
}
