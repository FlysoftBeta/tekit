package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.UsbDebugging
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * The helper-policy rows teardown and dehydrate release. The install whitelist, catalogue rows and
 * the service refresh stay with the lifecycle operation that owns that package set.
 */
internal class MdmPolicyCleanup(
    private val helperPolicy: HelperPolicyStore,
    private val usbDebugging: UsbDebugging,
) {
    /**
     * Removes tekit's helper-policy rows. A failed row is reported and the remaining rows still run.
     * The callback receives the device payload of the failed row.
     */
    fun removeHelperPolicies(onFailure: (device: String, failure: Exception) -> Unit) {
        fun release(device: String, action: () -> Unit) {
            try {
                action()
            } catch (failure: Exception) {
                onFailure(device, failure)
            }
        }
        release(HelperPolicyStore.USB_ADB_DEVICE, usbDebugging::release)
        release(HelperPolicyStore.BLUETOOTH_DEVICE, helperPolicy::releaseBluetooth)
    }

    companion object {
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
