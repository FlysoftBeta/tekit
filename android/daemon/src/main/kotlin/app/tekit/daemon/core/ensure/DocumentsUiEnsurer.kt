package app.tekit.daemon.core.ensure

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Keeps the system file manager enabled while [DevicePolicy.allowDocumentsUi] is on, at its default state otherwise. */
internal class DocumentsUiEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "documents-ui"
    override val requiresPolicy = true

    override suspend fun apply(desired: DevicePolicy) {
        val documentsUi = Endpoints.DOCUMENTS_UI_PACKAGE
        try {
            val target = if (desired.allowDocumentsUi) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            if (system.applicationEnabledSetting(documentsUi) != target) {
                system.setApplicationEnabled(documentsUi, if (desired.allowDocumentsUi) true else null)
            }
        } catch (failure: RpcException) {
            absent(failure)
        }
    }

    override suspend fun restore(desired: DevicePolicy) {
        try {
            system.setApplicationEnabled(Endpoints.DOCUMENTS_UI_PACKAGE, null)
        } catch (failure: RpcException) {
            absent(failure)
        }
    }

    /** A device without the package has nothing to keep; any other failure reaches the engine. */
    private fun absent(failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) throw failure
        Log.w(TAG, "${Endpoints.DOCUMENTS_UI_PACKAGE} is not installed: ${failure.describe()}")
    }

    private companion object {
        const val TAG = "teksystemd-documentsui"
    }
}
