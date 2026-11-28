package app.tekit.daemon.core

import android.content.ComponentName
import android.content.Intent
import android.util.Log
import app.tekit.protocol.Endpoints

/**
 * Requests an OEM silent install through the exported `MdmSilentInstallReceiver`.
 *
 * teksystemd runs from `app_process` without an ActivityManager ProcessRecord, so it cannot bind
 * `MdmSdkService`; AMS rejects every `bindService` from the system Context. The receiver is a
 * broadcast target and works from the same Context. It authorizes a request by the `package`
 * extra; `com.iflytek.mdmstore` is in its fixed trusted list. The actual install is asynchronous,
 * so callers poll the package manager.
 */
internal class MdmSdkClient(private val system: SystemContext) {
    fun silentInstall(apkPath: String) {
        val intent = Intent(Endpoints.MDM_SILENT_INSTALL_ACTION)
            .setComponent(
                ComponentName(
                    Endpoints.MDM_SERVICE_PACKAGE,
                    Endpoints.MDM_SILENT_INSTALL_RECEIVER_CLASS,
                ),
            )
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            .putExtra("package", Endpoints.MDM_INSTALL_SOURCE_PACKAGE)
            .putExtra("path", apkPath)
            .putExtra("installPkg", Endpoints.APP_PACKAGE)
        system.sendBroadcast(intent)
        Log.i(TAG, "requested silent install of $apkPath")
    }

    private companion object {
        const val TAG = "teksystemd-mdm"
    }
}
