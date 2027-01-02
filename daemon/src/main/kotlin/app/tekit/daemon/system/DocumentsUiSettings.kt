package app.tekit.daemon.system

import android.content.pm.PackageManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Applies the file-picker override through Main's package service. */
internal object DocumentsUiSettings {
    const val PACKAGE = "com.android.documentsui"

    fun reconcile(packages: Packages?, enabled: Boolean) {
        if (packages == null) return
        setState(
            packages,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
        )
    }

    fun release(packages: Packages?) {
        val manager = packages ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        setState(manager, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    private fun setState(packages: Packages, state: Int) {
        try {
            packages.setApplicationEnabledSettingIfNeeded(PACKAGE, state)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
        } catch (_: IllegalArgumentException) {
            // PackageManager can report an absent package as an invalid argument.
        }
    }
}
